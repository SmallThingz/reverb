use crate::bridge::{self, Error, Result};
use jni::{JNIEnv, JavaVM, objects::{GlobalRef, JClass, JObject, JValue}};
use std::{path::PathBuf, sync::{Arc, OnceLock}};

pub struct Platform {
    pub vm: JavaVM,
    pub context: GlobalRef,
    loader: GlobalRef,
    pub sdk: i32,
    pub files: PathBuf,
    pub no_backup: PathBuf,
    pub cache: PathBuf,
    pub package: String,
}
static PLATFORM: OnceLock<Arc<Platform>> = OnceLock::new();

fn promoted_local<'a>(env: &JNIEnv<'a>, value: JObject<'a>, unavailable: &str) -> Result<JObject<'a>> {
    // Delete a rejected local even while an exception is pending; leave the exception for the boundary.
    let value = env.auto_local(value);
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if value.is_null() { return Err(Error::Unavailable(unavailable.into())); }
    Ok(value.forget())
}

impl Platform {
    pub fn initialize(env: &mut JNIEnv<'_>, context: &JObject<'_>) -> Result<Arc<Self>> {
        if let Some(platform) = PLATFORM.get() { return Ok(platform.clone()); }
        bridge::rust_frame(env, 32, |env| {
            let app = env.call_method(context, "getApplicationContext", "()Landroid/content/Context;", &[])?.l()?;
            let app = if app.is_null() {
                // Never promote an Activity or Service to process lifetime.
                if context.is_null() || !env.is_instance_of(context, "android/app/Application")? {
                    return Err(Error::Unavailable("application context unavailable".into()));
                }
                env.new_local_ref(context)?
            } else { app };
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if app.is_null() { return Err(Error::Unavailable("application context unavailable".into())); }
            let loader = env.call_method(&app, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?.l()?;
            if loader.is_null() { return Err(Error::Unavailable("application class loader unavailable".into())); }
            let sdk = env.get_static_field("android/os/Build$VERSION", "SDK_INT", "I")?.i()?;
            let package = env.call_method(&app, "getPackageName", "()Ljava/lang/String;", &[])?.l()?;
            let package = bridge::string(env, package)?;
            fn directory(env: &mut JNIEnv<'_>, app: &JObject<'_>, method: &str) -> Result<PathBuf> {
                let file = env.call_method(app, method, "()Ljava/io/File;", &[])?.l()?;
                let path = env.call_method(file, "getAbsolutePath", "()Ljava/lang/String;", &[])?.l()?;
                Ok(PathBuf::from(bridge::string(env, path)?))
            }
            let files = directory(env, &app, "getFilesDir")?;
            let no_backup = directory(env, &app, "getNoBackupFilesDir")?;
            let cache = directory(env, &app, "getCacheDir")?;
            // JNI 0.21's NewGlobalRef wrapper can return a null ref with an OOME pending.
            let context = env.new_global_ref(&app)?;
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if context.as_obj().is_null() { return Err(Error::Unavailable("cannot retain application context".into())); }
            let loader = env.new_global_ref(loader)?;
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if loader.as_obj().is_null() { return Err(Error::Unavailable("cannot retain class loader".into())); }
            let candidate = Arc::new(Self { vm: env.get_java_vm()?, context,
                loader, sdk, files, no_backup, cache, package });
            let _ = PLATFORM.set(candidate);
            Self::get()
        })
    }

    pub fn get() -> Result<Arc<Self>> {
        PLATFORM.get().cloned().ok_or_else(|| Error::Unavailable("application not initialized".into()))
    }

    /// Returns only Rust-owned values or global references, with Java failures captured as Rust errors.
    pub fn with_env<T>(&self, operation: impl FnOnce(&mut JNIEnv<'_>) -> Result<T>) -> Result<T> {
        let mut env = self.vm.attach_current_thread()?;
        // A preexisting throwable rejects this operation before opening its frame.
        bridge::normalize_pending(&mut env, Ok(()))?;
        let outcome = bridge::rust_frame(&mut env, 128, operation);
        // Capture in the outer frame, including PushLocalFrame failure and Ok with a throwable pending.
        bridge::normalize_pending(&mut env, outcome)
    }

    pub fn class<'a>(&self, env: &mut JNIEnv<'a>, name: &str) -> Result<JClass<'a>> {
        let class = env.with_local_frame_returning_local(8, |env| -> Result<JObject<'_>> {
            let name = env.new_string(name.replace('/', "."))?;
            let class = env.call_method(self.loader.as_obj(), "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", &[(&name).into()])?.l()?;
            if class.is_null() { return Err(Error::Unavailable("application class unavailable".into())); }
            Ok(class)
        })?;
        Ok(JClass::from(promoted_local(env, class, "application class unavailable")?))
    }

    pub fn service<'a>(&self, env: &mut JNIEnv<'a>, name: &str) -> Result<JObject<'a>> {
        let service = env.with_local_frame_returning_local(8, |env| {
            let name = env.new_string(name)?;
            let service = env.call_method(self.context.as_obj(), "getSystemService", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&name).into()])?.l()?;
            if service.is_null() { Err(Error::Unavailable("Android service unavailable".into())) } else { Ok(service) }
        })?;
        promoted_local(env, service, "Android service unavailable")
    }

    pub fn resource(&self, env: &mut JNIEnv<'_>, kind: &str, name: &str) -> Result<i32> {
        bridge::rust_frame(env, 8, |env| {
            let resources = env.call_method(self.context.as_obj(), "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
            let name = env.new_string(name)?;
            let kind = env.new_string(kind)?;
            let package = env.new_string(&self.package)?;
            let id = env.call_method(resources, "getIdentifier", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
                &[(&name).into(), (&kind).into(), (&package).into()])?.i()?;
            if id == 0 { Err(Error::Invalid("missing packaged resource".into())) } else { Ok(id) }
        })
    }

    pub fn text(&self, env: &mut JNIEnv<'_>, name: &str) -> Result<String> {
        let id = self.resource(env, "string", name)?;
        let text = env.call_method(self.context.as_obj(), "getString", "(I)Ljava/lang/String;", &[id.into()])?.l()?;
        bridge::string(env, text)
    }

    pub fn permission(&self, env: &mut JNIEnv<'_>, permission: &str) -> Result<bool> {
        bridge::rust_frame(env, 4, |env| {
            let name = env.new_string(permission)?;
            Ok(env.call_method(self.context.as_obj(), "checkSelfPermission", "(Ljava/lang/String;)I", &[(&name).into()])?.i()? == 0)
        })
    }

    pub fn intent<'a>(&self, env: &mut JNIEnv<'a>, component: &str, action: Option<&str>) -> Result<JObject<'a>> {
        let intent = env.with_local_frame_returning_local(8, |env| -> Result<JObject<'_>> {
            let class = self.class(env, component)?;
            let intent = env.new_object("android/content/Intent", "(Landroid/content/Context;Ljava/lang/Class;)V",
                &[self.context.as_obj().into(), (&class).into()])?;
            if let Some(action) = action {
                let value = env.new_string(action)?;
                env.call_method(&intent, "setAction", "(Ljava/lang/String;)Landroid/content/Intent;", &[(&value).into()])?;
            }
            Ok(intent)
        })?;
        promoted_local(env, intent, "Android intent unavailable")
    }

    /// A null ComponentName is a rejected handoff, even when Android did not throw.
    pub fn start_service(&self, env: &mut JNIEnv<'_>, intent: &JObject<'_>, foreground: bool) -> Result<()> {
        bridge::rust_frame(env, 4, |env| {
            let method = if foreground { "startForegroundService" } else { "startService" };
            let result = env.call_method(self.context.as_obj(), method,
                "(Landroid/content/Intent;)Landroid/content/ComponentName;", &[intent.into()])?.l()?;
            if result.is_null() { Err(Error::Unavailable("service lifetime handoff rejected".into())) } else { Ok(()) }
        })
    }

    pub fn system_dark(&self, env: &mut JNIEnv<'_>) -> Result<bool> {
        bridge::rust_frame(env, 8, |env| {
            let resources = env.call_method(self.context.as_obj(), "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
            let configuration = env.call_method(resources, "getConfiguration", "()Landroid/content/res/Configuration;", &[])?.l()?;
            Ok(env.get_field(configuration, "uiMode", "I")?.i()? & 0x30 == 0x20)
        })
    }

    pub fn uptime(env: &mut JNIEnv<'_>) -> Result<u64> {
        let value = env.call_static_method("android/os/SystemClock", "uptimeMillis", "()J", &[])?.j()?;
        Ok(value.max(0) as u64)
    }

    pub fn extra_int(env: &mut JNIEnv<'_>, intent: &JObject<'_>, key: &str, fallback: i32) -> Result<i32> {
        bridge::rust_frame(env, 4, |env| {
            let key = env.new_string(key)?;
            Ok(env.call_method(intent, "getIntExtra", "(Ljava/lang/String;I)I", &[(&key).into(), JValue::Int(fallback)])?.i()?)
        })
    }
}

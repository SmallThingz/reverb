//! Process-lifetime unexpected-failure boundary. Fatal JVM errors are persisted before
//! delegating to Android's original handler, never queued behind a dying app worker.
use crate::{bridge::{self, Error, Result}, incident_platform::AndroidIncidents, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject, JObjectArray, JThrowable}};
use reverb_core::incidents::RecordingIncidentStore;
use std::{cell::Cell, fmt::{self, Write as _}, io, panic::{catch_unwind, AssertUnwindSafe}, sync::{Arc, OnceLock, atomic::{AtomicBool, Ordering}}, thread::{self, LocalKey}, time::Duration};

type Store = RecordingIncidentStore<AndroidIncidents>;
struct Handler { store: Arc<Store>, previous: Option<GlobalRef>, java: GlobalRef, installed: AtomicBool }
static HANDLER: OnceLock<Handler> = OnceLock::new();
struct Recovery { store: Arc<Store>, started: AtomicBool }
static RECOVERY: OnceLock<Recovery> = OnceLock::new();
fn recovery_owner(store: &Arc<Store>) -> io::Result<&'static Recovery> {
    let owner = RECOVERY.get_or_init(|| Recovery { store: store.clone(), started: AtomicBool::new(false) });
    if !Arc::ptr_eq(&owner.store, store) { return Err(io::Error::other("process error store owner changed")); }
    Ok(owner)
}
thread_local! {
    static REPORTING: Cell<bool> = const { Cell::new(false) };
    static UNCAUGHT: Cell<bool> = const { Cell::new(false) };
}
struct Active(&'static LocalKey<Cell<bool>>);
impl Active {
    fn enter(key: &'static LocalKey<Cell<bool>>) -> Option<Self> {
        key.try_with(|active| !active.replace(true)).ok().filter(|entered| *entered).map(|_| Self(key))
    }
}
impl Drop for Active { fn drop(&mut self) { let _ = self.0.try_with(|active| active.set(false)); } }

// Panic payloads may have user-defined Drop. Only a second panicking payload is leaked.
pub(crate) fn discard_panic(panic: Box<dyn std::any::Any + Send>) {
    if let Err(secondary) = catch_unwind(AssertUnwindSafe(|| drop(panic))) { std::mem::forget(secondary); }
}
fn contain<T>(work: impl FnOnce() -> T) -> Option<T> {
    match catch_unwind(AssertUnwindSafe(work)) {
        Ok(value) => Some(value),
        Err(panic) => { discard_panic(panic); None }
    }
}

#[cfg(target_os = "android")]
#[link(name = "log")]
extern "C" { fn __android_log_write(priority: libc::c_int, tag: *const libc::c_char, text: *const libc::c_char) -> libc::c_int; }
/// No JNI, allocation, incident recursion, or panic on a failed log write.
fn native_log(message: &str) {
    #[cfg(target_os = "android")]
    {
        let mut bytes = [0u8; 2048];
        let mut used = 0;
        for c in message.chars() {
            let c = if c == '\0' { '?' } else { c };
            if used + c.len_utf8() >= bytes.len() { break; }
            used += c.encode_utf8(&mut bytes[used..]).len();
        }
        unsafe { __android_log_write(6, c"ReverbProcess".as_ptr(), bytes.as_ptr().cast()); }
    }
    #[cfg(not(target_os = "android"))]
    unsafe {
        libc::write(libc::STDERR_FILENO, message.as_ptr().cast(), message.len().min(2047));
        libc::write(libc::STDERR_FILENO, b"\n".as_ptr().cast(), 1);
    }
}

/// Called on an attached bootstrap worker after publishing the retained environment.
/// A failed Java setter can be retried without replacing the saved original handler.
pub fn install(platform: &Platform, env: &mut JNIEnv<'_>, store: Arc<Store>) -> Result<()> {
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    recovery_owner(&store)?;
    if HANDLER.get().is_none() {
        let candidate = bridge::rust_frame(env, 12, |env| {
            let previous = env.call_static_method("java/lang/Thread", "getDefaultUncaughtExceptionHandler",
                "()Ljava/lang/Thread$UncaughtExceptionHandler;", &[])?.l()?;
            let previous = if previous.is_null() { None } else { Some(bridge::global(env, &previous)?) };
            let class = platform.class(env, "app.smallthingz.reverb.NativeUncaughtExceptionHandler")?;
            let java = env.new_object(class, "()V", &[])?;
            Ok(Handler { store: store.clone(), previous, java: bridge::global(env, &java)?, installed: AtomicBool::new(false) })
        })?;
        let _ = HANDLER.set(candidate);
    }
    let handler = HANDLER.get().ok_or_else(|| Error::Unavailable("process error owner unavailable".into()))?;
    if !Arc::ptr_eq(&handler.store, &store) { return Err(Error::Invalid("process error store owner changed".into())); }
    if !handler.installed.load(Ordering::Acquire) {
        env.call_static_method("java/lang/Thread", "setDefaultUncaughtExceptionHandler",
            "(Ljava/lang/Thread$UncaughtExceptionHandler;)V", &[handler.java.as_obj().into()])?;
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
        handler.installed.store(true, Ordering::Release);
    }
    Ok(())
}

/// Explicit unexpected faults only. Do not use for permission/lifecycle/cancel results.
/// Returns false before the shared owner is retained or during nested reporting.
pub fn record_native(description: &str) -> std::io::Result<bool> {
    let Some(store) = RECOVERY.get().map(|owner| &owner.store) else { return Ok(false); };
    let Some(_reporting) = Active::enter(&REPORTING) else { return Ok(false); };
    store.record_unexpected_error(description)?;
    Ok(true)
}

/// Worker owners can guard their outer boundary and still run their terminal cleanup.
/// Requires unwind-enabled Rust; no JNI/filesystem work is attempted from a panic hook.
pub fn guard<T>(source: &str, work: impl FnOnce() -> T) -> Option<T> {
    match catch_unwind(AssertUnwindSafe(work)) {
        Ok(value) => Some(value),
        Err(panic) => {
            let detail = panic.downcast_ref::<String>().map(String::as_str)
                .or_else(|| panic.downcast_ref::<&str>().copied()).unwrap_or("native panic");
            // Log the original before touching storage; reporting must not replace it.
            if contain(|| {
                native_log(source); native_log(detail);
                // At most three UTF-8 bytes per UTF-16 unit: no growth while reporting.
                let mut message = String::with_capacity(384 * 3);
                append(&mut message, source); append(&mut message, ": "); append(&mut message, detail);
                match record_native(&message) {
                    Ok(true) => {},
                    Ok(false) => native_log("Native panic incident owner unavailable or already reporting"),
                    Err(error) => {
                        message.clear(); append(&mut message, "Unable to persist native panic incident: ");
                        let _ = write!(Bounded(&mut message), "{error}"); native_log(&message);
                    },
                }
            }).is_none() { native_log("Native panic incident reporting panicked"); }
            discard_panic(panic);
            None
        }
    }
}

/// Best-effort finite startup retry, independent of UI/history formatting and capture readiness.
/// Durable pending identities remain owned by the store after this startup budget ends.
pub fn start_recovery(platform: Arc<Platform>, store: Arc<Store>) -> io::Result<()> {
    let owner = recovery_owner(&store)?;
    if owner.started.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire).is_err() { return Ok(()); }
    let spawned = thread::Builder::new().name("reverb-incident-recovery".into()).spawn(move || {
        guard("Incident startup recovery", || {
            let _ = platform.with_env(|env| {
                env.call_static_method("android/os/Process", "setThreadPriority", "(I)V", &[10.into()])?;
                Ok(())
            });
            let mut capture = store.recover_prior_session();
            if let Err(error) = &capture { native_log(&format!("Unable to recover prior recording incident: {error}")); }
            for attempt in 0..=5 {
                capture = match capture {
                    Err(_) => store.recover_prior_session(),
                    Ok(true) => store.retry_pending_capture_evidence(),
                    Ok(false) => Ok(false),
                };
                // A failed capture proof must never skip marking/recovering the app process.
                let app = store.recover_unexpected_process_exit();
                if attempt == 5 {
                    if let Err(error) = &capture { native_log(&format!("Unable to recover pending capture exit evidence: {error}")); }
                    if let Err(error) = &app { native_log(&format!("Unable to recover prior app-process incident: {error}")); }
                }
                if (matches!(capture, Ok(false)) && matches!(app, Ok(false))) || attempt == 5 { break; }
                thread::sleep(Duration::from_millis(500u64 << attempt));
            }
        });
    });
    if let Err(error) = spawned { owner.started.store(false, Ordering::Release); return Err(error); }
    Ok(())
}

// Copy at most the persisted UTF-16 budget even if a provider supplies a huge message.
fn bounded_string(env: &mut JNIEnv<'_>, value: JObject<'_>) -> Result<String> {
    if value.is_null() { return Ok(String::new()); }
    let value = env.auto_local(value);
    let count = env.call_method(&*value, "length", "()I", &[])?.i()?.clamp(0, 384);
    let chars = env.new_char_array(count)?;
    let chars = env.auto_local(chars);
    env.call_method(&*value, "getChars", "(II[CI)V", &[0.into(), count.into(), (&*chars).into(), 0.into()])?;
    let mut buffer = [0u16; 384];
    env.get_char_array_region(&*chars, 0, &mut buffer[..count as usize])?;
    Ok(String::from_utf16_lossy(&buffer[..count as usize]))
}
fn text_method(env: &mut JNIEnv<'_>, object: &JObject<'_>, method: &str) -> Result<String> {
    // Bound helper-created JNI locals too, not just the explicitly returned string.
    bridge::rust_frame(env, 12, |env| {
        let value = env.call_method(object, method, "()Ljava/lang/String;", &[])?.l()?;
        bounded_string(env, value)
    })
}
fn class_name(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<String> {
    let class = env.get_object_class(object)?;
    let class = env.auto_local(JObject::from(class));
    text_method(env, &*class, "getName")
}
fn append(message: &mut String, text: &str) {
    let mut left = 384usize.saturating_sub(message.encode_utf16().count());
    for c in text.chars() { if c.len_utf16() > left { break; } left -= c.len_utf16(); message.push(c); }
}
struct Bounded<'a>(&'a mut String);
impl fmt::Write for Bounded<'_> {
    fn write_str(&mut self, text: &str) -> fmt::Result { append(self.0, text); Ok(()) }
}
fn full(message: &str) -> bool { message.encode_utf16().count() >= 384 }
/// Preserve Throwable subclass diagnostics, as in the original JVM handler. The caller
/// contains secondary exceptions/panics without replacing the original Throwable.
fn throwable_method<'j>(env: &mut JNIEnv<'j>, object: &JObject<'_>, method: &str, signature: &str) -> Result<JObject<'j>> {
    Ok(env.call_method(object, method, signature, &[])?.l()?)
}
fn throwable_text(env: &mut JNIEnv<'_>, error: &JObject<'_>, message: &mut String) -> Result<()> {
    append(message, &class_name(env, error)?);
    if full(message) { return Ok(()); }
    let detail = throwable_method(env, error, "getMessage", "()Ljava/lang/String;")?;
    let detail = bounded_string(env, detail)?;
    if !detail.trim().is_empty() { append(message, ": "); append(message, detail.trim()); }
    Ok(())
}
fn diagnostics(env: &mut JNIEnv<'_>, thread: &JObject<'_>, error: &JObject<'_>, message: &mut String) -> Result<()> {
    // Preserve this prefix: process-exit enrichment deduplicates the fatal incident by it.
    append(message, "Uncaught exception on ");
    append(message, &text_method(env, thread, "getName")?);
    append(message, ": ");
    if full(message) { return Ok(()); }
    throwable_text(env, error, message)?;
    if full(message) { return Ok(()); }
    let frames = throwable_method(env, error, "getStackTrace", "()[Ljava/lang/StackTraceElement;")?;
    if !frames.is_null() {
        let frames = env.auto_local(JObjectArray::from(frames));
        let count = env.get_array_length(&*frames)?;
        let mut selected = None;
        for index in 0..count {
            let frame = env.get_object_array_element(&*frames, index)?;
            let frame = env.auto_local(frame);
            let name = text_method(env, &*frame, "getClassName")?;
            if index == 0 || name.starts_with("app.smallthingz.reverb") {
                selected = Some((name.clone(), text_method(env, &*frame, "getMethodName")?,
                    env.call_method(&*frame, "getLineNumber", "()I", &[])?.i()?));
            }
            if name.starts_with("app.smallthingz.reverb") { break; }
        }
        if let Some((name, method, line)) = selected {
            append(message, " @ "); append(message, name.rsplit('.').next().unwrap_or(&name));
            append(message, "."); append(message, &method);
            if line > 0 { append(message, ":"); append(message, &line.to_string()); }
        }
    }
    if full(message) { return Ok(()); }
    // Guard malicious/cyclic Throwable implementations; retained locals have one bounded frame.
    let first = env.new_local_ref(error)?;
    let mut causes = vec![env.auto_local(first)];
    for _ in 0..64 {
        let cause = throwable_method(env, &*causes[causes.len() - 1], "getCause", "()Ljava/lang/Throwable;")?;
        if cause.is_null() { break; }
        let cause = env.auto_local(cause);
        let mut cycle = false;
        for prior in &causes { if env.is_same_object(&**prior, &*cause)? { cycle = true; break; } }
        if cycle { break; }
        causes.push(cause);
    }
    if causes.len() > 1 { append(message, "; cause "); throwable_text(env, &*causes[causes.len() - 1], message)?; }
    Ok(())
}

fn terminate() -> ! { unsafe { libc::kill(libc::getpid(), libc::SIGKILL); libc::_exit(10) } }

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeUncaughtExceptionHandler_uncaughtException(
    mut env: JNIEnv<'_>, _handler: JObject<'_>, thread: JObject<'_>, error: JThrowable<'_>,
) {
    let Some(handler) = HANDLER.get() else { terminate(); };
    // This guard spans delegation too: an old handler can otherwise call us forever.
    let Some(_uncaught) = Active::enter(&UNCAUGHT) else { terminate(); };
    let error_object: &JObject<'_> = error.as_ref();
    // Never use crate::entry: recording errors must not recurse through app dispatch.
    if contain(|| {
        if let Some(_reporting) = Active::enter(&REPORTING) {
            let mut message = String::with_capacity(384);
            // Original arguments are method locals, outside the diagnostic frame.
            let result = contain(|| {
                env.exception_clear()?;
                bridge::rust_frame(&mut env, 128, |env| diagnostics(env, &thread, error_object, &mut message))
            });
            if !matches!(result, Some(Ok(()))) {
                let _ = env.exception_clear();
                native_log("Unable to complete uncaught-exception diagnostics");
            }
            if message.is_empty() { message.push_str("Uncaught exception on unknown thread"); }
            if let Err(failure) = handler.store.record_unexpected_error(&message) {
                native_log(&format!("Unable to persist uncaught-exception incident: {failure}"));
            }
        }
    }).is_none() { native_log("Uncaught-exception incident persistence panicked"); }
    // A secondary diagnostic failure must not replace the original Thread/Throwable.
    let delegated = contain(|| {
        if env.exception_clear().is_err() { return false; }
        let Some(previous) = &handler.previous else { return false; };
        env.call_method(previous.as_obj(), "uncaughtException", "(Ljava/lang/Thread;Ljava/lang/Throwable;)V",
            &[(&thread).into(), error_object.into()]).is_ok() && !env.exception_check().unwrap_or(true)
    });
    if delegated == Some(true) { return; }
    let _ = contain(|| env.exception_clear());
    terminate();
}

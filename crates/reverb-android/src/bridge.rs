//! JNI ownership and error boundary. No local JVM reference is retained by a worker.
use jni::{JNIEnv, objects::{AutoLocal, GlobalRef, JObject, JString, JThrowable}, sys::jvalue};
use std::{fmt, io, panic::{catch_unwind, resume_unwind, AssertUnwindSafe}};

/// Owned diagnostics only; domain code, not the JNI transport, decides what is modeled.
#[derive(Debug)]
pub struct JavaFailure {
    pub class: Option<String>,
    pub detail: Option<String>,
}
impl fmt::Display for JavaFailure {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.class.as_deref().unwrap_or("Java throwable"))?;
        if let Some(detail) = &self.detail { write!(f, ": {detail}")?; }
        Ok(())
    }
}

#[derive(Debug)]
pub enum Error {
    Java(jni::errors::Error),
    PendingJava { primary: Box<Error>, exception: JavaFailure },
    Secondary { primary: Box<Error>, secondary: Box<Error> },
    Io(io::Error),
    Invalid(String),
    Unavailable(String),
}
pub type Result<T> = std::result::Result<T, Error>;
impl From<jni::errors::Error> for Error { fn from(e: jni::errors::Error) -> Self { Self::Java(e) } }
impl From<io::Error> for Error { fn from(e: io::Error) -> Self { Self::Io(e) } }
impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Java(e) => e.fmt(f),
            Self::PendingJava { primary, exception } => write!(f, "{primary}: {exception}"),
            Self::Secondary { primary, secondary } => write!(f, "{primary}; additionally: {secondary}"),
            Self::Io(e) => e.fmt(f),
            Self::Invalid(s) | Self::Unavailable(s) => f.write_str(s),
        }
    }
}
impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Java(e) => Some(e),
            Self::PendingJava { primary, .. } | Self::Secondary { primary, .. } => Some(primary.as_ref()),
            Self::Io(e) => Some(e),
            _ => None,
        }
    }
}

/// Runs an operation returning Rust values or global refs, never frame-owned locals.
/// If unwinding is enabled, pop the JNI frame before resuming a Rust panic.
/// Pending Java exceptions still belong to the caller's JNI boundary.
pub fn rust_frame<T>(env: &mut JNIEnv<'_>, capacity: i32,
    operation: impl FnOnce(&mut JNIEnv<'_>) -> Result<T>) -> Result<T> {
    let caught = env.with_local_frame(capacity, |env| {
        Ok::<_, Error>(catch_unwind(AssertUnwindSafe(|| operation(env))))
    })?;
    match caught {
        Ok(outcome) => outcome,
        Err(panic) => resume_unwind(panic),
    }
}

/// Rejects null owners and unchecked NewGlobalRef failures before owner publication.
/// Leaves an allocation exception pending for the calling boundary to capture or rethrow.
pub fn global(env: &JNIEnv<'_>, object: &JObject<'_>) -> Result<GlobalRef> {
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if object.is_null() { return Err(Error::Invalid("cannot retain a null Java object".into())); }
    let reference = env.new_global_ref(object)?;
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if reference.as_obj().is_null() { return Err(Error::Unavailable("cannot retain Java object".into())); }
    Ok(reference)
}

/// Consumes a local string reference, including on conversion failure.
pub fn string(env: &mut JNIEnv<'_>, value: JObject<'_>) -> Result<String> {
    if value.is_null() { return Err(Error::Invalid("unexpected null string".into())); }
    let value = JString::from(value);
    // get_string itself creates class locals in JNI 0.21; bound those as well.
    let result = rust_frame(env, 8, |env| -> Result<String> {
        Ok(env.get_string(&value)?.into())
    });
    // JavaStr must release its characters before the local reference is deleted.
    let deleted = env.delete_local_ref(value).map_err(Error::from);
    match result { Err(error) => Err(error), Ok(text) => deleted.map(|_| text) }
}

/// Saves and clears the exact pending throwable, without invoking Java or pushing
/// a local frame. A reported exception without a recoverable handle is an error,
/// never permission to continue as if there had been no exception.
pub fn take_exception<'j>(env: &mut JNIEnv<'j>) -> Result<Option<AutoLocal<'j, JThrowable<'j>>>> {
    if !env.exception_check()? { return Ok(None); }
    let throwable = env.exception_occurred().map(|throwable| env.auto_local(throwable));
    let cleared = env.exception_clear();
    let throwable = throwable?;
    cleared?;
    if throwable.is_null() { return Err(jni::errors::Error::JavaException.into()); }
    Ok(Some(throwable))
}

pub(crate) fn inspect_throwable(env: &mut JNIEnv<'_>, throwable: &JThrowable<'_>) -> JavaFailure {
    let mut failure = JavaFailure { class: None, detail: None };
    // Diagnostics must not touch an unrelated pending exception.
    if throwable.is_null() || env.exception_check().unwrap_or(true) { return failure; }
    let result = rust_frame(env, 8, |env| -> Result<()> {
        let class = env.get_object_class(throwable)?;
        let name = env.call_method(&class, "getName", "()Ljava/lang/String;", &[])?.l()?;
        failure.class = Some(string(env, name)?);

        // Don't invoke a throwable's overriding toString/getMessage: provider or
        // application code must not reenter a native owner during diagnostics.
        let base = env.find_class("java/lang/Throwable")?;
        // jni-rs allows converting any JObject to JThrowable without a type check.
        if !env.is_instance_of(throwable, &base)? { return Ok(()); }
        let method = env.get_method_id(&base, "getMessage", "()Ljava/lang/String;")?;
        let raw = env.get_raw();
        let call = unsafe { (**raw).CallNonvirtualObjectMethodA }
            .ok_or_else(|| Error::Unavailable("JNI nonvirtual call unavailable".into()))?;
        // SAFETY: throwable is a java.lang.Throwable, and the method has no arguments.
        let detail = unsafe { call(raw, throwable.as_raw(), base.as_raw(), method.into_raw(), std::ptr::null()) };
        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
        if !detail.is_null() { failure.detail = Some(string(env, unsafe { JObject::from_raw(detail) })?); }
        Ok(())
    });
    if result.is_err() { let _ = env.exception_clear(); }
    failure
}

/// Formats a previously captured throwable without consuming its reference.
/// Call only after mandatory terminal work and before restoring any saved primary.
pub fn describe_throwable(env: &mut JNIEnv<'_>, throwable: &JThrowable<'_>) -> String {
    inspect_throwable(env, throwable).to_string()
}

/// Clears the pending exception before diagnostics; no Java reference escapes.
pub fn capture_exception(env: &mut JNIEnv<'_>) -> Result<Option<JavaFailure>> {
    Ok(take_exception(env)?.map(|throwable| inspect_throwable(env, &throwable)))
}

/// Keeps ordinary Rust outcomes unchanged and retains an existing error as
/// primary when JNI also failed. Capture before dropping any returned owner.
pub fn normalize_pending<T>(env: &mut JNIEnv<'_>, outcome: Result<T>) -> Result<T> {
    match capture_exception(env) {
        Ok(None) => outcome,
        Ok(Some(exception)) => Err(Error::PendingJava {
            primary: Box::new(outcome.err().unwrap_or_else(|| jni::errors::Error::JavaException.into())),
            exception,
        }),
        Err(error) => match outcome {
            Err(primary) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(error) }),
            Ok(_) => Err(error),
        },
    }
}

/// Includes and clears a pending Java exception so subsequent cleanup calls are legal.
/// The returned message is passed to the durable incident owner at the native boundary.
pub fn describe_failure(env: &mut JNIEnv<'_>, operation: &str, error: &Error) -> String {
    match capture_exception(env) {
        Ok(Some(exception)) => format!("{operation}: {error}: {exception}"),
        Ok(None) => format!("{operation}: {error}"),
        Err(secondary) => format!("{operation}: {error}; capture Java exception: {secondary}"),
    }
}

pub fn log(env: &mut JNIEnv<'_>, level: i32, message: &str) {
    // Logging must neither call Java with an unrelated pending exception nor erase it.
    if env.exception_check().unwrap_or(true) { return; }
    let result = rust_frame(env, 8, |env| -> Result<()> {
        let tag = env.new_string("Reverb")?;
        let text = env.new_string(message)?;
        env.call_static_method("android/util/Log", "println", "(ILjava/lang/String;Ljava/lang/String;)I",
            &[level.into(), (&tag).into(), (&text).into()])?;
        Ok(())
    });
    if result.is_err() { let _ = env.exception_clear(); }
}

/// Calls a framework superclass implementation, not the generated native override.
///
/// # Safety
/// The caller supplies the exact void-returning signature and matching JNI argument union
/// values, and `receiver` is an instance of `superclass`. All call sites use fixed SDK APIs.
pub unsafe fn super_void(env: &mut JNIEnv<'_>, receiver: &JObject<'_>, superclass: &str,
    method: &str, signature: &str, args: &[jvalue]) -> Result<()> {
    let class = env.find_class(superclass)?;
    let class = env.auto_local(class);
    let method = env.get_method_id(&*class, method, signature)?;
    let raw = env.get_raw();
    let call = unsafe { (**raw).CallNonvirtualVoidMethodA }
        .ok_or_else(|| Error::Unavailable("JNI nonvirtual call unavailable".into()))?;
    unsafe { call(raw, receiver.as_raw(), class.as_raw(), method.into_raw(), args.as_ptr()); }
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    Ok(())
}

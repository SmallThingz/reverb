//! ContentResolver/SAF transport. The core owns selected-object identity and destructive
//! authority; this layer never interprets a missing cursor row as permission to erase data.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{AutoLocal, GlobalRef, JObject, JObjectArray, JThrowable, JValue}};
use reverb_core::storage::ProviderFile;
use std::{fmt, fs::File, io, os::fd::BorrowedFd, sync::Arc};

#[derive(Debug, Clone, PartialEq)]
pub enum Cell { Null, Integer(i64), Real(f64), Text(String), Blob(Vec<u8>) }
#[derive(Debug, Clone)]
pub struct Table { pub columns: Vec<String>, pub rows: Vec<Vec<Cell>> }

impl Table {
    /// Check the caller's required projection even when the provider returned zero rows.
    /// Optional metadata columns must not be passed here.
    pub fn require_columns(&self, required: &[&str]) -> Result<()> {
        for &name in required {
            if !self.columns.iter().any(|column| column == name) {
                return Err(Error::Unavailable(format!("provider cursor is missing required column {name}")));
            }
        }
        Ok(())
    }
}

const PEER_UNAVAILABLE: &[&str] = &[
    "java/io/IOException", "java/lang/SecurityException", "android/os/RemoteException",
    "android/os/OperationCanceledException", "java/util/concurrent/CancellationException",
];
const CHECK_UNAVAILABLE: &[&str] = &["java/io/IOException"];
const CURSOR_CLOSE_UNAVAILABLE: &[&str] = &["android/os/DeadObjectException"];

#[derive(Debug)]
struct OperationFailure { operation: &'static str, cause: Error, detail: String }
impl fmt::Display for OperationFailure {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}{}", self.operation, self.cause, self.detail)
    }
}
impl std::error::Error for OperationFailure {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.cause) }
}

fn io_kind(error: &Error) -> io::ErrorKind {
    match error {
        Error::Io(error) => error.kind(),
        Error::Secondary { primary, .. } | Error::PendingJava { primary, .. } => io_kind(primary),
        _ => io::ErrorKind::Other,
    }
}

fn report_failure(operation: &'static str, cause: Error, detail: String) -> Error {
    let kind = io_kind(&cause);
    let failure = OperationFailure { operation, cause, detail };
    crate::report_unexpected(&failure.to_string());
    Error::Io(io::Error::new(kind, failure))
}

struct HeldFailure<'j> {
    primary: Error,
    throwable: Option<AutoLocal<'j, JThrowable<'j>>>,
    capture_error: Option<Error>,
    clear_proved: bool,
}

// A failed capture does not prove whether clearing happened. Keep every failure,
// and admit further Java calls only on a fresh positive clear-state observation.
fn clear_after_capture_failure(env: &mut JNIEnv<'_>, mut error: Error) -> (Error, bool) {
    if let Err(clear) = env.exception_clear() {
        error = Error::Secondary { primary: Box::new(error), secondary: Box::new(clear.into()) };
    }
    match env.exception_check() {
        Ok(false) => (error, true),
        Ok(true) => (error, false),
        Err(probe) => (Error::Secondary { primary: Box::new(error), secondary: Box::new(probe.into()) }, false),
    }
}

// Capture and clear only: no throwable formatting, class inspection, or reporting
// before the resource's mandatory close attempt.
fn hold<'j, T>(env: &mut JNIEnv<'j>, result: Result<T>) -> std::result::Result<T, HeldFailure<'j>> {
    let (throwable, capture_error, clear_proved) = match bridge::take_exception(env) {
        Ok(throwable) => (throwable, None, true),
        Err(error) => {
            let (error, clear_proved) = clear_after_capture_failure(env, error);
            (None, Some(error), clear_proved)
        }
    };
    match result {
        Ok(value) if throwable.is_none() && capture_error.is_none() => Ok(value),
        other => Err(HeldFailure {
            primary: other.err().unwrap_or_else(|| jni::errors::Error::JavaException.into()),
            throwable, capture_error, clear_proved,
        }),
    }
}

impl HeldFailure<'_> {
    fn uncertain(self, operation: &'static str, detail: &'static str) -> Error {
        let cause = match self.capture_error {
            Some(secondary) => Error::Secondary { primary: Box::new(self.primary), secondary: Box::new(secondary) },
            None => self.primary,
        };
        report_failure(operation, cause, detail.into())
    }

    fn describe(self, env: &mut JNIEnv<'_>, operation: &'static str, expected: &[&str]) -> Error {
        if !self.clear_proved {
            return self.uncertain(operation, "; Java exception state unproven; terminal outcome uncertain");
        }
        if self.throwable.is_none() && self.capture_error.is_none() {
            match &self.primary {
                Error::Invalid(_) | Error::Unavailable(_) => return self.primary,
                Error::Io(error) => {
                    crate::report_unexpected(&format!("{operation}: {error}"));
                    return self.primary;
                }
                _ => {}
            }
        }
        let (modeled, detail) = if let Some(throwable) = self.throwable {
            // A later cleanup capture may have failed. Its own failure is reported
            // separately; do not invoke Java or misclassify this earlier throwable.
            match env.exception_check() {
                Ok(false) => {}
                probe => {
                    let cause = match probe {
                        Err(error) => Error::Secondary { primary: Box::new(self.primary), secondary: Box::new(error.into()) },
                        _ => self.primary,
                    };
                    return Error::Io(io::Error::new(io_kind(&cause), OperationFailure {
                        operation, cause, detail: "; Java diagnostics unavailable after cleanup uncertainty".into(),
                    }));
                }
            }
            let modeled = if expected.is_empty() || !matches!(&self.primary, Error::Java(jni::errors::Error::JavaException)) {
                Ok(false)
            } else {
                env.with_local_frame(8, |env| -> Result<bool> {
                    for &class in expected {
                        if env.is_instance_of(&*throwable, class)? { return Ok(true); }
                    }
                    Ok(false)
                })
            };
            if modeled.is_err() { let _ = env.exception_clear(); }
            let detail = bridge::describe_throwable(env, &*throwable);
            (matches!(modeled, Ok(true)), if detail.is_empty() { detail } else { format!(": {detail}") })
        } else { (false, String::new()) };
        if modeled { return Error::Unavailable(format!("{operation}: {}{detail}", self.primary)); }
        let cause = match self.capture_error {
            Some(secondary) => Error::Secondary { primary: Box::new(self.primary), secondary: Box::new(secondary) },
            None => self.primary,
        };
        report_failure(operation, cause, detail)
    }
}

fn after_cleanup<T>(result: Result<T>, cleanup: Result<()>) -> Result<T> {
    match (result, cleanup) {
        (Err(primary), Err(secondary)) =>
            Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error),
        (Ok(value), Ok(())) => Ok(value),
    }
}

/// A peer failure must not skip close or be hidden by it. Infrastructure failure
/// with unproven JNI clear state instead reports uncertain ownership, never success.
fn finish_descriptor(env: &mut JNIEnv<'_>, descriptor: &JObject<'_>) -> Result<()> {
    let checked = env.call_method(descriptor, "checkError", "()V", &[]).map(|_| ()).map_err(Error::from);
    let checked = match hold(env, checked) {
        Err(error) if !error.clear_proved => return Err(error.uncertain(
            "provider terminal verification", "; close not attempted: Java exception state unproven; descriptor ownership uncertain")),
        checked => checked,
    };
    let closed = env.call_method(descriptor, "close", "()V", &[]).map(|_| ()).map_err(Error::from);
    let closed = hold(env, closed);
    after_cleanup(
        checked.map_err(|error| error.describe(env, "provider terminal verification", CHECK_UNAVAILABLE)),
        closed.map_err(|error| error.describe(env, "provider descriptor close", &[])),
    )
}

fn descriptor_operation(platform: &Platform, operation: &'static str,
    body: impl FnOnce(&mut JNIEnv<'_>) -> Result<()>) -> io::Result<()> {
    let result = (|| -> Result<()> {
        let mut env = platform.vm.attach_current_thread().map_err(|error|
            report_failure(operation, error.into(), "; attach current thread".into()))?;
        // A checkpoint or early-error Drop may run before its caller's JNI
        // boundary clears an exception. Restore that exact throwable afterwards.
        let pending = match bridge::take_exception(&mut env) {
            Err(error) => {
                let (error, clear_proved) = clear_after_capture_failure(&mut env, error);
                if !clear_proved {
                    return Err(report_failure(operation, error,
                        "; descriptor operation not attempted: Java exception state unproven; ownership uncertain".into()));
                }
                Err(error)
            }
            pending => pending,
        };
        let result = body(&mut env);
        let restored = match pending {
            Ok(Some(throwable)) => {
                // A failed body snapshot may leave a secondary exception pending.
                // Restore only the captured original, after a fresh clear-state proof;
                // all Java diagnostics are complete before this bounded attempt.
                let cleared = env.exception_clear().map_err(Error::from);
                let restored = match env.exception_check() {
                    Ok(false) => env.throw(&*throwable).map_err(Error::from),
                    Ok(true) => Err(Error::Unavailable(
                        "provider exception restoration skipped: secondary exception still pending".into())),
                    Err(error) => Err(error.into()),
                };
                after_cleanup(cleared, restored)
            }
            Ok(None) => Ok(()),
            Err(error) => Err(error),
        }.map_err(|error| report_failure(operation, error, "; preserve pending exception".into()));
        after_cleanup(result, restored)
    })();
    result.map_err(|error| match error { Error::Io(error) => error, other => io::Error::new(io_kind(&other), other) })
}

fn terminal_descriptor(platform: &Platform, descriptor: &GlobalRef) -> io::Result<()> {
    descriptor_operation(platform, "provider terminal cleanup", |env| finish_descriptor(env, descriptor.as_obj()))
}

/// Check the reliable channel after pipe EOF without retiring the original PFD.
/// Core still owns the one terminal check/close or the verified platform transfer.
fn checkpoint_descriptor(platform: &Platform, descriptor: &GlobalRef) -> io::Result<()> {
    descriptor_operation(platform, "provider EOF checkpoint", |env| {
        let checked = env.call_method(descriptor.as_obj(), "checkError", "()V", &[]).map(|_| ()).map_err(Error::from);
        hold(env, checked).map_err(|error| error.describe(env, "provider EOF checkpoint", CHECK_UNAVAILABLE))
    })
}

pub fn strings<'a>(env: &mut JNIEnv<'a>, values: &[String]) -> Result<JObjectArray<'a>> {
    let length = i32::try_from(values.len()).map_err(|_| Error::Invalid("too many string arguments".into()))?;
    let array = env.new_object_array(length, "java/lang/String", JObject::null())?;
    let array = env.auto_local(array);
    for (index, value) in values.iter().enumerate() {
        let value = env.new_string(value)?;
        let value = env.auto_local(value);
        env.set_object_array_element(&*array, index as i32, &*value)?;
    }
    Ok(array.forget())
}

fn require_complete_cursor(env: &mut JNIEnv<'_>, cursor: &JObject<'_>) -> Result<()> {
    env.with_local_frame(16, |env| -> Result<()> {
        let extras = env.call_method(cursor, "getExtras", "()Landroid/os/Bundle;", &[])?.l()?;
        if extras.is_null() { return Err(Error::Unavailable("provider returned no cursor extras".into())); }
        let loading_key = env.get_static_field("android/provider/DocumentsContract", "EXTRA_LOADING", "Ljava/lang/String;")?.l()?;
        let loading = env.call_method(&extras, "get", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&loading_key).into()])?.l()?;
        if !loading.is_null() {
            // Bundle.getBoolean's default would silently accept a wrong-type loading flag.
            if !env.is_instance_of(&loading, "java/lang/Boolean")?
                || env.call_method(&loading, "booleanValue", "()Z", &[])?.z()? {
                return Err(Error::Unavailable("provider returned an incomplete listing".into()));
            }
        }
        let error_key = env.get_static_field("android/provider/DocumentsContract", "EXTRA_ERROR", "Ljava/lang/String;")?.l()?;
        let error = env.call_method(&extras, "get", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&error_key).into()])?.l()?;
        if !error.is_null() { return Err(Error::Unavailable("provider returned an incomplete listing".into())); }
        Ok(())
    })
}

pub fn read_cursor(env: &mut JNIEnv<'_>, cursor: JObject<'_>, row_limit: usize) -> Result<Table> {
    if cursor.is_null() { return Err(Error::Unavailable("provider returned no cursor".into())); }
    let result = env.with_local_frame(32, |env| -> Result<Table> {
        require_complete_cursor(env, &cursor)?;
        let expected = env.call_method(&cursor, "getCount", "()I", &[])?.i()?;
        let expected = usize::try_from(expected)
            .map_err(|_| Error::Unavailable("provider returned a negative cursor count".into()))?;
        if expected > row_limit { return Err(Error::Unavailable("provider result exceeds bound".into())); }
        let names = env.call_method(&cursor, "getColumnNames", "()[Ljava/lang/String;", &[])?.l()?;
        if names.is_null() { return Err(Error::Unavailable("provider returned no cursor schema".into())); }
        let names = JObjectArray::from(names);
        let mut columns = Vec::new();
        for index in 0..env.get_array_length(&names)? {
            let value = env.get_object_array_element(&names, index)?;
            let name = bridge::string(env, value)?;
            if name.trim().is_empty() || columns.contains(&name) {
                return Err(Error::Unavailable("provider returned a blank or duplicate cursor column".into()));
            }
            columns.push(name);
        }
        if columns.is_empty() { return Err(Error::Unavailable("provider returned an empty cursor schema".into())); }
        let mut rows = Vec::new();
        while env.call_method(&cursor, "moveToNext", "()Z", &[])?.z()? {
            if rows.len() == expected { return Err(Error::Unavailable("provider cursor exceeded its reported count".into())); }
            let row = env.with_local_frame(32, |env| -> Result<Vec<Cell>> {
                let mut row = Vec::with_capacity(columns.len());
                for index in 0..columns.len() {
                    let args = [JValue::Int(index as i32)];
                    let kind = env.call_method(&cursor, "getType", "(I)I", &args)?.i()?;
                    row.push(match kind {
                        0 => Cell::Null,
                        1 => Cell::Integer(env.call_method(&cursor, "getLong", "(I)J", &args)?.j()?),
                        2 => Cell::Real(env.call_method(&cursor, "getDouble", "(I)D", &args)?.d()?),
                        3 => { let value = env.call_method(&cursor, "getString", "(I)Ljava/lang/String;", &args)?.l()?; Cell::Text(bridge::string(env, value)?) },
                        4 => { let value = env.call_method(&cursor, "getBlob", "(I)[B", &args)?.l()?;
                            let value = env.auto_local(jni::objects::JByteArray::from(value));
                            Cell::Blob(env.convert_byte_array(&*value)?) },
                        _ => return Err(Error::Invalid("unknown cursor field type".into())),
                    });
                }
                Ok(row)
            })?;
            rows.push(row);
        }
        // False can be a failed cursor/window move, not just exhaustion.
        require_complete_cursor(env, &cursor)?;
        if rows.len() != expected {
            return Err(Error::Unavailable("provider cursor ended before its reported count".into()));
        }
        Ok(Table { columns, rows })
    });
    let result = hold(env, result);
    if let Err(error) = &result {
        if !error.clear_proved {
            // DeleteLocalRef is legal with a pending exception; Cursor.close is not.
            let released = env.delete_local_ref(cursor).map_err(|error|
                report_failure("release provider cursor local", error.into(), String::new()));
            let result = result.map_err(|error| error.uncertain("read provider cursor",
                "; close not attempted: Java exception state unproven; cursor ownership uncertain"));
            return after_cleanup(result, released);
        }
    }
    let closed = env.call_method(&cursor, "close", "()V", &[]).map(|_| ()).map_err(Error::from);
    let closed = hold(env, closed);
    let released = env.delete_local_ref(cursor).map_err(|error|
        report_failure("release provider cursor local", error.into(), String::new()));
    let result = result.map_err(|error| error.describe(env, "read provider cursor", PEER_UNAVAILABLE));
    let closed = closed.map_err(|error| error.describe(env, "close provider cursor", CURSOR_CLOSE_UNAVAILABLE));
    after_cleanup(after_cleanup(result, closed), released)
}

#[derive(Clone)]
pub struct Documents { pub platform: Arc<Platform> }
impl Documents {
    pub fn uri<'a>(env: &mut JNIEnv<'a>, value: &str) -> Result<JObject<'a>> {
        if !value.starts_with("content://") { return Err(Error::Invalid("expected a content URI".into())); }
        let value = env.new_string(value)?;
        let value = env.auto_local(value);
        Ok(env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;", &[(&*value).into()])?.l()?)
    }
    pub fn resolver<'a>(&self, env: &mut JNIEnv<'a>) -> Result<JObject<'a>> {
        Ok(env.call_method(self.platform.context.as_obj(), "getContentResolver", "()Landroid/content/ContentResolver;", &[])?.l()?)
    }

    pub fn query(&self, uri: &str, columns: &[String], selection: Option<&str>, arguments: &[String], order: Option<&str>, limit: usize) -> Result<Table> {
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let uri = Self::uri(env, uri)?;
            let columns = strings(env, columns)?;
            let arguments = if arguments.is_empty() { JObject::null() } else { JObject::from(strings(env, arguments)?) };
            let selection = match selection { Some(value) => JObject::from(env.new_string(value)?), None => JObject::null() };
            let order = match order { Some(value) => JObject::from(env.new_string(value)?), None => JObject::null() };
            let cursor = env.call_method(resolver, "query",
                "(Landroid/net/Uri;[Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;)Landroid/database/Cursor;",
                &[(&uri).into(), (&columns).into(), (&selection).into(), (&arguments).into(), (&order).into()])
                .and_then(|value| value.l()).map_err(Error::from);
            let cursor = hold(env, cursor)
                .map_err(|error| error.describe(env, "query provider", PEER_UNAVAILABLE))?;
            read_cursor(env, cursor, limit)
        })
    }

    /// Rust owns a duplicated fd; the original PFD retains its reliable error channel
    /// until ProviderFile::finish (or early-error Drop) checks and closes it once.
    /// A pipe EOF checkpoint checks that same channel without closing or duplicating it.
    /// A verified platform handoff may instead consume its original GlobalRef token.
    pub fn open(&self, uri: &str, mode: &str) -> Result<ProviderFile> {
        if !matches!(mode, "r" | "w" | "wt" | "wa" | "rw" | "rwt") { return Err(Error::Invalid("invalid provider open mode".into())); }
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let uri = Self::uri(env, uri)?;
            let mode = env.new_string(mode)?;
            let descriptor = env.call_method(resolver, "openFileDescriptor", "(Landroid/net/Uri;Ljava/lang/String;)Landroid/os/ParcelFileDescriptor;",
                &[(&uri).into(), (&mode).into()]).and_then(|value| value.l()).map_err(Error::from);
            let descriptor = hold(env, descriptor)
                .map_err(|error| error.describe(env, "open provider descriptor", PEER_UNAVAILABLE))?;
            if descriptor.is_null() { return Err(Error::Unavailable("provider returned no descriptor".into())); }
            let descriptor = env.auto_local(descriptor);
            let prepared = (|| -> Result<(File, GlobalRef)> {
                let original = env.new_global_ref(&*descriptor)?;
                if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
                if original.as_obj().is_null() { return Err(io::Error::other("cannot retain provider descriptor").into()); }
                let fd = env.call_method(&*descriptor, "getFd", "()I", &[])?.i()?;
                if fd < 0 { return Err(io::Error::other("invalid provider descriptor").into()); }
                // The original PFD remains open and exclusively owned here; only the
                // duplicate becomes a Rust File. Never adopt or detach the borrowed fd.
                let duplicate = unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned()?;
                Ok((File::from(duplicate), original))
            })();
            match hold(env, prepared) {
                Ok((file, original)) => {
                    let platform = self.platform.clone();
                    // GlobalRef::clone shares the same JNI global; this is not another
                    // fd or PFD. into_platform::<GlobalRef>() transfers that original.
                    let transfer = original.clone();
                    let checkpoint = original.clone();
                    let checkpoint_platform = platform.clone();
                    Ok(ProviderFile::new(file, move || terminal_descriptor(&platform, &original))
                        .with_checkpoint(move || checkpoint_descriptor(&checkpoint_platform, &checkpoint))
                        .with_transfer(transfer))
                }
                Err(error) => {
                    if !error.clear_proved {
                        return Err(error.uncertain("prepare provider descriptor",
                            "; check/close not attempted: Java exception state unproven; descriptor ownership uncertain"));
                    }
                    let terminal = finish_descriptor(env, &descriptor);
                    let primary = error.describe(env, "prepare provider descriptor", &[]);
                    after_cleanup(Err(primary), terminal)
                }
            }
        })
    }

    pub fn persist_permission(&self, uri: &str, granted_flags: i32) -> Result<()> {
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let uri = Self::uri(env, uri)?;
            env.call_method(resolver, "takePersistableUriPermission", "(Landroid/net/Uri;I)V", &[(&uri).into(), (granted_flags & 3).into()])?;
            Ok(())
        })
    }

    pub fn create(&self, parent: &str, mime: &str, name: &str) -> Result<String> {
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let parent = Self::uri(env, parent)?;
            let mime = env.new_string(mime)?;
            let name = env.new_string(name)?;
            let uri = env.call_static_method("android/provider/DocumentsContract", "createDocument",
                "(Landroid/content/ContentResolver;Landroid/net/Uri;Ljava/lang/String;Ljava/lang/String;)Landroid/net/Uri;",
                &[(&resolver).into(), (&parent).into(), (&mime).into(), (&name).into()])?.l()?;
            if uri.is_null() { return Err(Error::Unavailable("provider rejected document creation".into())); }
            let value = env.call_method(uri, "toString", "()Ljava/lang/String;", &[])?.l()?;
            bridge::string(env, value)
        })
    }

    /// Must only be called after core admission proves authority for this exact selected object.
    pub fn delete_document(&self, uri: &str) -> Result<bool> {
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let uri = Self::uri(env, uri)?;
            Ok(env.call_static_method("android/provider/DocumentsContract", "deleteDocument",
                "(Landroid/content/ContentResolver;Landroid/net/Uri;)Z", &[(&resolver).into(), (&uri).into()])?.z()?)
        })
    }

    pub fn rename_document(&self, uri: &str, name: &str) -> Result<String> {
        self.platform.with_env(|env| {
            let resolver = self.resolver(env)?;
            let uri = Self::uri(env, uri)?;
            let name = env.new_string(name)?;
            let renamed = env.call_static_method("android/provider/DocumentsContract", "renameDocument",
                "(Landroid/content/ContentResolver;Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;",
                &[(&resolver).into(), (&uri).into(), (&name).into()])?.l()?;
            if renamed.is_null() { return Err(Error::Unavailable("provider rejected rename".into())); }
            let value = env.call_method(renamed, "toString", "()Ljava/lang/String;", &[])?.l()?;
            bridge::string(env, value)
        })
    }

    pub fn children_uri(&self, tree: &str) -> Result<String> {
        self.platform.with_env(|env| {
            let uri = Self::uri(env, tree)?;
            let id = env.call_static_method("android/provider/DocumentsContract", "getTreeDocumentId", "(Landroid/net/Uri;)Ljava/lang/String;", &[(&uri).into()])?.l()?;
            let children = env.call_static_method("android/provider/DocumentsContract", "buildChildDocumentsUriUsingTree", "(Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;", &[(&uri).into(), (&id).into()])?.l()?;
            let value = env.call_method(children, "toString", "()Ljava/lang/String;", &[])?.l()?;
            bridge::string(env, value)
        })
    }
}

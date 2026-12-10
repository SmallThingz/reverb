//! Identity-bound, read-only Android URI providers. Android owns grants; a grant is
//! permission to ask for the selected revision, not authority to reopen a path by name.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{
    objects::{GlobalRef, JObject, JObjectArray, JThrowable, JValue},
    sys::{jboolean, jint, jobject, jvalue},
    JNIEnv,
};
use reverb_core::storage::{storage_key, AssetKey, Library, Recording, StorageType, VerifiedDescriptor};
use std::{
    ffi::CString,
    fs::{File, OpenOptions},
    io,
    os::{fd::{AsRawFd, FromRawFd}, unix::fs::{MetadataExt, OpenOptionsExt}},
    path::{Path, PathBuf},
    sync::{Arc, Condvar, Mutex, OnceLock},
};

const FILE_SUFFIX: &str = ".provider";
const PROXY_SUFFIX: &str = ".recording-provider";
const ID_QUERY: &str = "reverb_identity";
const METADATA_NAME: &str = "android.support.FILE_PROVIDER_PATHS";
const DISPLAY_NAME: &str = "_display_name";
const SIZE: &str = "_size";
const FALLBACK_AUDIO: &str = "audio/*";
const GENERIC_MIME: &str = "application/octet-stream";
const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Kind { File, Proxy }

impl Kind {
    fn suffix(self) -> &'static str {
        match self { Self::File => FILE_SUFFIX, Self::Proxy => PROXY_SUFFIX }
    }
    fn state(self) -> &'static OnceLock<Attachment> {
        match self { Self::File => &FILE_PROVIDER, Self::Proxy => &PROXY_PROVIDER }
    }
    fn attachment(self) -> Result<&'static Attachment> {
        self.state().get().ok_or_else(|| unavailable("recording provider is not attached"))
    }
}

#[derive(PartialEq, Eq)]
struct Root {
    alias: &'static str,
    path: PathBuf,
    canonical_base: PathBuf,
    relative: &'static str,
    managed: bool,
}

#[derive(PartialEq, Eq)]
struct Attachment {
    authority: String,
    roots: Vec<Root>,
    managed: Option<ManagedFileRoots>,
}

/// The baseline discovery/mutation roots, not the complete manifest alias list.
/// Library construction and URI issuance must share this one application snapshot.
#[derive(Clone, PartialEq, Eq)]
pub(crate) struct ManagedFileRoots {
    pub private: PathBuf,
    pub shared: PathBuf,
}

static FILE_PROVIDER: OnceLock<Attachment> = OnceLock::new();
static PROXY_PROVIDER: OnceLock<Attachment> = OnceLock::new();
static LIBRARY: OnceLock<Arc<Library>> = OnceLock::new();
// None means initialization is pending, not that a selected recording is stale.
// A failed attempt wakes readers; only accepting the process owner clears it.
static LIBRARY_ATTEMPT: (Mutex<Option<String>>, Condvar) = (Mutex::new(None), Condvar::new());

/// Install the same process owner used by Library mutations and save publication.
/// Android attaches both providers before Application.onCreate; attachment does
/// not wait for this barrier. The caller must have completed legacy journal import.
pub(crate) fn install_library(library: Arc<Library>) -> Result<()> {
    let mut failure = LIBRARY_ATTEMPT.0.lock().unwrap_or_else(|error| error.into_inner());
    if let Err(library) = LIBRARY.set(library) {
        if !LIBRARY.get().is_some_and(|installed| Arc::ptr_eq(installed, &library)) {
            return Err(invalid("a different recording Library is already installed"));
        }
    }
    *failure = None;
    LIBRARY_ATTEMPT.1.notify_all();
    drop(failure);
    // This is only a pure readiness latch: no JNI, import, worker or new owner.
    // In particular, a conflicting installation must never release it.
    crate::recording_open::library_installed();
    Ok(())
}

/// Called by the one Library initialization owner on a failed attempt. Preserve
/// the failure until that SAME runtime successfully imports and installs its Arc;
/// a retry must not erase an outcome before existing Binder waiters observe it.
pub(crate) fn library_attempt_failed(message: String) {
    let mut failure = LIBRARY_ATTEMPT.0.lock().unwrap_or_else(|error| error.into_inner());
    if LIBRARY.get().is_some() { return; }
    *failure = Some(message);
    LIBRARY_ATTEMPT.1.notify_all();
    drop(failure);
    // Wake the trampoline only after this authoritative failure is observable.
    // Its pure latch grants permission to verify, not permission to launch.
    crate::recording_open::library_attempt_failed();
}

pub(crate) fn managed_file_roots() -> Result<ManagedFileRoots> {
    Kind::File.attachment()?.managed.clone().ok_or_else(|| unavailable("managed recording roots unavailable"))
}

fn library() -> Result<&'static Library> {
    if let Some(library) = LIBRARY.get() { return Ok(library.as_ref()); }
    let mut failure = LIBRARY_ATTEMPT.0.lock().unwrap_or_else(|error| error.into_inner());
    loop {
        if let Some(library) = LIBRARY.get() { return Ok(library.as_ref()); }
        if let Some(message) = failure.as_ref() {
            return Err(Error::Unavailable(format!("recording Library initialization failed: {message}")));
        }
        failure = LIBRARY_ATTEMPT.1.wait(failure).unwrap_or_else(|error| error.into_inner());
    }
}
fn invalid(message: &'static str) -> Error { Error::Invalid(message.into()) }
fn unavailable(message: &'static str) -> Error { Error::Unavailable(message.into()) }

fn invariant(message: &'static str) -> Error {
    // Report once here; the type presented to IPC reveals no internal state.
    crate::report_unexpected(message);
    unavailable("recording provider descriptor invariant failed")
}

fn is_java_failure(error: &Error) -> bool {
    match error {
        Error::Java(_) | Error::PendingJava { .. } => true,
        Error::Secondary { primary, secondary } => is_java_failure(primary) || is_java_failure(secondary),
        Error::Io(error) => error.get_ref().and_then(|cause| cause.downcast_ref::<Error>())
            .is_some_and(is_java_failure),
        _ => false,
    }
}

fn no_pending_on_success<T>(env: &mut JNIEnv<'_>, result: Result<T>) -> Result<T> {
    // Don't clear or turn a pending local Throwable into owned diagnostics at
    // this boundary. The failure handler can still preserve the Java object.
    let output = result?;
    if env.exception_check()? {
        return Err(jni::errors::Error::JavaException.into());
    }
    Ok(output)
}

fn non_null_string(env: &mut JNIEnv<'_>, value: JObject<'_>) -> Result<String> {
    if value.is_null() { return Err(invalid("recording provider requires a non-null value")); }
    bridge::string(env, value)
}

fn string_call(env: &mut JNIEnv<'_>, object: &JObject<'_>, name: &str) -> Result<String> {
    let value = env.call_method(object, name, "()Ljava/lang/String;", &[])?.l()?;
    non_null_string(env, value)
}

fn read_paths(
    env: &mut JNIEnv<'_>, context: &JObject<'_>, info: &JObject<'_>,
) -> Result<(Vec<Root>, ManagedFileRoots)> {
    const PATHS: [(&str, &str, &str); 3] = [
        ("external-files-path", "external_recordings", "Music/Reverb/"),
        ("external-path", "shared_recordings", "Music/Reverb/"),
        ("files-path", "internal_recordings", "recordings/Reverb/"),
    ];
    let package_manager = env.call_method(context, "getPackageManager",
        "()Landroid/content/pm/PackageManager;", &[])?.l()?;
    let key = env.new_string(METADATA_NAME)?;
    let parser = env.call_method(info, "loadXmlMetaData",
        "(Landroid/content/pm/PackageManager;Ljava/lang/String;)Landroid/content/res/XmlResourceParser;",
        &[(&package_manager).into(), (&key).into()])?.l()?;
    if parser.is_null() { return Err(invalid("FileProvider paths XML is missing")); }

    let parsed = (|| -> Result<()> {
        let attribute = |env: &mut JNIEnv<'_>, key: &str| -> Result<String> {
            let key = env.new_string(key)?;
            let null = JObject::null();
            let value = env.call_method(&parser, "getAttributeValue",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", &[(&null).into(), (&key).into()])?.l()?;
            non_null_string(env, value)
        };
        let mut seen_root = false;
        let mut seen = [false; PATHS.len()];
        loop {
            let event = env.call_method(&parser, "next", "()I", &[])?.i()?;
            match event {
                1 => break, // END_DOCUMENT
                2 => {
                    let depth = env.call_method(&parser, "getDepth", "()I", &[])?.i()?;
                    let tag = string_call(env, &parser, "getName")?;
                    if depth == 1 && !seen_root && tag == "paths" {
                        seen_root = true;
                    } else if depth == 2 && seen_root {
                        let alias = attribute(env, "name")?;
                        let path = attribute(env, "path")?;
                        let Some(index) = PATHS.iter().position(|&(t, a, p)| tag == t && alias == a && path == p)
                            else { return Err(invalid("FileProvider XML would expand its recording scope")); };
                        if seen[index] { return Err(invalid("duplicate FileProvider root")); }
                        seen[index] = true;
                    } else {
                        return Err(invalid("unexpected FileProvider paths element"));
                    }
                }
                _ => {}
            }
        }
        if !seen_root || !seen.into_iter().all(|present| present) {
            return Err(invalid("missing managed FileProvider root"));
        }
        Ok(())
    })();

    // A Java exception cannot remain pending while releasing the parser. Re-throw
    // the primary throwable afterwards instead of promoting a cleanup failure.
    let pending = take_exception(env);
    let closed = env.call_method(&parser, "close", "()V", &[]).map(|_| ()).map_err(Error::from);
    if parsed.is_err() {
        if let Err(error) = closed {
            let cleanup = pending_exception(env);
            report_jni(env, "FileProvider paths XML cleanup", &error);
            if let (Some(primary), Some(cleanup)) = (pending.as_ref(), cleanup.as_ref()) {
                if let Err(error) = env.call_method(primary, "addSuppressed", "(Ljava/lang/Throwable;)V", &[JValue::Object(cleanup)]) {
                    report_jni(env, "FileProvider path cleanup exception attachment", &error.into());
                }
            }
        }
        if let Some(pending) = pending { env.throw(pending)?; }
        parsed?;
    } else {
        closed?;
        if let Some(pending) = pending {
            env.throw(pending)?;
            return Err(jni::errors::Error::JavaException.into());
        }
    }

    let null = JObject::null();
    let private_external = env.call_method(context, "getExternalFilesDir",
        "(Ljava/lang/String;)Ljava/io/File;", &[(&null).into()])?.l()?;
    let shared_external = env.call_static_method("android/os/Environment", "getExternalStorageDirectory",
        "()Ljava/io/File;", &[])?.l()?;
    let private_internal = env.call_method(context, "getFilesDir", "()Ljava/io/File;", &[])?.l()?;
    if private_internal.is_null() { return Err(unavailable("private recording root unavailable")); }
    // Resolve the app's currently managed roots independently of FileProvider's
    // alias policy. Both private aliases can receive old grants, but only the
    // selected private directory and the public directory can issue new ones.
    let music = env.new_string("Music")?;
    let private_music = env.call_method(context, "getExternalFilesDir",
        "(Ljava/lang/String;)Ljava/io/File;", &[(&music).into()])?.l()?;
    let shared_music = env.call_static_method("android/os/Environment", "getExternalStoragePublicDirectory",
        "(Ljava/lang/String;)Ljava/io/File;", &[(&music).into()])?.l()?;
    let resolved = |env: &mut JNIEnv<'_>, directory: &JObject<'_>, child: &str| -> Result<(PathBuf, PathBuf)> {
        Ok((
            PathBuf::from(string_call(env, directory, "getAbsolutePath")?).join(child),
            PathBuf::from(string_call(env, directory, "getCanonicalPath")?).join(child),
        ))
    };
    let private = if private_music.is_null() {
        resolved(env, &private_internal, "recordings/Reverb")?
    } else {
        resolved(env, &private_music, "Reverb")?
    };
    if shared_music.is_null() { return Err(unavailable("shared recording root unavailable")); }
    let shared = resolved(env, &shared_music, "Reverb")?;
    let mut roots = Vec::with_capacity(PATHS.len());
    for ((_, alias, relative), directory) in PATHS.into_iter().zip([private_external, shared_external, private_internal]) {
        if directory.is_null() {
            if alias == "internal_recordings" { return Err(unavailable("private recording root unavailable")); }
            continue; // AndroidX omits an unavailable external base.
        }
        // Android itself chooses the base. Resolve its OS aliases once; do not
        // canonicalize caller paths or follow links in the recording subtree.
        let base = PathBuf::from(string_call(env, &directory, "getAbsolutePath")?);
        let canonical_base = PathBuf::from(string_call(env, &directory, "getCanonicalPath")?);
        if !base.is_absolute() || !canonical_base.is_absolute() {
            return Err(invalid("Android returned a relative recording root"));
        }
        let relative = relative.trim_end_matches('/');
        let declared_path = base.join(relative);
        let declared_canonical = canonical_base.join(relative);
        let active = if alias == "shared_recordings" { &shared } else { &private };
        let active = (active.0 == declared_path || active.1 == declared_canonical).then_some(active);
        roots.push(Root {
            alias, path: active.map_or(declared_path, |(path, _)| path.clone()),
            canonical_base, relative, managed: active.is_some(),
        });
    }
    Ok((roots, ManagedFileRoots { private: private.0, shared: shared.0 }))
}

fn attach(
    env: &mut JNIEnv<'_>, provider: &JObject<'_>, context: &JObject<'_>,
    info: &JObject<'_>, kind: Kind,
) -> Result<()> {
    if context.is_null() || info.is_null() { return Err(invalid("incomplete recording provider manifest")); }
    let package = string_call(env, context, "getPackageName")?;
    let authority = env.get_field(info, "authority", "Ljava/lang/String;")?.l()?;
    let authority = non_null_string(env, authority)?;
    if authority != format!("{package}{}", kind.suffix())
        || env.get_field(info, "exported", "Z")?.z()?
        || !env.get_field(info, "grantUriPermissions", "Z")?.z()?
    {
        return Err(invalid("invalid recording provider authority or grant policy"));
    }
    let (roots, managed) = match kind {
        Kind::File => {
            let (roots, managed) = read_paths(env, context, info)?;
            (roots, Some(managed))
        }
        Kind::Proxy => (Vec::new(), None),
    };
    let attachment = Attachment { authority, roots, managed };
    if kind.state().get().is_some_and(|attached| *attached != attachment) {
        return Err(invalid("recording provider cannot change its attached authority"));
    }
    // Framework installs Context, grant policy and calling-attribution state,
    // then invokes native onCreate. Do not publish an attachment on failure.
    unsafe {
        bridge::super_void(env, provider, "android/content/ContentProvider", "attachInfo",
            "(Landroid/content/Context;Landroid/content/pm/ProviderInfo;)V",
            &[jvalue { l: context.as_raw() }, jvalue { l: info.as_raw() }])?;
    }
    if let Err(attachment) = kind.state().set(attachment) {
        if kind.state().get() != Some(&attachment) {
            return Err(invalid("conflicting recording provider attachment"));
        }
    }
    Ok(())
}

fn pending_exception<'j>(env: &mut JNIEnv<'j>) -> Option<JThrowable<'j>> {
    if !env.exception_check().ok()? { return None; }
    env.exception_occurred().ok().filter(|exception| !exception.is_null())
}

fn take_exception<'j>(env: &mut JNIEnv<'j>) -> Option<JThrowable<'j>> {
    let exception = pending_exception(env);
    let _ = env.exception_clear();
    exception
}

fn report_jni(env: &mut JNIEnv<'_>, operation: &str, error: &Error) {
    let message = bridge::describe_failure(env, operation, error);
    bridge::log(env, 6, &message);
    crate::report_unexpected(&message);
}

fn lifecycle_failure(env: &mut JNIEnv<'_>, operation: &str, error: &Error) {
    let throwable = pending_exception(env);
    report_jni(env, operation, error);
    if let Some(throwable) = throwable {
        let _ = env.throw(throwable);
    } else {
        let _ = env.throw_new("java/lang/SecurityException", "Recording provider attachment failed");
    }
}

fn report_unexpected_jni(env: &mut JNIEnv<'_>, operation: &str, error: &Error) {
    let pending = pending_exception(env);
    report_jni(env, operation, error);
    if let Some(pending) = pending {
        let _ = env.throw(pending);
    } else {
        let _ = env.throw_new("java/lang/IllegalStateException", "Recording provider JNI operation failed");
    }
}

/// A specific framework exception is an ordinary modeled outcome; anything
/// else remains the exact pending Throwable for the outer JNI error boundary.
fn modeled_exception(env: &mut JNIEnv<'_>, class: &str) -> Result<bool> {
    let Some(primary) = take_exception(env) else { return Ok(false) };
    match env.is_instance_of(&primary, class) {
        Ok(true) => Ok(true),
        Ok(false) => { env.throw(primary)?; Ok(false) }
        Err(error) => {
            report_jni(env, "classify recording provider exception", &error.into());
            env.throw(primary)?;
            Err(jni::errors::Error::JavaException.into())
        }
    }
}

fn b64(value: &str) -> String {
    let bytes = value.as_bytes();
    let mut out = String::with_capacity(bytes.len().saturating_mul(4) / 3 + 2);
    for part in bytes.chunks(3) {
        let a = part[0];
        let b = part.get(1).copied().unwrap_or(0);
        let c = part.get(2).copied().unwrap_or(0);
        out.push(B64[(a >> 2) as usize] as char);
        out.push(B64[(((a & 3) << 4) | (b >> 4)) as usize] as char);
        if part.len() > 1 { out.push(B64[(((b & 15) << 2) | (c >> 6)) as usize] as char); }
        if part.len() > 2 { out.push(B64[(c & 63) as usize] as char); }
    }
    out
}

fn unb64(value: &str) -> Result<String> {
    let mut out = Vec::with_capacity(value.len() / 4 * 3 + 2);
    let (mut buffer, mut bits) = (0u16, 0u8);
    for b in value.bytes() {
        let n = match b {
            b'A'..=b'Z' => b - b'A',
            b'a'..=b'z' => 26 + b - b'a',
            b'0'..=b'9' => 52 + b - b'0',
            b'-' => 62,
            b'_' => 63,
            _ => return Err(invalid("invalid recording URI base64")),
        };
        buffer = (buffer << 6) | u16::from(n);
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buffer >> bits) as u8);
            buffer &= (1 << bits) - 1;
        }
    }
    if bits == 6 || buffer != 0 { return Err(invalid("non-canonical recording URI base64")); }
    String::from_utf8(out).map_err(|_| invalid("recording URI fields must be UTF-8"))
}

fn uri_encode(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    for b in value.bytes() {
        if b.is_ascii_alphanumeric() || b"_-!.~'()*".contains(&b) {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 15) as usize] as char);
        }
    }
    out
}

fn file_leaf(encoded: &str) -> Result<String> {
    let mut out = Vec::with_capacity(encoded.len());
    let mut bytes = encoded.as_bytes().iter().copied();
    let digit = |x: Option<u8>| -> Result<u8> {
        x.and_then(|b| (b as char).to_digit(16)).map(|n| n as u8)
            .ok_or_else(|| invalid("invalid recording path escape"))
    };
    while let Some(b) = bytes.next() {
        if b == b'%' { out.push((digit(bytes.next())? << 4) | digit(bytes.next())?); }
        else { out.push(b); }
    }
    let out = String::from_utf8(out).map_err(|_| invalid("recording path must be UTF-8"))?;
    if out.is_empty() || matches!(out.as_str(), "." | "..") || out.contains(['/', '\\', '\0'])
        || uri_encode(&out) != encoded
    {
        return Err(invalid("invalid or non-canonical recording filename"));
    }
    Ok(out)
}

struct Request {
    key: AssetKey,
    identity: String,
    root: Option<&'static Root>,
    mime: Option<String>,
    display: String,
    size: Option<i64>,
}

fn route<'a>(uri: &'a str, authority: &str) -> Result<&'a str> {
    let uri = uri.strip_prefix("content://").ok_or_else(|| invalid("expected recording content URI"))?;
    let (auth, route) = uri.split_once('/').ok_or_else(|| invalid("recording URI has no path"))?;
    if auth != authority || route.contains('#') { return Err(invalid("recording URI authority or fragment is invalid")); }
    Ok(route)
}

fn safe_key(storage: StorageType, id: String, package: &str) -> Result<AssetKey> {
    if storage != StorageType::File {
        // Recursing into either of our own providers could turn a delegated URI
        // into an ambient Reverb resolver operation or a Binder recursion.
        let source_authority = id.strip_prefix("content://")
            .and_then(|s| s.split_once('/')).map(|(authority, _)| authority)
            .ok_or_else(|| invalid("recording source URI is invalid"))?;
        if [FILE_SUFFIX, PROXY_SUFFIX].into_iter().any(|suffix| {
            source_authority.strip_suffix(suffix) == Some(package)
        }) {
            return Err(invalid("recording proxy cannot delegate to itself"));
        }
    }
    Ok(storage_key(storage, id)?)
}

fn parse_request(kind: Kind, uri: &str) -> Result<Request> {
    let attached = kind.attachment()?;
    let path = route(uri, &attached.authority)?;
    let package = attached.authority.strip_suffix(kind.suffix())
        .ok_or_else(|| invalid("recording provider authority is invalid"))?;
    match kind {
        Kind::File => {
            let (path, query) = path.split_once('?').ok_or_else(|| invalid("recording URI has no identity"))?;
            let (alias, encoded) = path.split_once('/').ok_or_else(|| invalid("recording path is missing"))?;
            let root = attached.roots.iter().find(|root| root.alias == alias)
                .ok_or_else(|| invalid("recording path is not in a declared root"))?;
            let filename = file_leaf(encoded)?;
            let selected = root.path.join(&filename);
            let id = selected.to_str().ok_or_else(|| invalid("recording path is not UTF-8"))?.to_owned();
            let identity = query.strip_prefix(ID_QUERY).and_then(|s| s.strip_prefix('='))
                .ok_or_else(|| invalid("recording URI has no identity")).and_then(unb64)?;
            if identity.trim().is_empty() { return Err(invalid("recording identity is missing")); }
            Ok(Request { key: safe_key(StorageType::File, id, package)?, identity,
                root: Some(root), mime: None, display: filename, size: None })
        }
        Kind::Proxy => {
            if path.contains('?') { return Err(invalid("recording proxy URI cannot have a query")); }
            let parts = path.split('/').take(8).collect::<Vec<_>>();
            let ["v1", storage, id, identity, mime, display, size] = parts.as_slice() else {
                return Err(invalid("invalid verified recording proxy URI"));
            };
            let storage = match *storage { "2" => StorageType::Document, "3" => StorageType::MediaStore,
                _ => return Err(invalid("invalid verified recording storage type")) };
            let id = unb64(id)?;
            let identity = unb64(identity)?;
            let mime = unb64(mime)?;
            let display = unb64(display)?;
            let size = size.parse::<i64>().ok().filter(|n| *n >= 0 && n.to_string() == *size)
                .ok_or_else(|| invalid("invalid verified recording size"))?;
            if identity.trim().is_empty() { return Err(invalid("recording identity is missing")); }
            Ok(Request {
                key: safe_key(storage, id, package)?,
                identity,
                root: None,
                mime: Some(if mime.trim().is_empty() { FALLBACK_AUDIO.to_owned() } else { mime }),
                display: if display.trim().is_empty() { "recording".to_owned() } else { display },
                size: Some(size),
            })
        }
    }
}

/// A verified, owned URI string and its launch MIME. No descriptor, grant, or JNI
/// reference survives the mint. Android grants only the URI actually handed off.
pub(crate) struct VerifiedContentUri {
    pub uri: String,
    pub mime_type: String,
}

fn issue(recording: &Recording) -> Result<VerifiedContentUri> {
    if recording.identity.trim().is_empty() { return Err(invalid("recording identity is missing")); }
    let kind = if recording.key.storage == StorageType::File { Kind::File } else { Kind::Proxy };
    let attached = kind.attachment()?;
    let mime = if recording.mime_type.trim().is_empty() { FALLBACK_AUDIO } else { &recording.mime_type };
    let path = match kind {
        Kind::File => {
            let file = Path::new(&recording.key.id);
            let parent = file.parent().ok_or_else(|| invalid("recording has no managed parent"))?;
            let root = attached.roots.iter().find(|r| r.managed && r.path == parent)
                .ok_or_else(|| invalid("recording is not directly under a declared FILE root"))?;
            let leaf = file.file_name().and_then(|name| name.to_str())
                .ok_or_else(|| invalid("recording has no valid filename"))?;
            format!("{}/{}?{ID_QUERY}={}", root.alias, uri_encode(leaf), b64(&recording.identity))
        }
        Kind::Proxy => {
            let display = if recording.display_name.trim().is_empty() { "recording" } else { &recording.display_name };
            let size = i64::try_from(recording.size_bytes).map_err(|_| invalid("recording size is too large"))?;
            format!("v1/{}/{}/{}/{}/{}/{size}", recording.key.storage as u8, b64(&recording.key.id),
                b64(&recording.identity), b64(mime), b64(display))
        }
    };
    let uri = format!("content://{}/{path}", attached.authority);
    let request = parse_request(kind, &uri)?;
    if request.key != recording.key || request.identity != recording.identity {
        return Err(invalid("recording URI does not retain the exact selected identity"));
    }
    verify_request(&request)?;
    Ok(VerifiedContentUri { uri, mime_type: mime.to_owned() })
}

/// Blocking worker-only issuer for notification/trampoline receipts. The receipt
/// need not have reached a refreshed catalog but must retain exact object identity.
pub(crate) fn verified_uri(recording: &Recording) -> Result<String> {
    Ok(issue(recording)?.uri)
}

pub(crate) fn mint_recording_uri(
    _env: &mut JNIEnv<'_>, platform: &Arc<Platform>, selected: &Recording,
) -> Result<VerifiedContentUri> {
    let kind = if selected.key.storage == StorageType::File { Kind::File } else { Kind::Proxy };
    if kind.attachment()?.authority != format!("{}{}", platform.package, kind.suffix()) {
        return Err(invalid("selected provider is not installed for this application"));
    }
    issue(selected)
}

pub(crate) fn mint_recording_uris(
    env: &mut JNIEnv<'_>, platform: &Arc<Platform>, selected: &[Recording],
) -> Result<Vec<VerifiedContentUri>> {
    selected.iter().map(|row| mint_recording_uri(env, platform, row)).collect()
}

fn context<'j>(env: &mut JNIEnv<'j>, provider: &JObject<'_>) -> Result<JObject<'j>> {
    let context = env.call_method(provider, "getContext", "()Landroid/content/Context;", &[])?.l()?;
    if context.is_null() { Err(unavailable("recording provider has no context")) } else { Ok(context) }
}

fn request_from_caller(
    env: &mut JNIEnv<'_>, provider: &JObject<'_>, uri: &JObject<'_>, kind: Kind,
) -> Result<Request> {
    if uri.is_null() { return Err(invalid("recording URI is missing")); }
    let caller = env.call_static_method("android/os/Binder", "getCallingUid", "()I", &[])?.i()?;
    let own = env.call_static_method("android/os/Process", "myUid", "()I", &[])?.i()?;
    if caller != own {
        let pid = env.call_static_method("android/os/Binder", "getCallingPid", "()I", &[])?.i()?;
        let context = context(env, provider)?;
        // Check the exact inbound Uri (including the identity query), especially
        // for legacy MIME lookup transports which need not enforce a read grant.
        let allowed = match env.call_method(&context, "checkUriPermission", "(Landroid/net/Uri;III)I",
            &[uri.into(), pid.into(), caller.into(), 1.into()]) {
            Ok(value) => value.i()? == 0,
            Err(_) if modeled_exception(env, "java/lang/SecurityException")? => false,
            Err(error) => return Err(error.into()),
        };
        if !allowed { return Err(invalid("recording URI read is not granted")); }
    }
    let request = parse_request(kind, &string_call(env, uri, "toString")?)?;
    if LIBRARY.get().is_none() {
        // Only authorized, well-formed reads may wait on cold initialization.
        // Never block Android main (including an in-process resolver caller):
        // Application/Library startup may still need that lifecycle thread.
        let current = env.call_static_method("android/os/Looper", "myLooper", "()Landroid/os/Looper;", &[])?.l()?;
        let current = env.auto_local(current);
        if !current.is_null() {
            let main = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
            let main = env.auto_local(main);
            if env.is_same_object(&*current, &*main)? && LIBRARY.get().is_none() {
                return Err(unavailable("recording Library is loading"));
            }
        }
        no_pending_on_success(env, Ok(()))?;
        library()?;
    }
    Ok(request)
}

fn open_at(dir: &File, name: &str, mode: i32) -> io::Result<File> {
    let name = CString::new(name).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid FILE component"))?;
    loop {
        // No create flag; the directory fd pins this exact parent and the leaf
        // may not be a symlink. Close-on-exec belongs to Rust's descriptor.
        let fd = unsafe { libc::openat(dir.as_raw_fd(), name.as_ptr(), mode | libc::O_NOFOLLOW | libc::O_CLOEXEC) };
        if fd >= 0 { return Ok(unsafe { File::from_raw_fd(fd) }); }
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted { return Err(error); }
    }
}

fn contained_file(request: &Request, flags: i32) -> Result<File> {
    let root = request.root.ok_or_else(|| invalid("recording has no contained FILE root"))?;
    let directory_flags = libc::O_PATH | libc::O_DIRECTORY | libc::O_NOFOLLOW;
    let mut directory = OpenOptions::new().read(true).custom_flags(directory_flags).open(&root.canonical_base)?;
    // Do not follow even the intermediate Music or recordings directory. A
    // lexical prefix plus O_NOFOLLOW on only the terminal directory isn't enough.
    for component in root.relative.split('/') { directory = open_at(&directory, component, directory_flags)?; }
    Ok(open_at(&directory, &request.display, flags)?)
}

type FileStamp = (u64, u64, i64, i64, u64);
fn stamp(meta: &std::fs::Metadata) -> Option<FileStamp> {
    (meta.is_file() && meta.ino() != 0 && (0..1_000_000_000).contains(&meta.ctime_nsec()))
        .then(|| (meta.dev(), meta.ino(), meta.ctime(), meta.ctime_nsec(), meta.len()))
}

fn matches_file_identity(value: &str, (device, inode, sec, nanos, _): FileStamp) -> bool {
    let mut parts = value.split(':');
    let identity = (|| -> Option<(i64, i64, i64, i64)> {
        if parts.next()? != "stat" { return None; }
        let result = (parts.next()?.parse().ok()?, parts.next()?.parse().ok()?,
            parts.next()?.parse().ok()?, parts.next()?.parse().ok()?);
        let _: i64 = parts.next()?.parse().ok()?; // Released optional birth evidence.
        if parts.next().is_some() { return None; }
        Some(result)
    })();
    identity == Some((device as i64, inode as i64, sec, nanos))
}

fn final_file_proof(request: &Request, file: &File, sampled: &std::fs::Metadata) -> Result<()> {
    // Anchor the final path independently of the Library's lexical roots, then
    // confirm the original FD still has the exact revision sampled for metadata.
    let pinned = contained_file(request, libc::O_PATH)?;
    library()?.require_exported_visibility(&request.key)?;
    let pinned = pinned.metadata()?;
    let after = file.metadata()?;
    let Some(expected) = stamp(sampled) else { return Err(unavailable("not a regular recording descriptor")); };
    if stamp(&pinned) != Some(expected) || stamp(&after) != Some(expected)
        || !matches_file_identity(&request.identity, expected)
    {
        return Err(unavailable("selected recording changed"));
    }
    Ok(())
}

fn strictly_read_only(file: &File) -> io::Result<()> {
    loop {
        let flags = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_GETFL) };
        if flags >= 0 {
            if flags & libc::O_ACCMODE == libc::O_RDONLY && flags & libc::O_PATH == 0 { return Ok(()); }
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, "provider descriptor is not read-only"));
        }
        let error = io::Error::last_os_error();
        if error.kind() != io::ErrorKind::Interrupted { return Err(error); }
    }
}

fn file_for(request: &Request) -> Result<File> {
    let root = request.root.ok_or_else(|| invalid("recording has no FILE root"))?;
    let library = library()?;
    library.require_exported_visibility(&request.key)?;
    let file = if root.managed {
        match library.open_verified_read(&request.key, &request.identity)? {
            VerifiedDescriptor::Local(file) => file,
            VerifiedDescriptor::Provider(_) => return Err(invariant("FILE selection returned an upstream descriptor")),
        }
    } else {
        // A previously issued grant can name a private alias which ceased to be
        // the current discovery root. Do not add it to the Library's mutable
        // roots. Revalidate its exact descriptor purely through the grant path.
        if request.display.get(..15).is_some_and(|p|
            p.eq_ignore_ascii_case("reverb-partial-") || p.eq_ignore_ascii_case(".reverb-delete-"))
        {
            return Err(unavailable("a staging recording cannot be delegated"));
        }
        contained_file(request, libc::O_RDONLY | libc::O_NONBLOCK)?
    };
    strictly_read_only(&file)?;
    Ok(file)
}

fn verify_request(request: &Request) -> Result<()> {
    if request.key.storage == StorageType::File {
        let file = file_for(request)?;
        let sampled = file.metadata()?;
        final_file_proof(request, &file, &sampled)
    } else {
        Ok(library()?.verify_exported_metadata(&request.key, &request.identity)?)
    }
}

fn pfd<'j>(
    env: &mut JNIEnv<'j>, provider: &JObject<'_>, uri: &JObject<'_>, mode: &JObject<'_>, kind: Kind,
) -> Result<JObject<'j>> {
    let mode = env.new_local_ref(mode)?;
    let mode = non_null_string(env, mode)?;
    if mode != "r" { return Err(invalid("recording provider is read-only")); }
    let request = request_from_caller(env, provider, uri, kind)?;
    match kind {
        Kind::File => {
            let file = file_for(&request)?;
            let sampled = file.metadata()?;
            final_file_proof(&request, &file, &sampled)?;
            // The Java PFD duplicates a borrowed read fd. Rust remains its sole
            // original owner even when JNI fails, so there is no adoption ambiguity.
            let out = match env.call_static_method("android/os/ParcelFileDescriptor", "fromFd",
                "(I)Landroid/os/ParcelFileDescriptor;", &[file.as_raw_fd().into()]) {
                Ok(out) => out.l()?,
                Err(_) if modeled_exception(env, "java/io/IOException")? => {
                    return Err(io::Error::other("could not duplicate recording descriptor").into());
                }
                Err(error) => return Err(error.into()),
            };
            if out.is_null() { return Err(unavailable("could not duplicate recording descriptor")); }
            Ok(out)
        }
        Kind::Proxy => match library()?.open_verified_read(&request.key, &request.identity)? {
            VerifiedDescriptor::Local(_) => Err(invariant("recording proxy returned a local descriptor")),
            VerifiedDescriptor::Provider(handle) => {
                strictly_read_only(&handle.file)?;
                // Allocate the return local while ProviderFile still owns its
                // terminal callback. A failed localization therefore checks
                // and closes the original PFD, exactly as early read failure.
                let original = handle.platform_token::<GlobalRef>()
                    .ok_or_else(|| invariant("verified provider descriptor has no Android owner token"))?;
                let local = env.new_local_ref(original.as_obj())?;
                if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
                if local.is_null() { return Err(unavailable("provider descriptor reference unavailable")); }
                let _transferred = handle.into_platform::<GlobalRef>()
                    .map_err(|_| invariant("verified provider descriptor lost its Android owner token"))?;
                Ok(local) // Return the original reliable PFD, not a raw-fd duplicate.
            }
        },
    }
}

fn file_mime<'j>(env: &mut JNIEnv<'j>, name: &str) -> Result<JObject<'j>> {
    if let Some((_, extension)) = name.rsplit_once('.') {
        let map = env.call_static_method("android/webkit/MimeTypeMap", "getSingleton",
            "()Landroid/webkit/MimeTypeMap;", &[])?.l()?;
        let ext = env.new_string(extension)?;
        let mime = env.call_method(map, "getMimeTypeFromExtension", "(Ljava/lang/String;)Ljava/lang/String;",
            &[(&ext).into()])?.l()?;
        if !mime.is_null() { return Ok(mime); }
    }
    Ok(env.new_string(GENERIC_MIME)?.into())
}

fn lookup_mime<'j>(
    env: &mut JNIEnv<'j>, provider: &JObject<'_>, uri: &JObject<'_>, kind: Kind,
) -> Result<JObject<'j>> {
    let request = request_from_caller(env, provider, uri, kind)?;
    match kind {
        Kind::File => {
            let file = file_for(&request)?;
            let sample = file.metadata()?;
            let mime = file_mime(env, &request.display)?;
            final_file_proof(&request, &file, &sample)?;
            Ok(mime)
        }
        Kind::Proxy => {
            verify_request(&request)?;
            Ok(env.new_string(request.mime.as_deref().ok_or_else(|| invalid("proxy MIME missing"))?)?.into())
        }
    }
}

fn projections(env: &mut JNIEnv<'_>, projection: JObject<'_>, kind: Kind) -> Result<Vec<Option<String>>> {
    if projection.is_null() { return Ok(vec![Some(DISPLAY_NAME.into()), Some(SIZE.into())]); }
    let projection = JObjectArray::from(projection);
    let n = env.get_array_length(&projection)?;
    let mut columns = Vec::with_capacity(n as usize);
    for i in 0..n {
        let column = env.get_object_array_element(&projection, i)?;
        let name = if column.is_null() { None } else { Some(bridge::string(env, column)?) };
        if kind == Kind::Proxy || matches!(name.as_deref(), Some(DISPLAY_NAME | SIZE)) {
            columns.push(name);
        }
    }
    Ok(columns)
}

fn matrix<'j>(
    env: &mut JNIEnv<'j>, columns: &[Option<String>], row: Option<(&str, i64)>,
) -> Result<JObject<'j>> {
    let n = i32::try_from(columns.len()).map_err(|_| invalid("excessive recording projection"))?;
    let names = env.new_object_array(n, "java/lang/String", JObject::null())?;
    for (i, column) in columns.iter().enumerate() {
        if let Some(column) = column {
            let name = env.new_string(column)?;
            let name = env.auto_local(name);
            env.set_object_array_element(&names, i as i32, &*name)?;
        }
    }
    let cursor = env.new_object("android/database/MatrixCursor", "([Ljava/lang/String;I)V",
        &[JValue::Object(&names), JValue::Int(1)])?;
    if let Some((display, len)) = row {
        let cells = env.new_object_array(n, "java/lang/Object", JObject::null())?;
        let display = env.new_string(display)?;
        let size = env.call_static_method("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", &[len.into()])?.l()?;
        for (i, column) in columns.iter().enumerate() {
            match column.as_deref() {
                Some(DISPLAY_NAME) => env.set_object_array_element(&cells, i as i32, &display)?,
                Some(SIZE) => env.set_object_array_element(&cells, i as i32, &size)?,
                _ => {}, // For Proxy, preserve unknown projection columns as SQL NULL.
            }
        }
        env.call_method(&cursor, "addRow", "([Ljava/lang/Object;)V", &[JValue::Object(&cells)])?;
    }
    Ok(cursor)
}

fn query<'j>(
    env: &mut JNIEnv<'j>, provider: &JObject<'_>, uri: &JObject<'_>, projection: JObject<'_>, kind: Kind,
) -> Result<JObject<'j>> {
    let columns = projections(env, projection, kind)?;
    let attempt = (|| -> Result<(String, i64)> {
        let request = request_from_caller(env, provider, uri, kind)?;
        let size = match kind {
            Kind::File => {
                let file = file_for(&request)?;
                let sample = file.metadata()?;
                let size = i64::try_from(sample.len()).map_err(|_| unavailable("recording size unavailable"))?;
                final_file_proof(&request, &file, &sample)?;
                size
            }
            Kind::Proxy => {
                verify_request(&request)?;
                request.size.ok_or_else(|| invalid("proxy size missing"))?
            }
        };
        Ok((request.display, size))
    })();
    match no_pending_on_success(env, attempt) {
        Ok((name, size)) => matrix(env, &columns, Some((&name, size))),
        Err(error) if !is_java_failure(&error) && matches!(env.exception_check(), Ok(false)) => {
            matrix(env, &columns, None)
        }
        Err(error) => Err(error),
    }
}

#[derive(Clone, Copy)]
enum Failure { Lifecycle, Open, Metadata }

fn boundary<'j, T>(
    env: &mut JNIEnv<'j>, operation: &str, how: Failure, fallback: T,
    run: impl FnOnce(&mut JNIEnv<'j>) -> Result<T>,
) -> T {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let result = run(env);
        no_pending_on_success(env, result)
    })) {
        Ok(Ok(out)) => out,
        Ok(Err(error)) => {
            match how {
                Failure::Lifecycle => lifecycle_failure(env, operation, &error),
                _ if is_java_failure(&error) || !matches!(env.exception_check(), Ok(false)) => {
                    report_unexpected_jni(env, operation, &error);
                }
                Failure::Open => { let _ = env.throw_new("java/io/FileNotFoundException", "Verified recording unavailable or read-only"); }
                Failure::Metadata => {}
            }
            fallback
        }
        Err(panic) => {
            let detail = panic.downcast_ref::<String>().map(String::as_str)
                .or_else(|| panic.downcast_ref::<&str>().copied()).unwrap_or("native panic");
            let error = Error::Unavailable(detail.to_owned());
            let pending = env.exception_occurred().ok().filter(|t| !t.is_null());
            report_jni(env, operation, &error);
            if let Some(pending) = pending { let _ = env.throw(pending); }
            else { let _ = env.throw_new("java/lang/IllegalStateException", "Recording provider failed"); }
            fallback
        }
    }
}

fn reject_write(env: &mut JNIEnv<'_>) {
    let _ = env.throw_new("java/lang/UnsupportedOperationException", "Recording provider is read-only");
}

macro_rules! entrypoints {
    ($kind:expr; $attach:ident, $create:ident, $open:ident, $mime:ident, $anonymous:ident,
        $query:ident, $insert:ident, $delete:ident, $update:ident) => {
        #[no_mangle]
        pub extern "system" fn $attach(mut env: JNIEnv<'_>, this: JObject<'_>, ctx: JObject<'_>, info: JObject<'_>) {
            boundary(&mut env, "attach recording provider", Failure::Lifecycle, (), |env| {
                attach(env, &this, &ctx, &info, $kind)
            })
        }
        #[no_mangle]
        pub extern "system" fn $create(mut env: JNIEnv<'_>, this: JObject<'_>) -> jboolean {
            boundary(&mut env, "initialize recording provider", Failure::Lifecycle, 0, |env| {
                // The framework invokes onCreate inside super.attachInfo, before the
                // Application creates the process Library; do not access it here.
                context(env, &this)?;
                Ok(1)
            })
        }
        #[no_mangle]
        pub extern "system" fn $open(mut env: JNIEnv<'_>, this: JObject<'_>, uri: JObject<'_>, mode: JObject<'_>) -> jobject {
            boundary(&mut env, "open selected recording", Failure::Open, std::ptr::null_mut(), |env| {
                Ok(pfd(env, &this, &uri, &mode, $kind)?.into_raw())
            })
        }
        #[no_mangle]
        pub extern "system" fn $mime(mut env: JNIEnv<'_>, this: JObject<'_>, uri: JObject<'_>) -> jobject {
            boundary(&mut env, "read selected recording MIME", Failure::Metadata, std::ptr::null_mut(), |env| {
                Ok(lookup_mime(env, &this, &uri, $kind)?.into_raw())
            })
        }
        #[no_mangle]
        pub extern "system" fn $anonymous(_env: JNIEnv<'_>, _this: JObject<'_>, _uri: JObject<'_>) -> jobject {
            std::ptr::null_mut() // No identity probe or MIME lookup without a grant.
        }
        #[no_mangle]
        pub extern "system" fn $query(mut env: JNIEnv<'_>, this: JObject<'_>, uri: JObject<'_>, projection: JObject<'_>,
            _selection: JObject<'_>, _args: JObject<'_>, _sort: JObject<'_>) -> jobject {
            boundary(&mut env, "query selected recording", Failure::Metadata, std::ptr::null_mut(), |env| {
                Ok(query(env, &this, &uri, projection, $kind)?.into_raw())
            })
        }
        #[no_mangle]
        pub extern "system" fn $insert(mut env: JNIEnv<'_>, _this: JObject<'_>, _uri: JObject<'_>, _values: JObject<'_>) -> jobject {
            reject_write(&mut env);
            std::ptr::null_mut()
        }
        #[no_mangle]
        pub extern "system" fn $delete(mut env: JNIEnv<'_>, _this: JObject<'_>, _uri: JObject<'_>,
            _selection: JObject<'_>, _args: JObject<'_>) -> jint {
            reject_write(&mut env);
            0
        }
        #[no_mangle]
        pub extern "system" fn $update(mut env: JNIEnv<'_>, _this: JObject<'_>, _uri: JObject<'_>, _values: JObject<'_>,
            _selection: JObject<'_>, _args: JObject<'_>) -> jint {
            reject_write(&mut env);
            0
        }
    };
}

entrypoints!(Kind::File;
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_attachInfo,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_onCreate,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_openFile,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_getType,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_getTypeAnonymous,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_query,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_insert,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_delete,
    Java_app_smallthingz_reverb_VerifiedRecordingFileProvider_update
);
entrypoints!(Kind::Proxy;
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_attachInfo,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_onCreate,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_openFile,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_getType,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_getTypeAnonymous,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_query,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_insert,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_delete,
    Java_app_smallthingz_reverb_VerifiedRecordingProvider_update
);

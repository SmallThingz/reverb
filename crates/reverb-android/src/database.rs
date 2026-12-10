//! Android SQLite transport. Only the process catalog owner may open a connection
//! or recover its backing files; callers borrow the connection for one operation.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject, JObjectArray}};
use reverb_core::storage::{CatalogSql, FrozenCatalog, SqlRowVisitor, SqlTransaction, SqlValue,
    CATALOG_CREATE, CATALOG_DATABASE_NAME, CATALOG_VERSION, catalog_indexes, catalog_migrations};
use std::{cell::Cell, fmt, io, panic::{catch_unwind, AssertUnwindSafe}, path::{Path, PathBuf},
    sync::{Arc, Mutex}, thread::{self, LocalKey, ThreadId}};

const SQLITE_CORRUPT: &str = "android/database/sqlite/SQLiteDatabaseCorruptException";
const SQLITE_CORRUPT_CLASS: &str = "android.database.sqlite.SQLiteDatabaseCorruptException";
struct CorruptionSignal { database: Option<GlobalRef>, other: Option<GlobalRef>, uncertain: bool }
static SIGNAL: Mutex<Option<CorruptionSignal>> = Mutex::new(None);
static OWNER: Mutex<CatalogOwner> = Mutex::new(CatalogOwner {
    path: None, database: None, initialized: false, close_pending: None, recovery: None, blocked: None,
    held_signal: None, needs_rebuild: false, reset_generation: 0, incident: None,
});
static RECONCILE: Mutex<()> = Mutex::new(());
thread_local! {
    static IN_RECONCILE: Cell<bool> = const { Cell::new(false) };
    static IN_OWNER: Cell<bool> = const { Cell::new(false) };
}
struct Scope(&'static LocalKey<Cell<bool>>);
impl Scope {
    fn enter(flag: &'static LocalKey<Cell<bool>>, message: &'static str) -> io::Result<Self> {
        if flag.with(|value| value.replace(true)) { return Err(io::Error::other(message)); }
        Ok(Self(flag))
    }
}
impl Drop for Scope { fn drop(&mut self) { self.0.with(|value| value.set(false)); } }

#[derive(Debug)]
struct Corrupt(String);
impl fmt::Display for Corrupt {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str(&self.0) }
}
impl std::error::Error for Corrupt {}
#[derive(Debug)]
struct OwnerUncertain(String);
impl fmt::Display for OwnerUncertain {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { f.write_str(&self.0) }
}
impl std::error::Error for OwnerUncertain {}
#[derive(Debug)]
struct RebuildRequired(Option<io::Error>);
impl fmt::Display for RebuildRequired {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("recording catalog reset; authoritative storage reconciliation required")?;
        if let Some(primary) = &self.0 { write!(f, ": {primary}")?; }
        Ok(())
    }
}
impl std::error::Error for RebuildRequired {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.0.as_ref().map(|error| error as &(dyn std::error::Error + 'static))
    }
}
#[derive(Debug)]
struct RetryCatalog(io::Error);
impl fmt::Display for RetryCatalog {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "catalog owner closed; authoritative read may retry: {}", self.0)
    }
}
impl std::error::Error for RetryCatalog {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.0) }
}
#[derive(Debug)]
struct Secondary { primary: io::Error, operation: &'static str, secondary: io::Error }
impl fmt::Display for Secondary {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}; {}: {}", self.primary, self.operation, self.secondary)
    }
}
impl std::error::Error for Secondary {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn with_secondary(primary: io::Error, operation: &'static str, secondary: io::Error) -> io::Error {
    io::Error::new(primary.kind(), Secondary { primary, operation, secondary })
}
#[derive(Debug)]
struct CleanupFault(io::Error);
impl fmt::Display for CleanupFault {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { fmt::Display::fmt(&self.0, f) }
}
impl std::error::Error for CleanupFault {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.0) }
}
fn cleanup_fault(error: io::Error) -> io::Error { io::Error::new(error.kind(), CleanupFault(error)) }
#[derive(Debug)]
struct CallbackPanic(String);
impl fmt::Display for CallbackPanic {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result { write!(f, "catalog callback panicked: {}", self.0) }
}
impl std::error::Error for CallbackPanic {}
fn sql_callback<T>(callback: impl FnOnce() -> io::Result<T>) -> io::Result<T> {
    match catch_unwind(AssertUnwindSafe(callback)) {
        Ok(result) => result,
        Err(panic) => {
            let detail = panic.downcast_ref::<String>().map(String::as_str)
                .or_else(|| panic.downcast_ref::<&str>().copied()).unwrap_or("non-string panic");
            Err(io::Error::other(CallbackPanic(detail.into())))
        }
    }
}
fn has_error<T: std::error::Error + 'static>(error: &io::Error) -> bool {
    error.get_ref().is_some_and(|cause| cause.is::<T>() || cause.downcast_ref::<Secondary>()
        .is_some_and(|pair| has_error::<T>(&pair.primary) || has_error::<T>(&pair.secondary))
        || cause.downcast_ref::<CleanupFault>().is_some_and(|fault| has_error::<T>(&fault.0)))
}
fn io_error(error: Error) -> io::Error {
    match error {
        Error::Io(error) => error,
        Error::Secondary { primary, secondary } =>
            with_secondary(io_error(*primary), "capture Java exception", io_error(*secondary)),
        Error::PendingJava { primary, exception } => {
            // Use the exact framework type, or the SQLite handler's independent
            // callback signal; never infer corruption from a class-name suffix.
            let java = if exception.class.as_deref() == Some(SQLITE_CORRUPT_CLASS) {
                io::Error::new(io::ErrorKind::InvalidData, Corrupt(exception.to_string()))
            } else {
                io::Error::other(exception.to_string())
            };
            match *primary {
                Error::Java(jni::errors::Error::JavaException) => java,
                primary => with_secondary(io_error(primary), "pending Java exception", java),
            }
        }
        error => io::Error::other(error),
    }
}

// Capture typed Java failures and clear them before mandatory cursor/transaction
// cleanup. A Rust callback's I/O error keeps its kind/source even if Java also failed.
fn normalized<T>(env: &mut JNIEnv<'_>, outcome: Result<T>) -> io::Result<T> {
    bridge::normalize_pending(env, outcome).map_err(io_error)
}
fn sqlite<T>(platform: &Platform, body: impl FnOnce(&mut JNIEnv<'_>) -> Result<T>) -> io::Result<T> {
    platform.with_env(body).map_err(io_error)
}
fn signal_pending() -> io::Result<bool> {
    SIGNAL.lock().map(|signal| signal.is_some()).map_err(|_| io::Error::other("catalog corruption signal lock poisoned"))
}
fn close_database(env: &mut JNIEnv<'_>, database: &JObject<'_>) -> Result<()> {
    if env.call_method(database, "isOpen", "()Z", &[])?.z()? {
        env.call_method(database, "close", "()V", &[])?;
    }
    if env.call_method(database, "isOpen", "()Z", &[])?.z()? {
        return Err(Error::Unavailable("SQLite still open after close".into()));
    }
    Ok(())
}
fn database_path(platform: &Platform) -> io::Result<PathBuf> {
    let path = sqlite(platform, |env| {
        let name = env.new_string(CATALOG_DATABASE_NAME)?;
        let file = env.call_method(platform.context.as_obj(), "getDatabasePath",
            "(Ljava/lang/String;)Ljava/io/File;", &[(&name).into()])?.l()?;
        let value = env.call_method(&file, "getAbsolutePath", "()Ljava/lang/String;", &[])?.l()?;
        Ok(PathBuf::from(bridge::string(env, value)?))
    })?;
    if !path.is_absolute() || path.file_name().and_then(|name| name.to_str()) != Some(CATALOG_DATABASE_NAME) {
        return Err(io::Error::other("invalid catalog path"));
    }
    let parent = path.parent().ok_or_else(|| io::Error::other("catalog path has no parent"))?;
    match std::fs::create_dir(parent) {
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {}
        other => other?,
    }
    if !std::fs::symlink_metadata(parent)?.is_dir() { return Err(io::Error::other("invalid catalog directory")); }
    Ok(path)
}
fn open_database(platform: &Platform, path: &Path) -> io::Result<GlobalRef> {
    sqlite(platform, |env| {
        let path = env.new_string(path.to_str().ok_or_else(|| Error::Invalid("invalid catalog path encoding".into()))?)?;
        let class = platform.class(env, "app.smallthingz.reverb.NativeDatabaseErrorHandler")?;
        let handler = env.new_object(class, "()V", &[])?;
        let database = env.call_static_method("android/database/sqlite/SQLiteDatabase", "openDatabase",
            "(Ljava/lang/String;Landroid/database/sqlite/SQLiteDatabase$CursorFactory;ILandroid/database/DatabaseErrorHandler;)Landroid/database/sqlite/SQLiteDatabase;",
            &[(&path).into(), (&JObject::null()).into(), 0x10000000.into(), (&handler).into()])?.l()?;
        if database.is_null() { return Err(Error::Unavailable("SQLite returned no database".into())); }
        match bridge::global(env, &database) {
            Ok(database) => Ok(database),
            Err(error) => {
                let primary = normalized::<()>(env, Err(error));
                let close = close_database(env, &database);
                match normalized(env, close) {
                    Ok(()) => Err(primary.unwrap_err().into()),
                    Err(cleanup) => {
                        // Try to keep the exact object rooted even if JNI allocation was
                        // initially unavailable. No subsequent open is allowed either way.
                        remember_corruption(env, &database, true);
                        let uncertain = io::Error::other(OwnerUncertain("cannot prove unretained SQLite handle closed".into()));
                        Err(with_secondary(primary.unwrap_err(), "close unretained catalog",
                            with_secondary(uncertain, "SQLite close", cleanup)).into())
                    }
                }
            }
        }
    })
}

#[derive(Clone, Copy, PartialEq)]
enum ClosePurpose { Corrupt, Cleanup }
struct CatalogOwner {
    path: Option<PathBuf>,
    database: Option<GlobalRef>,
    initialized: bool,
    close_pending: Option<ClosePurpose>,
    recovery: Option<FrozenCatalog>,
    blocked: Option<String>,
    held_signal: Option<CorruptionSignal>,
    needs_rebuild: bool,
    reset_generation: u64,
    incident: Option<String>,
}
impl CatalogOwner {
    fn accept_signal(&mut self, platform: &Platform, signal: CorruptionSignal) -> io::Result<()> {
        let exact = signal.database.as_ref().zip(self.path.as_deref()).is_some_and(|(callback, path)| {
            sqlite(platform, |env| {
                if let Some(current) = &self.database {
                    if !env.is_same_object(current.as_obj(), callback.as_obj())? { return Ok(false); }
                }
                let observed = env.call_method(callback.as_obj(), "getPath", "()Ljava/lang/String;", &[])?.l()?;
                Ok(Path::new(&bridge::string(env, observed)?) == path)
            }).unwrap_or(false)
        });
        if signal.uncertain || !exact {
            self.held_signal = Some(signal);
            return Err(io::Error::other(OwnerUncertain("corrupt SQLite handle not proven".into())));
        }
        if self.database.is_none() { self.database = signal.database; }
        Ok(())
    }
    fn resume_close(&mut self, platform: &Platform, primary: io::Error) -> io::Error {
        self.initialized = false;
        let Some(database) = &self.database else {
            return self.fail_closed(primary, "catalog close", io::Error::other("exact SQLite owner unavailable"));
        };
        // A failed close keeps this exact GlobalRef, and only reconcile may retry it.
        let closed = sqlite(platform, |env| close_database(env, database.as_obj()));
        let signal = match SIGNAL.lock() {
            Ok(mut signal) => signal.take(),
            Err(_) => return self.fail_closed(primary, "catalog close", io::Error::other("corruption signal lock poisoned")),
        };
        let corruption = closed.as_ref().is_err_and(has_error::<Corrupt>) || signal.is_some();
        if let Some(signal) = signal {
            if let Err(error) = self.accept_signal(platform, signal) {
                let primary = match closed { Err(close) => with_secondary(primary, "SQLite close", close), _ => primary };
                return self.fail_closed(primary, "catalog close signal", error);
            }
        }
        if corruption { self.close_pending = Some(ClosePurpose::Corrupt); }
        if let Err(error) = closed {
            let error = with_secondary(primary, "close exact SQLite owner", error);
            self.incident = Some(error.to_string());
            return error;
        }
        if self.close_pending == Some(ClosePurpose::Corrupt) {
            // freeze acquires only the complete fixed metadata/pin set. It performs
            // no payload reads: all hash/copy I/O retries the retained frozen owner.
            match FrozenCatalog::freeze(self.path.as_deref().expect("catalog path")) {
                Ok(frozen) => self.recovery = Some(frozen),
                Err(error) => return self.fail_closed(primary, "acquire original catalog backing set", error),
            }
            self.database = None;
            self.close_pending = None;
            self.preserve(platform, primary)
        } else {
            self.database = None;
            self.close_pending = None;
            io::Error::new(primary.kind(), RetryCatalog(primary))
        }
    }
    fn fail_closed(&mut self, primary: io::Error, phase: &'static str, secondary: io::Error) -> io::Error {
        let error = with_secondary(primary, phase, secondary);
        self.blocked = Some(error.to_string());
        self.incident = Some(error.to_string());
        error
    }
    fn preserve(&mut self, platform: &Platform, primary: io::Error) -> io::Error {
        match self.recovery.as_mut().expect("frozen catalog owner").preserve_and_reset(&platform.no_backup) {
            Ok(()) => {
                let Some(generation) = self.reset_generation.checked_add(1) else {
                    return self.fail_closed(primary, "catalog reset", io::Error::other("catalog reset generation exhausted"));
                };
                self.recovery = None;
                self.needs_rebuild = true;
                self.reset_generation = generation;
                io::Error::new(primary.kind(), RebuildRequired(Some(primary)))
            }
            Err(error) => {
                let error = with_secondary(primary, "preserve/reset recording catalog", error);
                self.incident = Some(error.to_string());
                error
            }
        }
    }
    fn run<T>(&mut self, platform: &Platform, operation: impl FnOnce(&Connection<'_>) -> io::Result<T>) -> io::Result<T> {
        if let Some(reason) = &self.blocked { return Err(io::Error::other(OwnerUncertain(reason.clone()))); }
        let reconciling = IN_RECONCILE.with(Cell::get);
        if self.close_pending.is_some() {
            let unavailable = io::Error::other("recording catalog exact-owner close pending");
            return Err(if reconciling { self.resume_close(platform, unavailable) } else { unavailable });
        }
        if self.recovery.is_some() {
            let unavailable = io::Error::other(Corrupt("recording catalog preservation pending".into()));
            return Err(if reconciling { self.preserve(platform, unavailable) } else { unavailable });
        }
        if self.needs_rebuild && !reconciling { return Err(io::Error::other(RebuildRequired(None))); }
        let result = (|| {
            if signal_pending()? { return Err(io::Error::other(Corrupt("pending SQLite corruption".into()))); }
            if self.path.is_none() { self.path = Some(database_path(platform)?); }
            if self.database.is_none() {
                self.database = Some(open_database(platform, self.path.as_deref().expect("catalog path"))?);
                if signal_pending()? { return Err(io::Error::other(Corrupt("SQLite signaled during open".into()))); }
            }
            let connection = Connection { platform, database: self.database.as_ref().expect("catalog handle"), transaction_thread: None };
            if !self.initialized {
                connection.initialize()?;
                if signal_pending()? { return Err(io::Error::other(Corrupt("SQLite signaled during initialization".into()))); }
                self.initialized = true;
            }
            operation(&connection)
        })();
        let signal = match SIGNAL.lock() {
            Ok(mut signal) => signal.take(),
            Err(_) => return Err(self.fail_closed(result.err().unwrap_or_else(|| io::Error::other("catalog corruption signal lost")),
                "catalog owner", io::Error::other("corruption signal lock poisoned"))),
        };
        let lost = result.as_ref().is_err_and(has_error::<OwnerUncertain>);
        let corrupt = result.as_ref().is_err_and(has_error::<Corrupt>) || signal.is_some();
        if lost || corrupt {
            let primary = result.err().unwrap_or_else(|| io::Error::other(Corrupt("SQLite reported catalog corruption".into())));
            self.incident = Some(primary.to_string());
            if let Some(signal) = signal {
                if lost {
                    self.held_signal = Some(signal);
                    return Err(self.fail_closed(primary, "catalog owner", io::Error::other("SQLite handle ownership lost")));
                }
                if let Err(error) = self.accept_signal(platform, signal) {
                    return Err(self.fail_closed(primary, "catalog owner", error));
                }
            }
            if lost || self.database.is_none() {
                return Err(self.fail_closed(primary, "catalog owner", io::Error::other("corrupt SQLite handle unavailable")));
            }
            self.close_pending = Some(ClosePurpose::Corrupt);
            return Err(self.resume_close(platform, primary));
        }
        let cleanup_failed = result.as_ref().is_err_and(has_error::<CleanupFault>);
        if let Err(error) = &result {
            if has_error::<CleanupFault>(error) || has_error::<CallbackPanic>(error) {
                self.incident = Some(error.to_string());
            }
        }
        if (!self.initialized || cleanup_failed) && self.database.is_some() {
            let primary = result.err().unwrap_or_else(|| io::Error::other("catalog initialization incomplete"));
            self.close_pending = Some(ClosePurpose::Cleanup);
            return Err(self.resume_close(platform, primary));
        }
        result
    }
}

#[derive(Clone)]
pub struct AndroidSql { platform: Arc<Platform> }
impl AndroidSql {
    pub fn open(platform: Arc<Platform>) -> io::Result<Self> { Ok(Self { platform }) }
    fn run<T>(&self, operation: impl FnOnce(&Connection<'_>) -> io::Result<T>) -> io::Result<T> {
        let (result, incident) = {
            let _scope = Scope::enter(&IN_OWNER, "reentrant recording catalog operation")?;
            let mut owner = OWNER.lock().map_err(|_| io::Error::other("catalog owner lock poisoned"))?;
            let result = owner.run(&self.platform, operation);
            (result, owner.incident.take())
        };
        if let Some(incident) = incident { crate::report_unexpected(&incident); }
        result
    }
    /// Call only on the authoritative Library storage refresh worker. Neither normal
    /// mutations nor first-paint queries retry; a fresh empty catalog is not published.
    pub fn reconcile<T>(&self, mut refresh: impl FnMut() -> io::Result<T>) -> io::Result<T> {
        if IN_OWNER.with(Cell::get) { return Err(io::Error::other("catalog reconciliation inside SQL callback")); }
        let _scope = Scope::enter(&IN_RECONCILE, "nested catalog reconciliation")?;
        let _serial = RECONCILE.lock().map_err(|_| io::Error::other("catalog reconciliation lock poisoned"))?;
        for retry in [false, true] {
            let generation = OWNER.lock().map_err(|_| io::Error::other("catalog owner lock poisoned"))?.reset_generation;
            let result = match refresh() {
                Err(error) if !retry && error.kind() != io::ErrorKind::Interrupted &&
                    (has_error::<RebuildRequired>(&error) || has_error::<RetryCatalog>(&error)) => continue,
                result => result?,
            };
            let mut owner = OWNER.lock().map_err(|_| io::Error::other("catalog owner lock poisoned"))?;
            if owner.recovery.is_some() || owner.close_pending.is_some() || owner.blocked.is_some() {
                return Err(io::Error::other("catalog refresh did not establish an authoritative database"));
            }
            // A best-effort secondary scope may report a catalog cleanup error as
            // an issue and keep scanning. Success must still cover one unbroken
            // catalog generation, never a prefix scanned before its reset.
            if owner.reset_generation != generation {
                if !retry { continue; }
                return Err(io::Error::other(RebuildRequired(None)));
            }
            if !owner.initialized {
                return Err(io::Error::other("catalog refresh did not establish an authoritative database"));
            }
            owner.needs_rebuild = false;
            return Ok(result);
        }
        unreachable!("bounded catalog reconciliation attempts")
    }
}
impl CatalogSql for AndroidSql {
    fn query(&self, sql: &str, arguments: &[SqlValue], row: &mut SqlRowVisitor<'_>) -> io::Result<()> {
        self.run(|database| database.query(sql, arguments, row))
    }
    fn execute(&self, sql: &str, arguments: &[SqlValue]) -> io::Result<()> {
        self.run(|database| database.execute(sql, arguments))
    }
    fn transaction(&self, body: &mut SqlTransaction<'_>) -> io::Result<()> {
        self.run(|database| database.transaction(body))
    }
}

#[derive(Clone, Copy)]
struct Connection<'a> { platform: &'a Platform, database: &'a GlobalRef, transaction_thread: Option<ThreadId> }
impl Connection<'_> {
    fn initialize(&self) -> io::Result<()> {
        self.transaction(&mut |tx| {
            let mut version = None;
            tx.query("PRAGMA user_version", &[], &mut |row| {
                if let [SqlValue::Integer(value)] = row {
                    if version.is_none() { version = u32::try_from(*value).ok(); return Ok(()); }
                }
                Err(io::Error::other("invalid catalog user_version result"))
            })?;
            let version = version.ok_or_else(|| io::Error::other("catalog version unavailable"))?;
            if version > CATALOG_VERSION {
                return Err(io::Error::new(io::ErrorKind::InvalidData, format!("refusing catalog downgrade {version} to {CATALOG_VERSION}")));
            }
            if version == 0 { tx.execute(CATALOG_CREATE, &[])?; }
            else { for sql in catalog_migrations(version, CATALOG_VERSION)? { tx.execute(sql, &[])?; } }
            for sql in catalog_indexes() { tx.execute(&sql, &[])?; }
            if version < CATALOG_VERSION { tx.execute(&format!("PRAGMA user_version = {CATALOG_VERSION}"), &[])?; }
            Ok(())
        })
    }
    fn run<T>(&self, body: impl FnOnce(&mut JNIEnv<'_>) -> Result<T>) -> io::Result<T> {
        if self.transaction_thread.is_some_and(|thread| thread != thread::current().id()) {
            return Err(io::Error::other("catalog transaction used from another thread"));
        }
        sqlite(self.platform, body)
    }
    fn string_arguments<'a>(env: &mut JNIEnv<'a>, values: &[SqlValue]) -> Result<JObjectArray<'a>> {
        let count = i32::try_from(values.len()).map_err(|_| Error::Invalid("too many SQL parameters".into()))?;
        let array = env.new_object_array(count, "java/lang/String", JObject::null())?;
        for (index, value) in values.iter().enumerate() {
            let value = match value {
                SqlValue::Null => continue,
                SqlValue::Integer(n) => n.to_string(), SqlValue::Text(text) => text.clone(),
                SqlValue::Other => return Err(Error::Invalid("unsupported SQL parameter".into())),
            };
            let value = env.new_string(value)?;
            env.set_object_array_element(&array, index as i32, &value)?;
            env.delete_local_ref(value)?;
        }
        Ok(array)
    }
}
impl CatalogSql for Connection<'_> {
    fn query(&self, sql: &str, arguments: &[SqlValue], row: &mut SqlRowVisitor<'_>) -> io::Result<()> {
        self.run(|env| {
            let sql = env.new_string(sql)?;
            let args = Self::string_arguments(env, arguments)?;
            let cursor = env.call_method(self.database.as_obj(), "rawQuery", "(Ljava/lang/String;[Ljava/lang/String;)Landroid/database/Cursor;", &[(&sql).into(), (&args).into()])?.l()?;
            if cursor.is_null() { return Err(Error::Unavailable("catalog returned no cursor".into())); }
            let result = (|| -> Result<()> {
                let columns = env.call_method(&cursor, "getColumnCount", "()I", &[])?.i()?;
                if !(0..=64).contains(&columns) { return Err(Error::Invalid("unexpected catalog column count".into())); }
                let expected = env.call_method(&cursor, "getCount", "()I", &[])?.i()?;
                if expected < 0 { return Err(Error::Unavailable("negative catalog row count".into())); }
                let mut observed = 0;
                while env.call_method(&cursor, "moveToNext", "()Z", &[])?.z()? {
                    if observed == expected { return Err(Error::Unavailable("catalog cursor exceeded its row count".into())); }
                    observed += 1;
                    let values = bridge::rust_frame(env, 32, |env| -> Result<Vec<SqlValue>> {
                        let mut values = Vec::with_capacity(columns as usize);
                        for column in 0..columns {
                            let kind = env.call_method(&cursor, "getType", "(I)I", &[column.into()])?.i()?;
                            values.push(match kind {
                                0 => SqlValue::Null,
                                1 => SqlValue::Integer(env.call_method(&cursor, "getLong", "(I)J", &[column.into()])?.j()?),
                                3 => { let text = env.call_method(&cursor, "getString", "(I)Ljava/lang/String;", &[column.into()])?.l()?;
                                    SqlValue::Text(bridge::string(env, text)?) },
                                _ => SqlValue::Other,
                            });
                        }
                        Ok(values)
                    })?;
                    sql_callback(|| row(&values))?;
                }
                if observed != expected { return Err(Error::Unavailable("incomplete catalog cursor".into())); }
                Ok(())
            })();
            let result = normalized(env, result);
            let close = env.call_method(&cursor, "close", "()V", &[]).map(|_| ()).map_err(Error::from);
            let close = normalized(env, close).map_err(cleanup_fault);
            match (result, close) {
                (Err(primary), Err(secondary)) => Err(with_secondary(primary, "close query cursor", secondary).into()),
                (Err(error), _) | (_, Err(error)) => Err(error.into()),
                _ => Ok(()),
            }
        })
    }
    fn execute(&self, sql: &str, arguments: &[SqlValue]) -> io::Result<()> {
        self.run(|env| {
            let sql = env.new_string(sql)?;
            let args = env.new_object_array(i32::try_from(arguments.len()).map_err(|_| Error::Invalid("too many SQL arguments".into()))?, "java/lang/Object", JObject::null())?;
            for (index, value) in arguments.iter().enumerate() {
                let value = match value {
                    SqlValue::Null => JObject::null(),
                    SqlValue::Integer(n) => env.call_static_method("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", &[(*n).into()])?.l()?,
                    SqlValue::Text(text) => JObject::from(env.new_string(text)?),
                    SqlValue::Other => return Err(Error::Invalid("unsupported SQL value".into())),
                };
                env.set_object_array_element(&args, index as i32, &value)?;
                env.delete_local_ref(value)?;
            }
            env.call_method(self.database.as_obj(), "execSQL", "(Ljava/lang/String;[Ljava/lang/Object;)V", &[(&sql).into(), (&args).into()])?;
            Ok(())
        })
    }
    fn transaction(&self, body: &mut SqlTransaction<'_>) -> io::Result<()> {
        if self.transaction_thread.is_some() { return Err(io::Error::other("nested catalog transaction")); }
        // Keep this JNI thread attached for the whole callback; Android binds its
        // SQLite transaction connection to that thread. No unscoped handle escapes.
        self.run(|env| {
            env.call_method(self.database.as_obj(), "beginTransaction", "()V", &[])?;
            let tx = Self { transaction_thread: Some(thread::current().id()), ..*self };
            let body = sql_callback(|| body(&tx)).map_err(Error::from);
            let result = normalized(env, body).and_then(|_| {
                let commit = env.call_method(self.database.as_obj(), "setTransactionSuccessful", "()V", &[])
                    .map(|_| ()).map_err(Error::from);
                normalized(env, commit)
            });
            let end = env.call_method(self.database.as_obj(), "endTransaction", "()V", &[]).map(|_| ()).map_err(Error::from);
            let end = normalized(env, end).map_err(cleanup_fault);
            match (result, end) {
                (Err(primary), Err(secondary)) => Err(with_secondary(primary, "end transaction", secondary).into()),
                (Err(error), _) | (_, Err(error)) => Err(error.into()),
                _ => Ok(()),
            }
        })
    }
}

fn remember_corruption(env: &mut JNIEnv<'_>, database: &JObject<'_>, uncertain: bool) {
    let Ok(mut slot) = SIGNAL.lock() else { return; };
    let signal = slot.get_or_insert_with(|| CorruptionSignal { database: None, other: None, uncertain: false });
    signal.uncertain |= uncertain || database.is_null();
    if database.is_null() { return; }
    if let Some(current) = &signal.database {
        if env.is_same_object(current.as_obj(), database).unwrap_or(false) { return; }
        signal.uncertain = true;
    }
    match bridge::global(env, database) {
        Ok(database) if signal.database.is_none() => signal.database = Some(database),
        Ok(database) if signal.other.is_none() => signal.other = Some(database),
        Ok(_) => (),
        Err(_) => {
            signal.uncertain = true;
            let _ = env.exception_clear();
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeDatabaseErrorHandler_onCorruption(
    mut env: JNIEnv<'_>, _this: JObject<'_>, database: JObject<'_>,
) {
    // Do not use DefaultDatabaseErrorHandler (it deletes the active files), and
    // do not close under SQLite's own stack. Rust recovers after cursor/tx cleanup.
    if catch_unwind(AssertUnwindSafe(|| remember_corruption(&mut env, &database, false))).is_err() {
        if let Ok(mut signal) = SIGNAL.lock() {
            signal.get_or_insert_with(|| CorruptionSignal { database: None, other: None, uncertain: true }).uncertain = true;
        }
        let _ = env.exception_clear();
    }
    let _ = env.throw_new(SQLITE_CORRUPT, "Reverb catalog corruption; preservation required");
}

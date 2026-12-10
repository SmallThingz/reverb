use super::{busy, changed, invalid};
use crate::atomic_file::DurableDirectory;
use std::{ffi::{CStr, CString, OsString}, fs::{self, File, FileType, Metadata, OpenOptions},
    io::{self, Read, Write}, os::{fd::{AsRawFd, FromRawFd, IntoRawFd},
    unix::{ffi::OsStringExt, fs::{FileExt, MetadataExt, OpenOptionsExt}}},
    path::PathBuf, path::Path, ptr::NonNull, sync::Arc};
mod sha { include!("sha256.rs"); }
use sha::Sha256;

pub(super) fn basename(name: &str) -> bool {
    !name.is_empty() && !matches!(name, "." | "..") && !name.contains(['/', '\\', '\0'])
}
pub(super) fn absolute(path: &Path) -> bool {
    path.is_absolute() && path.to_str().is_some_and(|s| !s.contains('\0') &&
        !s[1..].split('/').any(|v| matches!(v, "" | "." | "..")))
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) struct Stamp { pub dev: u64, pub ino: u64, pub sec: i64, pub nanos: i64, pub len: u64 }
impl Stamp {
    fn new(meta: &Metadata) -> io::Result<Self> {
        if meta.ino() == 0 || !(0..1_000_000_000).contains(&meta.ctime_nsec()) {
            return Err(changed("storage identity is unavailable"));
        }
        Ok(Self { dev: meta.dev(), ino: meta.ino(), sec: meta.ctime(), nanos: meta.ctime_nsec(), len: meta.len() })
    }
    pub(super) fn of(file: &File) -> io::Result<Self> { Self::new(&file.metadata()?) }
    pub(super) fn same_object(self, other: Self) -> bool { self.dev == other.dev && self.ino == other.ino }
    pub(super) fn identity(self) -> String { format!("stat:{}:{}:{}:{}:0", self.dev as i64, self.ino as i64, self.sec, self.nanos) }
    fn directory(self) -> String { format!("dirstat:{}:{}", self.dev as i64, self.ino as i64) }
    pub(super) fn matches(self, identity: &str) -> bool {
        stat_identity(identity) == Some((self.dev, self.ino, self.sec, self.nanos))
    }
}
pub(super) fn stat_identity(identity: &str) -> Option<(u64, u64, i64, i64)> {
    let mut parts = identity.split(':');
    if parts.next()? != "stat" { return None; }
    let dev = parts.next()?.parse::<i64>().ok()? as u64;
    let ino = parts.next()?.parse::<i64>().ok()? as u64;
    let sec = parts.next()?.parse().ok()?;
    let ns = parts.next()?.parse().ok()?;
    let _: i64 = parts.next()?.parse().ok()?;
    if parts.next().is_some() || ino == 0 || !(0..1_000_000_000).contains(&ns) { return None; }
    Some((dev, ino, sec, ns))
}
fn call(result: libc::c_int) -> io::Result<()> {
    if result == -1 { Err(io::Error::last_os_error()) } else { Ok(()) }
}
/// Consume the sole close owner. Linux/Android may release the fd even when close
/// reports an error, so retrying (including EINTR) could close a reused descriptor.
pub(super) fn close_file(file: File) -> io::Result<()> {
    call(unsafe { libc::close(file.into_raw_fd()) })
}
#[derive(Debug)]
struct CleanupError { primary: io::Error, cleanup: io::Error }
impl std::fmt::Display for CleanupError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; cleanup: {}", self.primary, self.cleanup)
    }
}
impl std::error::Error for CleanupError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
/// Evidence only that the rename syscall returned success. The destination is
/// unverified: this never grants relocation, unlink, or copy ownership.
#[derive(Debug)]
struct AppliedButUnverified { primary: io::Error }
impl std::fmt::Display for AppliedButUnverified {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "rename applied but postcondition unverified: {}", self.primary)
    }
}
impl std::error::Error for AppliedButUnverified {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
/// Direct typed classification of a move_to error, before errno-based fallback.
pub(super) fn move_applied_but_unverified(error: &io::Error) -> bool {
    error.get_ref().is_some_and(|inner| inner.is::<AppliedButUnverified>())
}
pub(super) fn finish<T>(result: io::Result<T>, cleanup: io::Result<()>) -> io::Result<T> {
    match (result, cleanup) {
        (Ok(value), Ok(())) => Ok(value),
        (Ok(_), Err(error)) | (Err(error), Ok(())) => Err(error),
        (Err(primary), Err(cleanup)) => Err(io::Error::new(primary.kind(), CleanupError { primary, cleanup })),
    }
}
fn open_at(directory: &File, name: &CStr, flags: libc::c_int) -> io::Result<File> {
    let fd = unsafe { libc::openat(directory.as_raw_fd(), name.as_ptr(),
        flags | libc::O_CLOEXEC | libc::O_NOFOLLOW, 0o600) };
    if fd == -1 { Err(io::Error::last_os_error()) } else { Ok(unsafe { File::from_raw_fd(fd) }) }
}
// O_PATH observes the final entry itself (including symlinks) without opening a
// device or blocking on a FIFO. fstat then supplies std Metadata on Linux/Android.
fn metadata_at(directory: &File, name: &CStr) -> io::Result<Metadata> {
    let file = open_at(directory, name, libc::O_PATH)?;
    finish(file.metadata(), close_file(file))
}
fn c_name(name: &str) -> io::Result<CString> {
    if !basename(name) { return Err(invalid("expected a direct child name")); }
    CString::new(name).map_err(|_| invalid("invalid child name"))
}
fn directory_metadata(path: &Path, parent: Option<&Dir>) -> io::Result<Metadata> {
    match parent {
        Some(parent) => {
            if path.parent() != Some(parent.path.as_path()) { return Err(invalid("directory outside its pinned parent")); }
            parent.current()?;
            let name = path.file_name().and_then(|n| n.to_str()).ok_or_else(|| invalid("directory name"))?;
            let result = metadata_at(&parent.file, &c_name(name)?);
            finish(result, parent.current())
        }
        None => fs::symlink_metadata(path),
    }
}

#[derive(Clone)]
pub(super) struct Dir { pub path: PathBuf, file: Arc<File>, identity: Stamp, parent: Option<Arc<Dir>> }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum EntryKind { Missing, Regular(Stamp), Other }
impl Dir {
    pub(super) fn open(path: &Path) -> io::Result<Self> {
        let file = OpenOptions::new().read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC).open(path)?;
        Self::from_file(path.to_owned(), file, None)
    }
    fn from_file(path: PathBuf, file: File, parent: Option<Arc<Dir>>) -> io::Result<Self> {
        let checked = (|| {
            let descriptor = file.metadata()?;
            let identity = Stamp::new(&descriptor)?;
            let named = directory_metadata(&path, parent.as_deref())?;
            if !descriptor.is_dir() || descriptor.nlink() == 0 || !named.is_dir() ||
                !identity.same_object(Stamp::new(&named)?) || !identity.same_object(Stamp::of(&file)?) {
                return Err(changed("storage directory changed during open"));
            }
            Ok(identity)
        })();
        let identity = match checked {
            Ok(identity) => identity,
            Err(error) => return finish(Err(error), close_file(file)),
        };
        Ok(Self { path, file: Arc::new(file), identity, parent })
    }
    fn rejected(self, error: io::Error) -> io::Result<Self> {
        match Arc::try_unwrap(self.file) {
            Ok(file) => finish(Err(error), close_file(file)),
            Err(_) => Err(error), // Another live owner still owns this descriptor.
        }
    }
    pub(super) fn current(&self) -> io::Result<()> {
        let descriptor = self.file.metadata()?;
        let meta = directory_metadata(&self.path, self.parent.as_deref())?;
        if !descriptor.is_dir() || descriptor.nlink() == 0 || !meta.is_dir() ||
            !self.identity.same_object(Stamp::new(&descriptor)?) || !self.identity.same_object(Stamp::new(&meta)?) {
            return Err(changed("storage directory identity changed"));
        }
        Ok(())
    }
    pub(super) fn identity(&self) -> String { self.identity.directory() }
    pub(super) fn sync(&self) -> io::Result<()> {
        self.current()?;
        let barrier = open_at(&self.file, c".", libc::O_RDONLY | libc::O_DIRECTORY)?;
        let result = (|| {
            if !self.identity.same_object(Stamp::of(&barrier)?) { return Err(changed("directory barrier changed owner")); }
            self.current()?;
            barrier.sync_all()?;
            self.current()
        })();
        finish(result, close_file(barrier))?;
        self.current()
    }
    pub(super) fn state(&self) -> io::Result<DurableDirectory> {
        self.current()?;
        let state = DurableDirectory::from_file(&self.path, self.file.try_clone()?)?;
        self.current()?;
        Ok(state)
    }
    pub(super) fn entries(&self) -> io::Result<Entries> {
        self.current()?;
        // A new open description is required: dup would share a listing cursor
        // with another scan and could turn an incomplete scan into false absence.
        let file = open_at(&self.file, c".", libc::O_RDONLY | libc::O_DIRECTORY)?;
        let checked = (|| {
            if !self.identity.same_object(Stamp::of(&file)?) { return Err(changed("directory scan changed owner")); }
            self.current()
        })();
        if let Err(error) = checked { return finish(Err(error), close_file(file)); }
        let stream = unsafe { libc::fdopendir(file.as_raw_fd()) };
        let Some(stream) = NonNull::new(stream) else {
            return finish(Err(io::Error::last_os_error()), close_file(file));
        };
        let _ = file.into_raw_fd(); // fdopendir/closedir is now the sole owner.
        Ok(Entries { directory: self.clone(), stream: Some(stream) })
    }
    pub(super) fn names(&self) -> io::Result<Vec<OsString>> {
        let result = self.entries()?.map(|entry| entry.map(|entry| entry.file_name())).collect();
        finish(result, self.current())
    }
    pub(super) fn sub(&self, name: &str, create: bool) -> io::Result<Self> {
        let c = c_name(name)?;
        self.current()?;
        if create {
            match call(unsafe { libc::mkdirat(self.file.as_raw_fd(), c.as_ptr(), 0o700) }) {
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {},
                other => other?,
            }
        }
        let file = open_at(&self.file, &c, libc::O_RDONLY | libc::O_DIRECTORY)?;
        let child = Self::from_file(self.path.join(name), file, Some(Arc::new(self.clone())))?;
        let checked = (|| {
            if create { self.sync()?; }
            child.current()?;
            self.current()
        })();
        if let Err(error) = checked { return child.rejected(error); }
        Ok(child)
    }
    pub(super) fn reserve(&self, name: &str) -> io::Result<Self> {
        self.current()?;
        let c = c_name(name)?;
        call(unsafe { libc::mkdirat(self.file.as_raw_fd(), c.as_ptr(), 0o700) })?;
        let child = self.sub(name, false)?;
        if let Err(error) = self.sync().and_then(|()| child.current()) { return child.rejected(error); }
        Ok(child)
    }
    pub(super) fn open_file(&self, name: &str, flags: libc::c_int) -> io::Result<File> {
        self.current()?;
        let c = c_name(name)?;
        if flags & libc::O_TRUNC != 0 { return Err(invalid("unverified storage open cannot truncate")); }
        let before = if flags & libc::O_EXCL == 0 { self.probe(name)? } else { None };
        if before.is_none() && flags & libc::O_CREAT == 0 {
            return Err(io::Error::new(io::ErrorKind::NotFound, "storage entry is missing"));
        }
        let file = open_at(&self.file, &c, flags | libc::O_NONBLOCK)?;
        let checked = self.bound(name, &file).and_then(|stamp| {
            if before.is_some_and(|before| before != stamp) { Err(changed("storage entry changed during open")) } else { Ok(()) }
        });
        if let Err(error) = checked { return finish(Err(error), close_file(file)); }
        Ok(file)
    }
    pub(super) fn probe(&self, name: &str) -> io::Result<Option<Stamp>> {
        match self.probe_kind(name)? {
            EntryKind::Missing => Ok(None),
            EntryKind::Regular(stamp) => Ok(Some(stamp)),
            EntryKind::Other => Err(invalid("storage entry is not a regular file")),
        }
    }
    /// Classification only: Other never grants read, overwrite or unlink authority.
    pub(super) fn probe_kind(&self, name: &str) -> io::Result<EntryKind> {
        self.current()?;
        let observation = metadata_at(&self.file, &c_name(name)?);
        let result = match observation {
            Ok(meta) if meta.is_file() => Stamp::new(&meta).map(EntryKind::Regular),
            Ok(_) => Ok(EntryKind::Other),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(EntryKind::Missing),
            Err(e) => Err(e),
        };
        finish(result, self.current())
    }
    pub(super) fn bound(&self, name: &str, file: &File) -> io::Result<Stamp> {
        let meta = file.metadata()?;
        if !meta.is_file() { return Err(invalid("storage entry is not a regular file")); }
        let stamp = Stamp::new(&meta)?;
        if self.probe(name)? != Some(stamp) || Stamp::of(file)? != stamp {
            return Err(changed("file descriptor no longer matches its name"));
        }
        Ok(stamp)
    }
    pub(super) fn reserve_file(&self, name: &str) -> io::Result<File> {
        let file = self.open_file(name, libc::O_RDWR | libc::O_CREAT | libc::O_EXCL)?;
        let checked = self.bound(name, &file).and_then(|stamp| {
            if stamp.len == 0 { Ok(()) } else { Err(changed("new file is not empty")) }
        });
        if let Err(error) = checked { return finish(Err(error), close_file(file)); }
        Ok(file)
    }
    pub(super) fn exclusive_owner(&self, name: &str) -> io::Result<File> {
        let file = self.open_file(name, libc::O_RDWR | libc::O_CREAT)?;
        let locked = call(unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) })
            .map_err(|e| if e.kind() == io::ErrorKind::WouldBlock { busy("previous owner still holds storage") } else { e })
            .and_then(|()| self.bound(name, &file).map(|_| ()));
        if let Err(error) = locked { return finish(Err(error), close_file(file)); }
        Ok(file)
    }
    pub(super) fn move_to(&self, name: &str, destination: &Dir, target: &str, replace: bool) -> io::Result<()> {
        let (source, target) = (c_name(name)?, c_name(target)?);
        self.current()?;
        destination.current()?;
        let (from_fd, to_fd) = (self.file.as_raw_fd(), destination.file.as_raw_fd());
        let source_meta = metadata_at(&self.file, &source)?;
        if !source_meta.is_file() && !source_meta.is_dir() { return Err(invalid("rename source is not a regular file or directory")); }
        let before = Stamp::new(&source_meta)?;
        if replace {
            match metadata_at(&destination.file, &target) {
                Ok(meta) if meta.file_type() != source_meta.file_type() => return Err(invalid("rename replacement has an unexpected entry type")),
                Ok(_) => {},
                Err(e) if e.kind() == io::ErrorKind::NotFound => {},
                Err(e) => return Err(e),
            }
        }
        let moved = if replace {
            call(unsafe { libc::renameat(from_fd, source.as_ptr(), to_fd, target.as_ptr()) })
        } else {
            let result = unsafe { libc::syscall(libc::SYS_renameat2, from_fd, source.as_ptr(), to_fd, target.as_ptr(), 1u32) };
            if result == -1 { Err(io::Error::last_os_error()) } else { Ok(()) }
        };
        if let Err(error) = moved {
            return finish(Err(error), self.current().and_then(|()| destination.current()));
        }
        let verified = (|| {
            self.current()?;
            destination.current()?;
            let after = metadata_at(&destination.file, &target)?;
            if source_meta.file_type() != after.file_type() || !before.same_object(Stamp::new(&after)?) {
                return Err(changed("renamed entry changed identity"));
            }
            self.current()?;
            destination.current()
        })();
        verified.map_err(|primary| io::Error::new(primary.kind(), AppliedButUnverified { primary }))
    }
    pub(super) fn unlink(&self, name: &str, expected: Stamp) -> io::Result<()> {
        if self.probe(name)? != Some(expected) { return Err(changed("refusing to unlink a changed file")); }
        let name = c_name(name)?;
        call(unsafe { libc::unlinkat(self.file.as_raw_fd(), name.as_ptr(), 0) })?;
        self.sync()
    }
    pub(super) fn rmdir(&self, child: &Dir) -> io::Result<()> {
        child.current()?;
        let name = c_name(child.path.file_name().and_then(|n| n.to_str()).ok_or_else(|| invalid("directory name"))?)?;
        if child.path.parent() != Some(self.path.as_path()) { return Err(invalid("directory outside owner")); }
        self.current()?;
        let observed = metadata_at(&self.file, &name)?;
        if !observed.is_dir() || !child.identity.same_object(Stamp::new(&observed)?) {
            return Err(changed("refusing to remove a changed directory"));
        }
        call(unsafe { libc::unlinkat(self.file.as_raw_fd(), name.as_ptr(), libc::AT_REMOVEDIR) })?;
        self.sync()
    }
}

pub(super) struct Entry { directory: Dir, name: CString }
impl Entry {
    pub(super) fn file_name(&self) -> OsString { OsString::from_vec(self.name.as_bytes().to_vec()) }
    pub(super) fn metadata(&self) -> io::Result<Metadata> {
        self.directory.current()?;
        let result = metadata_at(&self.directory.file, &self.name);
        finish(result, self.directory.current())
    }
    pub(super) fn file_type(&self) -> io::Result<FileType> { self.metadata().map(|m| m.file_type()) }
}
pub(super) struct Entries { directory: Dir, stream: Option<NonNull<libc::DIR>> }
impl Entries {
    fn close(&mut self) -> io::Result<()> {
        match self.stream.take() {
            Some(stream) => call(unsafe { libc::closedir(stream.as_ptr()) }),
            None => Ok(()),
        }
    }
}
impl Iterator for Entries {
    type Item = io::Result<Entry>;
    fn next(&mut self) -> Option<Self::Item> {
        let stream = self.stream?;
        let next = (|| {
            self.directory.current()?;
            loop {
                // readdir uses null for both EOF and failure; clear thread-local
                // errno immediately before each call, then sample it immediately.
                #[cfg(target_os = "android")]
                let errno = unsafe { libc::__errno() };
                #[cfg(not(target_os = "android"))]
                let errno = unsafe { libc::__errno_location() };
                unsafe { *errno = 0; }
                let entry = unsafe { libc::readdir(stream.as_ptr()) };
                if entry.is_null() {
                    let error = unsafe { *errno };
                    if error != 0 { return Err(io::Error::from_raw_os_error(error)); }
                    self.directory.current()?;
                    return Ok(None);
                }
                let name = unsafe { CStr::from_ptr((*entry).d_name.as_ptr()) };
                if matches!(name.to_bytes(), b"." | b"..") { continue; }
                let name = name.to_owned();
                self.directory.current()?;
                return Ok(Some(Entry { directory: self.directory.clone(), name }));
            }
        })();
        match next {
            Ok(Some(entry)) => Some(Ok(entry)),
            terminal => finish(terminal, self.close()).transpose(),
        }
    }
}
impl Drop for Entries {
    fn drop(&mut self) { let _ = self.close(); }
}
pub(super) fn unsupported_move(error: &io::Error) -> bool {
    matches!(error.raw_os_error(), Some(libc::ENOSYS | libc::EINVAL | libc::EOPNOTSUPP))
}
pub(super) fn read_state(dir: &Dir, name: &str, max: usize) -> io::Result<Option<Vec<u8>>> {
    let bytes = dir.state()?.read(name, max)?;
    dir.current()?;
    Ok(bytes)
}
pub(super) fn read_regular(dir: &Dir, name: &str, max: usize) -> io::Result<Option<Vec<u8>>> {
    let Some(stamp) = dir.probe(name)? else { return Ok(None); };
    if stamp.len > max as u64 { return Err(invalid("oversized state")); }
    let file = dir.open_file(name, libc::O_RDONLY)?;
    let result = (|| {
        if dir.bound(name, &file)? != stamp { return Err(changed("state changed before read")); }
        let mut bytes = Vec::new();
        bytes.try_reserve_exact(stamp.len as usize).map_err(|_| io::Error::other("state allocation unavailable"))?;
        (&file).take(stamp.len).read_to_end(&mut bytes)?;
        let mut trailing = [0];
        if bytes.len() as u64 != stamp.len || (&file).read(&mut trailing)? != 0 || dir.bound(name, &file)? != stamp {
            return Err(changed("state changed during read"));
        }
        Ok(Some(bytes))
    })();
    finish(result, close_file(file))
}
pub(super) fn publish(dir: &Dir, name: &str, data: &[u8]) -> io::Result<()> {
    dir.state()?.publish(name, data).map_err(io::Error::other)?;
    dir.current()
}
pub(super) fn copy_blocked(input: &mut dyn Read, mut output: Option<&mut dyn Write>,
    check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(u64, [u8; 32])>
{
    let mut hash = Sha256::new();
    let mut scratch = [0; 64 * 1024];
    let mut bytes = 0u64;
    loop {
        check()?;
        let count = match input.read(&mut scratch) {
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            other => other?,
        };
        if count == 0 { check()?; break; }
        bytes = bytes.checked_add(count as u64).ok_or_else(|| invalid("output length overflow"))?;
        check()?;
        hash.update(&scratch[..count]);
        if let Some(writer) = &mut output { writer.write_all(&scratch[..count])?; }
    }
    Ok((bytes, hash.finish()))
}
pub(super) fn hash_file(file: &File, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(u64, [u8; 32])> {
    struct Input<'a> { file: &'a File, offset: u64, limit: u64 }
    impl Read for Input<'_> {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            let wanted = (bytes.len() as u64).min(self.limit - self.offset) as usize;
            if wanted == 0 { return Ok(0); }
            let read = self.file.read_at(&mut bytes[..wanted], self.offset)?;
            self.offset = self.offset.checked_add(read as u64).ok_or_else(|| invalid("file offset overflow"))?;
            Ok(read)
        }
    }
    let metadata = file.metadata()?;
    if !metadata.is_file() { return Err(invalid("file digest requires a regular descriptor")); }
    let before = Stamp::new(&metadata)?;
    // read_at leaves every clone's shared seek offset alone. Callers still bind
    // the descriptor to its selected name before/after this whole-payload proof.
    let limit = before.len.checked_add(1).ok_or_else(|| invalid("file digest size overflow"))?;
    let result = copy_blocked(&mut Input { file, offset: 0, limit }, None, check)?;
    if result.0 != before.len || Stamp::of(file)? != before { return Err(changed("file changed during digest")); }
    Ok(result)
}
pub(super) fn hex(bytes: &[u8]) -> String {
    const DIGITS: &[u8] = b"0123456789abcdef";
    let mut s = String::with_capacity(bytes.len() * 2);
    for &b in bytes { s.push(DIGITS[(b >> 4) as usize] as char); s.push(DIGITS[(b & 15) as usize] as char); }
    s
}
pub(super) fn unhex(value: &str) -> io::Result<[u8; 32]> {
    if value.len() != 64 || !value.is_ascii() { return Err(invalid("SHA-256 length")); }
    let mut result = [0; 32];
    for (i, out) in result.iter_mut().enumerate() {
        *out = u8::from_str_radix(&value[i * 2..i * 2 + 2], 16).map_err(|_| invalid("invalid SHA-256"))?;
    }
    Ok(result)
}
pub(super) fn digest(bytes: &[u8]) -> [u8; 32] {
    let mut hash = Sha256::new();
    hash.update(bytes);
    hash.finish()
}

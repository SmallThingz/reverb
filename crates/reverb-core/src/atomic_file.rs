//! Private durable state: descriptor-relative publication, crash recovery, exact payload reads.
//! A failed directory barrier after rename is an uncertain publication, never permission to
//! roll back or delete the published file. Caller records that uncertainty and retries recovery.
use std::ffi::{CStr, CString};
use std::fs::{File, Metadata, OpenOptions};
use std::io::{self, BufReader, Read, Write};
use std::os::fd::{AsRawFd, FromRawFd, IntoRawFd, RawFd};
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path,PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};

#[derive(Clone)]
pub struct DurableDirectory {
    directory: Arc<File>,
    path:PathBuf,
    lock: Arc<Mutex<()>>,
    #[cfg(test)]
    publication_sync_failure: Arc<Mutex<Option<CString>>>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FileIdentity { pub device: u64, pub inode: u64 }

impl FileIdentity {
    fn from(metadata: &Metadata) -> Self { Self { device: metadata.dev(), inode: metadata.ino() } }
}
fn same_version(a:&Metadata,b:&Metadata)->bool{
    FileIdentity::from(a)==FileIdentity::from(b)&&a.len()==b.len()&&a.mtime()==b.mtime()&&
        a.mtime_nsec()==b.mtime_nsec()&&a.ctime()==b.ctime()&&a.ctime_nsec()==b.ctime_nsec()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PublicationStage { Prepare, Write, SyncPayload, Rename, SyncDirectory, Verify }

#[derive(Debug)]
pub struct PublicationError {
    pub stage: PublicationStage,
    /// True means the name may already refer to the new payload. No destructive retry is safe.
    pub publication_started: bool,
    pub cause: io::Error,
}

impl std::fmt::Display for PublicationError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "durable publication {:?}: {}", self.stage, self.cause)
    }
}
impl std::error::Error for PublicationError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.cause) }
}

#[derive(Debug)]
struct SecondaryError { primary: io::Error, secondary: io::Error }
impl std::fmt::Display for SecondaryError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; additionally: {}", self.primary, self.secondary)
    }
}
impl std::error::Error for SecondaryError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn finish<T>(primary: io::Result<T>, cleanup: io::Result<()>) -> io::Result<T> {
    match (primary, cleanup) {
        (Ok(value), Ok(())) => Ok(value),
        (Err(error), Ok(())) | (Ok(_), Err(error)) => Err(error),
        (Err(primary), Err(secondary)) => Err(io::Error::new(primary.kind(), SecondaryError { primary, secondary })),
    }
}

enum ReadWitness { Missing, Present { file: File, before: Metadata } }

struct DirectoryLock<'a> { _local: MutexGuard<'a, ()>, file: File }
impl Drop for DirectoryLock<'_> {
    fn drop(&mut self) { unsafe { libc::flock(self.file.as_raw_fd(), libc::LOCK_UN); } }
}

fn syscall(result: libc::c_int) -> io::Result<()> {
    if result == -1 { Err(io::Error::last_os_error()) } else { Ok(()) }
}
fn name(value: &str) -> io::Result<CString> {
    if value.is_empty() || matches!(value, "." | "..") || value.contains('/') || value.starts_with(".reverb-lock") {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "expected one private file name"));
    }
    CString::new(value).map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "NUL in file name"))
}
fn open_at(directory: RawFd, name: &CStr, flags: libc::c_int) -> io::Result<File> {
    let fd = unsafe { libc::openat(directory, name.as_ptr(), flags | libc::O_CLOEXEC | libc::O_NOFOLLOW, 0o600) };
    if fd < 0 { Err(io::Error::last_os_error()) } else { Ok(unsafe { File::from_raw_fd(fd) }) }
}

impl DurableDirectory {
    pub fn open(path: &Path) -> io::Result<Self> {
        let file = OpenOptions::new().read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW).open(path)?;
        Self::from_file(path, file)
    }

    /// Retain the supplied descriptor, validating its binding to the non-followed
    /// directory name without reopening or replacing the caller's file.
    pub(crate) fn from_file(path: &Path, file: File) -> io::Result<Self> {
        if !file.metadata()?.is_dir() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "not a directory")); }
        let directory = Self { directory: Arc::new(file),path:path.to_owned(), lock: Arc::new(Mutex::new(())),
            #[cfg(test)]
            publication_sync_failure: Arc::new(Mutex::new(None)),
        };
        directory.current()?;
        Ok(directory)
    }

    /// Arm one logical post-rename barrier failure for this exact filename.
    /// Clones share the arm; separately opened directories do not. Reads, recovery,
    /// other filenames and publications failing before rename do not consume it.
    /// This exercises uncertain publication, not an actual kernel fsync/close failure.
    #[cfg(test)]
    pub(crate) fn test_fail_next_publication_directory_sync(&self, filename: &str) -> io::Result<()> {
        let filename = name(filename)?;
        // Serialize arming with publication, so an in-flight publication finishes
        // before the next-publication fault is installed. Do not call from validate.
        let _local = self.lock.lock().map_err(|_| io::Error::other("durable directory lock poisoned"))?;
        let mut fault = self.publication_sync_failure.lock().unwrap_or_else(|e| e.into_inner());
        if fault.is_some() {
            return Err(io::Error::new(io::ErrorKind::AlreadyExists, "publication barrier failure already armed"));
        }
        *fault = Some(filename);
        Ok(())
    }

    #[cfg(test)]
    fn test_publication_directory_sync(&self, filename: &CStr) -> io::Result<()> {
        let mut fault = self.publication_sync_failure.lock().unwrap_or_else(|e| e.into_inner());
        if fault.as_deref() == Some(filename) {
            *fault = None;
            return Err(io::Error::other("injected post-rename directory barrier failure"));
        }
        Ok(())
    }

    fn current(&self)->io::Result<()>{
        let descriptor=self.directory.metadata()?;
        let named=std::fs::symlink_metadata(&self.path)?;
        if !descriptor.is_dir()||descriptor.nlink()==0||!named.is_dir()||
            FileIdentity::from(&descriptor)!=FileIdentity::from(&named){
            return Err(io::Error::other("private state directory identity changed"))
        }
        Ok(())
    }

    fn sync_directory(&self) -> io::Result<()> {
        self.current()?;
        let barrier=open_at(self.directory.as_raw_fd(), c".", libc::O_RDONLY | libc::O_DIRECTORY)?;
        let synced=(|| {
            let descriptor=self.directory.metadata()?;
            let opened=barrier.metadata()?;
            if !opened.is_dir() || opened.nlink()==0 ||
                FileIdentity::from(&descriptor)!=FileIdentity::from(&opened) {
                return Err(io::Error::other("directory barrier changed owner"));
            }
            self.current()?;
            barrier.sync_all()
        })();
        // Consume before close: even EINTR is an uncertain release, never a retry
        // or a second close via Drop. Close must run after every fsync failure.
        let closed=syscall(unsafe { libc::close(barrier.into_raw_fd()) });
        let current=self.current();
        finish(finish(synced, closed), current)
    }

    fn acquire(&self) -> io::Result<DirectoryLock<'_>> {
        let local = self.lock.lock().map_err(|_| io::Error::other("durable directory lock poisoned"))?;
        self.current()?;
        let file = open_at(self.directory.as_raw_fd(), c".reverb-lock", libc::O_CREAT | libc::O_RDWR)?;
        if !file.metadata()?.is_file() { return Err(io::Error::other("invalid directory lock object")); }
        loop {
            let result = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX) };
            match syscall(result) {
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                result => { result?; break; }
            }
        }
        self.current()?;
        Ok(DirectoryLock { _local: local, file })
    }

    fn regular(&self, filename: &CStr) -> io::Result<Option<File>> {
        match open_at(self.directory.as_raw_fd(), filename, libc::O_RDONLY | libc::O_NONBLOCK) {
            Ok(file) if file.metadata()?.is_file() => Ok(Some(file)),
            Ok(_) => Err(io::Error::other("private state is not a regular file")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e),
        }
    }

    fn rename(&self, from: &CStr, to: &CStr) -> io::Result<()> {
        syscall(unsafe { libc::renameat(self.directory.as_raw_fd(), from.as_ptr(), self.directory.as_raw_fd(), to.as_ptr()) })
    }

    fn remove_name(&self, filename: &CStr) -> io::Result<()> {
        syscall(unsafe { libc::unlinkat(self.directory.as_raw_fd(), filename.as_ptr(), 0) })
    }

    fn recover(&self, filename: &str) -> io::Result<()> {
        let base = name(filename)?;
        let backup = name(&format!("{filename}.bak"))?;
        let pending = name(&format!("{filename}.new"))?;
        // Legacy AtomicFile .bak is the last committed value. Validate every observed backing
        // object before changing any name; unreadable objects must never count as missing.
        let old = self.regular(&backup)?;
        let current = self.regular(&base)?;
        let new = self.regular(&pending)?;
        // A sole .new is not an authoritative absence or committed payload. Keep
        // the evidence for recovery instead of deleting it and inventing defaults.
        if old.is_none()&&current.is_none()&&new.is_some(){
            return Err(io::Error::new(io::ErrorKind::InvalidData,"private state has only an uncommitted new file"));
        }
        if old.is_some() { self.rename(&backup, &base)?; }
        if new.is_some() { self.remove_name(&pending)?; }
        // A prior recovery may have changed names then failed its barrier. The
        // absence of .bak/.new on retry is not proof that change was durable.
        self.sync_directory()
    }

    pub fn read(&self, filename: &str, maximum: usize) -> io::Result<Option<Vec<u8>>> {
        self.read_with(filename,|reader,length|{
            let length=usize::try_from(length).map_err(|_|io::Error::other("state size overflow"))?;
            if length>maximum{return Err(io::Error::new(io::ErrorKind::InvalidData,"oversized private state"))}
            let mut data=Vec::new();
            data.try_reserve_exact(length).map_err(|_|io::Error::other("private state allocation unavailable"))?;
            reader.take(length as u64).read_to_end(&mut data)?;
            if data.len()!=length{return Err(io::Error::new(io::ErrorKind::UnexpectedEof,"private state shortened during read"))}
            Ok(data)
        })
    }

    /// Decode a legacy stream without imposing an unrelated allocation limit.
    /// The decoder sees one descriptor and its observed length under the durable
    /// directory lock. Successful reads require exact EOF and unchanged identity,
    /// size and timestamps at both the descriptor and its current directory name.
    pub fn read_with<T>(&self,filename:&str,decode:impl FnOnce(&mut BufReader<&File>,u64)->io::Result<T>)->io::Result<Option<T>>{
        let _lock = self.acquire()?;
        self.recover(filename)?;
        self.read_locked(filename, |source| match source {
            Some((reader, length)) => decode(reader, length).map(Some),
            None => Ok(None),
        }).map(|(value, _)| value)
    }

    // Caller retains the one directory lock through any subsequent publication.
    fn read_locked<T>(&self, filename: &str,
        decode: impl FnOnce(Option<(&mut BufReader<&File>, u64)>) -> io::Result<T>,
    ) -> io::Result<(T, ReadWitness)> {
        let base=name(filename)?;
        let Some(file)=self.regular(&base)?else{
            self.verify_absence(filename)?;
            let decoded=decode(None);
            let verified=self.verify_absence(filename);
            return finish(decoded, verified).map(|value| (value, ReadWitness::Missing))
        };
        let before=file.metadata()?;
        self.verify_read_descriptor(&base,&file,&before)?;
        let mut reader=BufReader::new(&file);
        let decoded=decode(Some((&mut reader,before.len()))).and_then(|value|{
            let mut trailing=[0u8;1];
            if reader.read(&mut trailing)?!=0{return Err(io::Error::new(io::ErrorKind::InvalidData,"trailing private state bytes"))}
            Ok(value)
        });
        drop(reader);
        let verified=self.verify_read_descriptor(&base,&file,&before);
        let value=finish(decoded, verified)?;
        Ok((value, ReadWitness::Present { file, before }))
    }

    fn verify_absence(&self, filename: &str) -> io::Result<()> {
        // Visible absence after an uncertain removal is not yet durable absence.
        self.sync_directory()?;
        if self.regular(&name(filename)?)?.is_some() ||
            self.regular(&name(&format!("{filename}.bak"))?)?.is_some() ||
            self.regular(&name(&format!("{filename}.new"))?)?.is_some() {
            return Err(io::Error::other("private backing state changed while observing absence"));
        }
        self.current()
    }

    fn verify_witness(&self, filename: &str, witness: &ReadWitness) -> io::Result<()> {
        let base=name(filename)?;
        match witness {
            ReadWitness::Missing => {
                if self.regular(&base)?.is_some() {
                    return Err(io::Error::other("private state appeared before publication"));
                }
            }
            ReadWitness::Present { file, before } => self.verify_read_descriptor(&base, file, before)?,
        }
        // The writer owns .new now, but a newly observed backup is never ours.
        if self.regular(&name(&format!("{filename}.bak"))?)?.is_some() {
            return Err(io::Error::other("private state backup appeared before publication"));
        }
        self.current()
    }

    fn verify_read_descriptor(&self,filename:&CStr,file:&File,before:&Metadata)->io::Result<()>{
        self.current()?;
        let after=file.metadata()?;
        let named=self.regular(filename)?.ok_or_else(||io::Error::other("private state name vanished during read"))?;
        let named=named.metadata()?;
        if !after.is_file()||after.nlink()==0||!same_version(before,&after)||!same_version(&after,&named){
            return Err(io::Error::other("private state descriptor changed during read"));
        }
        self.current()
    }

    pub fn publish(&self, filename: &str, payload: &[u8]) -> Result<FileIdentity, PublicationError> {
        let failure = |stage, started, cause| PublicationError { stage, publication_started: started, cause };
        let _lock = self.acquire().map_err(|e| failure(PublicationStage::Prepare, false, e))?;
        self.recover(filename).map_err(|e| failure(PublicationStage::Prepare, false, e))?;
        self.publish_locked(filename, payload, None)
    }

    /// Compare/decode the current value and publish its replacement under one lock.
    /// A present stream must be consumed to exact EOF; None means proven absence.
    /// The callback must not re-enter this directory's locking operations.
    pub fn publish_checked(&self, filename: &str, payload: &[u8],
        validate: impl FnOnce(Option<(&mut BufReader<&File>, u64)>) -> io::Result<()>,
    ) -> Result<FileIdentity, PublicationError> {
        let failure = |cause| PublicationError { stage: PublicationStage::Prepare, publication_started: false, cause };
        let _lock = self.acquire().map_err(failure)?;
        self.recover(filename).map_err(failure)?;
        let ((), witness)=self.read_locked(filename, validate).map_err(failure)?;
        self.publish_locked(filename, payload, Some(&witness))
    }

    fn publish_locked(&self, filename: &str, payload: &[u8], witness: Option<&ReadWitness>) -> Result<FileIdentity, PublicationError> {
        let failure = |stage, started, cause| PublicationError { stage, publication_started: started, cause };
        let base = name(filename).map_err(|e| failure(PublicationStage::Prepare, false, e))?;
        let pending = name(&format!("{filename}.new")).map_err(|e| failure(PublicationStage::Prepare, false, e))?;
        let mut output = open_at(self.directory.as_raw_fd(), &pending, libc::O_CREAT | libc::O_EXCL | libc::O_WRONLY)
            .map_err(|e| failure(PublicationStage::Prepare, false, e))?;
        let prepared=(|| {
            output.write_all(payload).map_err(|e| (PublicationStage::Write, e))?;
            output.sync_all().map_err(|e| (PublicationStage::SyncPayload, e))?;
            let sealed=output.metadata().map_err(|e| (PublicationStage::Verify, e))?;
            self.verify_read_descriptor(&pending, &output, &sealed).map_err(|e| (PublicationStage::Verify, e))?;
            if let Some(witness)=witness {
                self.verify_witness(filename, witness).map_err(|e| (PublicationStage::Verify, e))?;
            }
            Ok(FileIdentity::from(&sealed))
        })();
        let identity=match prepared {
            Ok(identity) => identity,
            Err((stage, primary)) => {
                let rollback=self.rollback_pending(&pending, &output);
                let cause=finish::<()>(Err(primary), rollback).unwrap_err();
                return Err(failure(stage, false, cause))
            }
        };
        // Once rename is attempted its outcome may be uncertain. Never roll back
        // either name after this fence, including on the final directory barrier.
        self.rename(&pending, &base).map_err(|e| failure(PublicationStage::Rename, true, e))?;
        #[cfg(test)]
        self.test_publication_directory_sync(&base).map_err(|e| failure(PublicationStage::SyncDirectory, true, e))?;
        self.sync_directory().map_err(|e| failure(PublicationStage::SyncDirectory, true, e))?;
        let published = self.regular(&base).map_err(|e| failure(PublicationStage::Verify, true, e))?
            .ok_or_else(|| failure(PublicationStage::Verify, true, io::Error::other("published state missing")))?;
        let current = FileIdentity::from(&published.metadata().map_err(|e| failure(PublicationStage::Verify, true, e))?);
        if current != identity {
            return Err(failure(PublicationStage::Verify, true, io::Error::other("published descriptor identity changed")));
        }
        self.current().map_err(|e|failure(PublicationStage::Verify,true,e))?;
        Ok(identity)
    }

    fn rollback_pending(&self, pending: &CStr, output: &File) -> io::Result<()> {
        let removed=(|| {
            self.current()?;
            let descriptor=output.metadata()?;
            if !descriptor.is_file() { return Err(io::Error::other("rollback descriptor is not a regular file")); }
            if let Some(named)=self.regular(pending)? {
                if FileIdentity::from(&descriptor)!=FileIdentity::from(&named.metadata()?) {
                    return Err(io::Error::other("rollback refused a replaced private new file"));
                }
                self.remove_name(pending)?;
            }
            Ok(())
        })();
        // Attempt the barrier even after unlink failure, retaining both errors.
        let synced=self.sync_directory();
        finish(removed, synced)
    }

    pub fn remove(&self, filename: &str) -> io::Result<bool> {
        let _lock = self.acquire()?;
        self.recover(filename)?;
        let filename = name(filename)?;
        if self.regular(&filename)?.is_none() { self.sync_directory()?;return Ok(false); }
        self.remove_name(&filename)?;
        self.sync_directory()?;
        Ok(true)
    }
}

//! Shared test transport boundaries. Real storage/journals/codecs remain under test.
//! No platform/SQLite implementation is substituted with a second storage policy.
use super::*;
use super::filesystem::{close_file, finish, hash_file, Stamp};
use crate::audio::{AudioFingerprint, PcmFormat, SampleEncoding, WavWriter};
use std::{collections::{BTreeMap, VecDeque}, fs::{self, File, OpenOptions},
    io, path::{Path, PathBuf}, sync::{Arc, Mutex, atomic::{AtomicU64, AtomicUsize, Ordering}}};
use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt};

static NEXT_ROOT: AtomicU64 = AtomicU64::new(1);

pub(super) struct TestRoot { path: PathBuf, directory: File, dev: u64, ino: u64 }
impl TestRoot {
    pub fn new(label: &str) -> io::Result<Self> {
        if !filesystem::basename(label) { return Err(invalid("invalid test root label")); }
        loop {
            let number = NEXT_ROOT.fetch_add(1, Ordering::Relaxed);
            let path = std::env::temp_dir().join(format!("reverb-{label}-{}-{number}", std::process::id()));
            match fs::DirBuilder::new().mode(0o700).create(&path) {
                Ok(()) => {
                    let directory = OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW).open(&path)?;
                    let metadata = directory.metadata()?;
                    return Ok(Self { path, directory, dev: metadata.dev(), ino: metadata.ino() });
                }
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(error) => return Err(error),
            }
        }
    }
    pub fn path(&self) -> &Path { &self.path }
    pub fn directory(&self, name: &str) -> io::Result<PathBuf> {
        if !filesystem::basename(name) { return Err(invalid("invalid test directory name")); }
        let path = self.path.join(name);
        fs::create_dir(&path)?;
        Ok(path)
    }
}
impl Drop for TestRoot {
    fn drop(&mut self) {
        // Tests may replace children, never the private 0700 owner. Do not remove
        // a different directory if a boundary test nevertheless replaces its name.
        let owned = fs::symlink_metadata(&self.path).is_ok_and(|m| m.is_dir() && m.dev() == self.dev && m.ino() == self.ino) &&
            self.directory.metadata().is_ok_and(|m| m.dev() == self.dev && m.ino() == self.ino);
        if owned {
            if let Err(error) = fs::remove_dir_all(&self.path) { eprintln!("test root cleanup {}: {error}", self.path.display()); }
        } else { eprintln!("test root changed; cleanup skipped: {}", self.path.display()); }
    }
}

pub(super) fn mono_i16() -> PcmFormat {
    PcmFormat { sample_rate: 16_000, channels: 1, encoding: SampleEncoding::I16 }
}
pub(super) fn pcm(frames: usize) -> Vec<u8> {
    (0..frames).flat_map(|index| ((index as u16).wrapping_mul(977) as i16).to_le_bytes()).collect()
}
/// Uses the maintained WAV writer, with the only descriptor explicitly closed.
pub(super) fn write_wav(path: &Path, format: PcmFormat, bytes: &[u8]) -> io::Result<()> {
    let frames = u64::try_from(format.frames_in(bytes.len())?).map_err(|_| invalid("test WAV frame count"))?;
    let file = OpenOptions::new().read(true).write(true).create_new(true).open(path)?;
    let written = (|| {
        let mut writer = WavWriter::open(format, frames, || Ok(&file))?;
        writer.write_frames(bytes)?;
        let _ = writer.finish()?;
        Ok(())
    })();
    finish(written, close_file(file))
}
pub(super) fn file_identity(path: &Path) -> io::Result<String> {
    let file = File::open(path)?;
    finish(Stamp::of(&file).map(Stamp::identity), close_file(file))
}
pub(super) fn file_fingerprint(path: &Path) -> io::Result<AudioFingerprint> {
    let file = File::open(path)?;
    let proof = hash_file(&file, &mut || Ok(())).map(|(byte_count, sha256)| AudioFingerprint { byte_count, sha256 });
    finish(proof, close_file(file))
}

/// Scripted SQLite *transport*, not an SQL/CAS implementation. Production
/// SqlCatalog builds/decodes SQL and owns guards. A distinct transaction view
/// rejects accidental root-connection reentry while the transaction is active.
#[derive(Clone, Debug, PartialEq)]
pub(super) enum SqlCall {
    Query { sql: String, args: Vec<SqlValue> },
    Execute { sql: String, args: Vec<SqlValue> },
}
#[derive(Default)]
struct SqlState {
    queries: VecDeque<Vec<Vec<SqlValue>>>, calls: Vec<SqlCall>, committed: Vec<SqlCall>,
    scopes: Vec<bool>, pending: Vec<SqlCall>, active: bool, rollbacks: usize,
}
struct SqlRollback { state: Arc<Mutex<SqlState>>, armed: bool }
impl Drop for SqlRollback {
    fn drop(&mut self) {
        if self.armed {
            if let Ok(mut state) = self.state.lock() {
                state.pending.clear(); state.active = false; state.rollbacks += 1;
            }
        }
    }
}
#[derive(Clone)]
pub(super) struct SqlTranscript { state: Arc<Mutex<SqlState>>, transaction_view: bool }
impl SqlTranscript {
    pub fn new(queries: Vec<Vec<Vec<SqlValue>>>) -> Self {
        Self { state: Arc::new(Mutex::new(SqlState { queries: queries.into(), ..SqlState::default() })), transaction_view: false }
    }
    pub fn calls(&self) -> Vec<SqlCall> { self.state.lock().unwrap().calls.clone() }
    pub fn call_scopes(&self) -> Vec<bool> { self.state.lock().unwrap().scopes.clone() }
    pub fn committed(&self) -> Vec<SqlCall> { self.state.lock().unwrap().committed.clone() }
    pub fn rollbacks(&self) -> usize { self.state.lock().unwrap().rollbacks }
    pub fn remaining_queries(&self) -> usize { self.state.lock().unwrap().queries.len() }
    fn connection(&self, state: &SqlState) -> io::Result<()> {
        if state.active != self.transaction_view {
            return Err(io::Error::other("SQL root/transaction connection mismatch"));
        }
        Ok(())
    }
}
impl CatalogSql for SqlTranscript {
    fn query(&self, sql: &str, args: &[SqlValue], visit: &mut SqlRowVisitor<'_>) -> io::Result<()> {
        let rows = {
            let mut state = self.state.lock().unwrap();
            self.connection(&state)?;
            state.calls.push(SqlCall::Query { sql: sql.into(), args: args.to_vec() });
            state.scopes.push(self.transaction_view);
            state.queries.pop_front().ok_or_else(|| io::Error::other("unscripted SQL query"))?
        };
        for row in rows { visit(&row)?; }
        Ok(())
    }
    fn execute(&self, sql: &str, args: &[SqlValue]) -> io::Result<()> {
        let mut state = self.state.lock().unwrap();
        self.connection(&state)?;
        let call = SqlCall::Execute { sql: sql.into(), args: args.to_vec() };
        state.calls.push(call.clone());
        state.scopes.push(self.transaction_view);
        if self.transaction_view { state.pending.push(call); } else { state.committed.push(call); }
        Ok(())
    }
    fn transaction(&self, body: &mut SqlTransaction<'_>) -> io::Result<()> {
        {
            let mut state = self.state.lock().unwrap();
            if self.transaction_view || state.active { return Err(io::Error::other("nested SQL transaction")); }
            state.active = true;
            state.pending.clear();
        }
        let mut rollback = SqlRollback { state: self.state.clone(), armed: true };
        let tx = Self { state: self.state.clone(), transaction_view: true };
        body(&tx)?;
        let mut state = self.state.lock().unwrap();
        let pending = std::mem::take(&mut state.pending);
        state.active = false;
        state.committed.extend(pending);
        rollback.armed = false;
        Ok(())
    }
}

#[derive(Default)]
struct CatalogState { rows: BTreeMap<String, Recording>, generation: u64 }
type GuardHook = Box<dyn FnOnce() -> io::Result<()> + Send>;
/// Library's database boundary: atomic pending rows, a real caller guard, and
/// deterministic commit failure. SqlCatalog SQL semantics use SqlTranscript.
#[derive(Default)]
pub(super) struct MemoryCatalog {
    state: Mutex<CatalogState>, fail_applies: AtomicUsize, calls: AtomicUsize,
    commits: AtomicUsize, next_guard: Mutex<Option<GuardHook>>,
}
impl MemoryCatalog {
    pub fn put(&self, row: Recording) {
        let mut state = self.state.lock().unwrap();
        state.rows.insert(row.key.id.clone(), row); state.generation += 1;
    }
    pub fn rows(&self) -> Vec<Recording> { self.state.lock().unwrap().rows.values().cloned().collect() }
    pub fn fail_next_applies(&self, count: usize) { self.fail_applies.store(count, Ordering::SeqCst); }
    pub fn apply_calls(&self) -> usize { self.calls.load(Ordering::SeqCst) }
    pub fn committed_applies(&self) -> usize { self.commits.load(Ordering::SeqCst) }
    pub fn on_next_guard(&self, hook: impl FnOnce() -> io::Result<()> + Send + 'static) {
        let mut next = self.next_guard.lock().unwrap();
        assert!(next.is_none(), "test catalog guard already armed");
        *next = Some(Box::new(hook));
    }
    fn selected(a: &Recording, b: &Recording) -> bool {
        a.key == b.key && a.identity == b.identity && a.size_bytes == b.size_bytes &&
            a.duration_ms == b.duration_ms && a.missing_since_ms.is_none() && b.missing_since_ms.is_none()
    }
}
impl CatalogBackend for MemoryCatalog {
    fn list(&self, waveforms: bool) -> io::Result<Vec<Recording>> {
        let mut rows = self.rows();
        if !waveforms { for row in &mut rows { row.waveform_data.clear(); row.waveform_revision.clear(); } }
        Ok(rows)
    }
    fn find(&self, id: &str, waveforms: bool) -> io::Result<Option<Recording>> {
        Ok(self.list(waveforms)?.into_iter().find(|row| row.key.id == id))
    }
    fn apply(&self, upserts: &[Recording], deletes: &[String], guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        self.calls.fetch_add(1, Ordering::SeqCst);
        let (generation, mut rows) = { let state = self.state.lock().unwrap(); (state.generation, state.rows.clone()) };
        for id in deletes { rows.remove(id); }
        for row in upserts { rows.insert(row.key.id.clone(), row.clone()); }
        let hook = self.next_guard.lock().unwrap().take();
        if let Some(hook) = hook { hook()?; }
        guard()?;
        if self.fail_applies.fetch_update(Ordering::SeqCst, Ordering::SeqCst, |n| n.checked_sub(1)).is_ok() {
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, "injected catalog commit failure"));
        }
        let mut state = self.state.lock().unwrap();
        if state.generation != generation { return Err(io::Error::other("catalog changed during commit guard")); }
        state.rows = rows; state.generation += 1;
        self.commits.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }
    fn retire_selected(&self, key: &AssetKey, identity: &str, size: u64) -> io::Result<bool> {
        let mut state = self.state.lock().unwrap();
        if identity.trim().is_empty() || !state.rows.get(&key.id).is_some_and(|row|
            row.key == *key && row.identity == identity && row.size_bytes == size) { return Ok(false); }
        state.rows.remove(&key.id); state.generation += 1; Ok(true)
    }
    fn update_waveform(&self, selected: &Recording, data: &str, revision: &str,
        guard: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool>
    {
        let generation = {
            let state = self.state.lock().unwrap();
            if selected.identity.trim().is_empty() || !state.rows.get(&selected.key.id)
                .is_some_and(|row| Self::selected(row, selected)) { return Ok(false); }
            state.generation
        };
        guard()?;
        let mut state = self.state.lock().unwrap();
        if state.generation != generation { return Err(io::Error::other("catalog changed during cache guard")); }
        let row = state.rows.get_mut(&selected.key.id).ok_or_else(|| io::Error::other("cache row disappeared"))?;
        row.waveform_data = data.into(); row.waveform_revision = revision.into(); state.generation += 1;
        Ok(true)
    }
}

#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub(super) struct ProviderCounts {
    pub creates: usize, pub open_read: usize, pub open_write: usize, pub renames: usize,
    pub deletes: usize, pub terminals: usize,
    /// Sum of final lengths of completed write handles, not a syscall counter.
    pub written_bytes: u64,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum DeleteMode { Remove, Keep, Consent }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(super) enum RenameMode { Apply, SubmittedUnchanged }
#[derive(Clone)]
struct TestAsset { key: AssetKey, row: ProviderRow, path: PathBuf }
type TerminalHook = Box<dyn FnOnce(&TestProvider, &AssetKey, ProviderOpen) -> io::Result<()> + Send>;
const DOCUMENT_ROOT: &str = "content://test.reverb/tree/root";
struct ProviderState {
    assets: BTreeMap<String, TestAsset>, next: u64, counts: ProviderCounts,
    delete_modes: BTreeMap<String, DeleteMode>, rename_mode: RenameMode,
    terminals: VecDeque<(String, TerminalHook)>, open_failures: BTreeMap<String, io::ErrorKind>,
}
/// Coherent typed provider transport backed by real regular files. It does not
/// generate identities, receipts, fingerprints, or publication decisions.
#[derive(Clone)]
pub(super) struct TestProvider { root: PathBuf, state: Arc<Mutex<ProviderState>> }
impl TestProvider {
    fn new(root: PathBuf) -> Self {
        Self { root, state: Arc::new(Mutex::new(ProviderState { assets: BTreeMap::new(), next: 1,
            counts: ProviderCounts::default(), delete_modes: BTreeMap::new(), rename_mode: RenameMode::Apply,
            terminals: VecDeque::new(), open_failures: BTreeMap::new() })) }
    }
    pub fn counts(&self) -> ProviderCounts { self.state.lock().unwrap().counts }
    pub fn keys(&self) -> Vec<AssetKey> { self.state.lock().unwrap().assets.values().map(|a| a.key.clone()).collect() }
    fn asset(&self, key: &AssetKey) -> io::Result<TestAsset> {
        self.state.lock().unwrap().assets.get(&key.id).filter(|asset| asset.key == *key).cloned()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "test provider object missing"))
    }
    pub fn row(&self, key: &AssetKey) -> io::Result<ProviderRow> { Ok(self.asset(key)?.row) }
    pub fn update_row(&self, key: &AssetKey, edit: impl FnOnce(&mut ProviderRow)) -> io::Result<()> {
        let mut state = self.state.lock().unwrap();
        let asset = state.assets.get_mut(&key.id).filter(|asset| asset.key == *key)
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "test provider row missing"))?;
        edit(&mut asset.row); Ok(())
    }
    pub fn bytes(&self, key: &AssetKey) -> io::Result<Vec<u8>> { fs::read(self.asset(key)?.path) }
    pub fn native_identity(&self, key: &AssetKey) -> io::Result<String> {
        let asset = self.asset(key)?;
        let file = File::open(&asset.path)?;
        let identity = Stamp::of(&file).and_then(|stamp|
            media::row_identity(key, &asset.row, Some(stamp), Some("documentfd:"), true));
        finish(identity, close_file(file))
    }
    pub fn fail_next_terminal(&self, key: &AssetKey, kind: io::ErrorKind) {
        self.on_next_terminal(key, move |_, _, _| Err(io::Error::new(kind, "injected reliable terminal failure")));
    }
    pub fn rename_on_next_terminal(&self, key: &AssetKey, name: &str) {
        let name = name.to_owned();
        self.on_next_terminal(key, move |provider, key, _| provider.update_row(key, |row| row.display_name = name));
    }
    pub fn on_next_terminal(&self, key: &AssetKey,
        hook: impl FnOnce(&TestProvider, &AssetKey, ProviderOpen) -> io::Result<()> + Send + 'static)
    { self.state.lock().unwrap().terminals.push_back((key.id.clone(), Box::new(hook))); }
    pub fn set_open_failure(&self, key: &AssetKey, error: Option<io::ErrorKind>) {
        let mut state = self.state.lock().unwrap();
        if let Some(error) = error { state.open_failures.insert(key.id.clone(), error); }
        else { state.open_failures.remove(&key.id); }
    }
    pub fn set_delete_mode(&self, key: &AssetKey, mode: DeleteMode) {
        self.state.lock().unwrap().delete_modes.insert(key.id.clone(), mode);
    }
    pub fn set_rename_mode(&self, mode: RenameMode) { self.state.lock().unwrap().rename_mode = mode; }
    fn insert(&self, storage: StorageType, directory: &str, name: &str, mime: &str,
        native: bool, pending: bool, wav: bool) -> io::Result<AssetKey>
    {
        let number = { let mut state = self.state.lock().unwrap(); let n = state.next; state.next += 1; n };
        let (id, document_id) = match storage {
            StorageType::Document => (format!("{directory}/document/asset-{number}"), Some(format!("asset-{number}"))),
            StorageType::MediaStore => (format!("content://media/external/audio/media/{number}"), None),
            StorageType::File => return Err(invalid("FILE is not a test provider object")),
        };
        let key = storage_key(storage, id)?;
        if key.directory_id != directory { return Err(invalid("test provider directory mismatch")); }
        let path = self.root.join(number.to_string());
        if wav { write_wav(&path, mono_i16(), &pcm(64))?; }
        else { close_file(OpenOptions::new().read(true).write(true).create_new(true).open(&path)?)?; }
        let size = fs::metadata(&path)?.len();
        let row = ProviderRow { id: key.id.clone(), display_name: name.into(), mime_type: mime.into(), document_id,
            size: (!native).then_some(size), modified: (!native).then_some(1_700_000_000),
            generation_modified: (storage == StorageType::MediaStore).then_some(17),
            relative_path: (storage == StorageType::MediaStore).then(|| MEDIASTORE_RELATIVE_PATH.into()),
            pending: (storage == StorageType::MediaStore).then_some(pending) };
        self.state.lock().unwrap().assets.insert(key.id.clone(), TestAsset { key: key.clone(), row, path });
        Ok(key)
    }
    fn terminal(&self, key: &AssetKey, mode: ProviderOpen, original: File) -> io::Result<()> {
        // Account for the consumed reliable channel even if its URI/name was
        // removed. The held original fd, never the path, owns final byte length.
        let hook = {
            let mut state = self.state.lock().unwrap();
            state.counts.terminals += 1;
            let index = state.terminals.iter().position(|(id, _)| id == &key.id);
            index.and_then(|i| state.terminals.remove(i)).map(|(_, hook)| hook)
        };
        let measured = (|| {
            if mode == ProviderOpen::ReadWrite {
                let metadata = original.metadata()?;
                let mut state = self.state.lock().unwrap();
                state.counts.written_bytes += metadata.len();
                if let Some(asset) = state.assets.get_mut(&key.id).filter(|asset| asset.key == *key) {
                    // A replaced/missing name is not a reliable-close error and
                    // must not update the replacement row from the old writer.
                    if fs::metadata(&asset.path).is_ok_and(|current|
                        current.dev() == metadata.dev() && current.ino() == metadata.ino()) && asset.row.size.is_some()
                    { asset.row.size = Some(metadata.len()); }
                }
            }
            Ok(())
        })();
        let closed = finish(measured, close_file(original));
        // Always run a consumed terminal hook outside the provider mutex.
        finish(closed, hook.map_or(Ok(()), |hook| hook(self, key, mode)))
    }
}
impl ProviderBackend for TestProvider {
    fn media_store_generation_supported(&self) -> bool { true }
    fn observe(&self, key: &AssetKey) -> io::Result<Observation<ProviderRow>> {
        let state = self.state.lock().unwrap();
        Ok(match state.assets.get(&key.id).filter(|asset| asset.key == *key) {
            Some(asset) => Observation::Present(asset.row.clone()), None => Observation::Missing,
        })
    }
    fn list(&self, storage: StorageType, directory: &str) -> io::Result<Vec<ProviderRow>> {
        if !matches!((storage, directory), (StorageType::Document, DOCUMENT_ROOT) |
            (StorageType::MediaStore, MEDIASTORE_DIRECTORY_ID)) { return Err(invalid("unknown test provider directory")); }
        Ok(self.state.lock().unwrap().assets.values().filter(|a| a.key.storage == storage && a.key.directory_id == directory)
            .map(|a| a.row.clone()).collect())
    }
    fn list_with_confirmed_root(&self, directory: &str) -> io::Result<Vec<ProviderRow>> {
        if directory != DOCUMENT_ROOT {
            return Err(invalid("unknown test provider root"));
        }
        self.list(StorageType::Document, directory)
    }
    fn open(&self, key: &AssetKey, mode: ProviderOpen) -> io::Result<ProviderFile> {
        if let Some(kind) = self.state.lock().unwrap().open_failures.get(&key.id).copied() {
            return Err(io::Error::new(kind, "injected provider open failure"));
        }
        let file = OpenOptions::new().read(true).write(mode == ProviderOpen::ReadWrite).open(self.asset(key)?.path)?;
        let original = match file.try_clone() {
            Ok(original) => original,
            Err(error) => return finish(Err(error), close_file(file)),
        };
        {
            let mut state = self.state.lock().unwrap();
            match mode { ProviderOpen::Read => state.counts.open_read += 1, ProviderOpen::ReadWrite => state.counts.open_write += 1 }
        }
        let provider = self.clone(); let key = key.clone();
        Ok(ProviderFile::new(file, move || provider.terminal(&key, mode, original)))
    }
    fn create(&self, storage: StorageType, directory: &str, name: &str, mime: &str) -> io::Result<String> {
        let key = self.insert(storage, directory, name, mime, false, true, false)?;
        self.state.lock().unwrap().counts.creates += 1;
        Ok(key.id)
    }
    fn rename(&self, key: &AssetKey, expected: &ProviderRow, name: &str, publish: bool) -> io::Result<ProviderRename> {
        let mut state = self.state.lock().unwrap();
        if !state.assets.get(&key.id).is_some_and(|a| a.key == *key && a.row == *expected) {
            return Ok(ProviderRename::Rejected(io::Error::other("provider rename pre-row changed")));
        }
        state.counts.renames += 1;
        if state.rename_mode == RenameMode::Apply {
            let asset = state.assets.get_mut(&key.id).unwrap();
            asset.row.display_name = name.into();
            if publish && key.storage == StorageType::MediaStore { asset.row.pending = Some(false); }
        }
        Ok(ProviderRename::Submitted(key.id.clone()))
    }
    fn delete(&self, key: &AssetKey, expected: &ProviderRow) -> io::Result<ProviderDelete> {
        let mut state = self.state.lock().unwrap();
        if !state.assets.get(&key.id).is_some_and(|a| a.key == *key && a.row == *expected) {
            return Ok(ProviderDelete::Rejected(io::Error::other("provider delete pre-row changed")));
        }
        state.counts.deletes += 1;
        match state.delete_modes.get(&key.id).copied().unwrap_or(DeleteMode::Remove) {
            DeleteMode::Remove => {
                fs::remove_file(&state.assets.get(&key.id).unwrap().path)?;
                state.assets.remove(&key.id); Ok(ProviderDelete::Submitted)
            }
            DeleteMode::Keep => Ok(ProviderDelete::Submitted),
            DeleteMode::Consent => Ok(ProviderDelete::ConsentRequired(ProviderConsent::marker())),
        }
    }
}

pub(super) struct Harness {
    pub library: Arc<Library>, pub catalog: Arc<MemoryCatalog>, pub provider: TestProvider,
    pub source: Destination, pub target: Destination, pub document: Destination, pub media_store: Destination,
    pub no_backup: PathBuf, pub reports: Arc<AtomicUsize>,
    // Declared last so all process objects release before the temporary owner.
    pub root: TestRoot,
}
impl Harness {
    pub fn new(label: &str) -> io::Result<Self> {
        let root = TestRoot::new(label)?;
        let no_backup = root.directory("no_backup")?;
        let source_dir = root.directory("source")?;
        let target_dir = root.directory("target")?;
        let provider = TestProvider::new(root.directory("provider")?);
        let catalog = Arc::new(MemoryCatalog::default());
        let library = Arc::new(Library::open(&no_backup, vec![source_dir.clone(), target_dir.clone()],
            Arc::new(provider.clone()), catalog.clone())?);
        let reports = Arc::new(AtomicUsize::new(0)); let recorded = reports.clone();
        library.set_catalog_error_reporter(move |_| { recorded.fetch_add(1, Ordering::SeqCst); Ok(()) })?;
        Ok(Self { library, catalog, provider, source: Destination::file(&source_dir)?, target: Destination::file(&target_dir)?,
            document: Destination::document(DOCUMENT_ROOT)?, media_store: Destination::media_store(),
            no_backup, reports, root })
    }
    fn select(&self, key: &AssetKey, scope: &Destination) -> io::Result<Recording> {
        self.library.refresh_configured(scope, &[], &mut || Ok(()))?.recordings.into_iter()
            .find(|row| row.key == *key).ok_or_else(|| io::Error::other("fixture was not discovered by Library"))
    }
    pub fn add_file(&self, name: &str) -> io::Result<Recording> {
        if !filesystem::basename(name) { return Err(invalid("invalid test file name")); }
        let path = Path::new(&self.source.directory_id).join(name);
        write_wav(&path, mono_i16(), &pcm(64))?;
        self.select(&storage_key(StorageType::File, chunks::path_string(&path)?)?, &self.source)
    }
    pub fn add_document(&self, name: &str, native: bool) -> io::Result<Recording> {
        let key = self.provider.insert(StorageType::Document, &self.document.directory_id, name, "audio/wav", native, false, true)?;
        self.select_provider(&key)
    }
    pub fn add_media_store(&self, name: &str) -> io::Result<Recording> {
        let key = self.provider.insert(StorageType::MediaStore, &self.media_store.directory_id, name, "audio/wav", false, false, true)?;
        self.select_provider(&key)
    }
    pub fn select_provider(&self, key: &AssetKey) -> io::Result<Recording> {
        self.select(key, &Destination { storage: key.storage, directory_id: key.directory_id.clone() })
    }
}

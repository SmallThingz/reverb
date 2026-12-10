use super::{busy, changed, invalid, CatalogBackend, ExportFormat, MediaLayout, Observation, OutputJournal,
    ProviderBackend, ProviderDelete, Recording, StorageType, AssetKey, JournalKind};
use super::filesystem::{absolute, basename, copy_blocked, digest, hex, stat_identity, unsupported_move, Dir};
use super::journal::*;
use super::media::*;
use super::wire::{b64, unb64, uuid, MAX_SIGNED};
use crate::audio::{self, FlacReader, FlacWriter, WavWriter, PcmFormat, SampleEncoding};
use std::{collections::{BTreeSet, HashMap, HashSet, VecDeque}, fs::File, io::{self, Seek, SeekFrom},
    path::{Path, PathBuf}, sync::{Arc, Mutex, OnceLock}};

#[path = "library_refresh.rs"] mod reconcile;
#[path = "library_rename.rs"] mod rename;
#[path = "library_transform.rs"] mod transform;
#[path = "library_move.rs"] mod moving;
#[path = "library_recovery.rs"] mod recovery;
pub use reconcile::{RefreshSnapshot, SelectionObservation};
pub use rename::{RenameProof, RenameReceipt, RenameUncertain};

const STAGING_PREFIX: &str = "reverb-partial-";
const MAX_NAME: usize = 255;

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct Destination { pub storage: StorageType, pub directory_id: String }
impl Destination {
    pub fn file(path: &Path) -> io::Result<Self> {
        Ok(Self { storage: StorageType::File, directory_id: super::chunks::path_string(path)? })
    }
    pub fn document(tree_uri: &str) -> io::Result<Self> {
        Ok(Self { storage: StorageType::Document, directory_id: canonical_document_tree_id(tree_uri)? })
    }
    pub fn media_store() -> Self { Self { storage: StorageType::MediaStore, directory_id: MEDIASTORE_DIRECTORY_ID.into() } }
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum DeleteOutcome { Deleted, Preserved, Deferred, ConsentRequired }
/// Exact selected bytes and coherent destructive provider row; fields are not caller-forgeable.
#[derive(Clone, Debug)]
pub struct DeleteProof { selected: Recording, proof: Proof, row: Option<ProviderRow> }
impl DeleteProof {
    pub fn key(&self) -> &AssetKey { &self.selected.key }
    pub fn recording(&self) -> &Recording { &self.selected }
}
pub enum DeleteReceipt {
    Terminal(DeleteOutcome),
    Deleted { cleanup_error: Option<io::Error> },
    NeedsConsent { proof: DeleteProof, consent: ProviderConsent },
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Registration { Cataloged, VerifiedOutputOnly }
/// Internal, single-use handoff of the exact catalog-bound copy authority.
pub(super) struct RegistrationReceipt {
    status: Registration, key: AssetKey, identity: String, size: u64,
    copy: Option<(String, CopyReceipt)>,
}
impl RegistrationReceipt { pub(super) fn cataloged(&self) -> bool { self.status == Registration::Cataloged } }
type CatalogErrorReporter = dyn Fn(&io::Error) -> io::Result<()> + Send + Sync;
struct VerifiedRevision { key: AssetKey, proof: Proof, stamp: super::filesystem::Stamp }
const VERIFIED_REVISION_LIMIT: usize = 128;

pub struct Library {
    pub(super) media: Arc<Media>,
    pub(super) journal: OutputJournal,
    catalog: Arc<dyn CatalogBackend>,
    mutations: Arc<Mutex<HashSet<String>>>,
    namespace: Mutex<()>,
    catalog_error_reporter: OnceLock<Arc<CatalogErrorReporter>>,
    verified_revisions: Mutex<VecDeque<VerifiedRevision>>,
}
/// An accepted mutation owns its immutable selection until its process terminal.
pub struct Mutation { permit: MutationPermit, selected: Recording }
impl Mutation { pub fn selected(&self) -> &Recording { &self.selected } }
/// Cold service admission reserves only the immutable selector; catalog IO is deferred.
pub struct SelectorMutation { permit: MutationPermit, identity: String }
pub(super) struct MutationPermit { registry: Arc<Mutex<HashSet<String>>>, id: String, token: Arc<()> }
impl Drop for MutationPermit {
    fn drop(&mut self) { if let Ok(mut set) = self.registry.lock() { set.remove(&self.id); } }
}
/// A decoder retains this original bound read until terminal close on the IO lane.
pub struct RecordingRead { library: Arc<Library>, selected: Recording, source: AssetRead }
impl RecordingRead {
    pub fn file(&self) -> &File { &self.source.file }
    pub fn check_current(&self) -> io::Result<()> {
        self.library.require_exported_visibility(&self.selected.key)?;
        self.source.bound()?;
        if self.source.file.metadata()?.len() != self.selected.size_bytes {
            return Err(changed("selected recording geometry changed"));
        }
        self.library.require_exported_visibility(&self.selected.key)
    }
    pub fn close(self) -> io::Result<()> { self.source.close() }
    pub fn finish(self) -> io::Result<()> {
        let checked = self.check_current();
        settle(checked, self.source.finish())
    }
}
fn settle<T>(result: io::Result<T>, terminal: io::Result<()>) -> io::Result<T> {
    super::filesystem::finish(result, terminal)
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct Target {
    pub key: AssetKey, pub final_name: String, pub mime: String, pub started: u64,
    pub staging: bool, pub staging_name: String, pub staging_identity: String, pub published_identity: String,
}
pub(super) enum EncoderFile<'a> {
    Wav(WavWriter<&'a File>),
    Flac(FlacWriter<&'a File>),
}
impl<'a> EncoderFile<'a> {
    pub fn new(output: &'a OutputFile, format: ExportFormat, pcm: PcmFormat, level: u8, frames: u64) -> io::Result<Self> {
        let create = || Ok(output.file());
        match format {
            ExportFormat::Wav => Ok(Self::Wav(WavWriter::open(pcm, frames, create)?)),
            ExportFormat::Flac => Ok(Self::Flac(FlacWriter::open(pcm, level, create)?)),
        }
    }
    pub fn write(&mut self, bytes: &[u8]) -> io::Result<()> { self.write_checked(bytes, &mut || Ok(())) }
    pub fn write_checked(&mut self, bytes: &[u8], check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        check()?;
        match self { Self::Wav(w) => w.write_frames(bytes), Self::Flac(w) => w.write_frames_checked(bytes, check) }
    }
    pub fn finish(self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Encoded> {
        match self {
            Self::Wav(w) => {
                let (_, proof) = w.finish()?;
                if proof.layout.frame_count() == 0 { return Err(invalid("output contains no PCM")); }
                Ok(Encoded::Wav(proof))
            }
            Self::Flac(w) => {
                let (_, proof) = w.finish_checked(check)?;
                if proof.info.frame_count == 0 { return Err(invalid("output contains no PCM")); }
                Ok(Encoded::Flac(proof))
            }
        }
    }
}
pub(super) enum Encoded { Wav(audio::wav::WavProof), Flac(audio::flac::FlacProof) }
impl Encoded {
    pub fn layout(&self) -> MediaLayout {
        match self {
            Self::Wav(p) => MediaLayout { container: ExportFormat::Wav, format: p.layout.format, frames: p.layout.frame_count() },
            Self::Flac(p) => MediaLayout { container: ExportFormat::Flac, format: p.info.format, frames: p.info.frame_count },
        }
    }
    fn verify(&self, file: &mut File, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<audio::AudioFingerprint> {
        match self { Self::Wav(p) => p.verify(file, check), Self::Flac(p) => p.verify(file, check) }
    }
}
pub(super) fn frame_limit(format: ExportFormat, pcm: PcmFormat, level: u8) -> io::Result<u64> {
    match format {
        ExportFormat::Wav => audio::wav::max_frames(pcm),
        ExportFormat::Flac => { audio::flac::validate_format(pcm)?;
            if level > 8 { return Err(invalid("FLAC compression must be 0..8")); }
            Ok(audio::flac::MAX_SAMPLE_FRAMES)
        }
    }
}
impl Library {
    pub fn open(no_backup: &Path, managed_files: Vec<PathBuf>, provider: Arc<dyn ProviderBackend>,
        catalog: Arc<dyn CatalogBackend>) -> io::Result<Self>
    {
        if managed_files.iter().any(|p| !absolute(p)) { return Err(invalid("invalid managed recording roots")); }
        Ok(Self { media: Arc::new(Media { roots: managed_files, provider, scratch: Dir::open(no_backup)?.sub("recording-scratch", true)? }),
            journal: OutputJournal::open(no_backup)?, catalog, mutations: Arc::new(Mutex::new(HashSet::new())), namespace: Mutex::new(()),
            catalog_error_reporter: OnceLock::new(), verified_revisions: Mutex::new(VecDeque::new()) })
    }
    pub fn journal(&self) -> &OutputJournal { &self.journal }
    /// Install once before exposing the library. Called on IO outside journal and
    /// catalog locks for verified-output-only metadata failures; never silently lost.
    pub fn set_catalog_error_reporter(&self, reporter: impl Fn(&io::Error) -> io::Result<()> + Send + Sync + 'static) -> io::Result<()> {
        self.catalog_error_reporter.set(Arc::new(reporter)).map_err(|_| changed("catalog error reporter already installed"))
    }
    fn begin(&self, id: &str) -> io::Result<MutationPermit> {
        if id.trim().is_empty() { return Err(invalid("empty mutation selector")); }
        let mut set = self.mutations.lock().map_err(|_| changed("recording mutation registry poisoned"))?;
        if !set.insert(id.to_owned()) { return Err(busy("recording already has an accepted mutation")); }
        Ok(MutationPermit { registry: self.mutations.clone(), id: id.to_owned(), token: Arc::new(()) })
    }
    fn owns(&self, permit: &MutationPermit) -> io::Result<()> {
        if !Arc::ptr_eq(&permit.registry, &self.mutations) || !self.mutations.lock()
            .map_err(|_| changed("recording mutation registry poisoned"))?.contains(&permit.id)
        { return Err(changed("mutation belongs to another library or has retired")); }
        Ok(())
    }
    pub fn is_mutating(&self, id: &str) -> bool {
        self.mutations.lock().map_or(true, |set| set.contains(id))
    }
    pub fn reserve_mutation(&self, selected: &Recording) -> io::Result<Mutation> {
        if selected.identity.trim().is_empty() || selected.missing_since_ms.is_some() ||
            !valid_key(&selected.key, &self.media.roots) || hidden(&selected.display_name)
        { return Err(changed("mutation requires a published exact selected recording")); }
        let permit = self.begin(&selected.key.id)?;
        Ok(Mutation { permit, selected: selected.clone() })
    }
    pub fn reserve_selector(&self, id: &str, identity: &str) -> io::Result<SelectorMutation> {
        if identity.trim().is_empty() { return Err(changed("mutation selector has no identity")); }
        Ok(SelectorMutation { permit: self.begin(id)?, identity: identity.to_owned() })
    }
    pub(super) fn reserve_output(&self, key: &AssetKey) -> io::Result<MutationPermit> {
        if !valid_key(key, &self.media.roots) { return Err(invalid("unmanaged output selector")); }
        self.begin(&key.id)
    }
    /// Read-only delegation gate, not an expansion of mutable managed roots.
    pub fn require_exported_visibility(&self, key: &AssetKey) -> io::Result<()> {
        if storage_key(key.storage, key.id.clone())? != *key || self.suppressed()?.contains(&key.id) {
            return Err(changed("recording is suppressed or outside its declared scope"));
        }
        if key.storage == StorageType::File && Path::new(&key.id).file_name().and_then(|n| n.to_str()).is_none_or(hidden) {
            return Err(changed("hidden recording may not be delegated"));
        }
        Ok(())
    }
    pub fn verify_exported_metadata(&self, key: &AssetKey, expected_identity: &str) -> io::Result<()> {
        if expected_identity.trim().is_empty() { return Err(changed("verified metadata requires selected identity")); }
        self.require_exported_visibility(key)?;
        self.media.verify_metadata(key, expected_identity)?;
        self.require_exported_visibility(key)
    }
    fn selected_read(&self, key: &AssetKey, expected_identity: &str) -> io::Result<AssetRead> {
        if expected_identity.trim().is_empty() { return Err(changed("verified read requires selected identity")); }
        self.require_exported_visibility(key)?;
        let source = self.media.read(key, Some(expected_identity), false)?;
        let admission = (|| {
            if hidden(source.name()) || (key.storage == StorageType::MediaStore && source.pending() != Some(false)) {
                return Err(changed("staging may not be delegated"));
            }
            self.require_exported_visibility(key)
        })();
        if let Err(error) = admission { return settle(Err(error), source.finish()); }
        Ok(source)
    }
    pub fn open_verified_read(&self, key: &AssetKey, expected_identity: &str) -> io::Result<VerifiedDescriptor> {
        let source = self.selected_read(key, expected_identity)?;
        if let Err(error) = source.bound().and_then(|()| self.require_exported_visibility(key)) {
            return source.finish_result(Err(error));
        }
        source.into_descriptor()
    }
    pub fn verify_read_selection(&self, key: &AssetKey, expected_identity: &str) -> io::Result<()> {
        self.with_verified_read(key, expected_identity, |_| Ok(()))
    }
    pub fn with_verified_read<T>(&self, key: &AssetKey, expected_identity: &str,
        inspect: impl FnOnce(&File) -> io::Result<T>) -> io::Result<T>
    {
        let source = self.selected_read(key, expected_identity)?;
        let result = inspect(&source.file).and_then(|value| { self.require_exported_visibility(key)?; Ok(value) });
        settle(result, source.finish())
    }
    pub fn open_recording_read(self: &Arc<Self>, selected: &Recording) -> io::Result<RecordingRead> {
        self.open_recording_read_checked(selected, &mut || Ok(()))
    }
    pub fn open_recording_read_checked(self: &Arc<Self>, selected: &Recording,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<RecordingRead>
    {
        if selected.missing_since_ms.is_some() { return Err(changed("selected recording is missing")); }
        let mut source = self.selected_read(&selected.key, &selected.identity)?;
        let admitted = (|| {
            source.ensure_seekable_checked(check)?;
            source.bound()?;
            if source.file.metadata()?.len() != selected.size_bytes { return Err(changed("selected recording size changed")); }
            self.require_exported_visibility(&selected.key)
        })();
        if let Err(error) = admitted { return settle(Err(error), source.finish()); }
        Ok(RecordingRead { library: self.clone(), selected: selected.clone(), source })
    }
    pub fn with_verified_recording_file<T>(&self, recording: &Recording,
        check: &mut dyn FnMut() -> io::Result<()>,
        read: impl FnOnce(&mut File, &mut dyn FnMut() -> io::Result<()>) -> io::Result<T>) -> io::Result<T>
    {
        if recording.missing_since_ms.is_some() { return Err(changed("selected recording is missing")); }
        let mut source = self.selected_read(&recording.key, &recording.identity)?;
        let result = (|| {
            source.ensure_seekable_checked(check)?;
            source.bound()?;
            if source.file.metadata()?.len() != recording.size_bytes { return Err(changed("selected recording size changed")); }
            self.require_exported_visibility(&recording.key)?;
            let value = read(&mut source.file, check)?;
            self.require_exported_visibility(&recording.key)?;
            Ok(value)
        })();
        settle(result, source.finish())
    }
    pub fn with_recording_file<T>(&self, recording: &Recording, seekable: bool,
        read: impl FnOnce(&mut File) -> io::Result<T>) -> io::Result<T>
    {
        if seekable { return self.with_verified_recording_file(recording, &mut || Ok(()), |file, _| read(file)); }
        if recording.missing_since_ms.is_some() { return Err(changed("selected recording is missing")); }
        let mut source = self.selected_read(&recording.key, &recording.identity)?;
        let result = read(&mut source.file).and_then(|v| { self.require_exported_visibility(&recording.key)?; Ok(v) });
        settle(result, source.finish())
    }
    pub fn inspect_recording(&self, recording: &Recording) -> io::Result<MediaLayout> {
        self.with_recording_file(recording, true, |file| inspect(file, &mut || Ok(())))
    }
    pub fn list_known(&self, include_waveforms: bool) -> io::Result<Vec<Recording>> {
        let suppressed = self.suppressed()?;
        let mut rows = self.catalog.list(include_waveforms)?;
        rows.retain(|row| row.missing_since_ms.is_none() && !suppressed.contains(&row.key.id) && !hidden(&row.display_name));
        Ok(rows)
    }
    fn suppressed(&self) -> io::Result<HashSet<String>> {
        let mut ids = HashSet::new();
        for kind in [JournalKind::Deletion, JournalKind::OutputCleanup, JournalKind::FileCopy] {
            for raw in self.journal.entries(kind)? {
                if kind == JournalKind::FileCopy && CopyReceipt::decode(&raw).is_ok_and(|r| r.phase == CopyPhase::Cataloged) {
                    continue;
                }
                if let Some(id) = suppressed_id(kind, &raw) { ids.insert(id); }
            }
        }
        for raw in self.journal.entries(JournalKind::VerifiedStaging)? {
            if let Some(id) = moving::move_receipt_suppressed_id(&raw) { ids.insert(id); }
        }
        Ok(ids)
    }
    fn validate_destination(&self, dest: &Destination) -> io::Result<()> {
        match dest.storage {
            StorageType::File => {
                let path = Path::new(&dest.directory_id);
                if !self.media.roots.iter().any(|root| root == path) || !absolute(path) { return Err(invalid("unmanaged FILE destination")); }
                Dir::open(path)?;
            }
            StorageType::Document if canonical_document_tree_id(&dest.directory_id).as_deref().ok() == Some(dest.directory_id.as_str()) => {},
            StorageType::MediaStore if dest.directory_id == MEDIASTORE_DIRECTORY_ID => {},
            _ => return Err(invalid("invalid recording destination")),
        }
        Ok(())
    }
    pub(super) fn stage_name(&self, name: &str, token: &str) -> io::Result<String> {
        if !supported(name) || hidden(name) || name.len() > MAX_NAME { return Err(invalid("invalid final recording name")); }
        // COPY staging is never published without a verified digest receipt.
        let ext = name.rsplit_once('.').unwrap().1.to_ascii_lowercase();
        let session = uuid()?;
        let prefix = format!("{STAGING_PREFIX}3__{session}__{token}__");
        let inline = format!("{prefix}{}.{ext}", b64(name.as_bytes()));
        if inline.len() <= MAX_NAME { Ok(inline) }
        else { Ok(format!("{prefix}~{}.{ext}", hex(&digest(name.as_bytes())))) }
    }
    pub(super) fn creation_absent(&self, dest: &Destination, name: &str) -> io::Result<bool> {
        self.validate_destination(dest)?;
        if !basename(name) || !hidden(name) { return Err(invalid("invalid staging creation intent")); }
        if dest.storage == StorageType::File {
            let dir = Dir::open(Path::new(&dest.directory_id))?;
            let absent = dir.probe(name)?.is_none();
            if absent { dir.sync()?; }
            Ok(absent)
        } else {
            Ok(!self.media.provider.list(dest.storage, &dest.directory_id)?.iter().any(|row| row.display_name == name))
        }
    }
    pub(super) fn create_stage(&self, dest: &Destination, staging_name: &str, final_name: &str, started: u64,
        mime: &str, remember: &mut dyn FnMut(&Target) -> io::Result<()>) -> io::Result<(Target, OutputFile)>
    {
        if !self.creation_absent(dest, staging_name)? { return Err(busy("staging creation intent remains occupied")); }
        let (key, output, identity) = if dest.storage == StorageType::File {
            let key = file_key(&dest.directory_id, staging_name)?;
            let (dir, name) = self.media.local(&key)?;
            let file = dir.reserve_file(name)?;
            let admitted = (|| {
                let stamp = dir.bound(name, &file)?;
                if stamp.len != 0 { return Err(changed("new FILE staging is not empty")); }
                dir.sync()?;
                if dir.bound(name, &file)? != stamp { return Err(changed("staging file creation changed")); }
                Ok(stamp)
            })();
            let stamp = match admitted {
                Ok(stamp) => stamp,
                Err(error) => return settle(Err(error), super::filesystem::close_file(file)),
            };
            (key, OutputFile::Local(file), stamp.identity())
        } else {
            let id = self.media.provider.create(dest.storage, &dest.directory_id, staging_name, mime)?;
            let key = AssetKey { storage: dest.storage, id, directory_id: dest.directory_id.clone() };
            if !valid_key(&key, &self.media.roots) { return Err(changed("provider created output outside admitted scope")); }
            let (output, identity) = self.media.provider_creation(&key, staging_name)?;
            (key, output, identity)
        };
        let target = Target { key, final_name: final_name.to_owned(), mime: mime.to_owned(), started, staging: true,
            staging_name: staging_name.to_owned(), staging_identity: identity, published_identity: String::new() };
        let created = super::filesystem::Stamp::of(output.file());
        let admission = (|| {
            let created = created?;
            if created.len != 0 { return Err(changed("new staging writer is not empty")); }
            remember(&target)?;
            if super::filesystem::Stamp::of(output.file())? != created { return Err(changed("staging writer changed during journal handoff")); }
            let current = self.media.read(&target.key, Some(&target.staging_identity), false)?;
            let row = current.provider_row().cloned();
            let verified = (|| {
                if current.name() != target.staging_name || current.file.metadata()?.len() != 0 ||
                    !super::filesystem::Stamp::of(&current.file)?.same_object(created) ||
                    (target.key.storage == StorageType::MediaStore && current.pending() != Some(true))
                { return Err(changed("staging creation lost exact zero-length authority")); }
                if target.key.storage == StorageType::Document {
                    let children = self.media.provider.list(StorageType::Document, &target.key.directory_id)?;
                    let mut matches = children.iter().filter(|child| child.id == target.key.id);
                    let child = matches.next().ok_or_else(|| changed("staging child missing during writer handoff"))?;
                    if matches.next().is_some() || !row_valid(&target.key, child) || child.display_name != target.staging_name ||
                        child.size.is_some_and(|n| n != 0) || row.as_ref().is_none_or(|row| row.mime_type != child.mime_type)
                    { return Err(changed("staging creation left its direct tree slot")); }
                }
                Ok(())
            })();
            current.finish_result(verified)?;
            if let Some(row) = row {
                if self.media.require_row(&target.key)? != row { return Err(changed("staging row changed during terminal handoff")); }
            }
            if super::filesystem::Stamp::of(output.file())? != created { return Err(changed("staging writer changed before first write")); }
            Ok(())
        })();
        if let Err(error) = admission { return settle(Err(error), output.finish()); }
        Ok((target, output))
    }
    pub(super) fn verify_encoded(&self, target: &Target, output: OutputFile, encoded: &Encoded,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Proof>
    {
        let expected = if target.key.storage == StorageType::File {
            super::filesystem::Stamp::of(output.file()).map(Some)
        } else { Ok(output.file().metadata().ok().filter(|metadata| metadata.is_file())
            .and_then(|_| super::filesystem::Stamp::of(output.file()).ok())) };
        let expected = settle(expected, output.finish())?;
        let mut current = if target.staging_identity.starts_with("documentfd:") {
            self.media.read_preferred(&target.key, None, Some(&target.staging_identity), false)?
        } else { self.media.read_publication(&target.key, None, false)? };
        let verified = (|| {
            let observed_native = current.file.metadata().ok().filter(|metadata| metadata.is_file())
                .and_then(|_| super::filesystem::Stamp::of(&current.file).ok());
            if current.name() != target.staging_name ||
                !same_object(target.key.storage, &target.staging_identity, current.identity()) ||
                (target.key.storage == StorageType::File && expected.is_none_or(|stamp|
                    super::filesystem::Stamp::of(&current.file).ok() != Some(stamp))) ||
                (target.key.storage != StorageType::File && expected.zip(observed_native)
                    .is_some_and(|(before, after)| !before.same_object(after) || before.len != after.len))
            { return Err(changed("staging object changed before verification")); }
            current.ensure_seekable_checked(check)?;
            let digest = encoded.verify(&mut current.file, check)?;
            let reusable = observed_native.filter(|stamp| current.native_revision() == Some(*stamp) && stamp.len == digest.byte_count);
            Ok((Proof { identity: current.identity().to_owned(), digest }, reusable))
        })();
        let (proof, revision) = current.finish_result(verified)?;
        // Only this full encoder proof plus successful original terminal close
        // can seed reuse. Durable journals and catalog metadata never populate it.
        if let Some(stamp) = revision.filter(|_| target.key.storage != StorageType::File) {
            if let Ok(mut cached) = self.verified_revisions.lock() {
                cached.retain(|entry| entry.key != target.key);
                cached.push_back(VerifiedRevision { key: target.key.clone(), proof: proof.clone(), stamp });
                if cached.len() > VERIFIED_REVISION_LIMIT { cached.pop_front(); }
            }
        }
        Ok(proof)
    }
    /// Only the redundant pre-publication fence may consult process-local full
    /// proofs. Final publication and destructive reads always use the fresh path.
    fn prepublication_observation(&self, key: &AssetKey, expected: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<(Proof, String, Option<bool>)>
    {
        check()?;
        let mut read = self.media.read_publication(key, Some(&expected.identity), false)?;
        let native = read.native_revision();
        let cached = native.filter(|_| key.storage != StorageType::File).and_then(|stamp| self.verified_revisions.lock().ok().and_then(|mut entries| {
            let index = entries.iter().position(|entry| entry.key == *key && entry.stamp == stamp &&
                entry.proof.identity == read.identity() && entry.proof == *expected)?;
            let entry = entries.remove(index)?;
            let proof = entry.proof.clone();
            entries.push_back(entry);
            Some(proof)
        }));
        let mut reused = false;
        let result = (|| {
            let proof = if let Some(cached) = cached {
                check()?;
                read.bound()?;
                if read.native_revision() == native {
                    reused = true;
                    cached
                } else {
                    // A hit invalidated during validation is not a publication
                    // failure: verify all bytes on this still-unconsumed descriptor.
                    Proof { identity: read.identity().to_owned(), digest: read.publication_digest(check)? }
                }
            } else { Proof { identity: read.identity().to_owned(), digest: read.publication_digest(check)? } };
            if !expected.agrees(key, &proof) { return Err(changed("staging payload changed before publication")); }
            Ok((proof, read.name().to_owned(), read.pending()))
        })();
        if reused {
            // The cache path already ended with current binding followed by the
            // exact native revision sample. Settle the original reliable owner;
            // do not replace that exact sample with an optional-native data check.
            settle(result, read.close())
        } else { read.finish_result(result) }
    }
    pub(super) fn publication_proof(&self, key: &AssetKey, expected: Option<&str>,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Proof>
    {
        let (identity, digest) = self.media.fingerprint_publication(key, expected, check)?;
        Ok(Proof { identity, digest })
    }
    /// A retained published save may upgrade only its legacy representation,
    /// never its selected bytes. This path always performs a fresh whole read.
    pub(super) fn published_save_proof(&self, target: &Target, proof: &Proof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Proof>
    {
        if target.staging || !identity_matches(target.key.storage, &target.published_identity, &proof.identity) {
            return Err(changed("published save receipt lost its exact revision"));
        }
        let (identity, digest, name, pending) = self.media.fingerprint_publication_observed_preferred(
            &target.key, None, Some(&proof.identity), check)?;
        if name != target.final_name || hidden(&name) || digest != proof.digest ||
            (target.key.storage == StorageType::MediaStore && pending != Some(false))
        { return Err(changed("published save name, visibility or bytes changed")); }
        let equivalent = identity_matches(target.key.storage, &proof.identity, &identity);
        let native_revision = target.key.storage == StorageType::Document && proof.identity.starts_with("documentfd:") &&
            same_object(StorageType::Document, &proof.identity, &identity);
        let legacy_revision = target.key.storage == StorageType::MediaStore &&
            is_legacy_media_store_revision_upgrade(&proof.identity, &identity);
        if !equivalent && !native_revision && !legacy_revision { return Err(changed("published save revision was replaced")); }
        Ok(Proof { identity, digest })
    }
    pub(super) fn remember_verified(&self, target: &Target, proof: &Proof, job: Option<&str>) -> io::Result<String> {
        let entry = Staging { key: target.key.clone(), proof: proof.clone(), final_name: Some(target.final_name.clone()), job: job.map(str::to_owned) };
        let raw = entry.encode();
        self.journal.replace(JournalKind::VerifiedStaging, None, Some(raw.clone()))?;
        Ok(raw)
    }
    fn candidate_name(&self, source: &AssetKey, requested: &str, exclude: Option<&str>) -> io::Result<String> {
        if !supported(requested) || hidden(requested) || requested.len() > MAX_NAME { return Err(invalid("invalid requested recording name")); }
        let listed: Option<HashSet<String>> = if source.storage != StorageType::File {
            Some(self.media.provider.list(source.storage, &source.directory_id)?.into_iter()
                .filter(|row| Some(row.id.as_str()) != exclude).map(|row| row.display_name).collect())
        } else { None };
        let folder = if source.storage == StorageType::File { Some(Dir::open(Path::new(&source.directory_id))?) } else { None };
        self.find_name(requested, |name| {
            if let Some(folder) = &folder {
                if exclude.is_some_and(|id| folder.path.join(name) == Path::new(id)) { return Ok(false); }
                // Non-regular objects consume names, but never become recording authority.
                return Ok(!matches!(folder.probe_kind(name)?, super::filesystem::EntryKind::Missing));
            }
            Ok(listed.as_ref().unwrap().contains(name))
        })
    }
    fn find_name(&self, requested: &str, mut occupied: impl FnMut(&str) -> io::Result<bool>) -> io::Result<String> {
        if !occupied(requested)? { return Ok(requested.to_owned()); }
        let (base, ext) = requested.rsplit_once('.').map_or((requested, ""), |(base, ext)| (if base.is_empty() { "Recording" } else { base }, ext));
        for n in 2..i32::MAX {
            let ending = if ext.is_empty() { format!(" ({n})") } else { format!(" ({n}).{ext}") };
            let name = generated_name(base, &ending);
            if !occupied(&name)? { return Ok(name); }
        }
        Err(changed("no available recording display name"))
    }
    pub(super) fn publish_stage(&self, target: &Target, proof: &Proof, resume: bool,
        prepared: &mut dyn FnMut(&Target) -> io::Result<()>, check: &mut dyn FnMut() -> io::Result<()>)
        -> io::Result<(Target, Proof)>
    {
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        if !target.staging || !hidden(&target.staging_name) { return Err(invalid("target is not staging")); }
        if resume {
            if let Some(result) = self.recover_publication(target, proof, check)? { return Ok(result); }
        }
        // Complete reread on recovered or externally addressed staging. The first
        // writer verification was independently bound to the expected encoder output.
        let (current, _, _) = self.prepublication_observation(&target.key, proof, check)?;
        if !proof.agrees(&target.key, &current) { return Err(changed("verified staging bytes changed")); }
        let chosen = self.candidate_name(&target.key, &target.final_name, Some(&target.key.id))?;
        if resume && chosen != target.final_name { return Err(changed("durable chosen publication name is no longer free")); }
        let mut exact = target.clone();
        exact.final_name = chosen.clone();
        check()?;
        prepared(&exact)?;
        let (key, name, observed) = self.rename_bytes(&target.key, &chosen, proof, true, &mut || Ok(()))?;
        let mut published = exact;
        published.key = key;
        published.final_name = name;
        published.staging = false;
        published.published_identity = observed.identity.clone();
        Ok((published, observed))
    }
    fn recover_publication(&self, target: &Target, proof: &Proof, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Option<(Target, Proof)>> {
        if target.key.storage == StorageType::File {
            let final_key = file_key(&target.key.directory_id, &target.final_name)?;
            let mut matching = None;
            for raw in self.journal.entries(JournalKind::FileCopy)? {
                let copy = CopyReceipt::decode(&raw)?;
                if copy.target != final_key { continue; }
                if matching.is_some() || copy.purpose == CopyPurpose::ClaimRestore || copy.source != target.key ||
                    !copy.proof.agrees(&target.key, proof)
                { return Err(changed("conflicting FILE publication recovery receipts")); }
                matching = Some((raw, copy));
            }
            if let Some((raw, copy)) = matching {
                let copy = recover_copy(&self.media, &self.journal, &raw, copy, check)?
                    .ok_or_else(|| changed("FILE publication still requires recovery"))?;
                return self.published_target(target, final_key, target.final_name.clone(), copy.target_proof()).map(Some);
            }
            match self.media.state(&target.key)? {
                Observation::Present(()) => return Ok(None),
                Observation::Unavailable => return Err(changed("staging unavailable during publication recovery")),
                Observation::Missing => {},
            }
            let observed = self.publication_proof(&final_key, None, check)?;
            if observed.digest != proof.digest || !same_object(StorageType::File, &proof.identity, &observed.identity) {
                return Err(changed("FILE publication cannot be rebound to an unrelated equal output"));
            }
            self.media.local(&final_key)?.0.sync()?;
            return self.published_target(target, final_key, target.final_name.clone(), observed).map(Some);
        }
        let direct = self.media.fingerprint_publication_observed_preferred(&target.key, None, Some(&proof.identity), check);
        if target.key.storage == StorageType::MediaStore {
            let (identity, digest, name, pending) = direct?;
            let current = Proof { identity, digest };
            if pending == Some(false) && name == target.final_name && current.digest == proof.digest &&
                same_object(StorageType::MediaStore, &proof.identity, &current.identity)
            { return self.published_target(target, target.key.clone(), name, current).map(Some); }
            if pending == Some(true) && proof.agrees(&target.key, &current) { return Ok(None); }
            if pending == Some(false) && current.digest == proof.digest { self.suppress_only(&target.key, &current)?; }
            return Err(changed("MediaStore publication lacks its exact chosen name, bytes or visibility"));
        }
        let direct_error = match direct {
            Ok((identity, digest, name, _)) => {
                let current = Proof { identity, digest };
                if !hidden(&name) && supported(&name) && name_continuity(&target.final_name, &name) &&
                    current.digest == proof.digest && same_object(StorageType::Document, &proof.identity, &current.identity)
                { return self.published_target(target, target.key.clone(), name, current).map(Some); }
                if !hidden(&name) && current.digest == proof.digest { self.suppress_only(&target.key, &current)?; }
                changed("document publication is not proven; do not repeat an uncertain rename")
            }
            Err(error) => error,
        };
        // PUBLISHING SAF is never retried, even if the old hidden URI is unchanged:
        // the attempted rename may have made a second copy elsewhere in the tree.
        if matches!(self.media.state(&target.key), Ok(Observation::Present(()))) { return Err(direct_error); }
        let recovered = (|| {
            let rows = self.media.provider.list_with_confirmed_root(&target.key.directory_id)?;
            if rows.iter().any(|row| row.id == target.key.id) { return Err(changed("old document remains present")); }
            let mut candidates = rows.iter().filter(|row| name_continuity(&target.final_name, &row.display_name) &&
                row_valid(&AssetKey { id: row.id.clone(), ..target.key.clone() }, row));
            let candidate = candidates.next().ok_or_else(|| changed("document publication candidate absent"))?;
            if candidates.next().is_some() { return Err(changed("document publication candidate ambiguous")); }
            let key = AssetKey { id: candidate.id.clone(), ..target.key.clone() };
            let (identity, digest, name, _) = self.media.fingerprint_publication_observed_preferred(
                &key, None, Some(&proof.identity), check)?;
            let current = Proof { identity, digest };
            if current.digest != proof.digest || hidden(&name) || !supported(&name) || !name_continuity(&target.final_name, &name) {
                return Err(changed("document publication candidate changed"));
            }
            if !document_same_inode(&proof.identity, &current.identity) {
                self.suppress_only(&key, &current)?;
                return Err(changed("equal document bytes do not prove rename ownership"));
            }
            let after = self.media.provider.list_with_confirmed_root(&target.key.directory_id)?;
            if after.iter().any(|row| row.id == target.key.id) || after.iter().filter(|row| row.id == key.id &&
                row.display_name == name && row_valid(&key, row)).count() != 1 ||
                matches!(self.media.state(&target.key), Ok(Observation::Present(())))
            { return Err(changed("document publication retirement changed")); }
            self.published_target(target, key, name, current)
        })();
        match recovered { Ok(result) => Ok(Some(result)), Err(error) => settle(Err(direct_error), Err(error)) }
    }
    fn published_target(&self, target: &Target, key: AssetKey, name: String, proof: Proof) -> io::Result<(Target, Proof)> {
        if hidden(&name) || !supported(&name) { return Err(changed("published output still uses a staging name")); }
        let mut result = target.clone();
        result.key = key;
        result.final_name = name;
        result.staging = false;
        result.published_identity = proof.identity.clone();
        Ok((result, proof))
    }
    fn suppress_only(&self, key: &AssetKey, proof: &Proof) -> io::Result<()> {
        let mut proof = proof.clone();
        proof.identity.clear();
        let raw = Cleanup { key: key.clone(), proof, claim_capable: false }.encode();
        self.journal.replace(JournalKind::OutputCleanup, None, Some(raw))
    }
    pub(super) fn recording_for(&self, target: &Target, proof: &Proof, layout: MediaLayout) -> Recording {
        let now = now_ms();
        let format = layout.format;
        let sample = match format.encoding {
            SampleEncoding::U8 => "8-bit integer", SampleEncoding::I16 => "16-bit integer",
            SampleEncoding::F32 => "32-bit float",
        };
        let codec_summary = format!("{} · {} Hz · {} ch · {}", layout.container.extension().to_ascii_uppercase(),
            format.sample_rate, format.channels, sample);
        Recording { key: target.key.clone(), display_name: target.final_name.clone(), mime_type: layout.container.mime_type().into(),
            started_at_ms: target.started, duration_ms: duration_ms(layout.frames, format), size_bytes: proof.digest.byte_count,
            codec_summary, identity: proof.identity.clone(), waveform_data: String::new(), waveform_revision: String::new(),
            created_at_ms: now, last_seen_at_ms: now, missing_since_ms: None }
    }
    fn copy_registration(&self, row: &Recording) -> io::Result<(Option<BTreeSet<String>>, Option<(String, CopyReceipt)>)> {
        if row.key.storage != StorageType::File { return Ok((None, None)); }
        let snapshot = self.journal.entries(JournalKind::FileCopy)?;
        let mut matching = None;
        for raw in &snapshot {
            let copy = CopyReceipt::decode(raw)?;
            if !valid_key(&copy.source, &self.media.roots) || !valid_key(&copy.target, &self.media.roots) {
                return Err(invalid("unmanaged FILE copy catalog authority"));
            }
            if copy.target.id != row.key.id { continue; }
            if matching.is_some() || copy.target != row.key || copy.purpose == CopyPurpose::ClaimRestore ||
                copy.phase < CopyPhase::Verified || row.size_bytes != copy.proof.digest.byte_count ||
                !identity_matches(row.key.storage, &row.identity, &copy.target_identity)
            { return Err(changed("catalog row has conflicting FILE copy receipts")); }
            let current = observe_proof(&self.media, &copy.target, Some(&copy.target_identity), &mut || Ok(()))?;
            if !copy.target_proof().agrees(&copy.target, &current) { return Err(changed("FILE copy changed before catalog commitment")); }
            matching = Some((raw.clone(), copy));
        }
        Ok((Some(snapshot), matching))
    }
    pub(super) fn register(&self, row: &Recording, delete: &[String]) -> io::Result<RegistrationReceipt> {
        self.register_inner(row, delete, true)
    }
    fn register_strict(&self, row: &Recording, delete: &[String]) -> io::Result<RegistrationReceipt> {
        self.register_inner(row, delete, false)
    }
    fn register_inner(&self, row: &Recording, delete: &[String], allow_verified_only: bool) -> io::Result<RegistrationReceipt> {
        let (snapshot, mut copied) = self.copy_registration(row)?;
        self.media.catalog_check(row)?;
        let transition = copied.as_ref().filter(|(_, copy)| copy.phase == CopyPhase::Verified).map(|(raw, copy)| {
            let mut next = copy.clone(); next.phase = CopyPhase::Cataloged;
            (raw.as_str(), next.encode())
        });
        let mut work_started = false;
        let mut guard_failed = false;
        let mut apply = || {
            work_started = true;
            self.catalog.apply(std::slice::from_ref(row), delete, &mut || {
                let current = self.media.catalog_check(row);
                guard_failed |= current.is_err();
                current
            })
        };
        // This closure and catalog guard contain NO journal call. The complete
        // copy snapshot remains locked through SQLite commit and exact ack fsync.
        let result = match snapshot.as_ref() {
            Some(snapshot) => self.journal.commit_copy_snapshot(snapshot, transition, apply),
            None => apply(),
        };
        let status = match result {
            Ok(()) => {
                if let Some((raw, copy)) = &mut copied {
                    copy.phase = CopyPhase::Cataloged;
                    *raw = copy.encode();
                }
                Registration::Cataloged
            }
            Err(primary) => {
                if !allow_verified_only || !delete.is_empty() || copied.is_some() || !work_started || guard_failed {
                    return Err(primary);
                }
                if let Err(secondary) = self.media.catalog_check(row) { return settle(Err(primary), Err(secondary)); }
                let Some(report) = self.catalog_error_reporter.get() else { return Err(primary); };
                if let Err(secondary) = report(&primary) { return settle(Err(primary), Err(secondary)); }
                if let Err(secondary) = self.media.catalog_check(row) { return settle(Err(primary), Err(secondary)); }
                Registration::VerifiedOutputOnly
            }
        };
        Ok(RegistrationReceipt { status, key: row.key.clone(), identity: row.identity.clone(), size: row.size_bytes, copy: copied })
    }
    fn check_registration_copy(&self, published: &Recording, registration: &RegistrationReceipt,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        if registration.key != published.key || registration.identity != published.identity || registration.size != published.size_bytes {
            return Err(changed("catalog receipt belongs to another published revision"));
        }
        if published.key.storage != StorageType::File { return Ok(()); }
        let entries = self.journal.entries(JournalKind::FileCopy)?;
        let mut target_count = 0;
        for raw in &entries {
            let receipt = CopyReceipt::decode(raw)?;
            if receipt.target.id == published.key.id {
                target_count += 1;
                if registration.copy.as_ref().is_none_or(|(expected, _)| expected != raw) {
                    return Err(changed("FILE copy authority changed after catalog commit"));
                }
            }
        }
        if target_count != usize::from(registration.copy.is_some()) { return Err(changed("cataloged FILE copy receipt disappeared")); }
        if let Some((_, copy)) = &registration.copy {
            if !registration.cataloged() || copy.phase != CopyPhase::Cataloged || copy.purpose == CopyPurpose::ClaimRestore {
                return Err(changed("FILE source cleanup lacks exact catalog authority"));
            }
            let current = observe_proof(&self.media, &copy.target, Some(&copy.target_identity), check)?;
            if !copy.target_proof().agrees(&copy.target, &current) { return Err(changed("FILE copy target changed before cleanup")); }
        }
        Ok(())
    }
    pub(super) fn finish_copies(&self, published: &Recording, registration: RegistrationReceipt,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
    {
        self.check_registration_copy(published, &registration, check)?;
        let Some((raw, copy)) = registration.copy else { return Ok(()); };
        let deletion = Deletion { id: copy.source.id.clone(), key: Some(copy.source.clone()), proof: copy.proof,
            token: Some(uuid()?), deleted: false, target: Some((copy.target.clone(), copy.target_identity)) };
        if self.delete_intent(deletion, check)? != DeleteOutcome::Deleted {
            return Err(changed("verified FILE copy source cleanup is pending"));
        }
        self.journal.replace(JournalKind::FileCopy, Some(&raw), None)
    }
    fn selected_catalog_current(&self, selected: &Recording) -> io::Result<()> {
        let current = self.catalog.find(&selected.key.id, false)?.ok_or_else(|| changed("selected catalog row disappeared"))?;
        if selected.identity.trim().is_empty() || selected.missing_since_ms.is_some() || current.missing_since_ms.is_some() ||
            current.key != selected.key || current.size_bytes != selected.size_bytes || current.duration_ms != selected.duration_ms ||
            !identity_matches(selected.key.storage, &selected.identity, &current.identity)
        { return Err(changed("selected catalog revision changed")); }
        Ok(())
    }
    /// Off-main affordance only: exact selected presence/destructive identity,
    /// without hashing payloads or granting a later physical mutation permit.
    pub fn can_move_selection(&self, selected: &Recording,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool>
    {
        check()?;
        if selected.missing_since_ms.is_some() || selected.size_bytes == 0 || self.is_mutating(&selected.key.id) ||
            !valid_key(&selected.key, &self.media.roots) || !identity_valid_for(&selected.key, &selected.identity)
        { return Ok(false); }
        self.selected_catalog_current(selected)?;
        let source = self.selected_read(&selected.key, &selected.identity)?;
        let available = (|| {
            check()?;
            let metadata = source.file.metadata()?;
            if metadata.is_file() && metadata.len() != selected.size_bytes { return Ok(false); }
            if selected.key.storage == StorageType::MediaStore &&
                source.provider_row().is_none_or(|row| row.pending != Some(false) || row.size != Some(selected.size_bytes))
            { return Ok(false); }
            self.selected_catalog_current(selected)?;
            self.require_exported_visibility(&selected.key)?;
            check()?;
            Ok(true)
        })();
        source.finish_result(available)
    }
    pub fn snapshot_delete_proof(&self, selected: &Recording,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteProof>
    {
        self.require_exported_visibility(&selected.key)?;
        self.selected_catalog_current(selected)?;
        if !valid_key(&selected.key, &self.media.roots) { return Err(invalid("unmanaged deletion source")); }
        let row = if selected.key.storage == StorageType::File { None } else { Some(self.media.require_row(&selected.key)?) };
        if row.as_ref().is_some_and(|row| hidden(&row.display_name) ||
            (selected.key.storage == StorageType::MediaStore && (row.pending != Some(false) || row.size != Some(selected.size_bytes))))
        { return Err(changed("provider lacks published destructive row authority")); }
        let proof = observe_proof(&self.media, &selected.key, Some(&selected.identity), check)?;
        if proof.digest.byte_count == 0 || proof.digest.byte_count != selected.size_bytes ||
            (selected.key.storage == StorageType::File && stat_identity(&proof.identity).is_none())
        { return Err(changed("selected recording lacks exact deletion fingerprint")); }
        if let Some(row) = &row {
            if self.media.require_row(&selected.key)? != *row { return Err(changed("provider row changed during deletion snapshot")); }
        }
        self.selected_catalog_current(selected)?;
        self.require_exported_visibility(&selected.key)?;
        Ok(DeleteProof { selected: selected.clone(), proof, row })
    }
    fn validate_delete_snapshot(&self, proof: &DeleteProof, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        self.selected_catalog_current(&proof.selected)?;
        if let Some(row) = &proof.row {
            if self.media.require_row(proof.key())? != *row { return Err(changed("delete consent row changed")); }
        }
        let fresh = observe_proof(&self.media, proof.key(), Some(&proof.proof.identity), check)?;
        if !proof.proof.agrees(proof.key(), &fresh) { return Err(changed("delete consent bytes changed")); }
        if let Some(row) = &proof.row {
            if self.media.require_row(proof.key())? != *row { return Err(changed("delete consent row changed during proof")); }
        }
        self.selected_catalog_current(&proof.selected)
    }
    pub fn validate_delete_proof(&self, proof: &DeleteProof, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        self.require_exported_visibility(proof.key())?;
        self.validate_delete_snapshot(proof, check)?;
        self.require_exported_visibility(proof.key())
    }
    pub fn delete(&self, selected: &Recording, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteOutcome> {
        let mut owner = self.reserve_mutation(selected)?;
        self.delete_reserved(&mut owner, check)
    }
    pub fn delete_reserved(&self, owner: &mut Mutation, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteOutcome> {
        Ok(match self.delete_reserved_receipt(owner, check)? {
            DeleteReceipt::Terminal(outcome) => outcome,
            DeleteReceipt::Deleted { cleanup_error } => { if let Some(error) = cleanup_error { return Err(error); } DeleteOutcome::Deleted },
            DeleteReceipt::NeedsConsent { .. } => DeleteOutcome::ConsentRequired,
        })
    }
    pub fn delete_reserved_receipt(&self, owner: &mut Mutation,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteReceipt>
    {
        self.owns(&owner.permit)?;
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        let proof = self.snapshot_delete_proof(&owner.selected, check)?;
        self.delete_from_proof(proof, true, check)
    }
    pub fn prepare_delete_consent(&self, owner: &mut Mutation, proof: DeleteProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteReceipt>
    {
        self.owns(&owner.permit)?;
        if owner.selected.key != proof.selected.key ||
            !identity_matches(proof.key().storage, &owner.selected.identity, &proof.selected.identity)
        { return Err(changed("consent does not belong to this immutable selection")); }
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.validate_delete_proof(&proof, check)?;
        self.delete_from_proof(proof, true, check)
    }
    pub fn delete_after_consent(&self, owner: &mut Mutation, proof: DeleteProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteOutcome>
    {
        match self.delete_after_consent_receipt(owner, proof, check)? {
            DeleteReceipt::Terminal(outcome) => Ok(outcome),
            DeleteReceipt::Deleted { cleanup_error } => cleanup_error.map_or(Ok(DeleteOutcome::Deleted), Err),
            DeleteReceipt::NeedsConsent { .. } => Err(changed("delete retry cannot create another consent request")),
        }
    }
    pub fn delete_after_consent_receipt(&self, owner: &mut Mutation, proof: DeleteProof,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteReceipt>
    {
        self.owns(&owner.permit)?;
        if owner.selected.key != proof.selected.key ||
            !identity_matches(proof.key().storage, &owner.selected.identity, &proof.selected.identity)
        { return Err(changed("consent does not belong to this immutable selection")); }
        let _namespace = self.namespace.lock().map_err(|_| changed("recording namespace lock poisoned"))?;
        self.validate_delete_proof(&proof, check)?;
        self.delete_from_proof(proof, false, check)
    }
    fn delete_from_proof(&self, proof: DeleteProof, allow_consent: bool,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteReceipt>
    {
        let deletion = Deletion { id: proof.key().id.clone(), key: Some(proof.key().clone()), proof: proof.proof.clone(),
            token: if proof.key().storage == StorageType::File { Some(uuid()?) } else { None }, deleted: false, target: None };
        self.delete_intent_receipt(deletion, Some(proof), allow_consent, check)
    }
    fn delete_intent(&self, deletion: Deletion, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteOutcome> {
        match self.delete_intent_receipt(deletion, None, false, check)? {
            DeleteReceipt::Terminal(outcome) => Ok(outcome),
            DeleteReceipt::Deleted { cleanup_error } => cleanup_error.map_or(Ok(DeleteOutcome::Deleted), Err),
            DeleteReceipt::NeedsConsent { .. } => Err(changed("cleanup cannot request user consent")),
        }
    }
    fn delete_intent_receipt(&self, deletion: Deletion, proof: Option<DeleteProof>, allow_consent: bool,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<DeleteReceipt>
    {
        let key = deletion.key.as_ref().ok_or_else(|| invalid("missing live deletion authority"))?;
        if !valid_key(key, &self.media.roots) { return Err(invalid("unmanaged deletion source")); }
        let raw = deletion.encode()?;
        // Never retire an older exact uncertain intent after our pre-call rejection.
        if !self.journal.insert_new(JournalKind::Deletion, raw.clone())? {
            return Err(busy("exact deletion already has unresolved durable authority"));
        }
        if key.storage == StorageType::File {
            let outcome = self.finish_file_claim(&deletion, true, check)?;
            let cleanup = self.complete_deletion(&deletion, &raw, outcome);
            if outcome == DeleteOutcome::Deleted { return Ok(DeleteReceipt::Deleted { cleanup_error: cleanup.err() }); }
            cleanup?;
            return Ok(DeleteReceipt::Terminal(outcome));
        }
        let prepared = (|| {
            let row = self.media.require_row(key)?;
            if hidden(&row.display_name) || (key.storage == StorageType::MediaStore && (row.size.is_none() || row.pending != Some(false))) {
                return Err(changed("provider lacks destructive published identity"));
            }
            let before = key.storage == StorageType::Document && self.media.provider
                .list_with_confirmed_root(&key.directory_id).is_ok_and(|rows| rows.iter().filter(|r| **r == row).count() == 1);
            // All source and move-target proofs follow the directory read, immediately before submit.
            if let Some(proof) = &proof { self.validate_delete_snapshot(proof, check)?; }
            let current = observe_proof(&self.media, key, Some(&deletion.proof.identity), check)?;
            if !deletion.proof.agrees(key, &current) || self.media.require_row(key)? != row {
                return Err(changed("selected provider object changed before delete"));
            }
            self.check_move_target(&deletion, check)?;
            check()?;
            Ok((row, before))
        })();
        let (row, before) = match prepared {
            Ok(value) => value,
            Err(primary) => return settle(Err(primary), self.journal.replace(JournalKind::Deletion, Some(&raw), None)),
        };
        let submitted = self.media.provider.delete(key, &row);
        if let Ok(ProviderDelete::Rejected(error)) = submitted {
            return settle(Err(error), self.journal.replace(JournalKind::Deletion, Some(&raw), None));
        }
        // After submit cancellation cannot undo the attempted operation's observation/recovery.
        let check = &mut || Ok(());
        let missing = match self.media.state(key) {
            Ok(Observation::Missing) => true,
            Ok(Observation::Present(())) => false,
            Ok(Observation::Unavailable) | Err(_) => before && self.media.provider
                .list_with_confirmed_root(&key.directory_id).is_ok_and(|rows| !rows.iter().any(|r| r.id == key.id)) &&
                !matches!(self.media.state(key), Ok(Observation::Present(()))),
        };
        if missing {
            let cleanup_error = self.complete_deletion(&deletion, &raw, DeleteOutcome::Deleted).err();
            return Ok(DeleteReceipt::Deleted { cleanup_error });
        }
        if let Ok(ProviderDelete::ConsentRequired(consent)) = submitted {
            if let Some(proof) = proof {
                self.validate_delete_snapshot(&proof, check)?;
                // Only a surviving exact selection proves this challenge did not delete.
                self.journal.replace(JournalKind::Deletion, Some(&raw), None)?;
                if allow_consent { return Ok(DeleteReceipt::NeedsConsent { proof, consent }); }
                return Err(io::Error::new(io::ErrorKind::PermissionDenied, "delete consent retry was rejected"));
            }
            let fresh = observe_proof(&self.media, key, Some(&deletion.proof.identity), check)?;
            if !deletion.proof.agrees(key, &fresh) || self.media.require_row(key)? != row {
                return Err(changed("cleanup consent rejection lost source authority"));
            }
            self.check_move_target(&deletion, check)?;
            self.journal.replace(JournalKind::Deletion, Some(&raw), None)?;
            return Ok(DeleteReceipt::Terminal(DeleteOutcome::Preserved));
        }
        self.check_move_target(&deletion, check)?;
        Ok(DeleteReceipt::Terminal(DeleteOutcome::Deferred))
    }
    fn check_move_target(&self, deletion: &Deletion, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        if let Some((target, identity)) = &deletion.target {
            let p = observe_proof(&self.media, target, Some(identity), check)?;
            if p.digest != deletion.proof.digest { return Err(changed("move destination changed before source cleanup")); }
        }
        Ok(())
    }
    fn retire_deleted_metadata(&self, intent: &Deletion, raw: &str) -> io::Result<()> {
        // Terminal receipts describe an already-proven operation, never a new storage probe.
        if let Some(key) = intent.key.as_ref().filter(|_| !intent.proof.identity.trim().is_empty()) {
            if let Some(current) = self.catalog.find(&key.id, false)? {
                if current.key == *key && current.size_bytes == intent.proof.digest.byte_count &&
                    identity_matches(key.storage, &intent.proof.identity, &current.identity)
                { self.catalog.retire_selected(key, &current.identity, current.size_bytes)?; }
            }
        }
        // Legacy identity-less terminal records cannot delete any same-ID catalog revision.
        self.journal.replace(JournalKind::Deletion, Some(raw), None)
    }
    fn complete_deletion(&self, intent: &Deletion, raw: &str, outcome: DeleteOutcome) -> io::Result<()> {
        match outcome {
            DeleteOutcome::Deleted if intent.deleted => self.retire_deleted_metadata(intent, raw),
            DeleteOutcome::Deleted => {
                if intent.key.is_none() || intent.proof.identity.trim().is_empty() {
                    return self.journal.replace(JournalKind::Deletion, Some(raw), None);
                }
                let mut terminal = intent.clone();
                terminal.deleted = true;
                let receipt = terminal.encode()?;
                self.journal.replace(JournalKind::Deletion, Some(raw), Some(receipt.clone()))?;
                self.retire_deleted_metadata(&terminal, &receipt)
            }
            DeleteOutcome::Preserved | DeleteOutcome::ConsentRequired => self.journal.replace(JournalKind::Deletion, Some(raw), None),
            DeleteOutcome::Deferred => Ok(()),
        }
    }
    /// Compatibility entry: the first scope is the configured output destination.
    pub fn refresh(&self, directories: &[Destination], check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Vec<Recording>> {
        let configured = directories.first().ok_or_else(|| invalid("refresh needs a configured destination"))?;
        Ok(self.refresh_configured(configured, directories, check)?.recordings)
    }
    pub fn update_waveform(&self, selected: &Recording, data: String, revision: String) -> io::Result<()> {
        let _owner = self.reserve_mutation(selected)?;
        if !valid_waveform(&data) || revision != waveform_revision(selected) { return Err(invalid("invalid waveform cache record")); }
        let updated = self.catalog.update_waveform(selected, &data, &revision, &mut || {
            self.with_verified_read(&selected.key, &selected.identity, |file| {
                if file.metadata()?.len() != selected.size_bytes { return Err(changed("waveform selected size changed")); }
                Ok(())
            })
        })?;
        if !updated { return Err(changed("waveform selected catalog revision changed")); }
        Ok(())
    }

}

fn sanitize(label: &str) -> String {
    let replaced: String = label.chars().map(|c| if c.is_control() || "<>:\"/\\|?*".contains(c) { ' ' } else { c }).collect();
    let trimmed = replaced.split_whitespace().collect::<Vec<_>>().join(" ");
    if trimmed.is_empty() { "Recording".into() }
    else if hidden(&trimmed) { format!("Recording {trimmed}") }
    else { trimmed }
}
pub(super) fn export_name(name: &str, fallback: u64, format: ExportFormat) -> String {
    let base = if name.trim().is_empty() { fallback.to_string() } else { sanitize(name) };
    generated_name(&base, &format!(".{}", format.extension()))
}
fn generated_name(base: &str, ending: &str) -> String {
    let mut count = MAX_NAME.saturating_sub(ending.len()).min(base.len());
    while !base.is_char_boundary(count) { count -= 1; }
    format!("{}{ending}", &base[..count])
}
fn name_continuity(requested: &str, observed: &str) -> bool {
    if requested == observed { return true; }
    let Some((base, ext)) = requested.rsplit_once('.') else { return false; };
    let Some((actual, observed_ext)) = observed.rsplit_once('.') else { return false; };
    observed_ext.eq_ignore_ascii_case(ext) && actual.strip_prefix(base).and_then(|s| s.strip_prefix(" ("))
        .and_then(|s| s.strip_suffix(')')).is_some_and(|s| s.parse::<u32>().is_ok_and(|n| n >= 1))
}
fn document_same_inode(a: &str, b: &str) -> bool {
    let a = a.split(':').collect::<Vec<_>>();
    let b = b.split(':').collect::<Vec<_>>();
    a.len() == 7 && b.len() == 7 && a[0] == "documentfd" && b[0] == "documentfd" &&
        a[2] == b[2] && a[3..5] == b[3..5]
}
fn decode_stage_name(name: &str, journal_name: Option<&str>) -> io::Result<String> {
    let stem = name.rsplit_once('.').map(|s| s.0).and_then(|s| s.strip_prefix(STAGING_PREFIX)).ok_or_else(|| invalid("not a staging name"))?;
    let p = stem.splitn(4, "__").collect::<Vec<_>>();
    if p.len() != 4 || !matches!(p[0], "1" | "2" | "3" | "export" | "export-v2" | "copy") || p[1].is_empty() || p[2].is_empty() {
        return Err(invalid("staging name metadata"));
    }
    let name = if let Some(sum) = p[3].strip_prefix('~') {
        let name = journal_name.ok_or_else(|| invalid("compact staging needs verified name"))?;
        if hex(&digest(name.as_bytes())) != sum { return Err(invalid("compact staging name checksum")); }
        name.to_owned()
    } else { unb64(p[3])? };
    if !supported(&name) || hidden(&name) || journal_name.is_some_and(|expected| expected != name) {
        return Err(invalid("invalid recovered staging display name"));
    }
    Ok(name)
}
fn parse_recording_time(name: &str) -> Option<u64> {
    let base = name.rsplit_once('.')?.0;
    let first = base.split_once(" (").map_or(base, |(base, _)| base);
    first.parse::<u64>().ok().filter(|n| *n <= MAX_SIGNED)
}

fn waveform_revision(row: &Recording) -> String {
    if row.identity.trim().is_empty() { String::new() }
    else { format!("2|{}|{}|{}|{}", row.key.storage as u8, row.identity, row.size_bytes, row.duration_ms) }
}
fn valid_waveform(data: &str) -> bool {
    data.len() == (512 * 4 + 2) / 3 && data.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'/')
}

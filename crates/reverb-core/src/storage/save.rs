//! The commit chain is PINNING -> QUEUED -> WRITING -> VERIFIED -> PUBLISHING
//! -> PUBLISHED -> COMPLETE. Only COMPLETE/CANCELLED may retire source pins.
use super::{busy, changed, invalid, AssetKey, BufferKind, Destination, ExportFormat, Library, MediaLayout,
    PcmSegment, PersistentAudioChunkStore, RangeLease, Recording, Registration, StorageType, JournalKind};
use super::chunks::{Geometry, crc_file};
use super::filesystem::{digest, hex, read_regular, unsupported_move, Dir, Stamp};
use super::journal::{observe_proof, Proof, Staging};
use super::library::{export_name, frame_limit, EncoderFile, Target};
use super::media::{identity_matches, inspect, now_ms, duration_ms};
use super::pins::{self, PinProof};
use super::wire::*;
use crate::audio::{self, AudioFingerprint, FrameSource, PcmFormat, SampleEncoding};
use std::{collections::{HashMap, HashSet, VecDeque}, fs::File, io::{self, Write},
    os::unix::fs::FileExt, path::Path, sync::{Arc, Mutex, MutexGuard}};

#[path = "save_codec.rs"] mod codec;
#[path = "save_journal.rs"] mod persistence;
#[path = "save_pcm.rs"] mod pcm;
use codec::{encode_manifest, decode_manifest};
use pcm::{plan_runs, materialize_pcm, matches_wav_prefix};

pub const MAX_SAVE_JOBS: usize = 128;
const ROOT: &str = "durable-saves";
const MAGIC: u32 = 0x5256534a;

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SaveRequest {
    pub name: String,
    pub destination: Destination,
    pub container: ExportFormat,
    pub format: PcmFormat,
    pub flac_compression: u8,
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum SaveStage {
    Pinning = 1, Queued = 2, Writing = 3, Verified = 4, Publishing = 5,
    Published = 6, Complete = 7, Failed = 8, Cancelled = 9,
}
impl SaveStage {
    fn read(code: u8) -> io::Result<Self> {
        use SaveStage::*;
        match code { 1 => Ok(Pinning), 2 => Ok(Queued), 3 => Ok(Writing), 4 => Ok(Verified),
            5 => Ok(Publishing), 6 => Ok(Published), 7 => Ok(Complete), 8 => Ok(Failed), 9 => Ok(Cancelled),
            _ => Err(invalid("unsupported durable save stage")) }
    }
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct SaveStatus {
    pub id: String,
    pub stage: SaveStage,
    pub name: String,
    pub started_at_ms: u64,
    pub duration_ms: u64,
    pub error: Option<String>,
    pub published: Option<AssetKey>,
    pub published_identity: Option<String>,
}
pub struct SaveRecovery {
    pub jobs: Vec<SaveStatus>, pub owned: HashSet<String>, pub pending_count: usize, pub capacity_count: usize, pub authoritative: bool,
    /// Schedulable terminal delivery, but no longer pending work or output suppression.
    pub retired: HashSet<String>,
}
pub struct SaveCompletion { pub recording: Recording, pub fresh: bool }
pub struct SaveTicket { ids: Arc<Mutex<HashSet<String>>>, id: String }
impl SaveTicket { pub fn id(&self) -> &str { &self.id } }
impl Drop for SaveTicket {
    fn drop(&mut self) { if let Ok(mut ids) = self.ids.lock() { ids.remove(&self.id); } }
}
#[derive(Clone, Debug)]
struct Segment { pcm: PcmSegment, pin: String }
#[derive(Clone, Debug)]
struct Manifest {
    id: String, stage: SaveStage, request: SaveRequest, error: String, creation_name: String,
    duration_ms: u64, started: u64, ended: u64, duration: f64,
    groups: [Vec<Segment>; 3], pins: Vec<PinProof>, output: Option<Target>, proof: Option<Proof>,
}
impl Manifest {
    fn status(&self) -> SaveStatus {
        SaveStatus { id: self.id.clone(), stage: self.stage, name: self.request.name.clone(),
            started_at_ms: self.started, duration_ms: if self.duration_ms != 0 { self.duration_ms } else { (self.duration * 1000.) as u64 },
            error: (!self.error.is_empty()).then(|| self.error.clone()),
            published: self.output.as_ref().filter(|o| !o.staging).map(|o| o.key.clone()),
            published_identity: self.output.as_ref().filter(|o| !o.staging && !o.published_identity.is_empty()).map(|o| o.published_identity.clone()) }
    }
}

pub struct SaveCoordinator {
    no_backup: Dir, root: Dir, _owner: File, journals: Mutex<()>,
    work: Mutex<()>, active: Arc<Mutex<HashSet<String>>>, completed: Mutex<VecDeque<(String, Recording)>>,
    retiring: Mutex<HashMap<String, Recording>>, known_pending: Mutex<HashSet<String>>,
}
impl SaveCoordinator {
    pub fn open(no_backup: &Path) -> io::Result<Self> {
        let no_backup = Dir::open(no_backup)?;
        let root = no_backup.sub(ROOT, true)?;
        let owner = no_backup.exclusive_owner(".reverb-save-owner")?;
        Ok(Self { no_backup, root, _owner: owner, journals: Mutex::new(()), work: Mutex::new(()),
            active: Arc::new(Mutex::new(HashSet::new())), completed: Mutex::new(VecDeque::new()), retiring: Mutex::new(HashMap::new()), known_pending: Mutex::new(HashSet::new()) })
    }
    fn journal_lock(&self) -> io::Result<MutexGuard<'_, ()>> {
        self.journals.lock().map_err(|_| changed("save journal lock poisoned"))
    }
    fn directory(&self, id: &str) -> io::Result<Dir> {
        if !uuid_valid(id) { return Err(invalid("invalid save job ID")); }
        self.root.sub(id, false)
    }
    pub fn admit(&self, store: &mut PersistentAudioChunkStore, lease: &RangeLease, request: SaveRequest)
        -> io::Result<SaveStatus>
    {
        store.seal_for_save(lease)?;
        self.admit_sealed(lease, request)
    }
    /// The capture lane seals before handing off the frozen lease. Admission
    /// rechecks sealed geometry without reopening or mutating its live store.
    pub fn admit_sealed(&self, lease: &RangeLease, mut request: SaveRequest) -> io::Result<SaveStatus> {
        request.format.validate()?;
        if request.format.sample_rate > 384_000 || request.flac_compression > 8 {
            return Err(invalid("save request output geometry"));
        }
        frame_limit(request.container, request.format, request.flac_compression)?;
        if request.container == ExportFormat::Flac && (request.format.encoding != SampleEncoding::I16 ||
            lease.segments().iter().any(|s| s.format() != request.format)) {
            return Err(invalid("FLAC save requires matching retained PCM16"));
        }
        let selected_store = self.no_backup.path.join(lease.root_path().file_name().ok_or_else(|| invalid("PCM store name"))?);
        if lease.root_path() != selected_store { return Err(invalid("save lease belongs outside managed storage")); }
        request.name = export_name(&request.name, lease.ended_at_ms, request.container);
        let (proofs, source) = lease.describe_sealed()?;
        let by_leaf = proofs.iter().map(|p| (Path::new(&p.source).file_name().unwrap(), p.name.as_str())).collect::<HashMap<_, _>>();
        let groups = source.map(|group| group.into_iter().map(|pcm| {
            let leaf = pcm.chunk_id().to_string();
            let name = by_leaf.get(std::ffi::OsStr::new(&leaf)).ok_or_else(|| invalid("pin geometry has no owner"))?;
            Ok(Segment { pcm, pin: (*name).to_owned() })
        }).collect::<io::Result<Vec<_>>>());
        let [selected, leading, trailing] = groups;
        let mut manifest = Manifest { id: uuid()?, stage: SaveStage::Pinning, request, error: String::new(), creation_name: String::new(),
            duration_ms: 0, started: lease.started_at_ms, ended: lease.ended_at_ms, duration: lease.duration_seconds,
            groups: [selected?, leading?, trailing?], pins: proofs, output: None, proof: None };
        let _journals = self.journal_lock()?;
        if self.ids()?.len() >= MAX_SAVE_JOBS { return Err(busy("too many pending saves")); }
        let dir = self.root.reserve(&manifest.id)?;
        self.write(&dir, &manifest)?;
        pins::publish_batches(&self.no_backup, &manifest.id, &manifest.pins)?;
        manifest.stage = SaveStage::Queued;
        self.write(&dir, &manifest)?;
        self.known_pending.lock().map_err(|_| changed("save pending registry poisoned"))?.insert(manifest.id.clone());
        Ok(manifest.status())
    }
    fn ids(&self) -> io::Result<Vec<String>> {
        let mut ids = Vec::new();
        for entry in self.root.entries()? {
            let name = entry?.file_name();
            let name = name.into_string().map_err(|_| invalid("non-UTF-8 durable save directory"))?;
            ids.push(name);
            if ids.len() > MAX_SAVE_JOBS { return Err(invalid("durable save membership exceeds its bound")); }
        }
        self.root.current()?;
        ids.sort_unstable();
        Ok(ids)
    }
    pub fn recover(&self) -> io::Result<Vec<SaveStatus>> {
        let snapshot = self.recover_snapshot()?;
        Ok(snapshot.jobs.into_iter().filter(|job| !snapshot.owned.contains(&job.id)).collect())
    }
    pub fn recover_snapshot(&self) -> io::Result<SaveRecovery> {
        let _journals = self.journal_lock()?;
        let owned = self.active.lock().map_err(|_| changed("save ownership lock poisoned"))?.clone();
        self.root.sync()?;
        let mut result = Vec::new();
        let mut authoritative = true;
        for id in self.ids()? {
            let item = (|| -> io::Result<Option<SaveStatus>> {
                let dir = self.directory(&id)?;
                if owned.contains(&id) {
                    if dir.probe("manifest.new")?.is_some() { return Err(changed("owned save has an unsettled manifest")); }
                    let data = read_regular(&dir, "manifest", MAX_STATE)?.ok_or_else(|| changed("owned save manifest missing"))?;
                    return Ok(Some(decode_manifest(&data, &id)?.status()));
                }
                if dir.names()?.is_empty() {
                    self.root.rmdir(&dir)?;
                    if !self.confirm_retired_absence(&id)? { return Err(changed("empty save reservation reappeared")); }
                    return Ok(None);
                }
                let mut manifest = self.read(&dir, &id)?;
                if matches!(manifest.stage, SaveStage::Pinning | SaveStage::Cancelled) {
                    manifest.stage = SaveStage::Cancelled;
                    self.write(&dir, &manifest)?;
                    self.retire(&dir, &manifest)?;
                    return Ok(None);
                }
                Ok(Some(manifest.status()))
            })();
            match item {
                Ok(Some(status)) => {
                    if !matches!(status.stage, SaveStage::Pinning | SaveStage::Cancelled) {
                        self.known_pending.lock().map_err(|_| changed("save pending registry poisoned"))?.insert(id.clone());
                    }
                    result.push(status);
                }
                Ok(None) => { self.known_pending.lock().map_err(|_| changed("save pending registry poisoned"))?.remove(&id); },
                Err(error) => {
                    authoritative = false;
                    result.push(SaveStatus { id, stage: SaveStage::Failed, name: "Save recovery".into(),
                        started_at_ms: 0, duration_ms: 0, error: Some(error.to_string()), published: None, published_identity: None });
                }
            }
        }
        // A terminal delivery stays schedulable after its directory is durably gone.
        let mut retired = HashSet::new();
        for (id, row) in self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.iter() {
            if result.iter().any(|job| job.id == *id) { continue; }
            if self.retirement_absent(id)? { retired.insert(id.clone()); }
            result.push(SaveStatus { id: id.clone(), stage: SaveStage::Complete, name: row.display_name.clone(),
                started_at_ms: row.started_at_ms, duration_ms: row.duration_ms, error: None,
                published: Some(row.key.clone()), published_identity: Some(row.identity.clone()) });
        }
        let present = self.ids()?.into_iter().collect::<HashSet<_>>();
        self.root.sync()?;
        if self.ids()?.into_iter().collect::<HashSet<_>>() != present { return Err(changed("save membership changed during recovery")); }
        let mut pending = self.known_pending.lock().map_err(|_| changed("save pending registry poisoned"))?;
        pending.retain(|id| !retired.contains(id) && (present.contains(id) || owned.contains(id)));
        let pending_count = pending.len();
        let capacity_count = present.len();
        Ok(SaveRecovery { pending_count, capacity_count, jobs: result, owned, authoritative, retired })
    }
    pub fn reserve_job(&self, id: &str) -> io::Result<SaveTicket> {
        if !uuid_valid(id) { return Err(invalid("invalid save job ID")); }
        let _journals = self.journal_lock()?;
        if !self.active.lock().map_err(|_| changed("save ownership lock poisoned"))?.insert(id.to_owned()) {
            return Err(busy("save already has a worker owner"));
        }
        Ok(SaveTicket { ids: self.active.clone(), id: id.to_owned() })
    }
    fn retirement_absent(&self, id: &str) -> io::Result<bool> {
        match self.directory(id) {
            Ok(dir) => { if !dir.names()?.is_empty() { return Ok(false); } self.root.rmdir(&dir)?; }
            Err(error) if error.kind() == io::ErrorKind::NotFound => self.root.sync()?,
            Err(error) => return Err(error),
        }
        self.confirm_retired_absence(id)
    }
    fn confirm_retired_absence(&self, id: &str) -> io::Result<bool> {
        match self.directory(id) {
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                self.root.current()?;
                self.known_pending.lock().map_err(|_| changed("save pending registry poisoned"))?.remove(id);
                Ok(true)
            }
            Err(error) => Err(error), Ok(_) => Ok(false),
        }
    }
    /// Interrupted admission cleanup only. Accepted queued saves are durable jobs,
    /// not UI cancellation targets.
    pub fn cancel(&self, id: &str) -> io::Result<bool> {
        let _journals = self.journal_lock()?;
        if self.active.lock().map_err(|_| changed("save ownership lock poisoned"))?.contains(id) {
            return Ok(false);
        }
        let dir = self.directory(id)?;
        let mut manifest = self.read(&dir, id)?;
        if !matches!(manifest.stage, SaveStage::Pinning | SaveStage::Cancelled) {
            return Ok(false);
        }
        manifest.stage = SaveStage::Cancelled;
        self.write(&dir, &manifest)?;
        self.retire(&dir, &manifest)?;
        Ok(true)
    }
    pub fn materialize(&self, library: &Library, id: &str, progress: &mut dyn FnMut(f32),
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        Ok(self.materialize_reserved(library, self.reserve_job(id)?, progress, check)?.recording)
    }
    pub fn materialize_reserved(&self, library: &Library, ticket: SaveTicket, progress: &mut dyn FnMut(f32),
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<SaveCompletion>
    {
        if !Arc::ptr_eq(&ticket.ids, &self.active) || !self.active.lock()
            .map_err(|_| changed("save ownership lock poisoned"))?.contains(&ticket.id)
        { return Err(changed("save ticket belongs to another coordinator")); }
        let id = ticket.id.as_str();
        let _worker = self.work.lock().map_err(|_| changed("save materializer lock poisoned"))?;
        if let Some(recording) = self.completed.lock().map_err(|_| changed("save completion lock poisoned"))?
            .iter().find(|(completed, _)| completed == id).map(|(_, row)| row.clone())
        { return Ok(SaveCompletion { recording, fresh: false }); }
        let retiring = self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.get(id).cloned();
        if let Some(row) = retiring {
            let _journals = self.journal_lock()?;
            if self.retirement_absent(id)? {
                self.remember_completion(id, &row)?;
                self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.remove(id);
                progress(1.0);
                return Ok(SaveCompletion { recording: row, fresh: true });
            }
        }
        let (dir, mut manifest) = {
            let _journals = self.journal_lock()?;
            let dir = self.directory(id)?;
            let manifest = self.read(&dir, id)?;
            if matches!(manifest.stage, SaveStage::Pinning | SaveStage::Cancelled) { return Err(changed("save was not admitted")); }
            (dir, manifest)
        };
        // Preserve the exact pre-publication authority so a failed first attempt
        // to persist the returned URI can be retried without adopting another job.
        let mut publication_prior = None;
        match self.run(library, &dir, &mut manifest, &mut publication_prior, progress, check) {
            Ok(recording) => {
                self.remember_completion(id, &recording)?;
                self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.remove(id);
                Ok(SaveCompletion { recording, fresh: true })
            }
            Err(primary) => {
                let report = (|| -> io::Result<Option<Recording>> {
                    let _journals = self.journal_lock()?;
                    let retiring = self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.get(id).cloned();
                    if let Some(row) = retiring { if self.retirement_absent(id)? { return Ok(Some(row)); } }
                    if dir.probe("manifest")?.is_none() { return Ok(None); }
                    let mut durable = self.read(&dir, id)?;
                    if let Some(prior) = &publication_prior {
                        let same_authority = |a: &Manifest, b: &Manifest, published: bool| -> io::Result<bool> {
                            let mut a = a.clone(); let mut b = b.clone();
                            a.error.clear(); b.error.clear();
                            if published {
                                if !matches!(a.stage, SaveStage::Published | SaveStage::Complete) ||
                                    !matches!(b.stage, SaveStage::Published | SaveStage::Complete) { return Ok(false); }
                                a.stage = SaveStage::Published; b.stage = SaveStage::Published;
                            }
                            Ok(encode_manifest(&a)? == encode_manifest(&b)?)
                        };
                        // read() first settles a valid .new. Only the exact old
                        // PUBLISHING receipt or this same published handoff may
                        // be replaced by the latest in-memory publication receipt.
                        if !same_authority(&durable, prior, false)? && !same_authority(&durable, &manifest, true)? {
                            return Err(changed("save publication diagnostic found conflicting durable authority"));
                        }
                        durable = manifest.clone();
                    }
                    durable.error = primary.to_string().chars().take(2048).collect();
                    self.write(&dir, &durable)?;
                    Ok(None)
                })();
                match report {
                    Ok(Some(row)) => {
                        self.remember_completion(id, &row)?;
                        self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.remove(id);
                        progress(1.0);
                        Ok(SaveCompletion { recording: row, fresh: true })
                    }
                    Ok(None) => Err(primary),
                    Err(secondary) => super::filesystem::finish(Err(primary), Err(secondary)),
                }
            }
        }
    }
    fn remember_completion(&self, id: &str, recording: &Recording) -> io::Result<()> {
        let mut completed = self.completed.lock().map_err(|_| changed("save completion lock poisoned"))?;
        completed.push_back((id.to_owned(), recording.clone()));
        if completed.len() > MAX_SAVE_JOBS { completed.pop_front(); }
        Ok(())
    }
    fn prove_interrupted_write(&self, library: &Library, dir: &Dir, record: &Manifest, target: &Target,
        check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Option<Proof>>
    {
        if matches!(library.media.state(&target.key)?, super::Observation::Missing) { return Ok(None); }
        let native = target.key.storage == StorageType::File || target.staging_identity.starts_with("documentfd:");
        if !native && record.request.container == ExportFormat::Flac { return Ok(None); }
        if target.staging_identity.trim().is_empty() { return Ok(None); }
        let mut read = library.media.read_preferred(&target.key, None, Some(&target.staging_identity), false)?;
        let result = (|| {
            if read.name() != target.staging_name || !super::media::same_object(target.key.storage, &target.staging_identity, read.identity()) {
                return Err(changed("interrupted output lost creation ownership"));
            }
            read.ensure_seekable_checked(check)?;
            let (byte_count, sha256) = super::filesystem::hash_file(&read.file, check)?;
            let proof = Proof { identity: read.identity().to_owned(), digest: AudioFingerprint { byte_count, sha256 } };
            if native || (byte_count == 0 && identity_matches(target.key.storage, &target.staging_identity, &proof.identity)) {
                return Ok(Some(proof));
            }
            let mut header = audio::wav::header(record.request.format, 0)?;
            if byte_count <= header.len() as u64 || (byte_count - header.len() as u64) % width(&record.request.format) != 0 {
                return Ok(None);
            }
            read.file.read_exact_at(&mut header, 0)?;
            if !matches_wav_prefix(&self.no_backup, dir, record, &header, &proof.digest, check)? {
                return Err(changed("interrupted WAV does not match its pinned output prefix"));
            }
            Ok(Some(proof))
        })();
        read.finish_result(result)
    }
    fn commit(&self, dir: &Dir, manifest: &Manifest) -> io::Result<()> {
        let _journals = self.journal_lock()?;
        self.write(dir, manifest)
    }
    fn run(&self, library: &Library, dir: &Dir, record: &mut Manifest, publication_prior: &mut Option<Manifest>,
        progress: &mut dyn FnMut(f32), check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Recording>
    {
        use SaveStage::*;
        let mut committed = || Ok(());
        let claimed = matches!(record.stage, Publishing | Published | Complete) ||
            (record.stage == Failed && record.output.as_ref().is_some_and(|output| !output.staging) && record.proof.is_some());
        let check = if claimed { &mut committed as &mut dyn FnMut() -> io::Result<()> } else { check };
        check()?;
        if record.stage == Failed {
            record.stage = match (&record.output, &record.proof, record.creation_name.is_empty()) {
                (Some(o), Some(_), _) if !o.staging => Published,
                (Some(o), _, _) if o.staging => Writing,
                (None, None, false) => Writing,
                (None, None, true) => Queued,
                _ => return Err(invalid("failed save has ambiguous output ownership")),
            };
            self.commit(dir, record)?;
        }
        if record.stage == Writing {
            if let Some(output) = record.output.clone() {
                library.preserve_interrupted_staging(&output, &record.request.destination)?;
                let absent = matches!(library.media.state(&output.key)?, super::Observation::Missing);
                let proof = match record.proof.clone() {
                    Some(proof) => Some(proof),
                    None => self.prove_interrupted_write(library, dir, record, &output, check)?,
                };
                if let Some(proof) = proof {
                    if record.proof.is_none() { record.proof = Some(proof.clone()); self.commit(dir, record)?; }
                    library.discard_verified_staging(&output, &proof, check)?;
                } else if !absent { self.archive(dir, record)?; }
            } else if !record.creation_name.is_empty() &&
                !library.creation_absent(&record.request.destination, &record.creation_name)?
            {
                return Err(changed("interrupted staging creation still occupies its exact slot"));
            }
            record.output = None;
            record.proof = None;
            record.creation_name.clear();
            record.stage = Queued;
            record.error.clear();
            self.commit(dir, record)?;
        }
        if record.stage == Queued {
            pins::verify_sources(&self.no_backup, dir, &record.id, &record.pins, check)?;
            progress(0.1);
            let request = record.request.clone();
            let limit = frame_limit(request.container, request.format, request.flac_compression)?;
            let runs = plan_runs(&record.groups[0], request.format.sample_rate)?;
            let total = runs.last().map_or(0, |run| run.end_frame).min(limit);
            if total == 0 { return Err(invalid("selected history emits no frames")); }
            record.creation_name = library.stage_name(&request.name, &record.id)?;
            record.stage = Writing;
            record.error.clear();
            self.commit(dir, record)?;
            let creation_name = record.creation_name.clone();
            let started = record.started;
            let (output, descriptor) = library.create_stage(&request.destination, &creation_name, &request.name, started,
                request.container.mime_type(), &mut |output| {
                    record.output = Some(output.clone());
                    self.commit(dir, record)
                })?;
            let encoded = (|| {
                let mut writer = EncoderFile::new(&descriptor, request.container, request.format, request.flac_compression, total)?;
                let mut produced = 0;
                materialize_pcm(&self.no_backup, dir, record, &runs, limit, check, &mut |bytes, check| {
                    writer.write_checked(bytes, check)?;
                    produced += bytes.len() as u64 / width(&request.format);
                    progress(0.1 + 0.55 * (produced as f64 / total as f64).min(1.) as f32);
                    Ok(())
                })?;
                if produced != total { return Err(invalid("save PCM count disagrees with frame plan")); }
                let encoded = writer.finish(check)?;
                let layout = encoded.layout();
                if layout.frames != total || layout.format != request.format {
                    return Err(invalid("encoded save geometry disagrees with frame plan"));
                }
                Ok(encoded)
            })();
            let encoded = match encoded {
                Ok(encoded) => encoded,
                Err(primary) => return super::filesystem::finish(Err(primary), descriptor.finish()),
            };
            progress(0.7);
            let proof = library.verify_encoded(&output, descriptor, &encoded, check)?;
            progress(0.8);
            pins::verify_sources(&self.no_backup, dir, &record.id, &record.pins, check)?;
            record.duration_ms = duration_ms(encoded.layout().frames, encoded.layout().format);
            record.proof = Some(proof);
            record.stage = Verified;
            self.commit(dir, record)?;
        }
        let stage_key = record.output.as_ref().filter(|o| o.staging).map(|o| o.key.clone());
        let _stage_owner = stage_key.as_ref().map(|key| library.reserve_output(key)).transpose()?;
        let mut output_owner = None;
        if matches!(record.stage, Verified | Publishing) {
            let output = record.output.clone().ok_or_else(|| invalid("missing save staging target"))?;
            let proof = record.proof.clone().ok_or_else(|| invalid("missing save staging digest"))?;
            let resume = record.stage == Publishing;
            progress(0.9);
            let job = record.id.clone();
            library.remember_verified(&output, &proof, Some(&job))?;
            let (target, proof) = library.publish_stage(&output, &proof, resume, &mut |exact| {
                record.stage = Publishing;
                record.output = Some(exact.clone());
                self.commit(dir, record)
            }, check)?;
            *publication_prior = Some(record.clone());
            record.output = Some(target);
            record.proof = Some(proof);
            record.stage = Published;
            let published_key = &record.output.as_ref().ok_or_else(|| invalid("published save lacks output"))?.key;
            if stage_key.as_ref() != Some(published_key) {
                output_owner = match library.reserve_output(published_key) {
                    Ok(owner) => Some(owner),
                    Err(primary) => return super::filesystem::finish(Err(primary), self.commit(dir, record)),
                };
            }
            self.commit(dir, record)?;
        }
        if !matches!(record.stage, Published | Complete) {
            return Err(invalid("save has no published ownership"));
        }
        let mut target = record.output.clone().ok_or_else(|| invalid("published save lacks output"))?;
        let mut proof = record.proof.clone().ok_or_else(|| invalid("published save lacks digest"))?;
        if output_owner.is_none() && stage_key.as_ref() != Some(&target.key) {
            output_owner = Some(library.reserve_output(&target.key)?);
        }
        // Past publication no UI cancellation is permitted to strand a valid receipt.
        let check = &mut || Ok(());
        let current = library.published_save_proof(&target, &proof, check)?;
        if proof.identity != current.identity {
            *publication_prior = Some(record.clone());
            proof = current.clone();
            target.published_identity = proof.identity.clone();
            record.output = Some(target.clone());
            record.proof = Some(proof.clone());
            self.commit(dir, record)?;
        }
        let mut read = library.media.read_publication(&target.key, Some(&proof.identity), true)?;
        let layout = (|| {
            let layout = inspect(&mut read.file, check)?;
            if layout.container != record.request.container || layout.format != record.request.format ||
                duration_ms(layout.frames, layout.format) != record.duration_ms
            { return Err(changed("published save geometry changed")); }
            Ok(layout)
        })();
        let layout = read.finish_result(layout)?;
        let row = library.recording_for(&target, &proof, layout);
        let registration = library.register(&row, &[])?;
        progress(0.96);
        library.finish_copies(&row, registration, check)?;
        record.stage = Complete;
        record.error.clear();
        self.commit(dir, record)?;
        library.finish_save_markers(&record.id, &row, &current, check)?;
        progress(0.98);
        self.retiring.lock().map_err(|_| changed("save retirement lock poisoned"))?.insert(record.id.clone(), row.clone());
        {
            let _journals = self.journal_lock()?;
            self.retire(dir, record)?;
        }
        drop(output_owner);
        progress(1.0);
        Ok(row)
    }
    fn retire(&self, dir: &Dir, record: &Manifest) -> io::Result<()> {
        if !matches!(record.stage, SaveStage::Complete | SaveStage::Cancelled) { return Err(invalid("live save cannot release pins")); }
        self.read(dir, &record.id)?;
        let stamp = dir.probe("manifest")?.ok_or_else(|| changed("terminal save receipt disappeared"))?;
        let bytes = read_regular(dir, "manifest", MAX_STATE)?.ok_or_else(|| changed("terminal save receipt disappeared"))?;
        let durable = decode_manifest(&bytes, &record.id)?;
        if durable.stage != record.stage || durable.request != record.request || durable.output != record.output ||
            durable.proof != record.proof || durable.pins != record.pins ||
            dir.probe("manifest.new")?.is_some() || dir.probe("manifest")? != Some(stamp)
        { return Err(changed("save terminal receipt changed")); }
        pins::release(&self.no_backup, dir, &record.id, &record.pins, record.stage == SaveStage::Cancelled)?;
        if dir.probe("manifest.new")?.is_some() || dir.probe("manifest")? != Some(stamp) {
            return Err(changed("terminal save receipt lost ownership"));
        }
        dir.unlink("manifest", stamp)?;
        self.root.rmdir(dir)?;
        if !self.confirm_retired_absence(&record.id)? { return Err(changed("retired save reservation reappeared")); }
        Ok(())
    }
}
pub(super) fn read_pin_plan(no_backup: &Dir, id: &str) -> io::Result<Vec<PinProof>> {
    if !uuid_valid(id) { return Err(invalid("invalid interrupted save ID")); }
    no_backup.current()?;
    let root = no_backup.sub(ROOT, false)?;
    let dir = root.sub(id, false)?;
    if dir.probe("manifest.new")?.is_some() { return Err(changed("interrupted pin plan may have newer authority")); }
    let stamp = dir.probe("manifest")?.ok_or_else(|| changed("interrupted pin plan is missing"))?;
    let bytes = read_regular(&dir, "manifest", MAX_STATE)?.ok_or_else(|| changed("interrupted pin plan is missing"))?;
    let plan = decode_manifest(&bytes, id)?;
    if !matches!(plan.stage, SaveStage::Pinning | SaveStage::Cancelled) || !plan.creation_name.is_empty() ||
        plan.output.is_some() || plan.proof.is_some() || dir.probe("manifest.new")?.is_some() {
        return Err(invalid("save has no interrupted pin plan authority"));
    }
    if dir.probe("manifest")? != Some(stamp) { return Err(changed("interrupted pin plan changed")); }
    no_backup.current()?; root.current()?; dir.current()?;
    Ok(plan.pins)
}

//! The durable reference batch, not a path or a lease alone, owns finalized PCM.
use super::{busy, changed, invalid};
use super::chunks::{crc_file, read_header, CHUNK_PAYLOAD_BYTES};
use super::filesystem::{absolute, close_file, read_regular, stat_identity, Dir, Stamp};
use super::wire::*;
use std::{collections::{BTreeMap, HashSet}, fs::File, io::{self, Write},
    ops::Deref, path::{Path, PathBuf}, sync::{Mutex, MutexGuard}};

static LOCK: Mutex<()> = Mutex::new(());
const DIR: &str = "durable-pcm-refs";
const MAGIC: u32 = 0x52565052;
// Registered while holding mutation(); removal never acquires mutation(), so a
// terminal descriptor close cannot invert the store/reference lock order.
static HOLDS: Mutex<BTreeMap<(PathBuf, PathBuf), usize>> = Mutex::new(BTreeMap::new());
pub(super) fn mutation() -> io::Result<MutexGuard<'static, ()>> {
    LOCK.lock().map_err(|_| changed("PCM reference lock poisoned"))
}
#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct PinProof {
    pub name: String, pub identity: String, pub offset: u64, pub bytes: u64, pub checksum: u32,
    pub source: String, pub chunk_dir: String, pub store_dir: String,
}
impl PinProof {
    pub fn valid(&self) -> bool {
        let Some(number) = self.name.strip_prefix("pcm-") else { return false; };
        !number.is_empty() && number.len() <= 5 && number.bytes().all(|b| b.is_ascii_digit()) &&
            !self.identity.trim().is_empty() && self.identity.len() <= 512 &&
            self.bytes > 0 && self.bytes <= CHUNK_PAYLOAD_BYTES && self.offset <= MAX_SIGNED - self.bytes &&
            (self.source.is_empty() || (stat_identity(&self.identity).is_some() && checked_source(&self.source).is_ok() &&
                self.chunk_dir.starts_with("dirstat:") && self.store_dir.starts_with("dirstat:") &&
                self.chunk_dir.len() <= 512 && self.store_dir.len() <= 512))
    }
    pub fn write(&self, out: &mut Encoder, version: u32) -> io::Result<()> {
        if !self.valid() { return Err(invalid("unsafe PCM pin")); }
        out.text(&self.name)?; out.text(&self.identity)?; out.long(self.offset)?;
        out.long(self.bytes)?; out.int(self.checksum)?;
        if version >= 2 { out.text(&self.source)?; out.text(&self.chunk_dir)?; out.text(&self.store_dir)?; }
        Ok(())
    }
    pub fn read(input: &mut Decoder<'_>, version: u32) -> io::Result<Self> {
        let mut proof = Self { name: input.text()?, identity: input.text()?, offset: input.number()?,
            bytes: input.number()?, checksum: input.int()?, source: String::new(),
            chunk_dir: String::new(), store_dir: String::new() };
        if version >= 2 {
            proof.source = input.text()?; proof.chunk_dir = input.text()?; proof.store_dir = input.text()?;
        }
        if proof.valid() { Ok(proof) } else { Err(invalid("invalid PCM reference proof")) }
    }
}
pub(super) fn checked_source(source: &str) -> io::Result<&Path> {
    let path = Path::new(source);
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
    if source.len() > 8192 || source.contains(['\n','\r']) || !absolute(path) ||
        path.parent().and_then(Path::file_name).is_none_or(|s| s != "chunks") ||
        name.parse::<u32>().ok().is_none_or(|id| id.to_string() != name)
    { return Err(invalid("unsafe PCM source path")); }
    Ok(path)
}
fn source_parent(journal_parent: &Dir, store_path: &Path) -> io::Result<Dir> {
    journal_parent.current()?;
    let parent = store_path.parent().ok_or_else(|| invalid("PCM store has no parent"))?;
    if parent == journal_parent.path { return Ok(journal_parent.clone()); }
    if journal_parent.path.file_name().is_some_and(|name| name == "no_backup") {
        let app_path = journal_parent.path.parent().ok_or_else(|| invalid("save parent has no application directory"))?;
        if parent == app_path.join("files") {
            let app = Dir::open(app_path)?;
            if app.sub("no_backup", false)?.identity() != journal_parent.identity() {
                return Err(changed("save application directory changed"));
            }
            let files = app.sub("files", false)?;
            journal_parent.current()?;
            return Ok(files);
        }
    }
    Err(invalid("PCM source is outside the save application"))
}
fn source_dirs(journal_parent: &Dir, proof: &PinProof) -> io::Result<(Dir, Dir)> {
    let path = checked_source(&proof.source)?;
    let chunk_path = path.parent().unwrap();
    let store_path = chunk_path.parent().unwrap();
    let parent = source_parent(journal_parent, store_path)?;
    let root = parent.sub(store_path.file_name().and_then(|name| name.to_str())
        .ok_or_else(|| invalid("PCM store name"))?, false)?;
    let chunks = root.sub("chunks", false)?;
    if root.identity() != proof.store_dir || chunks.identity() != proof.chunk_dir {
        return Err(changed("PCM reference directory identity changed"));
    }
    Ok((root, chunks))
}
fn job_directory(journal_parent: &Dir, directory: &Dir, id: &str) -> io::Result<()> {
    if !uuid_valid(id) || directory.path != journal_parent.path.join("durable-saves").join(id) {
        return Err(invalid("PCM reference job is outside its journal"));
    }
    let root = journal_parent.sub("durable-saves", false)?;
    if root.sub(id, false)?.identity() != directory.identity() { return Err(changed("PCM reference job changed")); }
    directory.current()
}
fn grouped(proofs: &[PinProof]) -> io::Result<BTreeMap<PathBuf, Vec<&PinProof>>> {
    let mut groups = BTreeMap::<PathBuf, Vec<&PinProof>>::new();
    for proof in proofs.iter().filter(|p| !p.source.is_empty()) {
        let path = checked_source(&proof.source)?;
        groups.entry(path.parent().unwrap().parent().unwrap().to_owned()).or_default().push(proof);
    }
    Ok(groups)
}
fn bound_dir(root: &Dir, chunks: &Dir, proof: &PinProof) -> bool {
    root.identity() == proof.store_dir && chunks.identity() == proof.chunk_dir &&
        Path::new(&proof.source).parent() == Some(chunks.path.as_path())
}
fn name(id: &str) -> String { format!("batch-{id}") }
fn encode(id: &str, proofs: &[&PinProof]) -> io::Result<Vec<u8>> {
    if !uuid_valid(id) || proofs.is_empty() || proofs.len() > MAX_OBJECTS { return Err(invalid("PCM batch limits")); }
    let mut out = Encoder::new();
    out.int(MAGIC)?; out.int(1)?; out.text(id)?; out.int(proofs.len() as u32)?;
    let (mut paths, mut names) = (HashSet::new(), HashSet::new());
    for proof in proofs {
        if proof.source.is_empty() || !paths.insert(proof.source.as_str()) || !names.insert(proof.name.as_str()) {
            return Err(invalid("duplicate/legacy proof in PCM batch"));
        }
        proof.write(&mut out, 2)?;
    }
    Ok(out.finish())
}
fn decode(id: &str, bytes: &[u8]) -> io::Result<Vec<PinProof>> {
    let mut input = Decoder::checked(bytes)?;
    if input.int()? != MAGIC || input.int()? != 1 || input.text()? != id { return Err(invalid("PCM batch identity")); }
    let count = input.count(MAX_OBJECTS)?;
    if count == 0 { return Err(invalid("empty PCM batch")); }
    let mut result = Vec::with_capacity(count);
    let (mut paths, mut names) = (HashSet::new(), HashSet::new());
    for _ in 0..count {
        let p = PinProof::read(&mut input, 2)?;
        if p.source.is_empty() || !paths.insert(p.source.clone()) || !names.insert(p.name.clone()) {
            return Err(invalid("duplicate/legacy proof in PCM batch"));
        }
        result.push(p);
    }
    input.eof()?;
    Ok(result)
}
fn legacy_marker(id: &str, proof: &PinProof) -> Vec<u8> {
    format!("reverb-pcm-reference-v1\n{id}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n{}\n", proof.name,
        proof.source, proof.identity, proof.offset, proof.bytes, proof.checksum as i32,
        proof.chunk_dir, proof.store_dir).into_bytes()
}

pub(super) fn publish_batches(journal_parent: &Dir, id: &str, proofs: &[PinProof]) -> io::Result<()> {
    let _guard = mutation()?;
    if !uuid_valid(id) { return Err(invalid("invalid PCM reference job")); }
    let job = journal_parent.sub("durable-saves", false)?.sub(id, false)?;
    job_directory(journal_parent, &job, id)?;
    for group in grouped(proofs)?.into_values() {
        let (root, chunks) = source_dirs(journal_parent, group[0])?;
        for proof in &group {
            let leaf = checked_source(&proof.source)?.file_name().unwrap().to_str().unwrap();
            if !bound_dir(&root, &chunks, proof) ||
                chunks.probe(leaf)?.is_none_or(|s| !s.matches(&proof.identity) || s.len != proof.offset + proof.bytes)
            { return Err(changed("PCM changed before pin publication")); }
        }
        let refs = root.sub(DIR, true)?;
        let final_name = name(id);
        let pending = format!("{final_name}.pending");
        let data = encode(id, &group)?;
        if refs.probe(&final_name)?.is_some() { return Err(changed("PCM reference batch already exists")); }
        let mut output = refs.reserve_file(&pending)?;
        let published = (|| {
            output.write_all(&data)?;
            output.sync_all()?;
            let before = refs.bound(&pending, &output)?;
            match refs.move_to(&pending, &refs, &final_name, false) {
                Err(e) if super::filesystem::unsupported_move(&e) && refs.probe(&final_name)?.is_none() =>
                    refs.move_to(&pending, &refs, &final_name, true)?,
                other => other?,
            }
            if !refs.bound(&final_name, &output)?.same_object(before) ||
                read_regular(&refs, &final_name, MAX_STATE)?.as_deref() != Some(data.as_slice())
            { return Err(changed("PCM reference changed after publication")); }
            refs.sync()?; root.sync()?; chunks.sync()?;
            for proof in &group {
                let leaf = checked_source(&proof.source)?.file_name().unwrap().to_str().unwrap();
                if chunks.probe(leaf)?.is_none_or(|s| !s.matches(&proof.identity) || s.len != proof.offset + proof.bytes) {
                    return Err(changed("PCM source changed during reference publication"));
                }
            }
            journal_parent.current()?; job.current()
        })();
        close_result(output, published)?;
    }
    Ok(())
}

pub(super) struct Membership { all: bool, ids: HashSet<u32> }
impl Membership {
    pub fn contains(&self, id: u32) -> bool { self.all || self.ids.contains(&id) }
    pub fn is_unknown(&self) -> bool { self.all }
}
pub(super) fn protected(journal_parent: &Dir, root: &Dir, chunks: &Dir, id: u32) -> io::Result<bool> {
    Ok(membership(journal_parent, root, chunks)?.contains(id))
}
/// Caller holds mutation(), including while using the returned membership.
pub(super) fn membership(journal_parent: &Dir, root: &Dir, chunks: &Dir) -> io::Result<Membership> {
    let mut result = Membership { all: false, ids: HashSet::new() };
    source_parent(journal_parent, &root.path)?.current()?;
    root.current()?; chunks.current()?;
    if chunks.path != root.path.join("chunks") { return Err(invalid("PCM membership directory mismatch")); }
    for (_, source) in HOLDS.lock().map_err(|_| changed("PCM verification holds poisoned"))?.keys() {
        if source.parent() == Some(chunks.path.as_path()) {
            let id = source.file_name().and_then(|n| n.to_str()).and_then(|n| n.parse().ok())
                .ok_or_else(|| invalid("held PCM source ID"))?;
            result.ids.insert(id);
        }
    }
    let refs = match root.sub(DIR, false) {
        Ok(dir) => dir,
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            missing_reference_root(root)?;
            return Ok(result);
        }
        Err(e) => return Err(e),
    };
    // Also completes the barrier if a previous terminal unlink was visible but its fsync failed.
    refs.sync()?;
    let mut batches = 0;
    for entry in refs.entries()? {
        let entry = entry?;
        let entry_name = entry.file_name();
        let Some(n) = entry_name.to_str() else { result.all = true; break; };
        if let Some(tail) = n.strip_prefix("batch-") {
            batches += 1;
            let (id, pending) = tail.strip_suffix(".pending").map_or((tail, false), |id| (id, true));
            if !uuid_valid(id) || batches > super::save::MAX_SAVE_JOBS { result.all = true; break; }
            let stamp = refs.probe(n)?.ok_or_else(|| changed("PCM reference disappeared during membership scan"))?;
            let data = read_regular(&refs, n, MAX_STATE)?;
            let Some(data) = data else { return Err(changed("PCM reference disappeared during membership scan")); };
            let decoded = if !pending { decode(id, &data) } else { (|| {
                if data.len() < 8 + 2 + id.len() + 4 || refs.probe(&name(id))?.is_some() {
                    return Err(invalid("unowned pending PCM reference"));
                }
                let plan = super::save::read_pin_plan(journal_parent, id)?;
                let mut proofs = Vec::new();
                for proof in &plan {
                    if !proof.source.is_empty() && checked_source(&proof.source)?.parent() == Some(chunks.path.as_path()) {
                        if !bound_dir(root, chunks, proof) { return Err(changed("interrupted PCM plan directory changed")); }
                        proofs.push(proof);
                    }
                }
                let expected = encode(id, &proofs)?;
                if data.len() >= expected.len() || !expected.starts_with(&data) || refs.probe(&name(id))?.is_some() {
                    return Err(invalid("pending PCM reference is not its interrupted plan prefix"));
                }
                Ok(proofs.into_iter().cloned().collect())
            })() };
            let Ok(proofs) = decoded else { result.all = true; break; };
            if refs.probe(n)? != Some(stamp) { return Err(changed("PCM reference changed during membership scan")); }
            for proof in proofs {
                if !bound_dir(root, chunks, &proof) { result.all = true; break; }
                let path = checked_source(&proof.source)?;
                result.ids.insert(path.file_name().unwrap().to_str().unwrap().parse().map_err(|_| invalid("PCM pin ID"))?);
            }
        } else if let Ok(id) = n.parse::<u32>() {
            if id.to_string() != n { result.all = true; break; }
            let legacy = refs.sub(n, false)?;
            // An earlier legacy unlink may be visible but still lack its child barrier.
            legacy.sync()?;
            if legacy.entries()?.next().transpose()?.is_some() { result.ids.insert(id); }
        } else { result.all = true; break; }
    }
    refs.current()?;
    Ok(result)
}

fn missing_reference_root(root: &Dir) -> io::Result<()> {
    root.sync()?;
    match root.sub(DIR, false) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => root.current(),
        Err(e) => Err(e),
        Ok(_) => Err(changed("PCM reference root appeared during absence barrier")),
    }
}

struct PinHold { key: (PathBuf, PathBuf) }
impl PinHold {
    fn acquire(job: &Dir, source: PathBuf) -> io::Result<Self> {
        let key = (job.path.clone(), source);
        let mut holds = HOLDS.lock().map_err(|_| changed("PCM verification holds poisoned"))?;
        let count = holds.entry(key.clone()).or_default();
        *count = count.checked_add(1).ok_or_else(|| invalid("PCM verification hold overflow"))?;
        Ok(Self { key })
    }
}
impl Drop for PinHold {
    fn drop(&mut self) {
        if let Ok(mut holds) = HOLDS.lock() {
            if let Some(count) = holds.get_mut(&self.key) {
                *count -= 1;
                if *count == 0 { holds.remove(&self.key); }
            }
        }
    }
}
struct Reference { directory: Dir, name: String, stamp: Stamp }
impl Reference {
    fn current(&self) -> io::Result<()> {
        if self.directory.probe(&self.name)? != Some(self.stamp) { return Err(changed("held PCM reference changed")); }
        Ok(())
    }
}
fn reference(root: &Dir, id: &str, proof: &PinProof) -> io::Result<Reference> {
    let refs = root.sub(DIR, false)?;
    let batch = name(id);
    if let Some(stamp) = refs.probe(&batch)? {
        let data = read_regular(&refs, &batch, MAX_STATE)?.ok_or_else(|| changed("PCM batch vanished before verification"))?;
        if !decode(id, &data)?.iter().any(|candidate| candidate == proof) || refs.probe(&batch)? != Some(stamp) {
            return Err(changed("PCM batch no longer owns source"));
        }
        return Ok(Reference { directory: refs, name: batch, stamp });
    }
    if refs.probe(&format!("{batch}.pending"))?.is_some() {
        return Err(changed("pending PCM batch cannot fall back to legacy authority"));
    }
    // Finish any failed batch-unlink barrier before selecting legacy authority.
    refs.sync()?;
    if refs.probe(&batch)?.is_some() || refs.probe(&format!("{batch}.pending"))?.is_some() {
        return Err(changed("PCM batch appeared during legacy authority selection"));
    }
    let leaf = checked_source(&proof.source)?.file_name().unwrap().to_str().unwrap();
    let legacy = refs.sub(leaf, false)?;
    let stamp = legacy.probe(id)?.ok_or_else(|| changed("legacy PCM reference is missing"))?;
    if read_regular(&legacy, id, MAX_STATE)?.as_deref() != Some(legacy_marker(id, proof).as_slice()) || legacy.probe(id)? != Some(stamp) {
        return Err(changed("legacy PCM reference changed"));
    }
    Ok(Reference { directory: legacy, name: id.to_owned(), stamp })
}
#[derive(Debug)]
struct PinCloseError { primary: io::Error, close: io::Error }
impl std::fmt::Display for PinCloseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; PCM descriptor close: {}", self.primary, self.close)
    }
}
impl std::error::Error for PinCloseError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn close_result(file: File, primary: io::Result<()>) -> io::Result<()> {
    match (primary, close_file(file)) {
        (Err(primary), Err(close)) => Err(io::Error::new(primary.kind(), PinCloseError { primary, close })),
        (Err(primary), _) => Err(primary),
        (Ok(()), result) => result,
    }
}
fn verify_payload(file: &File, proof: &PinProof, stamp: Stamp) -> io::Result<()> {
    // Creating/retiring a legacy hard link changes ctime legitimately. Bind the
    // same object to one fresh complete revision and verify every payload byte.
    if !stat_identity(&proof.identity).is_some_and(|s| (s.0, s.1) == (stamp.dev, stamp.ino)) ||
        stamp.len != proof.offset + proof.bytes ||
        !read_header(file)?.is_some_and(|g| g.finalized && g.offset == proof.offset && g.bytes == proof.bytes && g.checksum == proof.checksum) ||
        crc_file(file, proof.offset, proof.bytes)? != proof.checksum {
        return Err(changed("saved PCM source failed exact identity or checksum"));
    }
    Ok(())
}

/// Explicit finish reports terminal close failures. The fallback drop still
/// closes the descriptor before releasing its source hold during unwinding.
#[must_use = "finish the verified PCM descriptor to observe close failures"]
pub(super) struct VerifiedPin {
    file: Option<File>, journal_parent: Dir, job_dir: Dir, store: Option<Dir>, parent: Dir,
    leaf: String, stamp: Stamp, reference: Option<Reference>, _hold: PinHold,
}
impl Deref for VerifiedPin {
    type Target = File;
    fn deref(&self) -> &File { self.file.as_ref().expect("owned PCM descriptor") }
}
impl VerifiedPin {
    pub(super) fn check(&self) -> io::Result<()> {
        self.journal_parent.current()?; self.job_dir.current()?;
        if let Some(store) = &self.store { store.current()?; }
        if let Some(reference) = &self.reference { reference.current()?; }
        if self.parent.bound(&self.leaf, self)? != self.stamp { return Err(changed("held PCM source changed")); }
        Ok(())
    }
    fn finish_result(mut self, primary: io::Result<()>) -> io::Result<()> {
        close_result(self.file.take().unwrap(), primary)
    }
    pub(super) fn finish(self) -> io::Result<()> {
        let result = self.check();
        self.finish_result(result)
    }
}
impl Drop for VerifiedPin {
    fn drop(&mut self) {
        if let Some(file) = self.file.take() { drop(file); }
    }
}
pub(super) fn verify_sources(journal_parent: &Dir, directory: &Dir, id: &str, proofs: &[PinProof],
    check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>
{
    job_directory(journal_parent, directory, id)?;
    for proof in proofs {
        check()?;
        open_verified(journal_parent, directory, proof)?.finish()?;
    }
    Ok(())
}
pub(super) fn open_verified(journal_parent: &Dir, directory: &Dir, proof: &PinProof) -> io::Result<VerifiedPin> {
    if !proof.valid() { return Err(invalid("invalid PCM pin proof")); }
    let id = directory.path.file_name().and_then(|name| name.to_str()).ok_or_else(|| invalid("PCM job ID"))?;
    let lock = mutation()?;
    job_directory(journal_parent, directory, id)?;
    let (store, parent, leaf, reference) = if proof.source.is_empty() {
        (None, directory.clone(), proof.name.clone(), None)
    } else {
        let (root, chunks) = source_dirs(journal_parent, proof)?;
        let reference = reference(&root, id, proof)?;
        let leaf = checked_source(&proof.source)?.file_name().unwrap().to_str().unwrap().to_owned();
        (Some(root), chunks, leaf, Some(reference))
    };
    let hold = PinHold::acquire(directory, parent.path.join(&leaf))?;
    let file = parent.open_file(&leaf, libc::O_RDONLY)?;
    let stamp = match parent.bound(&leaf, &file) {
        Ok(stamp) => stamp,
        Err(error) => { close_result(file, Err(error))?; unreachable!(); }
    };
    let pin = VerifiedPin { file: Some(file), journal_parent: journal_parent.clone(), job_dir: directory.clone(),
        store, parent, leaf, stamp, reference, _hold: hold };
    drop(lock);
    let result = verify_payload(&pin, proof, stamp).and_then(|_| pin.check());
    if let Err(error) = result { pin.finish_result(Err(error))?; unreachable!(); }
    Ok(pin)
}

pub(super) fn release(journal_parent: &Dir, directory: &Dir, id: &str, proofs: &[PinProof], _cancelled: bool) -> io::Result<()> {
    let _guard = mutation()?;
    job_directory(journal_parent, directory, id)?;
    if proofs.iter().any(|proof| !proof.valid()) { return Err(invalid("invalid PCM release proof")); }
    if HOLDS.lock().map_err(|_| changed("PCM verification holds poisoned"))?.keys().any(|(job, _)| *job == directory.path) {
        return Err(busy("PCM reference verification is still active; cleanup must retry"));
    }
    for group in grouped(proofs)?.into_values() {
        let (root, chunks) = source_dirs(journal_parent, group[0])?;
        if !group.iter().all(|p| bound_dir(&root, &chunks, p)) { return Err(changed("PCM reference location changed")); }
        let refs = match root.sub(DIR, false) {
            Ok(dir) => dir,
            Err(e) if e.kind() == io::ErrorKind::NotFound => { missing_reference_root(&root)?; continue; },
            Err(e) => return Err(e),
        };
        let expected = encode(id, &group)?;
        let mut candidates = [(name(id), None), (format!("batch-{id}.pending"), None)];
        for (candidate, stamp) in &mut candidates {
            let Some(before) = refs.probe(candidate)? else { continue; };
            if read_regular(&refs, candidate, MAX_STATE)?.as_deref() != Some(expected.as_slice()) {
                return Err(changed("PCM reference release proof changed"));
            }
            *stamp = Some(before);
        }
        for (candidate, stamp) in &candidates {
            if refs.probe(candidate)? != *stamp { return Err(changed("PCM reference changed during release preflight")); }
        }
        if candidates.iter().all(|(_, stamp)| stamp.is_none()) {
            let pending = format!("{id}.pending");
            for proof in group {
                let leaf = checked_source(&proof.source)?.file_name().unwrap().to_str().unwrap();
                let legacy = match refs.sub(leaf, false) {
                    Ok(dir) => dir,
                    Err(e) if e.kind() == io::ErrorKind::NotFound => {
                        refs.sync()?;
                        match refs.sub(leaf, false) {
                            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
                            Err(e) => return Err(e),
                            Ok(_) => return Err(changed("legacy PCM directory appeared during absence barrier")),
                        }
                    }
                    Err(e) => return Err(e),
                };
                let expected = legacy_marker(id, proof);
                let mut markers = [(id, None), (pending.as_str(), None)];
                for (candidate, stamp) in &mut markers {
                    let Some(before) = legacy.probe(*candidate)? else { continue; };
                    if read_regular(&legacy, *candidate, MAX_STATE)?.as_deref() != Some(expected.as_slice()) {
                        return Err(changed("legacy PCM marker changed before release"));
                    }
                    *stamp = Some(before);
                }
                for (candidate, stamp) in &markers {
                    if legacy.probe(candidate)? != *stamp { return Err(changed("legacy PCM marker changed during release preflight")); }
                }
                for (candidate, stamp) in markers {
                    if let Some(stamp) = stamp { legacy.unlink(candidate, stamp)?; }
                }
                legacy.sync()?;
                if legacy.probe(id)?.is_some() || legacy.probe(&pending)?.is_some() {
                    return Err(changed("legacy PCM reference reappeared during release"));
                }
            }
        } else {
            for (candidate, stamp) in candidates {
                if let Some(stamp) = stamp { refs.unlink(&candidate, stamp)?; }
            }
        }
        refs.sync()?; root.sync()?;
        if refs.probe(&name(id))?.is_some() || refs.probe(&format!("batch-{id}.pending"))?.is_some() {
            return Err(changed("PCM reference reappeared during release"));
        }
    }
    for proof in proofs.iter().filter(|p| p.source.is_empty()) {
        if let Some(stamp) = directory.probe(&proof.name)? {
            let file = directory.open_file(&proof.name, libc::O_RDONLY)?;
            let verified = (|| {
                if directory.bound(&proof.name, &file)? != stamp { return Err(changed("legacy PCM source changed before release")); }
                verify_payload(&file, proof, stamp)?;
                if directory.bound(&proof.name, &file)? != stamp { return Err(changed("legacy PCM source changed during release")); }
                Ok(())
            })();
            close_result(file, verified)?;
            directory.unlink(&proof.name, stamp)?;
        }
    }
    directory.sync()?;
    if proofs.iter().filter(|p| p.source.is_empty()).any(|proof| !matches!(directory.probe(&proof.name), Ok(None))) {
        return Err(changed("legacy PCM source absence is uncertain after release"));
    }
    Ok(())
}

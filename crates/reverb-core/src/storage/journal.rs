//! Durable suppression and FILE copy receipts. Unknown/torn rows can suppress a
//! recognizable target, but cannot acquire any authority to destroy it.
use super::{changed, invalid};
use super::filesystem::{basename, close_file, copy_blocked, hex, publish, read_state, stat_identity, unhex, Dir, EntryKind};
use super::media::{hidden, identity_matches, same_object, storage_key, supported, valid_key, AssetKey, Media, StorageType};
use super::wire::*;
use crate::audio::AudioFingerprint;
use std::{collections::BTreeSet, io::{self, Seek, SeekFrom},
    path::Path, sync::{Arc, Mutex}};

#[derive(Debug)]
struct CopyCleanupError { primary: io::Error, cleanup: io::Error }
impl std::fmt::Display for CopyCleanupError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; FILE copy cleanup: {}", self.primary, self.cleanup)
    }
}
impl std::error::Error for CopyCleanupError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
fn finish_copy<T>(result: io::Result<T>, cleanup: io::Result<()>) -> io::Result<T> {
    match (result, cleanup) {
        (Ok(value), Ok(())) => Ok(value),
        (Ok(_), Err(error)) | (Err(error), Ok(())) => Err(error),
        (Err(primary), Err(cleanup)) => Err(io::Error::new(primary.kind(), CopyCleanupError { primary, cleanup })),
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum JournalKind { Deletion, OutputCleanup, VerifiedStaging, FileCopy }
impl JournalKind {
    fn tag(self) -> &'static str {
        match self { Self::Deletion => "pending-deletion", Self::OutputCleanup => "pending-output-cleanup",
            Self::VerifiedStaging => "verified-export-staging", Self::FileCopy => "file-copy-publication" }
    }
}
static JOURNAL_LOCK: Mutex<()> = Mutex::new(());
const MAX_ROWS: usize = 2048;
const MAX_ROW_UNITS: usize = 16 * 1024;
const MAX_TOTAL_UNITS: usize = 2 * 1024 * 1024;

/// Optional one-time/ongoing adapter for legacy SharedPreferences StringSets.
/// Merge first and retire only the exact imported rows after the Rust receipt is durable.
pub trait LegacyJournalPreferences {
    fn read(&self, kind: JournalKind) -> io::Result<BTreeSet<String>>;
    fn retire_imported(&self, kind: JournalKind, exact: &BTreeSet<String>) -> io::Result<()>;
}

pub struct OutputJournal { directory: Dir }
impl OutputJournal {
    pub fn open(no_backup: &Path) -> io::Result<Self> {
        Ok(Self { directory: Dir::open(no_backup)?.sub("recording-journals", true)? })
    }
    pub fn import<P: LegacyJournalPreferences>(&self, prefs: &P) -> io::Result<()> {
        for kind in [JournalKind::Deletion, JournalKind::OutputCleanup, JournalKind::VerifiedStaging, JournalKind::FileCopy] {
            let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
            let entries = prefs.read(kind)?;
            if entries.is_empty() { continue; }
            let mut current = self.read_locked(kind)?;
            current.extend(entries.iter().cloned());
            self.write_locked(kind, &current)?;
            prefs.retire_imported(kind, &entries)?;
        }
        Ok(())
    }
    pub fn entries(&self, kind: JournalKind) -> io::Result<BTreeSet<String>> {
        let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
        self.read_locked(kind)
    }
    /// Fence a catalog commit against the exact observed FILE copy receipts.
    /// The global journal lock remains held throughout `work`, including its
    /// catalog guard. The callback and everything it calls MUST NOT invoke any
    /// journal API: this lock is shared by all journals and is not reentrant.
    pub(super) fn with_copy_snapshot<T>(&self, expected: &BTreeSet<String>,
        work: impl FnOnce() -> io::Result<T>) -> io::Result<T>
    {
        self.commit_copy_snapshot(expected, None, work)
    }
    /// Commit metadata and its optional exact Verified -> Cataloged receipt
    /// under one journal lock. Validate all transition authority before `work`;
    /// a callback error is returned unchanged and never acknowledges the copy.
    /// After callback success, acknowledgment durability must also succeed before
    /// returning success. `work` and its callees MUST NOT invoke journal APIs.
    pub(super) fn commit_copy_snapshot<T>(&self, expected: &BTreeSet<String>,
        transition: Option<(&str, String)>, work: impl FnOnce() -> io::Result<T>) -> io::Result<T>
    {
        let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
        let mut rows = self.read_locked(JournalKind::FileCopy)?;
        if &rows != expected {
            return Err(changed("FILE copy snapshot changed before catalog commit"));
        }
        if let Some((previous, next)) = &transition {
            if !rows.contains(*previous) || rows.contains(next) {
                return Err(changed("FILE copy acknowledgment does not own its prior receipt"));
            }
            let mut promoted = CopyReceipt::decode(previous)?;
            if promoted.phase != CopyPhase::Verified || promoted.purpose == CopyPurpose::ClaimRestore {
                return Err(invalid("FILE copy is not awaiting catalog acknowledgment"));
            }
            promoted.phase = CopyPhase::Cataloged;
            if CopyReceipt::decode(next)? != promoted || next != &promoted.encode() {
                return Err(invalid("FILE copy acknowledgment changes publication authority"));
            }
        }
        let result = work()?;
        if let Some((previous, next)) = transition {
            rows.remove(previous);
            rows.insert(next);
            self.write_locked(JournalKind::FileCopy, &rows)?;
        }
        Ok(result)
    }
    fn read_locked(&self, kind: JournalKind) -> io::Result<BTreeSet<String>> {
        let Some(bytes) = read_state(&self.directory, kind.tag(), MAX_STATE)? else { return Ok(BTreeSet::new()); };
        // An earlier visible but unsynced rename/removal cannot supply authority.
        self.directory.sync()?;
        let mut input = Decoder::checked(&bytes)?;
        if input.int()? != 0x52564f4a || input.int()? != 1 || input.text()? != kind.tag() {
            return Err(invalid("output journal identity mismatch"));
        }
        let count = input.count(MAX_ROWS)?;
        let mut entries = BTreeSet::new();
        let mut total_units = 0;
        let mut copy_tokens = BTreeSet::new();
        for _ in 0..count {
            let row = input.text_bounded(MAX_ROW_UNITS)?;
            total_units += row.encode_utf16().count();
            if total_units > MAX_TOTAL_UNITS { return Err(invalid("output journal text limit")); }
            if kind == JournalKind::FileCopy && !copy_tokens.insert(CopyReceipt::decode(&row)?.token) {
                return Err(invalid("duplicate FILE copy transaction"));
            }
            if !entries.insert(row) { return Err(invalid("duplicate output authority")); }
        }
        input.eof()?;
        Ok(entries)
    }
    fn write_locked(&self, kind: JournalKind, rows: &BTreeSet<String>) -> io::Result<()> {
        if rows.len() > MAX_ROWS { return Err(invalid("too many output journal entries")); }
        let mut data = Encoder::new();
        data.int(0x52564f4a)?; data.int(1)?; data.text(kind.tag())?; data.int(rows.len() as u32)?;
        let mut total_units = 0;
        let mut copy_tokens = BTreeSet::new();
        for row in rows {
            let units = row.encode_utf16().take(MAX_ROW_UNITS + 1).count();
            if units > MAX_ROW_UNITS { return Err(invalid("output journal row text limit")); }
            total_units += units;
            if total_units > MAX_TOTAL_UNITS { return Err(invalid("output journal text limit")); }
            if kind == JournalKind::FileCopy && !copy_tokens.insert(CopyReceipt::decode(row)?.token) {
                return Err(invalid("duplicate FILE copy transaction"));
            }
            data.text_bounded(row, MAX_ROW_UNITS)?;
        }
        publish(&self.directory, kind.tag(), &data.finish())
    }
    /// True owns a newly durable insertion. False means an exact earlier receipt
    /// already owns this intent; pre-call rejection must not retire that receipt.
    /// An error, including an uncertain publication, grants no rollback authority.
    pub(super) fn insert_new(&self, kind: JournalKind, raw: String) -> io::Result<bool> {
        let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
        let mut rows = self.read_locked(kind)?;
        if !rows.insert(raw) { return Ok(false); }
        self.write_locked(kind, &rows)?;
        Ok(true)
    }
    pub(super) fn replace(&self, kind: JournalKind, previous: Option<&str>, next: Option<String>) -> io::Result<()> {
        let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
        let mut rows = self.read_locked(kind)?;
        if let Some(raw) = previous {
            if !rows.remove(raw) && (next.is_some() || kind == JournalKind::FileCopy) {
                return Err(changed("output journal receipt was superseded"));
            }
        }
        if let Some(next) = next {
            if !rows.insert(next) && kind == JournalKind::FileCopy {
                return Err(changed("FILE copy transaction already exists"));
            }
        }
        self.write_locked(kind, &rows)
    }
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct Proof { pub identity: String, pub digest: AudioFingerprint }
impl Proof {
    pub fn agrees(&self, key: &AssetKey, observed: &Self) -> bool {
        self.digest == observed.digest && identity_matches(key.storage, &self.identity, &observed.identity)
    }
}
pub(super) fn observe_proof(media: &Arc<Media>, key: &AssetKey, expected: Option<&str>,
    check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Proof>
{
    let (identity, digest) = media.fingerprint(key, expected, check)?;
    Ok(Proof { identity, digest })
}

#[derive(Clone, Debug)]
pub(super) struct Cleanup {
    pub key: AssetKey, pub proof: Proof, pub claim_capable: bool,
}
#[derive(Clone, Debug)]
pub(super) struct Staging {
    pub key: AssetKey, pub proof: Proof, pub final_name: Option<String>, pub job: Option<String>,
}
fn enc(text: &str) -> String { b64(text.as_bytes()) }
fn storage_numeric(field: &str) -> Option<StorageType> { StorageType::from_code(field.parse().ok()?) }
fn storage_legacy(field: &str) -> Option<StorageType> {
    match field { "FILE" => Some(StorageType::File), "DOCUMENT" => Some(StorageType::Document),
        "MEDIASTORE" => Some(StorageType::MediaStore), _ => None }
}
fn encode_cleanup_fields(version: &str, key: &AssetKey, proof: &Proof) -> String {
    let (file, provider) = match key.storage { StorageType::File => (proof.identity.as_str(), ""), _ => ("", proof.identity.as_str()) };
    format!("{version}|{}|{}|{}|{}|{}|{}", key.storage as u8, enc(&key.id), proof.digest.byte_count, hex(&proof.digest.sha256), enc(file), enc(provider))
}
fn decode_cleanup_fields(fields: &[&str], storage: StorageType) -> io::Result<(AssetKey, Proof)> {
    let key = storage_key(storage, unb64(fields[2])?)?;
    let byte_count = fields[3].parse().ok().filter(|n| *n <= MAX_SIGNED).ok_or_else(|| invalid("cleanup byte count"))?;
    let file = unb64(fields[5])?;
    let provider = fields.get(6).map(|s| unb64(s)).transpose()?.unwrap_or_default();
    if (storage == StorageType::File && !provider.is_empty()) || (storage != StorageType::File && !file.is_empty()) {
        return Err(invalid("conflicting cleanup identities"));
    }
    Ok((key, Proof { identity: if storage == StorageType::File { file } else { provider },
        digest: AudioFingerprint { byte_count, sha256: unhex(fields[4])? } }))
}
impl Cleanup {
    pub fn encode(&self) -> String { encode_cleanup_fields("v3", &self.key, &self.proof) }
    pub fn decode(raw: &str) -> io::Result<Self> {
        let f: Vec<_> = raw.split('|').collect();
        let storage = match f.as_slice() {
            ["v1", storage, ..] if f.len() == 6 => storage_legacy(storage),
            ["v2", storage, ..] if f.len() == 7 => storage_legacy(storage),
            ["v3", storage, ..] if f.len() == 7 => storage_numeric(storage),
            _ => None,
        }.ok_or_else(|| invalid("output cleanup record version"))?;
        let (key, proof) = decode_cleanup_fields(&f, storage)?;
        let claim_capable = storage == StorageType::File && stat_identity(&proof.identity).is_some() &&
            (f[0] == "v3" || f[0] == "v2" || f[0] == "v1");
        Ok(Self { key, proof, claim_capable })
    }
    pub fn claim_tokens(&self) -> Vec<String> {
        let legacy = match self.key.storage { StorageType::File => "FILE", StorageType::Document => "DOCUMENT", StorageType::MediaStore => "MEDIASTORE" };
        // Numeric storage is the current writer; the enum spelling locates older
        // claims. These names locate evidence, never authorize deletion by themselves.
        [(self.key.storage as u8).to_string(), legacy.into()].iter().map(|s| {
            let payload = format!("{s}|{}|{}|{}|{}", self.key.id, self.proof.digest.byte_count,
                hex(&self.proof.digest.sha256), if self.key.storage == StorageType::File { self.proof.identity.as_str() } else { "" });
            claim_token(payload.as_bytes())
        }).collect()
    }
}
fn claim_token(payload: &[u8]) -> String {
    // Exact Java UUID.nameUUIDFromBytes compatibility for deployed cleanup names.
    let mut h = crate::audio::md5_compat(payload);
    h[6] = (h[6] & 15) | 0x30;
    h[8] = (h[8] & 63) | 0x80;
    let h = hex(&h);
    format!("{}-{}-{}-{}-{}", &h[..8], &h[8..12], &h[12..16], &h[16..20], &h[20..])
}
impl Staging {
    pub fn encode(&self) -> String {
        let mut raw = encode_cleanup_fields(if self.job.is_some() { "v4" } else if self.final_name.is_some() { "v3" } else { "v2" }, &self.key, &self.proof);
        if let Some(name) = &self.final_name { raw.push('|'); raw.push_str(&enc(name)); }
        if let Some(job) = &self.job { raw.push('|'); raw.push_str(&enc(job)); }
        raw
    }
    pub fn decode(raw: &str) -> io::Result<Self> {
        let f: Vec<_> = raw.split('|').collect();
        let storage = match f.as_slice() {
            ["v1", storage, ..] if f.len() == 7 => storage_legacy(storage),
            ["v2", storage, ..] if f.len() == 7 => storage_numeric(storage),
            ["v3", storage, ..] if f.len() == 8 => storage_numeric(storage),
            ["v4", storage, ..] if f.len() == 9 => storage_numeric(storage),
            _ => None,
        }.ok_or_else(|| invalid("verified staging version"))?;
        let (key, proof) = decode_cleanup_fields(&f, storage)?;
        let final_name = f.get(7).map(|s| unb64(s)).transpose()?;
        let job = f.get(8).map(|s| unb64(s)).transpose()?;
        if proof.digest.byte_count == 0 || final_name.as_deref().is_some_and(|n| !supported(n) || hidden(n)) ||
            job.as_deref().is_some_and(|id| !uuid_valid(id))
        { return Err(invalid("verified staging geometry or output name")); }
        Ok(Self { key, proof, final_name, job })
    }
}

#[derive(Clone, Debug)]
pub(super) struct Deletion {
    pub id: String, pub key: Option<AssetKey>, pub proof: Proof, pub token: Option<String>,
    pub deleted: bool, pub target: Option<(AssetKey, String)>,
}
impl Deletion {
    pub fn encode(&self) -> io::Result<String> {
        let key = self.key.as_ref().ok_or_else(|| invalid("no typed deletion authority"))?;
        if self.id != key.id || storage_key(key.storage, key.id.clone())? != *key ||
            self.proof.identity.trim().is_empty() || !(1..=MAX_SIGNED).contains(&self.proof.digest.byte_count)
        { return Err(invalid("unbound deletion receipt")); }
        let deleted = u8::from(self.deleted);
        let token = if key.storage == StorageType::File {
            self.token.as_deref().filter(|id| uuid_valid(id)).ok_or_else(|| invalid("missing deletion claim"))?
        } else {
            if self.token.is_some() { return Err(invalid("provider has no FILE claim authority")); }
            ""
        };
        // v6 keeps the exact source identity for every storage type. Its selected
        // key and content proof survive the physical-delete -> catalog boundary.
        // Directory scope is the validated canonical scope derived from storage/id.
        let mut raw = format!("v6|{}|{}|{}|{deleted}|{}|{token}|{}", enc(&self.id), self.proof.digest.byte_count,
            hex(&self.proof.digest.sha256), key.storage as u8, enc(&self.proof.identity));
        if let Some((target, expected)) = &self.target {
            if storage_key(target.storage, target.id.clone())? != *target || expected.trim().is_empty() {
                return Err(invalid("unbound deletion move target"));
            }
            raw.push_str(&format!("|{}|{}|{}", target.storage as u8, enc(&target.id), enc(expected)));
        }
        Ok(raw)
    }
    pub fn decode(raw: &str) -> io::Result<Self> {
        let f: Vec<_> = raw.split('|').collect();
        if !matches!((f.first().copied(), f.len()), (Some("v1"), 5) | (Some("v2" | "v3"), 8) |
            (Some("v4"), 11) | (Some("v6"), 8 | 11)) {
            return Err(invalid("deletion record version"));
        }
        let id = unb64(f[1])?;
        let deleted = match f[4] { "1" => true, "0" => false, _ => return Err(invalid("deletion status")) };
        let byte_count = f[2].parse().ok().filter(|n| (1..=MAX_SIGNED).contains(n)).ok_or_else(|| invalid("deletion digest size"))?;
        let digest = AudioFingerprint { byte_count, sha256: unhex(f[3])? };
        if f[0] == "v1" { return Ok(Self { id, key: None, proof: Proof { digest, identity: String::new() }, token: None, deleted, target: None }); }
        let storage = if f[0] == "v2" { storage_legacy(f[5]) } else { storage_numeric(f[5]) }.ok_or_else(|| invalid("deletion storage"))?;
        let key = storage_key(storage, id.clone())?;
        let mut token = None;
        let identity = unb64(f[7])?;
        if storage == StorageType::File {
            if !uuid_valid(f[6]) || identity.is_empty() { return Err(invalid("unbound FILE deletion claim")); }
            token = Some(f[6].to_owned());
        } else if f[0] == "v6" {
            if identity.trim().is_empty() || !f[6].is_empty() { return Err(invalid("unbound provider deletion receipt")); }
        } else if f[0] != "v4" || !identity.is_empty() || !f[6].is_empty() { return Err(invalid("provider has no FILE claim authority")); }
        let target = if f[0] == "v4" || (f[0] == "v6" && f.len() == 11) {
            let target_storage = storage_numeric(f[8]).ok_or_else(|| invalid("move target storage"))?;
            let identity = unb64(f[10])?;
            if identity.is_empty() { return Err(invalid("move target identity missing")); }
            Some((storage_key(target_storage, unb64(f[9])?)?, identity))
        } else { None };
        let record = Self { id, key: Some(key), proof: Proof { identity, digest }, token, deleted, target };
        // New terminal authority must be a complete canonical writer record. Old
        // versions retain their original decoding and never invent a lost identity.
        if f[0] == "v6" && record.encode()? != raw { return Err(invalid("noncanonical deletion receipt")); }
        Ok(record)
    }
}
pub(super) fn suppressed_id(kind: JournalKind, raw: &str) -> Option<String> {
    let fields = raw.split('|').collect::<Vec<_>>();
    let recognized = |versions: &[&str]| fields.first().is_some_and(|v| versions.contains(v));
    match kind {
        JournalKind::Deletion if recognized(&["v1", "v2", "v3", "v4", "v6"]) => unb64(fields.get(1)?).ok(),
        JournalKind::Deletion if !(fields.len() > 1 && fields[0].strip_prefix('v').is_some_and(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()))) =>
            (!raw.trim().is_empty()).then(|| raw.to_owned()),
        JournalKind::OutputCleanup if recognized(&["v1", "v2", "v3"]) => unb64(fields.get(2)?).ok(),
        JournalKind::FileCopy if recognized(&["v1"]) => unb64(fields.get(5)?).ok(),
        _ => None,
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub(super) enum CopyPurpose { Staging = 1, Rename = 2, ClaimRestore = 3 }
#[derive(Clone, Copy, Debug, Eq, PartialEq, Ord, PartialOrd)]
#[repr(u8)]
pub(super) enum CopyPhase { Reserved = 1, Created = 2, Verified = 3, Cataloged = 4 }
#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct CopyReceipt {
    pub token: String, pub purpose: CopyPurpose, pub source: AssetKey, pub target: AssetKey,
    pub requested: String, pub proof: Proof, pub phase: CopyPhase,
    pub created_identity: String, pub target_identity: String,
}
impl CopyReceipt {
    pub fn encode(&self) -> String {
        format!("v1|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}", self.token, self.purpose as u8,
            enc(&self.source.id), enc(&self.requested), enc(&self.target.id), enc(&self.proof.identity),
            self.proof.digest.byte_count, hex(&self.proof.digest.sha256), self.phase as u8,
            enc(&self.created_identity), enc(&self.target_identity))
    }
    pub fn decode(raw: &str) -> io::Result<Self> {
        let f: Vec<_> = raw.split('|').collect();
        if f.len() != 12 || f[0] != "v1" || !uuid_valid(f[1]) { return Err(invalid("FILE copy journal version")); }
        let purpose = match f[2] { "1" => CopyPurpose::Staging, "2" => CopyPurpose::Rename, "3" => CopyPurpose::ClaimRestore,
            _ => return Err(invalid("FILE copy purpose")) };
        let phase = match f[9] { "1" => CopyPhase::Reserved, "2" => CopyPhase::Created, "3" => CopyPhase::Verified, "4" => CopyPhase::Cataloged,
            _ => return Err(invalid("FILE copy phase")) };
        let source = storage_key(StorageType::File, unb64(f[3])?)?;
        let target = storage_key(StorageType::File, unb64(f[5])?)?;
        let requested = unb64(f[4])?;
        let leaf = Path::new(&target.id).file_name().unwrap().to_str().unwrap();
        let from = Path::new(&source.id).file_name().unwrap().to_str().unwrap();
        let byte_count = f[7].parse::<u64>().ok().filter(|n| *n <= MAX_SIGNED &&
            (*n > 0 || purpose == CopyPurpose::ClaimRestore) && n.to_string() == f[7]).ok_or_else(|| invalid("FILE copy size"))?;
        let proof = Proof { identity: unb64(f[6])?, digest: AudioFingerprint { byte_count, sha256: unhex(f[8])? } };
        let created_identity = unb64(f[10])?;
        let target_identity = unb64(f[11])?;
        if source == target || source.directory_id != target.directory_id || proof.identity.trim().is_empty() ||
            !basename(&requested) || phase >= CopyPhase::Created && created_identity.trim().is_empty() ||
            phase >= CopyPhase::Verified && !same_object(StorageType::File, &created_identity, &target_identity) ||
            (phase == CopyPhase::Reserved && (!created_identity.is_empty() || !target_identity.is_empty())) ||
            (phase == CopyPhase::Created && !target_identity.is_empty()) ||
            f[8].bytes().any(|b| !b.is_ascii_digit() && !(b'a'..=b'f').contains(&b)) ||
            (purpose == CopyPurpose::ClaimRestore && (!is_deletion_claim(from) || is_deletion_claim(leaf))) ||
            (purpose != CopyPurpose::ClaimRestore && (!supported(leaf) || hidden(leaf) || !supported(&requested) || hidden(&requested)))
        { return Err(invalid("invalid FILE copy ownership")); }
        Ok(Self { token: f[1].into(), purpose, source, target, requested, proof, phase, created_identity, target_identity })
    }
    pub fn target_proof(&self) -> Proof {
        Proof { identity: self.target_identity.clone(), digest: self.proof.digest.clone() }
    }
}
pub(super) fn claim_name(token: &str) -> String { format!(".reverb-delete-{token}.pending") }
pub(super) fn is_deletion_claim(name: &str) -> bool {
    name.strip_prefix(".reverb-delete-").and_then(|s| s.strip_suffix(".pending")).is_some_and(uuid_valid)
}
pub(super) fn file_key(parent: &str, leaf: &str) -> io::Result<AssetKey> {
    if !basename(leaf) { return Err(invalid("unsafe recording name")); }
    storage_key(StorageType::File, super::chunks::path_string(&Path::new(parent).join(leaf))?)
}
pub(super) fn copy_for_publication(media: &Arc<Media>, journal: &OutputJournal, source: &AssetKey,
    target: &AssetKey, requested: &str, proof: &Proof, purpose: CopyPurpose, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<CopyReceipt>
{
    if !valid_key(source, &media.roots) || !valid_key(target, &media.roots) {
        return Err(invalid("FILE copy is outside managed storage"));
    }
    let mut record = CopyReceipt { token: uuid()?, purpose, source: source.clone(), target: target.clone(),
        requested: requested.to_owned(), proof: proof.clone(), phase: CopyPhase::Reserved, created_identity: String::new(), target_identity: String::new() };
    CopyReceipt::decode(&record.encode())?;
    if !journal.insert_new(JournalKind::FileCopy, record.encode())? {
        return Err(changed("FILE copy reservation already exists"));
    }
    let (dir, leaf) = media.local(target)?;
    let mut output = match dir.reserve_file(leaf) {
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
            journal.replace(JournalKind::FileCopy, Some(&record.encode()), None)?;
            return Err(e);
        }
        other => other?,
    };
    let copied = (|| -> io::Result<Proof> {
        let created = dir.bound(leaf, &output)?;
        if created.len != 0 { return Err(changed("FILE copy creation is not empty")); }
        dir.sync()?;
        if dir.bound(leaf, &output)? != created { return Err(changed("FILE copy creation changed")); }
        let previous = record.encode();
        record.phase = CopyPhase::Created;
        record.created_identity = created.identity();
        journal.replace(JournalKind::FileCopy, Some(&previous), Some(record.encode()))?;
        let mut input = media.read(source, Some(&proof.identity), true)?;
        let bytes = (|| {
            input.file.seek(SeekFrom::Start(0))?;
            copy_blocked(&mut input.file, Some(&mut output), check)
        })();
        let (byte_count, sha256) = finish_copy(bytes, input.finish())?;
        output.sync_all()?;
        if proof.digest != (AudioFingerprint { byte_count, sha256 }) { return Err(changed("source changed during FILE copy")); }
        let verified = observe_proof(media, target, None, check)?;
        if verified.digest != proof.digest || !same_object(StorageType::File, &record.created_identity, &verified.identity) ||
            !dir.bound(leaf, &output)?.matches(&verified.identity)
        { return Err(changed("FILE copy target failed full verification")); }
        dir.sync()?;
        if !dir.bound(leaf, &output)?.matches(&verified.identity) { return Err(changed("FILE copy changed during durability barrier")); }
        Ok(verified)
    })();
    // Exactly one terminal close, including every post-acquisition rejection.
    let verified = finish_copy(copied, close_file(output))?;
    let previous = record.encode();
    record.phase = CopyPhase::Verified;
    record.target_identity = verified.identity;
    journal.replace(JournalKind::FileCopy, Some(&previous), Some(record.encode()))?;
    Ok(record)
}
pub(super) fn recover_copy(media: &Arc<Media>, journal: &OutputJournal, raw: &str, mut record: CopyReceipt,
    check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<Option<CopyReceipt>>
{
    if CopyReceipt::decode(raw)? != record { return Err(changed("FILE copy receipt does not own this recovery")); }
    let receipts = journal.entries(JournalKind::FileCopy)?;
    if !receipts.contains(raw) { return Err(changed("FILE copy receipt was superseded")); }
    let mut related = 0;
    for receipt in &receipts {
        let candidate = CopyReceipt::decode(receipt)?;
        if candidate.source == record.source && candidate.proof.agrees(&record.source, &record.proof) { related += 1; }
    }
    if related != 1 { return Err(changed("conflicting FILE copy publications")); }
    if !valid_key(&record.source, &media.roots) || !valid_key(&record.target, &media.roots) {
        return Err(invalid("FILE copy is outside managed storage"));
    }
    let (dir, name) = media.local(&record.target)?;
    let candidate = dir.probe_kind(name)?;
    match candidate {
        EntryKind::Missing | EntryKind::Other if record.phase == CopyPhase::Reserved => {
            dir.sync()?;
            if dir.probe_kind(name)? != candidate { return Err(changed("FILE copy candidate changed during retirement barrier")); }
            journal.replace(JournalKind::FileCopy, Some(raw), None)?;
            return Ok(None);
        }
        EntryKind::Missing => return Err(changed("previous FILE copy is missing; source remains preserved")),
        EntryKind::Other => return Err(changed("previous FILE copy is not regular; source remains preserved")),
        EntryKind::Regular(_) => {},
    }
    let current = observe_proof(media, &record.target, None, check)?;
    match record.phase {
        CopyPhase::Reserved => {},
        CopyPhase::Created if !same_object(StorageType::File, &record.created_identity, &current.identity) => {
            return Err(changed("FILE copy candidate was replaced; both objects remain preserved"));
        }
        CopyPhase::Created if current.digest == record.proof.digest => {
            let file = dir.open_file(name, libc::O_RDONLY)?;
            let barrier = (|| {
                if !dir.bound(name, &file)?.matches(&current.identity) { return Err(changed("copied output changed before recovery")); }
                file.sync_all()?; dir.sync()?;
                if !dir.bound(name, &file)?.matches(&current.identity) { return Err(changed("copied output changed during recovery barrier")); }
                Ok(())
            })();
            finish_copy(barrier, close_file(file))?;
            record.phase = CopyPhase::Verified;
            record.target_identity = current.identity;
            journal.replace(JournalKind::FileCopy, Some(raw), Some(record.encode()))?;
            return Ok(Some(record));
        }
        CopyPhase::Created => {},
        CopyPhase::Verified | CopyPhase::Cataloged if record.target_proof().agrees(&record.target, &current) => {
            if !journal.entries(JournalKind::FileCopy)?.contains(raw) { return Err(changed("verified FILE copy receipt was superseded")); }
            return Ok(Some(record));
        }
        _ => return Err(changed("incomplete or replaced FILE copy is preserved")),
    }
    // An ambiguous creation or same-created-object partial must stop monopolizing
    // publication, but it never gains delete authority. Commit suppression first;
    // a crash/failure between these writes leaves the old copy owner intact too.
    let _lock = JOURNAL_LOCK.lock().map_err(|_| changed("output journal lock poisoned"))?;
    let mut copies = journal.read_locked(JournalKind::FileCopy)?;
    if !copies.remove(raw) { return Err(changed("incomplete FILE copy receipt was superseded")); }
    let mut cleanup = journal.read_locked(JournalKind::OutputCleanup)?;
    cleanup.insert(Cleanup { key: record.target.clone(),
        proof: Proof { identity: String::new(), digest: current.digest }, claim_capable: false }.encode());
    journal.write_locked(JournalKind::OutputCleanup, &cleanup)?;
    journal.write_locked(JournalKind::FileCopy, &copies)?;
    Err(changed("interrupted FILE copy preserved under suppression; retry may choose another name"))
}

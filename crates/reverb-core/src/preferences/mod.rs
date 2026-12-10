//! Recorder preference schema and process-owned transactions.
//! Use one RecorderPreferences per Android preference file. No caller may write these
//! keys behind this owner (except Android's own ordered asynchronous disk flush).
mod onboarding;
mod recorder;
mod retention;
mod settings;
mod silence;
mod tiles;

pub use onboarding::*;
pub use recorder::*;
pub use retention::*;
pub use settings::*;
pub use silence::*;
pub use tiles::*;

use crate::atomic_file::DurableDirectory;
use std::collections::{BTreeMap, BTreeSet};
use std::fmt;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

macro_rules! preference_keys {
    ($($key:ident),+ $(,)?) => {
        #[allow(non_camel_case_types)]
        #[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
        pub enum PrefKey { $($key),+ }
        impl PrefKey {
            pub const ALL: &'static [Self] = &[$(Self::$key),+];
            pub const fn as_str(self) -> &'static str {
                match self { $(Self::$key => stringify!($key)),+ }
            }
            pub fn from_name(name: &str) -> Option<Self> {
                Self::ALL.iter().copied().find(|key| key.as_str() == name)
            }
        }
    };
}
preference_keys! {
    AUDIO_MEMORY_ENABLED, CAPTURE_BUFFER_SLOT, QUICK_TILE_ONE_SHOT_FULL,
    QUICK_TILE_ONE_SHOT_DURATION_MILLIS, QUICK_TILE_LOOPING_DURATION_MILLIS,
    RANGE_EXPORT_ONE_SHOT_SELECTION_MILLIS, RANGE_EXPORT_ONE_SHOT_END_OFFSET_MILLIS,
    RANGE_EXPORT_LOOPING_SELECTION_MILLIS, RANGE_EXPORT_LOOPING_END_OFFSET_MILLIS,
    ONBOARDING_SHOWN, AUDIO_MEMORY_SIZE, RETENTION_MODE, RETENTION_CONFIG_DIGEST,
    RETENTION_SECONDS, ONE_SHOT_RETENTION_SECONDS, ONE_SHOT_AUDIO_MEMORY_SIZE,
    EXPORT_DIRECTORY_URI, OUTPUT_FORMAT, OUTPUT_CODEC, FLAC_COMPRESSION_LEVEL,
    QUICK_SAVE_ENABLED, QUICK_SAVE_SECONDS, QUICK_SAVE_TILE_OPTIONS, QUICK_SAVE_TILE_ADDED_STATES,
    PCM_SAMPLE_FORMAT, SILENCE_GATE, SILENCE_CALIBRATION_HISTOGRAM, AUDIO_SOURCE, CHANNEL_MODE,
    INPUT_ROUTE, SAMPLE_RATE, THEME_MODE, PENDING_RECORDING_DELETIONS, PENDING_OUTPUT_CLEANUP,
    VERIFIED_EXPORT_STAGING, FILE_COPY_PUBLICATIONS, AUTO_START_AFTER_RESTART,
}

#[derive(Debug, Clone)]
pub enum PrefValue {
    Boolean(bool),
    Int(i32),
    Long(i64),
    Float(f32),
    String(String),
    StringSet(BTreeSet<String>),
    /// Android strings with unpaired UTF-16 units: retain exactly for rollback, never
    /// salvage as lossy Unicode at an authority decoder.
    Utf16String(Vec<u16>),
    Utf16StringSet(BTreeSet<Vec<u16>>),
    /// A key present with a named null, or an Editor-unrepresentable value.
    Null,
    Unsupported,
}
impl PartialEq for PrefValue {
    fn eq(&self, other: &Self) -> bool {
        use PrefValue::*;
        match (self, other) {
            (Boolean(a), Boolean(b)) => a == b,
            (Int(a), Int(b)) => a == b,
            (Long(a), Long(b)) => a == b,
            (Float(a), Float(b)) => a.to_bits() == b.to_bits(),
            (String(a), String(b)) => a == b,
            (StringSet(a), StringSet(b)) => a == b,
            (Utf16String(a), Utf16String(b)) => a == b,
            (Utf16StringSet(a), Utf16StringSet(b)) => a == b,
            (Null, Null) | (Unsupported, Unsupported) => true,
            _ => false,
        }
    }
}

pub type PreferenceMap = BTreeMap<PrefKey, PrefValue>;
/// None removes a key; it is not the same as a present named null in a raw snapshot.
pub type PreferenceChanges = BTreeMap<PrefKey, Option<PrefValue>>;

pub trait PreferenceBackend: Send + Sync {
    /// One detached snapshot of SharedPreferences.getAll(), with no type coercion.
    fn snapshot(&self) -> io::Result<PreferenceMap>;
    /// One Editor transaction. May update Android's local map even if false or Err.
    fn commit(&self, changes: &PreferenceChanges) -> io::Result<bool>;
    /// One Editor.apply(), only for UI convenience / non-authoritative caches.
    fn apply(&self, changes: &PreferenceChanges) -> io::Result<()>;
}
impl<T: PreferenceBackend + ?Sized> PreferenceBackend for std::sync::Arc<T> {
    fn snapshot(&self) -> io::Result<PreferenceMap> { (**self).snapshot() }
    fn commit(&self, changes: &PreferenceChanges) -> io::Result<bool> { (**self).commit(changes) }
    fn apply(&self, changes: &PreferenceChanges) -> io::Result<()> { (**self).apply(changes) }
}

#[derive(Debug)]
pub struct PreferenceError {
    pub primary: io::Error,
    pub rollback_errors: Vec<io::Error>,
}
impl From<io::Error> for PreferenceError {
    fn from(primary: io::Error) -> Self { Self { primary, rollback_errors: Vec::new() } }
}
impl fmt::Display for PreferenceError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", self.primary)?;
        for error in &self.rollback_errors { write!(f, "; rollback failed: {error}")?; }
        Ok(())
    }
}
impl std::error::Error for PreferenceError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
pub type PreferenceResult<T> = Result<T, PreferenceError>;

fn lock<T>(mutex: &Mutex<T>) -> io::Result<MutexGuard<'_, T>> {
    mutex.lock().map_err(|_| io::Error::other("recorder preferences lock poisoned"))
}
fn invalid(label: impl Into<String>) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, label.into()) }
fn strict_string(map: &PreferenceMap, key: PrefKey) -> io::Result<Option<&str>> {
    match map.get(&key) {
        None => Ok(None),
        Some(PrefValue::String(value)) => Ok(Some(value)),
        _ => Err(invalid(key.as_str())),
    }
}
fn string(map: &PreferenceMap, key: PrefKey) -> Option<&str> { strict_string(map, key).ok().flatten() }
fn boolean(map: &PreferenceMap, key: PrefKey, fallback: bool) -> bool {
    if let Some(PrefValue::Boolean(value)) = map.get(&key) { *value } else { fallback }
}
fn int(map: &PreferenceMap, key: PrefKey, fallback: i32) -> i32 {
    if let Some(PrefValue::Int(value)) = map.get(&key) { *value } else { fallback }
}
fn long(map: &PreferenceMap, key: PrefKey) -> Option<i64> {
    if let Some(PrefValue::Long(value)) = map.get(&key) { Some(*value) } else { None }
}

fn string_set_key(key: PrefKey) -> bool {
    use PrefKey::*;
    matches!(key, PENDING_RECORDING_DELETIONS | PENDING_OUTPUT_CLEANUP | VERIFIED_EXPORT_STAGING | FILE_COPY_PUBLICATIONS)
}
fn rollback_values(map: &PreferenceMap, changes: &PreferenceChanges) -> PreferenceChanges {
    changes.keys().map(|&key| {
        let value = match map.get(&key) {
            Some(PrefValue::Null | PrefValue::Unsupported) if string_set_key(key) =>
                Some(PrefValue::String("__reverb_unrestorable_raw_value__".into())),
            Some(PrefValue::Null | PrefValue::Unsupported) => Some(PrefValue::StringSet(BTreeSet::new())),
            raw => raw.cloned(),
        };
        (key, value)
    }).collect()
}
fn commit(backend: &impl PreferenceBackend, changes: &PreferenceChanges) -> io::Result<()> {
    if backend.commit(changes)? { Ok(()) } else { Err(io::Error::other("SharedPreferences commit returned false")) }
}
fn commit_or_restore(backend: &impl PreferenceBackend, raw: &PreferenceMap, changes: &PreferenceChanges) -> PreferenceResult<()> {
    if let Err(primary) = commit(backend, changes) {
        let rollback_errors = commit(backend, &rollback_values(raw, changes)).err().into_iter().collect();
        return Err(PreferenceError { primary, rollback_errors });
    }
    Ok(())
}

#[derive(Default)]
struct DurableState {
    silence_revision: u64,
    retention_unproven: bool,
    auto_start_unavailable: bool,
    tile_full_invalid_through: u64,
    write_uncertain: BTreeSet<PrefKey>,
    tiles: tiles::TileStore,
}

pub struct RecorderPreferences<B: PreferenceBackend> {
    backend: B,
    dir: DurableDirectory,
    root: PathBuf,
    transaction: Mutex<DurableState>,
    capture: Mutex<CapturePreferenceState>,
    pub tile_full: QuickTileFullCache,
    pub tile_lifetimes: QuickSaveTileLifetimes,
    pub settings_barrier: SettingsCommitBarrier,
    pub onboarding_finish: OnboardingFinishCoordinator,
}

impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn open(backend: B, no_backup_root: &Path) -> io::Result<Self> {
        Ok(Self {
            backend, dir: DurableDirectory::open(no_backup_root)?, root: no_backup_root.to_owned(),
            transaction: Mutex::default(), capture: Mutex::default(),
            tile_full: QuickTileFullCache::default(), tile_lifetimes: QuickSaveTileLifetimes::default(),
            settings_barrier: SettingsCommitBarrier::default(),
            onboarding_finish: OnboardingFinishCoordinator::default(),
        })
    }

    pub fn durable_string_set(&self, key: PrefKey) -> io::Result<BTreeSet<String>> {
        if !string_set_key(key) { return Err(invalid("not a durable journal key")); }
        let owner = lock(&self.transaction)?;
        if owner.write_uncertain.contains(&key) { return Err(invalid("uncertain durable journal")); }
        read_bounded_set(&self.backend.snapshot()?, key)
    }

    /// Exact previous-entry comparison prevents a delayed producer from overwriting a newer journal.
    pub fn replace_durable_string_set(&self, key: PrefKey, expected: &BTreeSet<String>, next: BTreeSet<String>) -> PreferenceResult<()> {
        if !string_set_key(key) { return Err(invalid("not a durable journal key").into()); }
        validate_set(&next)?;
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        if owner.write_uncertain.contains(&key) || read_bounded_set(&raw, key)? != *expected {
            return Err(invalid("durable journal changed or is uncertain").into());
        }
        let changes = [(key, (!next.is_empty()).then_some(PrefValue::StringSet(next)))].into();
        let result = commit_or_restore(&self.backend, &raw, &changes);
        owner.remember_uncertainty(&changes, &result);
        result
    }
}

impl DurableState {
    fn remember_uncertainty(&mut self, changes: &PreferenceChanges, result: &PreferenceResult<()>) {
        if result.is_ok() { for key in changes.keys() { self.write_uncertain.remove(key); } }
        else if result.as_ref().is_err_and(|e| !e.rollback_errors.is_empty()) {
            self.write_uncertain.extend(changes.keys().copied());
        }
    }
}
fn legacy_journal_key(kind: crate::storage::JournalKind) -> PrefKey {
    use crate::storage::JournalKind;
    match kind {
        JournalKind::Deletion => PrefKey::PENDING_RECORDING_DELETIONS,
        JournalKind::OutputCleanup => PrefKey::PENDING_OUTPUT_CLEANUP,
        JournalKind::VerifiedStaging => PrefKey::VERIFIED_EXPORT_STAGING,
        JournalKind::FileCopy => PrefKey::FILE_COPY_PUBLICATIONS,
    }
}
impl<B: PreferenceBackend> crate::storage::LegacyJournalPreferences for RecorderPreferences<B> {
    fn read(&self, kind: crate::storage::JournalKind) -> io::Result<BTreeSet<String>> {
        self.durable_string_set(legacy_journal_key(kind))
    }
    fn retire_imported(&self, kind: crate::storage::JournalKind, exact: &BTreeSet<String>) -> io::Result<()> {
        self.replace_durable_string_set(legacy_journal_key(kind), exact, BTreeSet::new()).map_err(io::Error::other)
    }
}

fn read_bounded_set(raw: &PreferenceMap, key: PrefKey) -> io::Result<BTreeSet<String>> {
    match raw.get(&key) {
        None => Ok(BTreeSet::new()),
        Some(PrefValue::StringSet(entries)) => { validate_set(entries)?; Ok(entries.clone()) }
        _ => Err(invalid(key.as_str())),
    }
}
fn validate_set(entries: &BTreeSet<String>) -> io::Result<()> {
    if entries.len() > 2048 { return Err(invalid("too many journal entries")); }
    let mut total = 0;
    for entry in entries {
        let size = entry.encode_utf16().count();
        if size > 16 * 1024 { return Err(invalid("oversized journal entry")); }
        total += size;
        if total > 2 * 1024 * 1024 { return Err(invalid("oversized journal")); }
    }
    Ok(())
}

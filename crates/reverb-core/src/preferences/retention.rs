use super::*;
use crate::storage::{RetentionConfiguration as StorageRetention, RetentionMode as StorageRetentionMode};
pub use crate::storage::RetentionSource;

pub const RETENTION_RECOVERY_FILE: &str = "retention-config.v1";
pub const DEFAULT_RETENTION_SECONDS: i64 = 86_400;
pub const DEFAULT_RETENTION_SIZE_BYTES: i64 = 512 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RetentionConfiguration {
    pub mode: RetentionMode,
    pub one_shot_seconds: i64,
    pub one_shot_bytes: i64,
    pub looping_seconds: i64,
    pub looping_bytes: i64,
}
impl Default for RetentionConfiguration {
    fn default() -> Self {
        Self {
            mode: RetentionMode::Size, one_shot_seconds: DEFAULT_RETENTION_SECONDS,
            one_shot_bytes: DEFAULT_RETENTION_SIZE_BYTES, looping_seconds: DEFAULT_RETENTION_SECONDS,
            looping_bytes: DEFAULT_RETENTION_SIZE_BYTES,
        }
    }
}
impl RetentionConfiguration {
    pub fn normalized(self, slot: BufferSlot, input: AudioInput) -> i64 {
        let (seconds, bytes) = match slot {
            BufferSlot::OneShot => (self.one_shot_seconds, self.one_shot_bytes),
            BufferSlot::Looping => (self.looping_seconds, self.looping_bytes),
        };
        match self.mode {
            RetentionMode::Time => seconds.max(0),
            RetentionMode::Size => bytes.max(0) / input.frame_bytes() * input.frame_bytes(),
        }
    }
    pub fn bytes(self, slot: BufferSlot, input: AudioInput) -> i64 {
        let value = self.normalized(slot, input);
        match self.mode { RetentionMode::Time => value.saturating_mul(input.bytes_per_second()), RetentionMode::Size => value }
    }
    pub fn storage_configuration(self) -> io::Result<StorageRetention> {
        let signed = |value| u64::try_from(value).map_err(|_| invalid("negative retention value"));
        Ok(StorageRetention {
            mode: match self.mode { RetentionMode::Size => StorageRetentionMode::Size, RetentionMode::Time => StorageRetentionMode::Time },
            one_shot_seconds: signed(self.one_shot_seconds)?, one_shot_bytes: signed(self.one_shot_bytes)?,
            looping_seconds: signed(self.looping_seconds)?, looping_bytes: signed(self.looping_bytes)?,
        })
    }
    pub fn encode(self) -> io::Result<[u8; 48]> { self.storage_configuration()?.encode() }
    pub fn decode(bytes: &[u8]) -> io::Result<Self> {
        let value = StorageRetention::decode(bytes)?;
        let signed = |value| i64::try_from(value).map_err(|_| invalid("retention exceeds signed wire range"));
        Ok(Self {
            mode: match value.mode { StorageRetentionMode::Size => RetentionMode::Size, StorageRetentionMode::Time => RetentionMode::Time },
            one_shot_seconds: signed(value.one_shot_seconds)?, one_shot_bytes: signed(value.one_shot_bytes)?,
            looping_seconds: signed(value.looping_seconds)?, looping_bytes: signed(value.looping_bytes)?,
        })
    }
    pub fn digest(self) -> io::Result<String> { self.storage_configuration()?.digest() }
    pub(super) fn changes(self) -> io::Result<PreferenceChanges> {
        use PrefKey::*;
        Ok([
            (RETENTION_MODE, Some(PrefValue::Int(self.mode.code()))),
            (ONE_SHOT_RETENTION_SECONDS, Some(PrefValue::Long(self.one_shot_seconds))),
            (ONE_SHOT_AUDIO_MEMORY_SIZE, Some(PrefValue::Long(self.one_shot_bytes))),
            (RETENTION_SECONDS, Some(PrefValue::Long(self.looping_seconds))),
            (AUDIO_MEMORY_SIZE, Some(PrefValue::Long(self.looping_bytes))),
            (RETENTION_CONFIG_DIGEST, Some(PrefValue::String(self.digest()?))),
        ].into())
    }
}

#[derive(Debug, Clone, Copy)]
pub struct ResolvedRetention {
    pub configuration: RetentionConfiguration,
    pub source: RetentionSource,
}
#[derive(Debug)]
pub struct PreparedCapturePreferences {
    pub tile_full_configuration_epoch: u64,
    pub configuration: RecorderConfiguration,
    pub silence: SilenceGateConfig,
    pub silence_warning: Option<io::Error>,
    pub retention: ResolvedRetention,
    pub warning: Option<PreferenceError>,
}
#[derive(Debug, Clone, Copy)]
pub(super) enum Recovery { Missing, Valid(RetentionConfiguration), Invalid }
impl Recovery {
    fn config(self) -> Option<RetentionConfiguration> { if let Self::Valid(c) = self { Some(c) } else { None } }
}

pub(super) struct RetentionRead { recovery: Recovery, primary: Option<RetentionConfiguration>, verified: Option<RetentionConfiguration> }
impl RetentionRead {
    pub fn resolve(&self, mut history: impl FnMut() -> bool) -> Option<ResolvedRetention> {
        use RetentionSource::*;
        let (configuration, source) = match (self.primary, self.recovery.config()) {
            (Some(a), Some(b)) if a != b && history() => return None,
            (Some(a), _) => (a, Preferences),
            (None, Some(b)) => (b, Recovery),
            (None, None) if history() => return None,
            _ => (RetentionConfiguration::default(), Defaults),
        };
        Some(ResolvedRetention { configuration, source })
    }
    pub fn settings_baseline(&self, history: impl FnOnce() -> bool) -> RetentionConfiguration {
        match (self.verified, self.recovery.config()) {
            (Some(a), Some(b)) if a != b && history() => b,
            (Some(a), _) => a,
            (None, Some(b)) => b,
            _ => self.primary.unwrap_or_default(),
        }
    }
    pub fn mutation_safe(&self, history: impl FnOnce() -> bool) -> bool {
        self.primary.is_some() || self.recovery.config().is_some() || !history()
    }
}

fn from_prefs(raw: &PreferenceMap, fallback: Option<RetentionConfiguration>, allow_legacy: bool) -> Option<RetentionConfiguration> {
    use PrefKey::*;
    let time1 = long(raw, ONE_SHOT_RETENTION_SECONDS).filter(|&n| n >= 0);
    let bytes1 = long(raw, ONE_SHOT_AUDIO_MEMORY_SIZE).filter(|&n| n >= 0);
    let time2 = long(raw, RETENTION_SECONDS).filter(|&n| n >= 0);
    let bytes2 = long(raw, AUDIO_MEMORY_SIZE).filter(|&n| n >= 0);
    let sizes = bytes1.is_some() && bytes2.is_some();
    let times = time1.is_some() && time2.is_some();
    let mode = match raw.get(&RETENTION_MODE) {
        Some(PrefValue::Int(n)) => RetentionMode::from_code(*n)?,
        None if sizes && !times => RetentionMode::Size,
        None if times && !sizes => RetentionMode::Time,
        _ => return None,
    };
    if (mode == RetentionMode::Time && !times) || (mode == RetentionMode::Size && !sizes) { return None; }
    let fallback = fallback.unwrap_or_default();
    let cfg = RetentionConfiguration {
        mode, one_shot_seconds: time1.unwrap_or(fallback.one_shot_seconds),
        one_shot_bytes: bytes1.unwrap_or(fallback.one_shot_bytes),
        looping_seconds: time2.unwrap_or(fallback.looping_seconds), looping_bytes: bytes2.unwrap_or(fallback.looping_bytes),
    };
    match raw.get(&RETENTION_CONFIG_DIGEST) {
        Some(PrefValue::String(s)) if s.eq_ignore_ascii_case(&cfg.digest().ok()?) => Some(cfg),
        None if allow_legacy => Some(cfg),
        _ => None,
    }
}

impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub(super) fn history_may_exist(&self) -> bool {
        ["reverb", "reverb-one-shot"].iter().any(|name| {
            let store = self.root.join(name);
            match std::fs::symlink_metadata(&store) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => return false,
                Ok(meta) if meta.is_dir() => (),
                _ => return true,
            }
            let chunks = store.join("chunks");
            match std::fs::symlink_metadata(&chunks) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => false,
                Ok(meta) if meta.is_dir() => std::fs::read_dir(&chunks).map_or(true, |mut entries| entries.next().is_some()),
                _ => true,
            }
        })
    }
    pub(super) fn retention_read(&self, raw: &PreferenceMap) -> RetentionRead {
        let recovery = match self.dir.read(RETENTION_RECOVERY_FILE, 48) {
            Ok(None) => Recovery::Missing,
            Ok(Some(bytes)) => RetentionConfiguration::decode(&bytes).map_or(Recovery::Invalid, Recovery::Valid),
            Err(_) => Recovery::Invalid,
        };
        let primary = from_prefs(raw, recovery.config(), matches!(recovery, Recovery::Missing));
        let verified = from_prefs(raw, None, false);
        RetentionRead { recovery, primary, verified }
    }
    fn publish_retention(&self, cfg: RetentionConfiguration) -> io::Result<()> {
        self.dir.publish(RETENTION_RECOVERY_FILE, &cfg.encode()?).map(|_| ()).map_err(io::Error::other)
    }
    pub fn operational_retention(&self) -> io::Result<Option<ResolvedRetention>> {
        let owner = lock(&self.transaction)?;
        if owner.retention_unproven { return Ok(None); }
        Ok(self.retention_read(&self.backend.snapshot()?).resolve(|| self.history_may_exist()))
    }
    pub fn retention_mutation_safe(&self) -> io::Result<bool> {
        let _owner = lock(&self.transaction)?;
        Ok(self.retention_read(&self.backend.snapshot()?).mutation_safe(|| self.history_may_exist()))
    }
    /// Cross an independent write-ahead barrier before passing these limits to either store.
    /// A preference repair failure is reportable, but cannot revoke the now-durable recovery copy.
    pub fn prepare_capture_retention(&self, history_exists: bool) -> PreferenceResult<(ResolvedRetention, Option<PreferenceError>)> {
        let owner = lock(&self.transaction)?;
        if owner.retention_unproven { return Err(invalid("retention rollback is uncertain; explicit resolution required").into()); }
        let raw = self.backend.snapshot()?;
        self.prepare_retention_snapshot(&raw, history_exists)
    }
    /// Capture configuration and its eviction authority come from one immutable raw read.
    /// Release the transaction before configuring stores or handing work to Android.
    pub fn prepare_capture_preferences(&self, history_exists: bool) -> PreferenceResult<PreparedCapturePreferences> {
        let owner = lock(&self.transaction)?;
        if owner.retention_unproven { return Err(invalid("retention rollback is uncertain; explicit resolution required").into()); }
        let raw = self.backend.snapshot()?;
        let mut configuration = RecorderConfiguration::decode(&raw);
        if owner.auto_start_unavailable { configuration.auto_start_after_restart = false; }
        let silence = SilencePreferenceSnapshot::decode(&raw);
        let silence_warning = if owner.write_uncertain.contains(&PrefKey::SILENCE_GATE) {
            Some(invalid("uncertain silence configuration; silence gate disabled"))
        } else if !silence.valid { Some(invalid("unreadable silence configuration; silence gate disabled")) }
        else { None };
        let silence = if silence_warning.is_some() { SilenceGateConfig::default() } else { silence.config };
        let (retention, warning) = self.prepare_retention_snapshot(&raw, history_exists)?;
        Ok(PreparedCapturePreferences { tile_full_configuration_epoch: self.tile_full.configuration_epoch(),
            configuration, silence, silence_warning, retention, warning })
    }
    fn prepare_retention_snapshot(&self, raw: &PreferenceMap, history_exists: bool)
        -> PreferenceResult<(ResolvedRetention, Option<PreferenceError>)> {
        let read = self.retention_read(raw);
        let resolved = read.resolve(|| history_exists || self.history_may_exist())
            .ok_or_else(|| invalid("retention authority unavailable; preserving audio"))?;
        self.publish_retention(resolved.configuration)?;
        let warning = if read.verified == Some(resolved.configuration) {
            None
        } else {
            commit_or_restore(&self.backend, raw, &resolved.configuration.changes()?).err()
        };
        Ok((resolved, warning))
    }
    pub(super) fn retention_transaction(&self, owner: &mut DurableState, raw: &PreferenceMap,
        previous: RetentionConfiguration, next: RetentionConfiguration, changes: &PreferenceChanges,
        before_commit: impl FnOnce() -> io::Result<()>) -> PreferenceResult<()> {
        let mut attempted_prefs = false;
        let primary = match self.publish_retention(next).and_then(|()| {
            before_commit()?;
            attempted_prefs = true;
            commit(&self.backend, changes)
        }) {
            Ok(()) => {
                owner.retention_unproven = false;
                owner.remember_uncertainty(changes, &Ok(()));
                return Ok(());
            }
            Err(e) => e,
        };
        let mut rollback_errors: Vec<_> = self.publish_retention(previous).err().into_iter().collect();
        if attempted_prefs {
            let restored = commit(&self.backend, &rollback_values(raw, changes));
            if restored.is_err() { owner.write_uncertain.extend(changes.keys().copied()); }
            rollback_errors.extend(restored.err());
        }
        owner.retention_unproven |= !rollback_errors.is_empty();
        Err(PreferenceError { primary, rollback_errors })
    }
}

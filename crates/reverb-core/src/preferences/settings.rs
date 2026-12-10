use super::*;
use crate::ownership::{ServiceLease, ServiceLifetimes, ServiceOwner};
use PrefKey::*;
use std::sync::{Arc, Condvar};

#[derive(Default)]
struct CommitState { epoch: u64, accepted: usize }
#[derive(Default, Clone)]
pub struct SettingsCommitBarrier(Arc<(Mutex<CommitState>, Condvar)>);
pub struct AcceptedSettingsSave { barrier: SettingsCommitBarrier }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SettingsReadEpoch(u64);
impl SettingsCommitBarrier {
    /// Reserve synchronously in the click callback; move the permit with the exact submission
    /// into the process IO owner. Do not store it only inside the disposable Activity.
    pub fn accept(&self) -> io::Result<AcceptedSettingsSave> {
        let mut state = lock(&self.0.0)?;
        state.accepted = state.accepted.checked_add(1).ok_or_else(|| invalid("settings admission overflow"))?;
        state.epoch = state.epoch.wrapping_add(1);
        Ok(AcceptedSettingsSave { barrier: self.clone() })
    }
    pub fn read_settled<T>(&self, mut read: impl FnMut() -> io::Result<T>) -> io::Result<T> {
        self.read_settled_tagged(&mut read).map(|(_, value)| value)
    }
    /// Deliver on main only while this tag remains current; supersession retries, not fails.
    pub fn is_current(&self, epoch: SettingsReadEpoch) -> bool {
        self.0.0.try_lock().is_ok_and(|state| state.accepted == 0 && state.epoch == epoch.0)
    }
    pub fn read_settled_tagged<T>(&self, mut read: impl FnMut() -> io::Result<T>) -> io::Result<(SettingsReadEpoch, T)> {
        let settled = || {
            let owner = self.0.1.wait_while(lock(&self.0.0)?, |s| s.accepted != 0)
                .map_err(|_| io::Error::other("settings barrier poisoned"))?;
            Ok::<_, io::Error>(owner.epoch)
        };
        loop {
            let before = settled()?;
            let result = read();
            if before == settled()? { return result.map(|value| (SettingsReadEpoch(before), value)); }
        }
    }
}
impl Drop for AcceptedSettingsSave {
    fn drop(&mut self) {
        let (mutex, changed) = &*self.barrier.0;
        let mut state = mutex.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
        state.accepted -= 1;
        state.epoch = state.epoch.wrapping_add(1);
        changed.notify_all();
    }
}

pub const DURABLE_UI_RETRY_INITIAL_MILLIS: u64 = 500;
pub fn next_durable_ui_retry_millis(current: u64) -> u64 { current.saturating_mul(2).min(30_000) }

/// The Android bridge resolves the current service or performs started-Service handoff.
/// A true bound admission consumes the counted lease until audio-thread apply is terminal.
pub trait SettingsRuntimeApply {
    fn accept_bound_reload(&mut self, lease: ServiceLease) -> io::Result<bool>;
    /// True only after Android returns a non-null ComponentName and the started lifetime owns
    /// this counted reload. False or Err releases the supplied lease and triggers fallback.
    fn start_reload(&mut self, lease: ServiceLease) -> io::Result<bool>;
    /// Memory-only invalidation and asynchronous hydration/feedback scheduling.
    fn refresh_stopped_tiles(&mut self);
}
pub fn converge_committed_settings(runtime: &mut impl SettingsRuntimeApply,
    lifetimes: &ServiceLifetimes, listening: bool) -> io::Result<()> {
    let lease = || lifetimes.acquire(ServiceOwner::SettingsApply).ok_or_else(|| invalid("settings runtime lease overflow"));
    let result = (|| {
        if runtime.accept_bound_reload(lease()?)? { return Ok(true); }
        if !listening { return Ok(false); }
        if !runtime.start_reload(lease()?)? { return Err(io::Error::other("Settings runtime handoff returned no owner")); }
        Ok(true)
    })();
    match result {
        Ok(true) => Ok(()),
        Ok(false) => { runtime.refresh_stopped_tiles(); Ok(()) }
        Err(error) => { runtime.refresh_stopped_tiles(); Err(error) }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettingsSnapshot {
    pub theme: AppThemeMode,
    pub retention: RetentionConfiguration,
    pub format: Option<ExportFormat>,
    pub codec: Option<ExportCodec>,
    pub sample_format: PcmSampleFormat,
    pub source: Option<AudioSourceMode>,
    pub channel: Option<ChannelMode>,
    pub route: Option<InputRouteMode>,
    pub sample_rate: i32,
    pub export_tree: Option<String>,
    pub flac_compression: i32,
    pub quick_save_enabled: bool,
    pub quick_save_seconds: i32,
    pub silence_gate: String,
    pub silence_histogram: Option<String>,
    pub auto_start: bool,
}
impl SettingsSnapshot {
    fn input(&self) -> Option<AudioInput> {
        Some(AudioInput {
            rate: self.sample_rate, sample_format: self.sample_format, source: self.source?,
            channel: self.channel?, route: self.route?,
        })
    }
}
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettingsUiDraft {
    pub snapshot: SettingsSnapshot,
    pub one_shot_time: String, pub one_shot_size: String,
    pub looping_time: String, pub looping_size: String,
}
pub fn parse_retention_time_seconds(raw: &str) -> Option<i32> {
    let raw = raw.trim();
    if !raw.contains(':') {
        let minutes: f64 = raw.replace(',', ".").parse().ok()?;
        let seconds = minutes * 60.0;
        return (seconds.is_finite() && (0.0..=f64::from(i32::MAX)).contains(&seconds))
            .then(|| seconds.round() as i32);
    }
    let mut value = 0i64;
    let mut fields = 0;
    for (index, part) in raw.split(':').enumerate() {
        let field: i64 = part.parse().ok()?;
        if field < 0 || (index > 0 && field >= 60) || index >= 3 { return None; }
        value = value.checked_mul(60)?.checked_add(field)?;
        fields += 1;
    }
    (2..=3).contains(&fields).then(|| i32::try_from(value).ok()).flatten()
}
pub fn parse_retention_size_mib(raw: &str) -> Option<f64> {
    raw.trim().replace(',', ".").parse::<f64>().ok().filter(|n| n.is_finite())
}
pub fn retention_size_bytes(mib: f64) -> i64 {
    if !mib.is_finite() || mib <= 0.0 { 0 } else { (mib * 1_048_576.0).round() as i64 }
}
fn format_time(seconds: i64) -> String {
    let seconds = seconds.max(0);
    format!("{}:{:02}:{:02}", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
fn format_size(bytes: i64) -> String {
    format!("{:.3}", bytes.max(0) as f64 / 1_048_576.0)
        .trim_end_matches('0').trim_end_matches('.').to_owned()
}
impl SettingsUiDraft {
    pub fn normalized(snapshot: SettingsSnapshot) -> Self {
        let r = snapshot.retention;
        Self {
            snapshot, one_shot_time: format_time(r.one_shot_seconds), one_shot_size: format_size(r.one_shot_bytes),
            looping_time: format_time(r.looping_seconds), looping_size: format_size(r.looping_bytes),
        }
    }
    pub fn has_unsaved_changes(&self, baseline: &SettingsSnapshot) -> bool {
        if self.snapshot != *baseline { return true; }
        match self.snapshot.retention.mode {
            RetentionMode::Time => parse_retention_time_seconds(&self.one_shot_time).is_none() ||
                parse_retention_time_seconds(&self.looping_time).is_none(),
            RetentionMode::Size => [&self.one_shot_size, &self.looping_size].iter()
                .any(|text| parse_retention_size_mib(text).is_none_or(|n| n < 0.0)),
        }
    }
    /// Raw text is retained across Time/Size display changes. Update precise backing values only on a valid edit.
    pub fn edit_retention(&mut self, slot: BufferSlot, mode: RetentionMode, raw: String) {
        let value = &mut self.snapshot.retention;
        match (slot, mode) {
            (BufferSlot::OneShot, RetentionMode::Time) => {
                if let Some(n) = parse_retention_time_seconds(&raw) { value.one_shot_seconds = n.into(); }
                self.one_shot_time = raw;
            }
            (BufferSlot::Looping, RetentionMode::Time) => {
                if let Some(n) = parse_retention_time_seconds(&raw) { value.looping_seconds = n.into(); }
                self.looping_time = raw;
            }
            (BufferSlot::OneShot, RetentionMode::Size) => {
                if let Some(n) = parse_retention_size_mib(&raw).filter(|&n| n >= 0.0) { value.one_shot_bytes = retention_size_bytes(n); }
                self.one_shot_size = raw;
            }
            (BufferSlot::Looping, RetentionMode::Size) => {
                if let Some(n) = parse_retention_size_mib(&raw).filter(|&n| n >= 0.0) { value.looping_bytes = retention_size_bytes(n); }
                self.looping_size = raw;
            }
        }
    }
    /// The released Activity saveable v3 layout; old v1/v2 drafts can still be read.
    pub fn save_values(&self, auto_start: Option<bool>) -> Vec<PrefValue> {
        use PrefValue::*;
        let s = &self.snapshot;
        let r = s.retention;
        vec![Int(3), Int(s.theme.code()), Int(r.mode.code()),
            Int(r.one_shot_seconds.clamp(0, i64::from(i32::MAX)) as i32), Long(r.one_shot_bytes),
            Int(r.looping_seconds.clamp(0, i64::from(i32::MAX)) as i32), Long(r.looping_bytes),
            Int(s.format.map_or(-1, ExportFormat::code)), Int(s.codec.map_or(-1, ExportCodec::code)),
            Int(s.sample_format.code()), Int(s.source.map_or(-1, AudioSourceMode::code)),
            Int(s.channel.map_or(-1, ChannelMode::code)), Int(s.route.map_or(-1, InputRouteMode::code)), Int(s.sample_rate),
            String(s.export_tree.clone().unwrap_or_default()), Boolean(false), Int(s.flac_compression),
            Boolean(s.quick_save_enabled), Int(s.quick_save_seconds), String(s.silence_gate.clone()),
            String(self.one_shot_time.clone()), String(self.one_shot_size.clone()), String(self.looping_time.clone()),
            String(self.looping_size.clone()), String(s.silence_histogram.clone().unwrap_or_default()),
            auto_start.map_or_else(|| String(std::string::String::new()), Boolean)]
    }
    pub fn restore_values(v: &[PrefValue]) -> Option<(Self, Option<bool>)> {
        use PrefValue::*;
        let i = |at| if let Int(n) = v.get(at)? { Some(*n) } else { None };
        let l = |at| if let Long(n) = v.get(at)? { Some(*n) } else { None };
        let b = |at| if let Boolean(n) = v.get(at)? { Some(*n) } else { None };
        let s = |at| if let String(n) = v.get(at)? { Some(n.as_str()) } else { None };
        let ver = i(0)?;
        if !matches!((ver, v.len()), (1, 24) | (2, 25) | (3, 26)) { return None; }
        b(15)?;
        let auto = if ver == 3 {
            match &v[25] { Boolean(value) => Some(*value), String(s) if s.is_empty() => None, _ => return None }
        } else { None };
        let histogram = s(24).filter(|s| SilenceHistogram::decode(Some(s)).is_some()).map(str::to_owned);
        fn choice<T>(code: i32, decode: impl FnOnce(i32) -> Option<T>) -> Option<Option<T>> {
            if code == -1 { Some(None) } else { decode(code).map(Some) }
        }
        let draft = Self {
            snapshot: SettingsSnapshot {
                theme: AppThemeMode::from_code(i(1)?)?,
                retention: RetentionConfiguration {
                    mode: RetentionMode::from_code(i(2)?)?, one_shot_seconds: i(3)?.into(), one_shot_bytes: l(4)?,
                    looping_seconds: i(5)?.into(), looping_bytes: l(6)?,
                },
                format: choice(i(7)?, ExportFormat::from_code)?, codec: choice(i(8)?, ExportCodec::from_code)?,
                sample_format: PcmSampleFormat::from_code(i(9)?)?, source: choice(i(10)?, AudioSourceMode::from_code)?,
                channel: choice(i(11)?, ChannelMode::from_code)?, route: choice(i(12)?, InputRouteMode::from_code)?,
                sample_rate: i(13)?, export_tree: Some(s(14)?).filter(|s| !s.is_empty()).map(str::to_owned),
                flac_compression: i(16)?, quick_save_enabled: b(17)?, quick_save_seconds: i(18)?,
                silence_gate: s(19)?.to_owned(), silence_histogram: histogram, auto_start: auto.unwrap_or(false),
            },
            one_shot_time: s(20)?.to_owned(), one_shot_size: s(21)?.to_owned(),
            looping_time: s(22)?.to_owned(), looping_size: s(23)?.to_owned(),
        };
        Some((draft, auto))
    }
    pub fn validated(mut self) -> io::Result<Self> {
        let r = &mut self.snapshot.retention;
        match r.mode {
            RetentionMode::Time => {
                r.one_shot_seconds = parse_retention_time_seconds(&self.one_shot_time).ok_or_else(|| invalid("invalid one-shot time"))?.into();
                r.looping_seconds = parse_retention_time_seconds(&self.looping_time).ok_or_else(|| invalid("invalid looping time"))?.into();
            }
            RetentionMode::Size => {
                // The strings are rounded for presentation; retain exact byte values.
                if [&self.one_shot_size, &self.looping_size].iter().any(|s| parse_retention_size_mib(s).is_none_or(|n| n < 0.0)) {
                    return Err(invalid("invalid retention size"));
                }
            }
        }
        Ok(self)
    }
}

#[derive(Debug, Clone)]
pub struct SettingsDirectoryPickerState {
    active: bool, awaiting: bool, retired: bool, pending_tree: Option<String>,
}
impl SettingsDirectoryPickerState {
    pub fn new(active: bool) -> Self { Self { active, awaiting: false, retired: false, pending_tree: None } }
    pub fn set_panel_active(&mut self, active: bool) {
        self.active = active;
        if !active { self.retire(); }
    }
    pub fn accepts_result(&self) -> bool { self.active && self.awaiting && !self.retired }
    pub fn has_pending_selection(&self) -> bool { self.accepts_result() || self.pending_tree.is_some() }
    pub fn begin_request(&mut self) -> bool {
        if !self.active || self.awaiting || self.pending_tree.is_some() { return false; }
        self.awaiting = true;
        self.retired = false;
        true
    }
    pub fn retire(&mut self) {
        self.pending_tree = None;
        self.retired = self.awaiting;
    }
    /// Android acquires the retained grant first; Rust still verifies canonical URI spelling.
    pub fn receive_result(&mut self, value: Option<String>) {
        if !self.awaiting { return; }
        let accepts = self.accepts_result();
        self.awaiting = false;
        self.retired = false;
        self.pending_tree = value.filter(|s| accepts && canonical_document_tree(s).as_ref() == Some(s));
    }
    pub fn take_pending(&mut self, hydrated: bool) -> Option<String> {
        if !self.active || !hydrated { return None; }
        self.pending_tree.take()
    }
    pub fn save_values(&self) -> [PrefValue; 4] {
        [PrefValue::Boolean(self.active), PrefValue::Boolean(self.awaiting), PrefValue::Boolean(self.retired),
            PrefValue::String(self.pending_tree.clone().unwrap_or_default())]
    }
    pub fn restore(saved: &[PrefValue]) -> Option<Self> {
        let [PrefValue::Boolean(active), PrefValue::Boolean(awaiting), PrefValue::Boolean(retired), PrefValue::String(tree)] = saved
            else { return None; };
        if *retired && !*awaiting || !tree.is_empty() && (*awaiting || canonical_document_tree(tree).as_ref() != Some(tree)) {
            return None;
        }
        Some(Self { active: *active, awaiting: *awaiting, retired: *retired,
            pending_tree: (!tree.is_empty()).then(|| tree.clone()) })
    }
}

#[derive(Debug, Clone)]
pub struct SettingsBaseline { pub snapshot: SettingsSnapshot, pub silence: SilencePreferenceSnapshot }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SettingsSaveAdmission { activation: u64, edit_revision: u64 }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SettingsRetentionPreflight { Ready, Unsafe, Superseded }
impl SettingsSaveAdmission {
    pub fn preflight(self, safe: bool, current: Option<Self>) -> SettingsRetentionPreflight {
        if current != Some(self) { SettingsRetentionPreflight::Superseded }
        else if safe { SettingsRetentionPreflight::Ready }
        else { SettingsRetentionPreflight::Unsafe }
    }
}
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SettingsHydration { Applied, Superseded, Retired }
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SettingsPersistenceAttempt(u64);
pub struct SettingsSubmission {
    attempt: SettingsPersistenceAttempt, activation: u64, edit_revision: u64, output_revision: u64,
    pub previous: SettingsBaseline, pub snapshot: SettingsSnapshot,
}
impl SettingsSubmission {
    /// For a host whose typed scene already owns validation and the UI edit revision.
    /// Durable compare/commit still uses this exact baseline and immutable submission.
    pub fn from_host(previous: SettingsBaseline, snapshot: SettingsSnapshot) -> Self {
        Self { attempt: SettingsPersistenceAttempt(0), activation: 0, edit_revision: 0,
            output_revision: 0, previous, snapshot }
    }
}
#[derive(Debug)]
pub struct SettingsCommit {
    pub format: ExportFormat, pub auto_start: bool,
    /// Exact committed normalized snapshot, never reconstructed from later preference reads.
    pub baseline: SettingsBaseline,
    /// A durable save cannot be undone by Android failing to apply it.
    pub runtime_failure: Option<io::Error>,
}

pub struct SettingsDraftController {
    pub baseline: Option<SettingsBaseline>,
    pub displayed: Option<SettingsUiDraft>,
    active: bool,
    alive: bool,
    ready: bool,
    activation: u64,
    edit_revision: u64,
    pub output_revision: u64,
    pub calibration_reset_revision: u64,
    pub directory_picker: SettingsDirectoryPickerState,
    pending_restoration: Option<(SettingsUiDraft, Option<bool>)>,
    next_attempt: u64,
    persisting: Option<SettingsPersistenceAttempt>,
}
impl SettingsDraftController {
    pub fn new(active: bool, restored: &[PrefValue]) -> Self {
        Self::with_directory_picker(active, restored, &[])
    }
    pub fn with_directory_picker(active: bool, restored: &[PrefValue], directory_picker: &[PrefValue]) -> Self {
        let mut directory_picker = SettingsDirectoryPickerState::restore(directory_picker)
            .unwrap_or_else(|| SettingsDirectoryPickerState::new(active));
        directory_picker.set_panel_active(active);
        Self {
            baseline: None, displayed: None, active, alive: true, ready: false, activation: 1,
            edit_revision: 0, output_revision: 0, calibration_reset_revision: 0, next_attempt: 0, persisting: None,
            directory_picker,
            pending_restoration: active.then(|| SettingsUiDraft::restore_values(restored)).flatten(),
        }
    }
    pub fn activation(&self) -> u64 { self.activation }
    pub fn accepts_input(&self, activation: u64, actually_active: bool) -> bool {
        self.alive && self.active && self.ready && activation == self.activation && actually_active
    }
    pub fn has_unsaved_changes(&self) -> bool {
        self.displayed.as_ref().zip(self.baseline.as_ref()).is_some_and(|(d, b)| d.has_unsaved_changes(&b.snapshot))
    }
    pub fn set_active(&mut self, active: bool) {
        if !self.alive || self.active == active { return; }
        self.active = active;
        self.directory_picker.set_panel_active(active);
        self.activation = self.activation.wrapping_add(1);
        self.ready = false;
        if !active {
            self.pending_restoration = None;
            if self.persisting.is_none() { self.undo(); }
        } else if self.persisting.is_none() && self.has_unsaved_changes() { self.ready = true; }
    }
    pub fn begin_hydration(&mut self) -> Option<SettingsSaveAdmission> {
        if !self.alive || !self.active || self.persisting.is_some() || self.has_unsaved_changes() { return None; }
        self.ready = false;
        Some(SettingsSaveAdmission { activation: self.activation, edit_revision: self.edit_revision })
    }
    pub fn finish_hydration(&mut self, owner: SettingsSaveAdmission, baseline: SettingsBaseline,
        restore_fields: impl FnOnce(SettingsUiDraft) -> SettingsUiDraft) -> SettingsHydration {
        if !self.alive || !self.active || owner.activation != self.activation { return SettingsHydration::Retired; }
        if owner.edit_revision != self.edit_revision || self.persisting.is_some() {
            self.ready = self.persisting.is_none() && self.has_unsaved_changes();
            return SettingsHydration::Superseded;
        }
        self.output_revision = self.output_revision.wrapping_add(1);
        self.calibration_reset_revision = self.calibration_reset_revision.wrapping_add(1);
        self.displayed = Some(if let Some((mut restored, auto)) = self.pending_restoration.take() {
            self.output_revision = self.output_revision.wrapping_add(1);
            restored.snapshot.auto_start = auto.unwrap_or(baseline.snapshot.auto_start);
            restore_fields(restored)
        } else { SettingsUiDraft::normalized(baseline.snapshot.clone()) });
        self.baseline = Some(baseline);
        self.ready = true;
        self.apply_pending_directory_result();
        SettingsHydration::Applied
    }
    pub fn edited(&mut self, draft: SettingsUiDraft, explicit_output: bool) {
        self.displayed = Some(draft);
        self.edit_revision = self.edit_revision.wrapping_add(1);
        if explicit_output { self.output_revision = self.output_revision.wrapping_add(1); }
    }
    pub fn receive_directory_result(&mut self, canonical_tree: Option<String>, actually_active: bool) {
        if !actually_active { self.directory_picker.set_panel_active(false); }
        self.directory_picker.receive_result(canonical_tree);
        self.apply_pending_directory_result();
    }
    fn apply_pending_directory_result(&mut self) {
        if let Some(tree) = self.directory_picker.take_pending(self.alive && self.active && self.ready) {
            if let Some(draft) = &mut self.displayed {
                draft.snapshot.export_tree = Some(tree);
                self.edit_revision = self.edit_revision.wrapping_add(1);
            }
        }
    }
    pub fn undo(&mut self) -> bool {
        if !self.has_unsaved_changes() { return false; }
        self.pending_restoration = None;
        self.directory_picker.retire();
        self.edit_revision = self.edit_revision.wrapping_add(1);
        self.output_revision = self.output_revision.wrapping_add(1);
        self.calibration_reset_revision = self.calibration_reset_revision.wrapping_add(1);
        self.displayed = self.baseline.as_ref().map(|b| SettingsUiDraft::normalized(b.snapshot.clone()));
        true
    }
    pub fn admission(&self, owner_active: bool, restoration_conflict: bool) -> Option<SettingsSaveAdmission> {
        (self.alive && self.active && owner_active && !restoration_conflict)
            .then_some(SettingsSaveAdmission { activation: self.activation, edit_revision: self.edit_revision })
    }
    pub fn begin_persistence(&mut self, admission: SettingsSaveAdmission) -> Option<SettingsPersistenceAttempt> {
        if !self.ready || self.persisting.is_some() || self.admission(true, false) != Some(admission) { return None; }
        self.next_attempt = self.next_attempt.checked_add(1)?;
        let attempt = SettingsPersistenceAttempt(self.next_attempt);
        self.persisting = Some(attempt);
        Some(attempt)
    }
    pub fn submission(&mut self, attempt: SettingsPersistenceAttempt, draft: SettingsUiDraft) -> io::Result<SettingsSubmission> {
        if self.persisting != Some(attempt) { return Err(invalid("retired Settings save")); }
        let draft = draft.validated()?;
        let previous = self.baseline.clone().ok_or_else(|| invalid("Settings not hydrated"))?;
        let snapshot = draft.snapshot.clone();
        self.displayed = Some(draft);
        Ok(SettingsSubmission { attempt, activation: self.activation, edit_revision: self.edit_revision,
            output_revision: self.output_revision, previous, snapshot })
    }
    /// UI tail only: it cannot bless edits newer than the exact immutable submission.
    pub fn committed(&mut self, submission: &SettingsSubmission, commit: &SettingsCommit) -> bool {
        if !self.alive || self.persisting != Some(submission.attempt) { return false; }
        let baseline = commit.baseline.clone();
        if submission.edit_revision == self.edit_revision {
            self.displayed = Some(SettingsUiDraft::normalized(baseline.snapshot.clone()));
        } else if let Some(displayed) = &mut self.displayed {
            if submission.output_revision == self.output_revision { displayed.snapshot.format = Some(commit.format); }
            displayed.snapshot.auto_start = commit.auto_start;
        }
        self.baseline = Some(baseline);
        self.active && self.activation == submission.activation && !self.has_unsaved_changes()
    }
    pub fn finish_persistence(&mut self, attempt: SettingsPersistenceAttempt) {
        if self.persisting != Some(attempt) { return; }
        self.persisting = None;
        if !self.alive { return; }
        if !self.active { self.undo(); }
        self.ready = self.active && self.has_unsaved_changes();
    }
    pub fn saved_values(&self) -> Vec<PrefValue> {
        if !self.active || !self.alive { return Vec::new(); }
        match (&self.displayed, &self.baseline) {
            (Some(draft), Some(baseline)) if self.persisting.is_some() || draft.snapshot != baseline.snapshot ||
                *draft != SettingsUiDraft::normalized(draft.snapshot.clone()) =>
                draft.save_values((draft.snapshot.auto_start != baseline.snapshot.auto_start).then_some(draft.snapshot.auto_start)),
            (None, _) => self.pending_restoration.as_ref().map_or_else(Vec::new, |(draft, auto)| draft.save_values(*auto)),
            _ => Vec::new(),
        }
    }
    pub fn dispose(&mut self) {
        self.alive = false;
        self.ready = false;
        self.activation = self.activation.wrapping_add(1);
    }
}

impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn read_settings(&self) -> io::Result<SettingsBaseline> {
        self.settings_barrier.read_settled(|| self.read_committed_settings())
    }
    /// Serial writer terminal only, after its own commit. Does not wait for queued saves.
    pub fn read_committed_settings(&self) -> io::Result<SettingsBaseline> {
            let owner = lock(&self.transaction)?;
            let raw = self.backend.snapshot()?;
            let cfg = RecorderConfiguration::decode(&raw);
            let mut silence = SilencePreferenceSnapshot::decode(&raw);
            if owner.write_uncertain.contains(&SILENCE_GATE) {
                silence.valid = false;
                silence.config = SilenceGateConfig::default();
            }
            let mut retention = self.retention_read(&raw).settings_baseline(|| self.history_may_exist());
            retention.one_shot_seconds = retention.one_shot_seconds.min(i64::from(i32::MAX));
            retention.looping_seconds = retention.looping_seconds.min(i64::from(i32::MAX));
            let snapshot = SettingsSnapshot {
                theme: cfg.theme, retention, format: Some(cfg.output_format), codec: Some(cfg.output_codec),
                sample_format: cfg.input.sample_format, source: Some(cfg.input.source), channel: Some(cfg.input.channel),
                route: Some(cfg.input.route), sample_rate: cfg.input.rate,
                export_tree: string(&raw, EXPORT_DIRECTORY_URI).and_then(canonical_document_tree),
                flac_compression: cfg.flac_compression, quick_save_enabled: cfg.quick_save_enabled,
                quick_save_seconds: cfg.quick_save_seconds, silence_gate: silence.config.encode()?,
                silence_histogram: string(&raw, SILENCE_CALIBRATION_HISTOGRAM)
                    .filter(|s| SilenceHistogram::decode(Some(s)).is_some()).map(str::to_owned),
                auto_start: cfg.auto_start_after_restart && !owner.auto_start_unavailable,
            };
            Ok(SettingsBaseline { snapshot, silence })
    }
    /// Worker entry point. The permit spans commit, publication, and irrevocable runtime handoff.
    pub fn save_settings(&self, permit: AcceptedSettingsSave, submission: &SettingsSubmission,
        overlay_available: impl FnOnce() -> io::Result<bool>, publish_committed: impl FnOnce(&SettingsBaseline),
        runtime: &mut impl SettingsRuntimeApply, lifetimes: &ServiceLifetimes) -> PreferenceResult<SettingsCommit> {
        if !Arc::ptr_eq(&permit.barrier.0, &self.settings_barrier.0) {
            return Err(invalid("Settings permit belongs to a different preference owner").into());
        }
        let baseline = self.commit_settings(submission, overlay_available, publish_committed)?;
        let format = baseline.snapshot.format.ok_or_else(|| invalid("committed output format missing"))?;
        let auto_start = baseline.snapshot.auto_start;
        let listening = self.capture_intent().is_ok_and(|(_, intent)| intent.enabled);
        let runtime_failure = converge_committed_settings(runtime, lifetimes, listening).err();
        drop(permit);
        Ok(SettingsCommit { format, auto_start, baseline, runtime_failure })
    }
    fn commit_settings(&self, submission: &SettingsSubmission, overlay_available: impl FnOnce() -> io::Result<bool>,
        publish: impl FnOnce(&SettingsBaseline)) -> PreferenceResult<SettingsBaseline> {
        let mut state = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let previous = &submission.previous;
        let next = &submission.snapshot;
        let configured = RecorderConfiguration::decode(&raw);
        let input = next.input().ok_or_else(|| invalid("incomplete input configuration"))?;
        let active = match next.retention.mode {
            RetentionMode::Time => [next.retention.one_shot_seconds, next.retention.looping_seconds],
            RetentionMode::Size => [next.retention.one_shot_bytes, next.retention.looping_bytes],
        };
        if active.iter().all(|&value| value == 0) || active.iter().any(|&value| value < 0 ||
            match next.retention.mode {
                RetentionMode::Time => value > i64::from(i32::MAX),
                RetentionMode::Size => value > 0 && value < input.frame_bytes(),
            }) {
            return Err(invalid("invalid active retention limits").into());
        }
        if next.silence_histogram.as_deref().is_some_and(|value| SilenceHistogram::decode(Some(value)).is_none()) {
            return Err(invalid("invalid silence histogram").into());
        }
        let chosen = next.format.ok_or_else(|| invalid("no output format selected"))?;
        let format = if Some(chosen) == previous.snapshot.format { configured.output_format } else { chosen };
        if !STANDARD_SAMPLE_RATES.contains(&input.rate) ||
            !export_configuration_supported(format, input.rate, input.channel.channels()) ||
            (format == ExportFormat::Flac && input.sample_format != PcmSampleFormat::Pcm16) ||
            !(0..=8).contains(&next.flac_compression) || !(1..=86400).contains(&next.quick_save_seconds) {
            return Err(invalid("unsupported Settings configuration").into());
        }
        if raw.get(&SILENCE_GATE) != previous.silence.raw.as_ref() {
            return Err(invalid("silence settings changed").into());
        }
        let write_curve = previous.silence.valid || next.silence_gate != previous.snapshot.silence_gate;
        let write_auto = next.auto_start != previous.snapshot.auto_start;
        let auto_start = if write_auto { next.auto_start } else { configured.auto_start_after_restart && !state.auto_start_unavailable };
        let retention = self.retention_read(&raw);
        if !retention.mutation_safe(|| self.history_may_exist()) { return Err(invalid("unsafe retention mutation").into()); }
        let rollback = retention.settings_baseline(|| self.history_may_exist());
        let resize = rollback.mode != next.retention.mode ||
            configured.input.rate != input.rate || configured.input.channel != input.channel ||
            configured.input.sample_format != input.sample_format ||
            match next.retention.mode {
                RetentionMode::Size => next.retention.one_shot_bytes > rollback.one_shot_bytes,
                RetentionMode::Time => next.retention.one_shot_seconds > rollback.one_shot_seconds,
            };
        let fence_full = resize || state.retention_unproven ||
            rollback.normalized(BufferSlot::OneShot, configured.input) != next.retention.normalized(BufferSlot::OneShot, input);
        let mut snapshot = next.clone();
        snapshot.format = Some(format);
        snapshot.codec = Some(ExportCodec::Pcm16);
        snapshot.auto_start = auto_start;
        snapshot.export_tree = next.export_tree.as_deref().map(|s| canonical_document_tree(s)
            .ok_or_else(|| invalid("invalid export tree"))).transpose()?;
        let silence = if write_curve {
            SilencePreferenceSnapshot { raw: Some(PrefValue::String(next.silence_gate.clone())),
                config: SilenceGateConfig::decode(Some(&next.silence_gate))?, valid: true }
        } else { previous.silence.clone() };
        let baseline = SettingsBaseline { snapshot, silence };
        let mut changes = next.retention.changes()?;
        changes.extend([
            (OUTPUT_FORMAT, Some(PrefValue::Int(format.code()))), (OUTPUT_CODEC, Some(PrefValue::Int(ExportCodec::Pcm16.code()))),
            (FLAC_COMPRESSION_LEVEL, Some(PrefValue::Int(next.flac_compression))),
            (QUICK_SAVE_ENABLED, Some(PrefValue::Boolean(next.quick_save_enabled))),
            (QUICK_SAVE_SECONDS, Some(PrefValue::Int(next.quick_save_seconds))),
            (SILENCE_CALIBRATION_HISTOGRAM, next.silence_histogram.clone().map(PrefValue::String)),
            (PCM_SAMPLE_FORMAT, Some(PrefValue::Int(input.sample_format.code()))),
            (AUDIO_SOURCE, Some(PrefValue::Int(input.source.code()))),
            (CHANNEL_MODE, Some(PrefValue::Int(input.channel.code()))),
            (INPUT_ROUTE, Some(PrefValue::Int(input.route.code()))), (SAMPLE_RATE, Some(PrefValue::Int(input.rate))),
            (THEME_MODE, Some(PrefValue::Int(next.theme.code()))),
            (EXPORT_DIRECTORY_URI, baseline.snapshot.export_tree.clone().map(PrefValue::String)),
        ]);
        if write_auto { changes.insert(AUTO_START_AFTER_RESTART, Some(PrefValue::Boolean(auto_start))); }
        if write_curve {
            changes.insert(SILENCE_GATE, Some(PrefValue::String(next.silence_gate.clone())));
        }
        if resize { changes.insert(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(false))); }
        let mut prefs_attempted = false;
        let result = self.retention_transaction(&mut state, &raw, rollback, next.retention, &changes, || {
            if write_auto && auto_start && !overlay_available()? { return Err(invalid("auto-start permission unavailable")); }
            prefs_attempted = true;
            Ok(())
        });
        if let Err(mut failure) = result {
            if prefs_attempted && write_auto && (state.write_uncertain.contains(&AUTO_START_AFTER_RESTART) ||
                matches!(raw.get(&AUTO_START_AFTER_RESTART), Some(PrefValue::Unsupported | PrefValue::Null))) {
                state.auto_start_unavailable = true;
            }
            if prefs_attempted && resize {
                let (generation, full) = self.tile_full.latest();
                if generation > state.tile_full_invalid_through {
                    let correction = [(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(full)))].into();
                    if let Err(error) = self.backend.apply(&correction) {
                        state.write_uncertain.insert(QUICK_TILE_ONE_SHOT_FULL);
                        failure.rollback_errors.push(error);
                    } else { state.write_uncertain.remove(&QUICK_TILE_ONE_SHOT_FULL); }
                }
            }
            return Err(failure);
        }
        if fence_full { state.tile_full_invalid_through = self.tile_full.invalidate(resize); }
        if write_auto { state.auto_start_unavailable = false; }
        state.silence_revision = state.silence_revision.saturating_add(1);
        // Callback publishes exact process state only; do not reenter preferences here.
        publish(&baseline);
        Ok(baseline)
    }
}

use super::*;
use PrefKey::*;
use std::sync::{Arc, atomic::{AtomicU8, Ordering}};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OnboardingFinishState { Idle, Running, Succeeded }
#[derive(Default, Clone)]
pub struct OnboardingFinishCoordinator(Arc<AtomicU8>);
pub struct AcceptedOnboardingFinish { state: Arc<AtomicU8> }
impl OnboardingFinishCoordinator {
    pub fn state(&self) -> OnboardingFinishState {
        match self.0.load(Ordering::Acquire) { 1 => OnboardingFinishState::Running, 2 => OnboardingFinishState::Succeeded,
            _ => OnboardingFinishState::Idle }
    }
    /// Claim before returning from Finish; submit this permit and the immutable selection to
    /// process-lifetime IO. Dropping a rejected or failed submission restores Idle.
    pub fn accept(&self) -> Option<AcceptedOnboardingFinish> {
        self.0.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).ok()?;
        Some(AcceptedOnboardingFinish { state: self.0.clone() })
    }
}
impl Drop for AcceptedOnboardingFinish {
    fn drop(&mut self) { let _ = self.state.compare_exchange(1, 0, Ordering::AcqRel, Ordering::Acquire); }
}

#[derive(Debug, Clone, PartialEq)]
pub struct OnboardingAudioSelection {
    pub compression_enabled: bool,
    pub skip_silence: bool,
    pub flac_compression: Option<i32>,
    pub silence: Option<SilenceGateConfig>,
    pub silence_histogram: Option<String>,
}
impl OnboardingAudioSelection {
    pub fn restore_switches(mut configured: Self, restored: &Self) -> Self {
        configured.compression_enabled = restored.compression_enabled;
        configured.skip_silence = restored.skip_silence;
        configured
    }
}
#[derive(Debug, Clone)]
pub struct OnboardingConfiguration {
    pub one_shot_enabled: bool, pub looping_enabled: bool,
    pub audio: OnboardingAudioSelection, pub input: AudioInput,
    pub compression_available: bool, pub silence_valid: bool,
}
#[derive(Debug, Clone)]
pub struct OnboardingSelection {
    pub one_shot_enabled: bool, pub looping_enabled: bool,
    pub original_audio: OnboardingAudioSelection, pub audio: OnboardingAudioSelection,
}
impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn onboarding_pending(&self) -> io::Result<bool> {
        match self.onboarding_finish.state() {
            OnboardingFinishState::Running => Ok(true),
            OnboardingFinishState::Succeeded => Ok(false),
            OnboardingFinishState::Idle => {
                let owner = lock(&self.transaction)?;
                match self.onboarding_finish.state() {
                    OnboardingFinishState::Running => return Ok(true),
                    OnboardingFinishState::Succeeded => return Ok(false),
                    OnboardingFinishState::Idle => (),
                }
                let raw = self.backend.snapshot()?;
                Ok(owner.write_uncertain.contains(&ONBOARDING_SHOWN) || !boolean(&raw, ONBOARDING_SHOWN, false))
            }
        }
    }
    pub fn read_onboarding(&self) -> io::Result<OnboardingConfiguration> {
        let owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let cfg = RecorderConfiguration::decode(&raw);
        let mut silence = SilencePreferenceSnapshot::decode(&raw);
        if owner.write_uncertain.contains(&SILENCE_GATE) {
            silence.config = SilenceGateConfig::default();
            silence.valid = false;
        }
        let retention = if owner.retention_unproven { None }
            else { self.retention_read(&raw).resolve(|| self.history_may_exist()) };
        Ok(OnboardingConfiguration {
            one_shot_enabled: retention.is_some_and(|r| r.configuration.normalized(BufferSlot::OneShot, cfg.input) > 0),
            looping_enabled: retention.is_some_and(|r| r.configuration.normalized(BufferSlot::Looping, cfg.input) > 0),
            audio: OnboardingAudioSelection {
                compression_enabled: cfg.output_format == ExportFormat::Flac, skip_silence: silence.config.enabled,
                flac_compression: Some(cfg.flac_compression), silence: Some(silence.config),
                silence_histogram: (!owner.write_uncertain.contains(&SILENCE_CALIBRATION_HISTOGRAM))
                    .then(|| string(&raw, SILENCE_CALIBRATION_HISTOGRAM).map(str::to_owned)).flatten(),
            },
            input: cfg.input, compression_available: cfg.input.sample_format == PcmSampleFormat::Pcm16,
            silence_valid: silence.valid,
        })
    }
    /// Finish reports runtime handoff separately; a durable Finish always suppresses onboarding.
    pub fn finish_onboarding(&self, permit: AcceptedOnboardingFinish, selection: &OnboardingSelection,
        runtime: &mut impl SettingsRuntimeApply, lifetimes: &crate::ownership::ServiceLifetimes)
        -> PreferenceResult<Option<io::Error>> {
        if !Arc::ptr_eq(&permit.state, &self.onboarding_finish.0) {
            return Err(invalid("onboarding permit belongs to a different preference owner").into());
        }
        self.commit_onboarding(selection)?;
        // First-run Finish must apply the committed configuration even with capture off.
        let runtime_error = converge_committed_settings(runtime, lifetimes, true).err();
        permit.state.store(2, Ordering::Release);
        Ok(runtime_error)
    }
    fn commit_onboarding(&self, selection: &OnboardingSelection) -> PreferenceResult<()> {
        if !selection.one_shot_enabled && !selection.looping_enabled {
            return Err(invalid("at least one onboarding buffer must be enabled").into());
        }
        let mut owner = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let read = self.retention_read(&raw);
        if !read.mutation_safe(|| self.history_may_exist()) { return Err(invalid("unsafe onboarding retention mutation").into()); }
        let previous = read.settings_baseline(|| self.history_may_exist());
        let mut next = previous;
        let defaults = RetentionConfiguration::default();
        let configured = RecorderConfiguration::decode(&raw);
        let keep = |enabled, slot, fallback| if !enabled { 0 }
            else if previous.normalized(slot, configured.input) > 0 {
                match (previous.mode, slot) {
                    (RetentionMode::Time, BufferSlot::OneShot) => previous.one_shot_seconds,
                    (RetentionMode::Time, BufferSlot::Looping) => previous.looping_seconds,
                    (RetentionMode::Size, BufferSlot::OneShot) => previous.one_shot_bytes,
                    (RetentionMode::Size, BufferSlot::Looping) => previous.looping_bytes,
                }
            } else { fallback };
        match next.mode {
            RetentionMode::Size => {
                next.one_shot_bytes = keep(selection.one_shot_enabled, BufferSlot::OneShot, defaults.one_shot_bytes);
                next.looping_bytes = keep(selection.looping_enabled, BufferSlot::Looping, defaults.looping_bytes);
            }
            RetentionMode::Time => {
                next.one_shot_seconds = keep(selection.one_shot_enabled, BufferSlot::OneShot, defaults.one_shot_seconds);
                next.looping_seconds = keep(selection.looping_enabled, BufferSlot::Looping, defaults.looping_seconds);
            }
        }
        let original = &selection.original_audio;
        let selected = &selection.audio;
        let format = if original.compression_enabled == selected.compression_enabled { configured.output_format }
            else if selected.compression_enabled { ExportFormat::Flac } else { ExportFormat::Wav };
        if !export_configuration_supported(format, configured.input.rate, configured.input.channel.channels()) ||
            (format == ExportFormat::Flac && configured.input.sample_format != PcmSampleFormat::Pcm16) {
            return Err(invalid("unsupported onboarding export configuration").into());
        }
        let compression = selected.flac_compression.filter(|n| Some(*n) != original.flac_compression)
            .unwrap_or(configured.flac_compression);
        if !(0..=8).contains(&compression) { return Err(invalid("invalid FLAC compression").into()); }
        let silence_uncertain = owner.write_uncertain.contains(&SILENCE_GATE);
        let histogram_uncertain = owner.write_uncertain.contains(&SILENCE_CALIBRATION_HISTOGRAM);
        let current_silence = if silence_uncertain { SilenceGateConfig::default() }
            else { SilencePreferenceSnapshot::decode(&raw).config };
        let changed_curve = selected.silence.as_ref().filter(|cfg| original.silence.as_ref().is_none_or(|old| old.points != cfg.points));
        let histogram_changed = selected.silence_histogram != original.silence_histogram;
        let histogram = if histogram_changed { selected.silence_histogram.as_deref() }
            else if histogram_uncertain { None } else { string(&raw, SILENCE_CALIBRATION_HISTOGRAM) };
        let enabled = if original.skip_silence == selected.skip_silence { current_silence.enabled } else { selected.skip_silence };
        if let Some(changed) = changed_curve {
            if !silence_uncertain && original.silence.as_ref().is_some_and(|o| current_silence.points != o.points && current_silence.points != changed.points) {
                return Err(invalid("onboarding silence curve changed").into());
            }
            let curve_histogram = if histogram_uncertain && !histogram_changed { None }
                else { selected.silence_histogram.as_deref() };
            if enabled && SilenceHistogram::decode(curve_histogram).is_none_or(|h| h.input != configured.input) {
                return Err(invalid("onboarding calibration input changed").into());
            }
        }
        if histogram_changed && histogram.is_some() &&
            SilenceHistogram::decode(histogram).is_none_or(|h| h.input != configured.input) {
            return Err(invalid("onboarding calibration input changed").into());
        }
        let mut silence = changed_curve.cloned().unwrap_or(current_silence);
        silence.enabled = enabled;
        let mut changes = next.changes()?;
        changes.extend([
            (ONBOARDING_SHOWN, Some(PrefValue::Boolean(true))),
            (OUTPUT_FORMAT, Some(PrefValue::Int(format.code()))),
            (FLAC_COMPRESSION_LEVEL, Some(PrefValue::Int(compression))),
            (SILENCE_GATE, Some(PrefValue::String(silence.encode()?))),
        ]);
        if histogram_changed {
            changes.insert(SILENCE_CALIBRATION_HISTOGRAM, histogram.map(|h| PrefValue::String(h.to_owned())));
        } else if !histogram_uncertain {
            let payload = raw.get(&SILENCE_CALIBRATION_HISTOGRAM).filter(|value|
                matches!(value, PrefValue::String(_) | PrefValue::Utf16String(_))).cloned();
            changes.insert(SILENCE_CALIBRATION_HISTOGRAM, payload);
        }
        let fence_full = owner.retention_unproven || previous.mode != next.mode ||
            previous.normalized(BufferSlot::OneShot, configured.input) != next.normalized(BufferSlot::OneShot, configured.input);
        self.retention_transaction(&mut owner, &raw, previous, next, &changes, || Ok(()))?;
        if fence_full { owner.tile_full_invalid_through = self.tile_full.invalidate(false); }
        owner.silence_revision = owner.silence_revision.saturating_add(1);
        Ok(())
    }
}

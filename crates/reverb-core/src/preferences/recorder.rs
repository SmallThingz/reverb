use super::*;

macro_rules! coded {
    ($name:ident { $($item:ident = $code:literal : $old:literal),+ $(,)? }) => {
        #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
        #[repr(u8)]
        pub enum $name { $($item = $code),+ }
        impl $name {
            pub const fn code(self) -> i32 { self as i32 }
            pub const fn from_code(value: i32) -> Option<Self> {
                match value { $($code => Some(Self::$item)),+, _ => None }
            }
            pub fn from_legacy(value: &str) -> Option<Self> {
                match value { $($old => Some(Self::$item)),+, _ => None }
            }
            fn read(raw: &PreferenceMap, key: PrefKey, fallback: Self) -> Self {
                match raw.get(&key) {
                    Some(PrefValue::Int(n)) => Self::from_code(*n),
                    Some(PrefValue::String(s)) => Self::from_legacy(s),
                    _ => None,
                }.unwrap_or(fallback)
            }
        }
    };
}
coded!(BufferSlot { OneShot = 0: "ONE_SHOT", Looping = 1: "LOOPING" });
impl BufferSlot {
    /// Presentation preference only; never grants capture authority.
    pub fn read_preferred(raw: &PreferenceMap) -> Option<Self> {
        match raw.get(&PrefKey::CAPTURE_BUFFER_SLOT) {
            Some(PrefValue::Int(code)) => Self::from_code(*code),
            Some(PrefValue::String(name)) => Self::from_legacy(name),
            _ => None,
        }
    }
}
coded!(RetentionMode { Size = 0: "size", Time = 1: "time" });
coded!(ExportFormat { Wav = 1: "wav", Flac = 2: "flac" });
coded!(ExportCodec { Pcm16 = 1: "pcm_16" });
coded!(PcmSampleFormat { Pcm8 = 1: "pcm_8", Pcm16 = 2: "pcm_16", Float = 3: "pcm_float" });
coded!(InputRouteMode { Auto = 0: "auto", BuiltinMic = 1: "builtin_mic" });
coded!(ChannelMode { Mono = 1: "mono", Stereo = 2: "stereo" });
coded!(AppThemeMode { System = 0: "system", Light = 1: "light", Dark = 2: "dark" });
coded!(AudioSourceMode {
    VoiceRecognition = 6: "voice_recognition", VoiceCommunication = 7: "voice_communication",
    VoicePerformance = 10: "voice_performance", Camcorder = 5: "camcorder", Default = 0: "default",
    Mic = 1: "mic", Unprocessed = 9: "unprocessed", VoiceCall = 4: "voice_call",
    VoiceUplink = 2: "voice_uplink", VoiceDownlink = 3: "voice_downlink", RemoteSubmix = 8: "remote_submix",
});
impl AudioSourceMode {
    pub fn available(sdk: u32) -> impl Iterator<Item = Self> {
        use AudioSourceMode::*;
        [VoiceRecognition, VoiceCommunication, VoicePerformance, Camcorder, Default, Mic, Unprocessed]
            .into_iter().filter(move |mode| *mode != VoicePerformance || sdk >= 29)
    }
}
impl PcmSampleFormat {
    pub const fn bytes_per_sample(self) -> i64 { match self { Self::Pcm8 => 1, Self::Pcm16 => 2, Self::Float => 4 } }
}
impl ChannelMode { pub const fn channels(self) -> i32 { self.code() } }
pub const STANDARD_SAMPLE_RATES: [i32; 13] = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350];
pub const DEFAULT_SAMPLE_RATE: i32 = 44100;
pub const DEFAULT_FLAC_COMPRESSION: i32 = 5;
pub const DEFAULT_QUICK_SAVE_SECONDS: i32 = 120;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioInput {
    pub rate: i32,
    pub sample_format: PcmSampleFormat,
    pub channel: ChannelMode,
    pub source: AudioSourceMode,
    pub route: InputRouteMode,
}
impl AudioInput {
    pub fn frame_bytes(self) -> i64 { i64::from(self.channel.channels()) * self.sample_format.bytes_per_sample() }
    pub fn bytes_per_second(self) -> i64 { i64::from(self.rate.max(0)) * self.frame_bytes() }
    pub fn resolve_rate(self, format: ExportFormat, mut supported: impl FnMut(Self) -> bool) -> Option<i32> {
        if export_configuration_supported(format, self.rate, self.channel.channels()) && supported(self) {
            return Some(self.rate);
        }
        let mut rates = STANDARD_SAMPLE_RATES;
        if self.rate > 0 {
            rates.sort_by_key(|&n| if n > self.rate { (0, n) } else { (1, -n) });
        }
        rates.into_iter().filter(|&rate| rate != self.rate).find(|&rate| {
            export_configuration_supported(format, rate, self.channel.channels()) &&
                supported(Self { rate, ..self })
        })
    }
}
pub fn export_configuration_supported(format: ExportFormat, rate: i32, channels: i32) -> bool {
    rate > 0 && (1..=2).contains(&channels) && (format != ExportFormat::Flac || rate <= 655350)
}
pub fn export_frame_limit(format: ExportFormat, input: AudioInput) -> i64 {
    if !export_configuration_supported(format, input.rate, input.channel.channels()) { return 0; }
    if format == ExportFormat::Flac { return 0xF_FFFF_FFFF; }
    let encoding = match input.sample_format {
        PcmSampleFormat::Pcm8 => crate::audio::SampleEncoding::U8,
        PcmSampleFormat::Pcm16 => crate::audio::SampleEncoding::I16,
        PcmSampleFormat::Float => crate::audio::SampleEncoding::F32,
    };
    crate::audio::wav::max_frames(crate::audio::PcmFormat {
        sample_rate: input.rate as u32, channels: input.channel.channels() as u16, encoding,
    }).map_or(0, |frames| frames as i64)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RecorderConfiguration {
    pub input: AudioInput,
    pub output_format: ExportFormat,
    pub output_codec: ExportCodec,
    pub theme: AppThemeMode,
    pub flac_compression: i32,
    pub quick_save_enabled: bool,
    pub quick_save_seconds: i32,
    pub auto_start_after_restart: bool,
}
impl RecorderConfiguration {
    pub fn decode(raw: &PreferenceMap) -> Self {
        use PrefKey::*;
        let rate = int(raw, SAMPLE_RATE, DEFAULT_SAMPLE_RATE);
        let flac = int(raw, FLAC_COMPRESSION_LEVEL, DEFAULT_FLAC_COMPRESSION);
        let quick = int(raw, QUICK_SAVE_SECONDS, DEFAULT_QUICK_SAVE_SECONDS);
        Self {
            input: AudioInput {
                rate: if STANDARD_SAMPLE_RATES.contains(&rate) { rate } else { DEFAULT_SAMPLE_RATE },
                sample_format: PcmSampleFormat::read(raw, PCM_SAMPLE_FORMAT, PcmSampleFormat::Pcm16),
                source: AudioSourceMode::from_code(int(raw, AUDIO_SOURCE, 6)).unwrap_or(AudioSourceMode::VoiceRecognition),
                channel: ChannelMode::read(raw, CHANNEL_MODE, ChannelMode::Mono),
                route: InputRouteMode::read(raw, INPUT_ROUTE, InputRouteMode::Auto),
            },
            output_format: ExportFormat::read(raw, OUTPUT_FORMAT, ExportFormat::Wav),
            output_codec: ExportCodec::read(raw, OUTPUT_CODEC, ExportCodec::Pcm16),
            theme: AppThemeMode::read(raw, THEME_MODE, AppThemeMode::System),
            flac_compression: if (0..=8).contains(&flac) { flac } else { DEFAULT_FLAC_COMPRESSION },
            quick_save_enabled: !raw.contains_key(&QUICK_SAVE_ENABLED) || boolean(raw, QUICK_SAVE_ENABLED, false),
            quick_save_seconds: if (1..=86400).contains(&quick) { quick } else { DEFAULT_QUICK_SAVE_SECONDS },
            auto_start_after_restart: boolean(raw, AUTO_START_AFTER_RESTART, false),
        }
    }
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct CaptureIntent { pub enabled: bool, pub slot: Option<BufferSlot> }
impl CaptureIntent {
    pub fn decode(raw: &PreferenceMap) -> io::Result<Self> {
        use PrefKey::*;
        let enabled = match raw.get(&AUDIO_MEMORY_ENABLED) {
            None => false,
            Some(PrefValue::Boolean(value)) => *value,
            _ => return Err(invalid(AUDIO_MEMORY_ENABLED.as_str())),
        };
        let slot = match raw.get(&CAPTURE_BUFFER_SLOT) {
            None => None,
            Some(PrefValue::Int(code)) => Some(BufferSlot::from_code(*code).ok_or_else(|| invalid(CAPTURE_BUFFER_SLOT.as_str()))?),
            Some(PrefValue::String(name)) => Some(BufferSlot::from_legacy(name).ok_or_else(|| invalid(CAPTURE_BUFFER_SLOT.as_str()))?),
            _ => return Err(invalid(CAPTURE_BUFFER_SLOT.as_str())),
        };
        Ok(Self { enabled, slot })
    }
}
#[derive(Debug, Clone, Copy)]
pub enum CaptureIntentChange {
    Start(BufferSlot), Stop(BufferSlot), Select(BufferSlot),
    /// A failed fatal Stop revokes the caller's Service-local authority. Proven raw rollback
    /// remains available to a future Service; only uncertain rollback invalidates this owner.
    FatalStop(BufferSlot),
}
#[derive(Default)]
pub(super) struct CapturePreferenceState {
    pub(super) invalidated: bool,
    current: Option<CaptureIntent>,
    revision: u64,
}

impl CapturePreferenceState {
    pub(super) fn authoritative_decode(&self, raw: &PreferenceMap) -> io::Result<CaptureIntent> {
        if self.invalidated { Err(invalid("capture preference authority is invalid")) }
        else { self.current.map_or_else(|| CaptureIntent::decode(raw), Ok) }
    }
}

impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn configuration(&self) -> io::Result<RecorderConfiguration> {
        let owner = lock(&self.transaction)?;
        let mut config = RecorderConfiguration::decode(&self.backend.snapshot()?);
        if owner.auto_start_unavailable { config.auto_start_after_restart = false; }
        Ok(config)
    }
    pub fn capture_intent(&self) -> io::Result<(u64, CaptureIntent)> {
        let mut owner = lock(&self.capture)?;
        if owner.invalidated { return Err(invalid("capture preference authority is invalid")); }
        if let Some(current) = owner.current { return Ok((owner.revision, current)); }
        let current = CaptureIntent::decode(&self.backend.snapshot()?)?;
        owner.current = Some(current);
        Ok((owner.revision, current))
    }
    /// Explicit Start/Stop may repair None with this exact fence. Backend IO errors are not
    /// converted to defaults. Select, startup and automatic work still require Some(intent).
    pub fn capture_fence(&self) -> io::Result<(u64, Option<CaptureIntent>)> {
        let mut owner = lock(&self.capture)?;
        if owner.invalidated { return Ok((owner.revision, None)); }
        if let Some(current) = owner.current { return Ok((owner.revision, Some(current))); }
        let raw = self.backend.snapshot()?;
        let value = CaptureIntent::decode(&raw).ok();
        owner.current = value;
        Ok((owner.revision, value))
    }
    /// No Java or disk work. Command owners compare before using a sampled destination.
    pub fn cached_capture_intent(&self) -> io::Result<Option<(u64, CaptureIntent)>> {
        let owner = lock(&self.capture)?;
        Ok(owner.current.filter(|_| !owner.invalidated).map(|value| (owner.revision, value)))
    }
    pub fn capture_intent_is_current(&self, revision: u64) -> io::Result<bool> {
        Ok(self.cached_capture_intent()?.is_some_and(|(value, _)| value == revision))
    }
    /// CAS binds destination-only and automatic handoffs to the intent they sampled.
    /// An explicit known Stop with an armed session uses reserve_capture_stop instead.
    pub fn change_capture_intent(&self, expected_revision: Option<u64>, command: CaptureIntentChange)
        -> PreferenceResult<Option<(u64, CaptureIntent)>> {
        self.capture_transaction(expected_revision, command, |_| Ok(()))
            .map(|result| result.map(|(revision, value, ())| (revision, value)))
    }
    /// Commit Stop intent, reserve its exact incident marker, and publish new authority only
    /// if both succeed. The caller's lifetime lock covers this call and drain admission.
    pub fn reserve_capture_stop<T>(&self, expected_revision: Option<u64>, slot: BufferSlot,
        reserve: impl FnOnce(CaptureIntent) -> io::Result<T>) -> PreferenceResult<Option<(u64, CaptureIntent, T)>> {
        self.capture_transaction(expected_revision, CaptureIntentChange::Stop(slot), reserve)
    }
    fn capture_transaction<T>(&self, expected_revision: Option<u64>, command: CaptureIntentChange,
        after_commit: impl FnOnce(CaptureIntent) -> io::Result<T>) -> PreferenceResult<Option<(u64, CaptureIntent, T)>> {
        use CaptureIntentChange::*;
        use PrefKey::*;
        let mut state = lock(&self.capture)?;
        let expected_revision = expected_revision.ok_or_else(|| invalid("capture mutation requires an authority fence"))?;
        if expected_revision != state.revision { return Ok(None); }
        let raw = self.backend.snapshot()?;
        let current = state.authoritative_decode(&raw);
        let mut changes = PreferenceChanges::new();
        let next = match command {
            Start(slot) => {
                let next = CaptureIntent { enabled: true, slot: Some(slot) };
                if current.as_ref().ok() != Some(&next) {
                    changes.insert(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(true)));
                    changes.insert(CAPTURE_BUFFER_SLOT, Some(PrefValue::Int(slot.code())));
                }
                next
            }
            Stop(slot) => {
                if current.as_ref().is_ok_and(|v| v.enabled) || current.is_err() {
                    changes.insert(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)));
                }
                if current.is_err() { changes.insert(CAPTURE_BUFFER_SLOT, Some(PrefValue::Int(slot.code()))); }
                CaptureIntent { enabled: false, slot: current.as_ref().map_or(Some(slot), |v| v.slot) }
            }
            FatalStop(_) => {
                // Fatal teardown is not a user repair command and cannot invent a slot.
                let current = current.as_ref().map_err(|e| invalid(e.to_string()))?;
                changes.insert(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false)));
                CaptureIntent { enabled: false, slot: current.slot }
            }
            Select(slot) => {
                let current = current.as_ref().map_err(|e| invalid(e.to_string()))?;
                if current.slot != Some(slot) { changes.insert(CAPTURE_BUFFER_SLOT, Some(PrefValue::Int(slot.code()))); }
                CaptureIntent { enabled: current.enabled, slot: Some(slot) }
            }
        };
        let successor = state.revision.checked_add(1).ok_or_else(|| invalid("capture revision overflow"))?;
        let revision = if changes.is_empty() { state.revision } else { successor };
        let transaction = if changes.is_empty() { Ok(()) } else { commit(&self.backend, &changes) };
        match transaction.and_then(|()| after_commit(next)) {
            Ok(token) => {
                state.invalidated = false;
                state.revision = revision;
                state.current = Some(next);
                Ok(Some((revision, next, token)))
            }
            Err(primary) => {
                // Capture authority is one pair, including reservation rejection after a
                // no-op intent write. Settings intentionally keeps its touched-key rollback.
                let pair = [(AUDIO_MEMORY_ENABLED, None), (CAPTURE_BUFFER_SLOT, None)].into();
                let rollback_errors: Vec<_> = commit(&self.backend, &rollback_values(&raw, &pair)).err().into_iter().collect();
                if !rollback_errors.is_empty() {
                    state.invalidated = true;
                    state.current = None;
                    state.revision = successor;
                }
                Err(PreferenceError { primary, rollback_errors })
            }
        }
    }

    pub fn export_tree(&self) -> io::Result<Option<String>> {
        let state = lock(&self.transaction)?;
        if state.write_uncertain.contains(&PrefKey::EXPORT_DIRECTORY_URI) {
            return Err(invalid("uncertain export tree preference"));
        }
        strict_string(&self.backend.snapshot()?, PrefKey::EXPORT_DIRECTORY_URI)?
            .map(|s| canonical_document_tree(s).ok_or_else(|| invalid("invalid export tree"))).transpose()
    }
    pub fn set_export_tree(&self, tree: Option<&str>) -> PreferenceResult<()> {
        let value = tree.map(|s| canonical_document_tree(s).ok_or_else(|| invalid("invalid export tree"))).transpose()?;
        let mut state = lock(&self.transaction)?;
        let raw = self.backend.snapshot()?;
        let changes = [(PrefKey::EXPORT_DIRECTORY_URI, value.map(PrefValue::String))].into();
        let result = commit_or_restore(&self.backend, &raw, &changes);
        state.remember_uncertainty(&changes, &result);
        result
    }
}
pub fn canonical_document_tree(value: &str) -> Option<String> {
    crate::storage::canonical_document_tree_id(value).ok()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RememberedRangeExport { pub selection_millis: i64, pub end_offset_millis: i64 }
impl RememberedRangeExport {
    pub fn from_saved_range(available: f64, start: f32, end: f32, actual_millis: Option<i64>) -> Option<Self> {
        if !available.is_finite() || available <= 0.0 || !start.is_finite() || !end.is_finite() { return None; }
        let coordinate = |v: f32| if v == available as f32 { available }
            else { f64::from(v).clamp(0.0, available) };
        let start = coordinate(start);
        let end = coordinate(end).max(start);
        let requested = ((end - start) * 1000.0).round() as i64;
        if requested <= 0 { return None; }
        let available_millis = ((available * 1000.0).round() as i64).max(1);
        Some(Self {
            selection_millis: actual_millis.filter(|&n| n > 0).map_or(requested, |n| n.min(available_millis)),
            end_offset_millis: ((available - end) * 1000.0).round() as i64,
        })
    }
}
fn range_keys(slot: BufferSlot) -> (PrefKey, PrefKey) {
    use PrefKey::*;
    match slot {
        BufferSlot::OneShot => (RANGE_EXPORT_ONE_SHOT_SELECTION_MILLIS, RANGE_EXPORT_ONE_SHOT_END_OFFSET_MILLIS),
        BufferSlot::Looping => (RANGE_EXPORT_LOOPING_SELECTION_MILLIS, RANGE_EXPORT_LOOPING_END_OFFSET_MILLIS),
    }
}
impl<B: PreferenceBackend> RecorderPreferences<B> {
    pub fn remembered_range_export(&self, slot: BufferSlot) -> io::Result<Option<RememberedRangeExport>> {
        let raw = self.backend.snapshot()?;
        let (length, offset) = range_keys(slot);
        Ok(long(&raw, length).zip(long(&raw, offset)).filter(|&(len, end)| len > 0 && end >= 0)
            .map(|(selection_millis, end_offset_millis)| RememberedRangeExport { selection_millis, end_offset_millis }))
    }
    pub fn remember_range_export(&self, slot: BufferSlot, range: RememberedRangeExport) -> io::Result<()> {
        if range.selection_millis <= 0 || range.end_offset_millis < 0 { return Err(invalid("invalid remembered range")); }
        let (length, offset) = range_keys(slot);
        self.backend.apply(&[
            (length, Some(PrefValue::Long(range.selection_millis))),
            (offset, Some(PrefValue::Long(range.end_offset_millis))),
        ].into())
    }
}

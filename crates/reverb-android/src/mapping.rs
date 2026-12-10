//! Typed UI/core settings conversion. UI histogram pixels are not calibration authority.
use reverb_core::preferences as core;
use reverb_ui as ui;
use std::io;

macro_rules! map {
    ($to:ident, $from:ident, $ui:ident, $core:ident, $($u:ident => $c:ident),+ $(,)?) => {
        pub fn $to(v: ui::$ui) -> core::$core { match v { $(ui::$ui::$u => core::$core::$c),+ } }
        pub fn $from(v: core::$core) -> ui::$ui { match v { $(core::$core::$c => ui::$ui::$u),+ } }
    };
}
map!(buffer, ui_buffer, Buffer, BufferSlot, OneShot => OneShot, Looping => Looping);
map!(theme, ui_theme, Theme, AppThemeMode, System => System, Light => Light, Dark => Dark);
map!(mode, ui_mode, Retention, RetentionMode, Time => Time, Size => Size);
map!(channel, ui_channel, Channels, ChannelMode, Mono => Mono, Stereo => Stereo);
map!(sample, ui_sample, SampleFormat, PcmSampleFormat, U8 => Pcm8, I16 => Pcm16, F32 => Float);
map!(source, ui_source, Source, AudioSourceMode, VoiceRecognition => VoiceRecognition,
    VoiceCommunication => VoiceCommunication, VoicePerformance => VoicePerformance, Camcorder => Camcorder,
    Default => Default, Mic => Mic, Unprocessed => Unprocessed, VoiceCall => VoiceCall,
    VoiceUplink => VoiceUplink, VoiceDownlink => VoiceDownlink, RemoteSubmix => RemoteSubmix);
map!(route, ui_route, Route, InputRouteMode, System => Auto, BuiltinMic => BuiltinMic);
map!(output, ui_output, Output, ExportFormat, Wav => Wav, Flac => Flac);
map!(unit, ui_unit, TileUnit, QuickSaveUnit, Seconds => Seconds, Minutes => Minutes, Hours => Hours);
fn invalid(message: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, message) }

pub fn input(value: ui::AudioInput) -> io::Result<core::AudioInput> {
    Ok(core::AudioInput {
        rate: i32::try_from(value.hz).map_err(|_| invalid("sample rate overflow"))?,
        sample_format: sample(value.sample_format), channel: channel(value.channels), source: source(value.source), route: route(value.route),
    })
}
pub fn ui_input(value: core::AudioInput) -> ui::AudioInput {
    ui::AudioInput { hz: value.rate.max(0) as u32, sample_format: ui_sample(value.sample_format),
        channels: ui_channel(value.channel), source: ui_source(value.source), route: ui_route(value.route) }
}
pub fn silence(audio: &ui::AudioEdits) -> io::Result<core::SilenceGateConfig> {
    let points: io::Result<Vec<_>> = audio.curve.iter().map(|p| {
        Ok(core::SilencePoint { hz: i32::try_from(p.hz).map_err(|_| invalid("silence frequency overflow"))?, db: p.dbfs })
    }).collect();
    let points = points?;
    let cfg = core::SilenceGateConfig {
        enabled: audio.skip_silence, clearance_db: audio.clearance_db,
        points: if points.is_empty() { core::SilenceGateConfig::default().points } else { points },
    };
    cfg.validate()?;
    Ok(cfg)
}
pub fn ui_audio(output: core::ExportFormat, compression: i32, silence: &core::SilenceGateConfig,
    histogram: Option<&core::SilenceHistogram>) -> ui::AudioEdits {
    ui::AudioEdits {
        output: ui_output(output), compression: compression.clamp(0, 8) as u8, skip_silence: silence.enabled,
        curve: silence.points.iter().map(|p| ui::CurvePoint { hz: p.hz as u32, dbfs: p.db }).collect(),
        histogram: histogram.map(|h| ui::CalibrationHistogram {
            input: ui_input(h.input), measured_hz: h.measured_rate as u32, peaks: h.peaks,
        }), clearance_db: silence.clearance_db,
    }
}
fn snapshot_input(s: &core::SettingsSnapshot) -> core::AudioInput {
    core::AudioInput { rate: s.sample_rate, sample_format: s.sample_format, channel: s.channel.unwrap_or(core::ChannelMode::Mono),
        source: s.source.unwrap_or(core::AudioSourceMode::VoiceRecognition), route: s.route.unwrap_or(core::InputRouteMode::Auto) }
}
/// Project an already normalized committed baseline, without any backend read. Core
/// commit supplies every optional enum; the legacy defaults match its read decoder.
pub fn committed_configuration(baseline: &core::SettingsBaseline) -> core::RecorderConfiguration {
    let s = &baseline.snapshot;
    core::RecorderConfiguration {
        input: snapshot_input(s), output_format: s.format.unwrap_or(core::ExportFormat::Wav),
        output_codec: s.codec.unwrap_or(core::ExportCodec::Pcm16), theme: s.theme,
        flac_compression: s.flac_compression, quick_save_enabled: s.quick_save_enabled,
        quick_save_seconds: s.quick_save_seconds, auto_start_after_restart: s.auto_start,
    }
}
pub fn ui_settings(s: &core::SettingsSnapshot, silence: &core::SilenceGateConfig) -> ui::Settings {
    let input = snapshot_input(s);
    // Keep measurement provenance even when another input is selected. Rendering/refit
    // checks its input; returning to that input must not lose the measured spectrum.
    let hist = core::SilenceHistogram::decode(s.silence_histogram.as_deref());
    ui::Settings {
        theme: ui_theme(s.theme), retention: ui_mode(s.retention.mode),
        seconds: [s.retention.one_shot_seconds, s.retention.looping_seconds].map(|n| n.clamp(0, i64::from(i32::MAX)) as u32),
        bytes: [s.retention.one_shot_bytes, s.retention.looping_bytes].map(|n| n.max(0) as u64),
        input: ui_input(input), audio: ui_audio(s.format.unwrap_or(core::ExportFormat::Wav), s.flac_compression, silence, hist.as_ref()),
        directory: s.export_tree.clone(), quick_save: s.quick_save_enabled,
        quick_save_seconds: s.quick_save_seconds.max(0) as u32, auto_start: s.auto_start,
    }
}
pub fn ui_settings_draft(draft: core::SettingsUiDraft) -> io::Result<ui::SettingsDraft> {
    let silence = core::SilenceGateConfig::decode(Some(&draft.snapshot.silence_gate))?;
    let value = ui_settings(&draft.snapshot, &silence);
    Ok(ui::SettingsDraft { value, time_text: [draft.one_shot_time, draft.looping_time],
        size_text: [draft.one_shot_size, draft.looping_size] })
}
/// A draft carries its measurement identity; persisted config changes cannot be inferred
/// by reverse-lookup from lookalike bins. Preserve canonical legacy spelling when unchanged.
fn histogram_for(audio: &ui::AudioEdits, baseline_ui: &ui::AudioEdits,
    baseline_raw: Option<&str>) -> io::Result<Option<String>> {
    if audio.histogram == baseline_ui.histogram { return Ok(baseline_raw.map(str::to_owned)); }
    audio.histogram.as_ref().map(|histogram| {
        core::SilenceHistogram {
            input: input(histogram.input)?,
            measured_rate: i32::try_from(histogram.measured_hz).map_err(|_| invalid("measured sample rate overflow"))?,
            peaks: histogram.peaks,
        }.encode()
    }).transpose()
}
pub fn settings_submission(previous: core::SettingsBaseline, value: &ui::Settings) -> io::Result<core::SettingsSubmission> {
    let input = input(value.input)?;
    let [one_shot_seconds, looping_seconds] = value.seconds.map(i64::from);
    let [one_shot_bytes, looping_bytes] = value.bytes.map(|n| n.min(i64::MAX as u64) as i64);
    let retention = core::RetentionConfiguration { mode: mode(value.retention),
        one_shot_seconds, one_shot_bytes, looping_seconds, looping_bytes };
    let one = retention.normalized(core::BufferSlot::OneShot, input);
    let looping = retention.normalized(core::BufferSlot::Looping, input);
    if (one == 0 && looping == 0) || value.seconds.iter().any(|&n| n > i32::MAX as u32) ||
        value.bytes.iter().any(|&n| n > i64::MAX as u64) ||
        (retention.mode == core::RetentionMode::Size &&
            ((one == 0 && one_shot_bytes > 0) || (looping == 0 && looping_bytes > 0))) {
        return Err(invalid("invalid retention limits"));
    }
    let configured = ui_settings(&previous.snapshot, &previous.silence.config);
    let baseline = &previous.snapshot;
    let snapshot = core::SettingsSnapshot {
        theme: theme(value.theme), retention, format: Some(output(value.audio.output)), codec: Some(core::ExportCodec::Pcm16),
        sample_format: input.sample_format, source: Some(input.source), channel: Some(input.channel), route: Some(input.route),
        sample_rate: input.rate, export_tree: value.directory.clone(), flac_compression: value.audio.compression.into(),
        quick_save_enabled: value.quick_save, quick_save_seconds: i32::try_from(value.quick_save_seconds)
            .map_err(|_| invalid("notification save duration overflow"))?,
        silence_gate: silence(&value.audio)?.encode()?,
        silence_histogram: histogram_for(&value.audio, &configured.audio, baseline.silence_histogram.as_deref())?,
        auto_start: value.auto_start,
    };
    Ok(core::SettingsSubmission::from_host(previous, snapshot))
}
pub fn ui_onboarding(c: &core::OnboardingConfiguration) -> ui::OnboardingData {
    let curve = c.audio.silence.clone().unwrap_or_default();
    let histogram = core::SilenceHistogram::decode(c.audio.silence_histogram.as_deref());
    ui::OnboardingData {
        enabled: [c.one_shot_enabled, c.looping_enabled], input: ui_input(c.input), can_compress: c.compression_available,
        audio: ui_audio(if c.audio.compression_enabled { core::ExportFormat::Flac } else { core::ExportFormat::Wav },
            c.audio.flac_compression.unwrap_or(core::DEFAULT_FLAC_COMPRESSION), &curve, histogram.as_ref()),
    }
}
pub fn onboarding_submission(loaded: &core::OnboardingConfiguration, draft: &ui::OnboardingDraft) -> io::Result<core::OnboardingSelection> {
    let hydrated = ui_onboarding(loaded);
    let previous = &loaded.audio;
    let convert = |a: &ui::AudioEdits| -> io::Result<core::OnboardingAudioSelection> {
        Ok(core::OnboardingAudioSelection {
            compression_enabled: a.output == ui::Output::Flac, skip_silence: a.skip_silence,
            flac_compression: Some(i32::from(a.compression)), silence: Some(silence(a)?),
            silence_histogram: histogram_for(a, &hydrated.audio, previous.silence_histogram.as_deref())?,
        })
    };
    let original_audio = convert(&draft.original_audio)?;
    Ok(core::OnboardingSelection {
        one_shot_enabled: draft.enabled[0], looping_enabled: draft.enabled[1],
        original_audio, audio: convert(&draft.audio)?,
    })
}
pub fn ui_tiles(c: &core::QuickSaveTileConfiguration) -> Vec<ui::Tile> {
    c.options.iter().map(|option| {
        let added = c.history.observations.get(&option.slot).filter(|o| o.revision == option.revision)
            .and_then(|o| match o.state {
                core::QuickSaveAdded::Added => Some(true), core::QuickSaveAdded::NotAdded => Some(false), _ => None,
            });
        let buffer = ui_buffer(option.buffer);
        let symbol = match option.unit { core::QuickSaveUnit::Seconds => "s", core::QuickSaveUnit::Minutes => "m", core::QuickSaveUnit::Hours => "h" };
        ui::Tile {
            id: ui::TileIdentity { slot: option.slot as u8, revision: option.revision.clone() },
            draft: ui::TileDraft { buffer, amount: option.amount.to_string(), unit: ui_unit(option.unit) },
            label: format!("{}{} · {}", option.amount, symbol, if buffer == ui::Buffer::Looping { "Looping" } else { "One-shot" }),
            added,
        }
    }).collect()
}

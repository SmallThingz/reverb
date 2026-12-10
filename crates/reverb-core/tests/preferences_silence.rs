mod support;
use support::*;
use reverb_core::{ownership::ServiceLifetimes, preferences::*};
use std::{cell::Cell, io::ErrorKind};

// Released v1/v2 text, authored independently of the Rust encoders.
const CURVE_V1: &str = "1;1;20:-50,200:-50,2000:-50,20000:-50";
const CURVE_V2: &str = "2;1;20:-50,200:-50,2000:-50,20000:-50;6.0";
const HISTOGRAM_V1: &str = concat!(
    "1;96000;3;2;10;1;48000;",
    "-120,-0.0,0,-60.5,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,",
    "-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60,-60",
);

fn submit_settings(owner: &RecorderPreferences<MemoryBackend>, previous: SettingsBaseline,
    next: SettingsSnapshot) -> PreferenceResult<SettingsCommit> {
    owner.save_settings(owner.settings_barrier.accept().unwrap(),
        &SettingsSubmission::from_host(previous, next), || Ok(true), |_| {},
        &mut TestRuntime::default(), &ServiceLifetimes::default())
}

#[test]
fn absence_is_a_valid_disabled_default_and_reads_do_not_migrate_it() {
    let (_dir, backend, owner) = prefs(PreferenceMap::new());
    let (silence, revision) = owner.silence().unwrap();
    assert_eq!(silence.raw, None);
    assert!(silence.valid);
    assert_eq!(silence.config, SilenceGateConfig::default());
    assert_eq!(revision, 0);
    assert!(owner.read_settings().unwrap().silence.valid);
    assert!(owner.read_onboarding().unwrap().silence_valid);
    assert!(backend.raw().is_empty());
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
    let prepared = owner.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.silence, SilenceGateConfig::default());
    assert!(prepared.silence_warning.is_none());
    assert!(prepared.warning.is_none());
    assert!(!backend.raw().contains_key(&PrefKey::SILENCE_GATE));
}

#[test]
fn legacy_curve_is_read_without_rewrite_and_explicit_save_emits_v2() {
    let raw: PreferenceMap = [(PrefKey::SILENCE_GATE, PrefValue::String(CURVE_V1.into()))].into();
    let (_dir, backend, owner) = prefs(raw.clone());
    let (before, revision) = owner.silence().unwrap();
    let expected = SilenceGateConfig { enabled: true, ..SilenceGateConfig::default() };
    assert_eq!(before.config, expected);
    assert_eq!(before.raw, raw.get(&PrefKey::SILENCE_GATE).cloned());
    let hydrated = owner.read_settings().unwrap();
    assert_eq!(hydrated.snapshot.silence_gate, CURVE_V2);
    assert_eq!(hydrated.silence, before);
    assert_eq!(backend.raw(), raw);
    assert!(backend.commits().is_empty());
    let saved = owner.save_silence(&before, expected).unwrap();
    assert_eq!(saved.raw, Some(PrefValue::String(CURVE_V2.into())));
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), saved.raw.as_ref());
    assert_eq!(backend.commits(), vec![PreferenceChanges::from([(PrefKey::SILENCE_GATE, saved.raw.clone())])]);
    assert_eq!(owner.silence().unwrap(), (saved, revision + 1));
}

#[test]
fn semantically_equal_curve_reencoding_still_invalidates_the_raw_save_fence() {
    let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, PrefValue::String(CURVE_V1.into()))].into());
    let (before, revision) = owner.silence().unwrap();
    backend.set_raw(PrefKey::SILENCE_GATE, Some(PrefValue::String(CURVE_V2.into())));
    assert_eq!(owner.silence().unwrap().0.config, before.config);
    assert!(owner.save_silence(&before, SilenceGateConfig::default()).is_err());
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&PrefValue::String(CURVE_V2.into())));
    assert_eq!(owner.silence().unwrap().1, revision);
    assert!(backend.commits().is_empty());
}

#[test]
fn curve_ranges_and_structure_are_validated_before_any_write() {
    let (_dir, backend, owner) = prefs(PreferenceMap::new());
    let (before, _) = owner.silence().unwrap();
    for clearance in [-6.0, 18.0] {
        let raw = format!("2;1;20:-96,20000:0;{clearance}");
        backend.set_raw(PrefKey::SILENCE_GATE, Some(PrefValue::String(raw.clone())));
        let (value, _) = owner.silence().unwrap();
        assert_eq!(value.config.clearance_db, clearance);
        assert_eq!(value.config.points, vec![SilencePoint { hz: 20, db: -96 }, SilencePoint { hz: 20000, db: 0 }]);
        assert_eq!(value.raw, Some(PrefValue::String(raw)));
    }
    for bad in ["1;1;20:-50", "1;2;20:-50,20000:-50", "3;1;20:-50,20000:-50",
        "2;1;20:-50,20000:-50;NaN", "2;1;20:-50,20000:-50;inf",
        "2;1;20:-50,20000:-50;-6.1", "2;1;20:-50,20000:-50;18.1",
        "1;1;21:-50,20000:-50", "1;1;20:-50,19999:-50", "1;1;20:-97,20000:0",
        "1;1;20:1,20000:0", "1;1;20:-50,20:-50,20000:-50",
        "1;1;20:-50,200:-50,100:-50,20000:-50", "2;1;20:-50,20000:-50;6;extra"] {
        backend.set_raw(PrefKey::SILENCE_GATE, Some(PrefValue::String(bad.into())));
        assert_eq!(owner.silence().unwrap_err().kind(), ErrorKind::InvalidData, "{bad}");
        assert!(!owner.read_settings().unwrap().silence.valid, "{bad}");
    }
    backend.set_raw(PrefKey::SILENCE_GATE, None);
    let mut invalid = SilenceGateConfig::default();
    invalid.clearance_db = f32::NAN;
    assert!(owner.save_silence(&before, invalid).is_err());
    assert!(backend.raw().is_empty());
    assert_eq!(owner.silence().unwrap().1, 0);
    let mut sixteen = SilenceGateConfig { points: (20..35).map(|hz| SilencePoint { hz, db: -96 }).collect(),
        ..SilenceGateConfig::default() };
    sixteen.points.push(SilencePoint { hz: 20000, db: 0 });
    assert!(sixteen.encode().is_ok());
    sixteen.points.insert(15, SilencePoint { hz: 35, db: -96 });
    assert!(owner.save_silence(&before, sixteen).is_err());
    assert!(backend.raw().is_empty());
    assert!(backend.commits().is_empty());
}

#[test]
fn legacy_histogram_preserves_requested_and_measured_inputs_and_dormant_provenance() {
    let raw: PreferenceMap = [(PrefKey::SILENCE_CALIBRATION_HISTOGRAM,
        PrefValue::String(HISTOGRAM_V1.into()))].into();
    let (_dir, backend, owner) = prefs(raw.clone());
    let previous = owner.read_settings().unwrap();
    assert_eq!(previous.snapshot.silence_histogram.as_deref(), Some(HISTOGRAM_V1));
    let histogram = SilenceHistogram::decode(previous.snapshot.silence_histogram.as_deref()).unwrap();
    assert_eq!(histogram.input, AudioInput { rate: 96000, sample_format: PcmSampleFormat::Float,
        channel: ChannelMode::Stereo, source: AudioSourceMode::VoicePerformance, route: InputRouteMode::BuiltinMic });
    assert_eq!(histogram.measured_rate, 48000);
    assert_eq!(histogram.peaks.len(), 96);
    assert_eq!(&histogram.peaks[..4], &[-120.0, -0.0, 0.0, -60.5]);
    assert_eq!(histogram.peaks[1].to_bits(), (-0.0_f32).to_bits());
    assert!(histogram.peaks[4..].iter().all(|&v| v == -60.0));
    assert_eq!(backend.raw(), raw);
    assert!(backend.commits().is_empty());
    // Changing the configured input may hide a graph, but must not discard its old measurement.
    let mut next = previous.snapshot.clone();
    next.sample_rate = 8000;
    let committed = submit_settings(&owner, previous, next).unwrap();
    assert_eq!(committed.baseline.snapshot.silence_histogram.as_deref(), Some(HISTOGRAM_V1));
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_CALIBRATION_HISTOGRAM),
        Some(&PrefValue::String(HISTOGRAM_V1.into())));
    let reopened = owner.read_settings().unwrap();
    assert_eq!(reopened.snapshot.sample_rate, 8000);
    assert_eq!(SilenceHistogram::decode(reopened.snapshot.silence_histogram.as_deref()), Some(histogram));
}

#[test]
fn histogram_encoding_keeps_stable_codes_and_inclusive_numeric_bounds() {
    let mut histogram = SilenceHistogram::decode(Some(HISTOGRAM_V1)).unwrap();
    for (requested, measured) in [(7000, 192000), (192000, 7000)] {
        histogram.input.rate = requested;
        histogram.measured_rate = measured;
        let encoded = histogram.encode().unwrap();
        assert!(encoded.starts_with(&format!("1;{requested};3;2;10;1;{measured};")));
        let decoded = SilenceHistogram::decode(Some(&encoded)).unwrap();
        assert_eq!(decoded, histogram);
        assert_eq!(decoded.peaks[1].to_bits(), (-0.0_f32).to_bits());
    }
    for value in [6999, 192001] {
        let mut bad = histogram.clone();
        bad.input.rate = value;
        assert!(bad.encode().is_err());
        bad = histogram.clone();
        bad.measured_rate = value;
        assert!(bad.encode().is_err());
    }
    for value in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, -120.1, 0.1] {
        let mut bad = histogram.clone();
        bad.peaks[0] = value;
        assert!(bad.encode().is_err());
    }
}

#[test]
fn wire_length_limits_reject_an_otherwise_valid_numeric_payload() {
    let (_dir, backend, owner) = prefs(PreferenceMap::new());
    // Numeric parsing permits surrounding ASCII whitespace; only the size guard changes here.
    let curve = format!("{CURVE_V2}{}", " ".repeat(512 - CURVE_V2.len()));
    backend.set_raw(PrefKey::SILENCE_GATE, Some(PrefValue::String(curve.clone())));
    assert!(owner.silence().unwrap().0.config.enabled);
    backend.set_raw(PrefKey::SILENCE_GATE, Some(PrefValue::String(format!("{curve} "))));
    assert!(owner.silence().is_err());
    let histogram = format!("{HISTOGRAM_V1}{}", " ".repeat(2048 - HISTOGRAM_V1.len()));
    backend.set_raw(PrefKey::SILENCE_CALIBRATION_HISTOGRAM, Some(PrefValue::String(histogram.clone())));
    assert_eq!(owner.read_settings().unwrap().snapshot.silence_histogram.as_deref(), Some(histogram.as_str()));
    backend.set_raw(PrefKey::SILENCE_CALIBRATION_HISTOGRAM, Some(PrefValue::String(format!("{histogram} "))));
    assert!(owner.read_settings().unwrap().snapshot.silence_histogram.is_none());
}

#[test]
fn optional_histogram_corruption_never_disables_a_valid_capture_gate() {
    let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, PrefValue::String(CURVE_V1.into()))].into());
    let short = HISTOGRAM_V1.rsplit_once(',').unwrap().0.to_owned();
    let bad = [short, format!("{HISTOGRAM_V1},-60"), format!("{HISTOGRAM_V1};extra"),
        HISTOGRAM_V1.replacen("1;96000", "2;96000", 1),
        HISTOGRAM_V1.replacen(";3;2;10;1;", ";0;2;10;1;", 1),
        HISTOGRAM_V1.replacen(";3;2;10;1;", ";3;0;10;1;", 1),
        HISTOGRAM_V1.replacen(";3;2;10;1;", ";3;2;99;1;", 1),
        HISTOGRAM_V1.replacen(";3;2;10;1;", ";3;2;10;2;", 1),
        HISTOGRAM_V1.replacen(";96000;", ";6999;", 1),
        HISTOGRAM_V1.replacen(";48000;", ";192001;", 1),
        HISTOGRAM_V1.replacen("-120,", "NaN,", 1),
        HISTOGRAM_V1.replacen("-120,", "-120.1,", 1),
        HISTOGRAM_V1.replacen("-120,", "0.1,", 1), "x".repeat(2049)];
    for value in bad {
        backend.set_raw(PrefKey::SILENCE_CALIBRATION_HISTOGRAM, Some(PrefValue::String(value.clone())));
        assert!(SilenceHistogram::decode(Some(&value)).is_none(), "{value}");
        assert!(owner.read_settings().unwrap().snapshot.silence_histogram.is_none());
        let prepared = owner.prepare_capture_preferences(false).unwrap();
        assert!(prepared.silence.enabled);
        assert!(prepared.silence_warning.is_none());
        assert_eq!(backend.raw().get(&PrefKey::SILENCE_CALIBRATION_HISTOGRAM), Some(&PrefValue::String(value)));
    }
}

#[test]
fn invalid_histogram_save_is_rejected_before_preferences_or_recovery_publication() {
    let (dir, backend, owner) = prefs(PreferenceMap::new());
    let previous = owner.read_settings().unwrap();
    let mut next = previous.snapshot.clone();
    next.silence_histogram = Some(HISTOGRAM_V1.replacen(";3;2;10;1;", ";3;2;99;1;", 1));
    next.theme = AppThemeMode::Dark;
    let published = Cell::new(false);
    let result = owner.save_settings(owner.settings_barrier.accept().unwrap(),
        &SettingsSubmission::from_host(previous, next), || Ok(true), |_| published.set(true),
        &mut TestRuntime::default(), &ServiceLifetimes::default());
    let failure = result.unwrap_err();
    assert_eq!(failure.primary.kind(), ErrorKind::InvalidData);
    assert!(failure.rollback_errors.is_empty());
    assert!(!published.get());
    assert!(backend.raw().is_empty());
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
    assert!(!dir.path().join(RETENTION_RECOVERY_FILE).exists());
    assert_eq!(owner.read_settings().unwrap().snapshot.theme, AppThemeMode::System);
}

#[test]
fn malformed_gate_hydrates_disabled_without_repair_and_capture_warns() {
    for raw in [PrefValue::Null, PrefValue::Int(1), PrefValue::Utf16String(vec![0xd800]),
        PrefValue::String("2;1;20:-50,20000:-50;NaN".into()), PrefValue::String("x".repeat(513))] {
        let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, raw.clone())].into());
        assert!(owner.silence().is_err());
        let baseline = owner.read_settings().unwrap();
        assert!(!baseline.silence.valid);
        assert_eq!(baseline.silence.raw, Some(raw.clone()));
        assert_eq!(baseline.silence.config, SilenceGateConfig::default());
        let onboarding = owner.read_onboarding().unwrap();
        assert!(!onboarding.silence_valid);
        assert!(!onboarding.audio.skip_silence);
        let prepared = owner.prepare_capture_preferences(false).unwrap();
        assert_eq!(prepared.silence, SilenceGateConfig::default());
        assert_eq!(prepared.silence_warning.unwrap().kind(), ErrorKind::InvalidData);
        assert!(prepared.warning.is_none());
        assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&raw));
        // A theme-only Save is not permission to canonicalize the malformed curve.
        let mut next = baseline.snapshot.clone();
        next.theme = AppThemeMode::Dark;
        let saved = submit_settings(&owner, baseline, next).unwrap();
        assert!(!saved.baseline.silence.valid);
        assert_eq!(saved.baseline.silence.raw, Some(raw.clone()));
        assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&raw));
        assert!(!backend.commits().last().unwrap().contains_key(&PrefKey::SILENCE_GATE));
        assert!(owner.silence().is_err());
    }
}

#[test]
fn explicit_settings_repair_requires_the_exact_malformed_raw_value() {
    for original in [PrefValue::Null, PrefValue::Int(1), PrefValue::Utf16String(vec![0xd800]),
        PrefValue::String("broken curve".into())] {
        let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, original.clone())].into());
        let previous = owner.read_settings().unwrap();
        let mut repair = previous.snapshot.clone();
        repair.silence_gate = CURVE_V2.into();
        let replacement = PrefValue::Utf16String(vec![0xd801]);
        backend.set_raw(PrefKey::SILENCE_GATE, Some(replacement.clone()));
        assert!(submit_settings(&owner, previous, repair.clone()).is_err());
        assert!(backend.commits().is_empty());
        let replaced_raw: PreferenceMap = [(PrefKey::SILENCE_GATE, replacement)].into();
        assert_eq!(backend.raw(), replaced_raw);
        backend.set_raw(PrefKey::SILENCE_GATE, Some(original));
        let refreshed = owner.read_settings().unwrap();
        let saved = submit_settings(&owner, refreshed, repair).unwrap();
        assert!(saved.baseline.silence.valid);
        assert_eq!(saved.baseline.silence.raw, Some(PrefValue::String(CURVE_V2.into())));
        assert_eq!(owner.silence().unwrap().0, saved.baseline.silence);
        let prepared = owner.prepare_capture_preferences(false).unwrap();
        assert!(prepared.silence.enabled);
        assert!(prepared.silence_warning.is_none());
    }
}

#[test]
fn false_and_thrown_silence_commits_restore_exact_legacy_raw_without_revision() {
    for outcome in [WriteResult::False, WriteResult::Error] {
        let raw: PreferenceMap = [(PrefKey::SILENCE_GATE, PrefValue::String(CURVE_V1.into()))].into();
        let (_dir, backend, owner) = prefs(raw.clone());
        let before = owner.silence().unwrap();
        backend.commit_plan([outcome, WriteResult::Ok]);
        let failure = owner.save_silence(&before.0, SilenceGateConfig::default()).unwrap_err();
        assert!(failure.rollback_errors.is_empty());
        assert_eq!(backend.raw(), raw);
        assert_eq!(backend.commits().len(), 2);
        assert_eq!(backend.commits()[1], PreferenceChanges::from([
            (PrefKey::SILENCE_GATE, Some(PrefValue::String(CURVE_V1.into())))]));
        assert_eq!(owner.silence().unwrap(), before);
        let saved = owner.save_silence(&before.0, SilenceGateConfig::default()).unwrap();
        assert_eq!(owner.silence().unwrap(), (saved, before.1 + 1));
    }
}

#[test]
fn uncertain_rollback_disables_capture_until_an_explicit_exact_raw_repair() {
    let raw = PrefValue::String(CURVE_V2.into());
    let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, raw.clone())].into());
    let (before, _) = owner.silence().unwrap();
    backend.commit_plan([WriteResult::False, WriteResult::Error]);
    let failure = owner.save_silence(&before, SilenceGateConfig::default()).unwrap_err();
    assert_eq!(failure.rollback_errors.len(), 1);
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&raw));
    // The in-process bytes may look restored, but the failed durability barrier is authoritative.
    assert!(owner.silence().is_err());
    let baseline = owner.read_settings().unwrap();
    assert!(!baseline.silence.valid);
    assert_eq!(baseline.silence.raw, Some(raw.clone()));
    assert_eq!(baseline.silence.config, SilenceGateConfig::default());
    assert!(!owner.read_onboarding().unwrap().silence_valid);
    let prepared = owner.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.silence, SilenceGateConfig::default());
    assert!(prepared.silence_warning.is_some());
    assert!(prepared.warning.is_none());
    let mut untouched = baseline.snapshot.clone();
    untouched.theme = AppThemeMode::Dark;
    let saved = submit_settings(&owner, baseline, untouched).unwrap();
    assert!(!saved.baseline.silence.valid);
    assert!(owner.silence().is_err());
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&raw));
    assert!(!backend.commits().last().unwrap().contains_key(&PrefKey::SILENCE_GATE));
    let mut repair = saved.baseline.snapshot.clone();
    repair.silence_gate = CURVE_V2.into();
    let repaired = submit_settings(&owner, saved.baseline, repair).unwrap();
    assert!(repaired.baseline.silence.valid);
    let prepared = owner.prepare_capture_preferences(false).unwrap();
    assert!(prepared.silence.enabled);
    assert!(prepared.silence_warning.is_none());
    assert_eq!(owner.silence().unwrap().0, repaired.baseline.silence);
}

#[test]
fn silence_warning_is_separate_from_retention_repair_failure() {
    let (_dir, backend, owner) = prefs([(PrefKey::SILENCE_GATE, PrefValue::Null)].into());
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    let prepared = owner.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.silence, SilenceGateConfig::default());
    assert!(prepared.silence_warning.is_some());
    assert!(prepared.warning.unwrap().rollback_errors.is_empty());
    assert_eq!(prepared.retention.configuration, RetentionConfiguration::default());
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&PrefValue::Null));
    let retry = owner.prepare_capture_preferences(false).unwrap();
    assert!(retry.warning.is_none());
    assert!(retry.silence_warning.is_some());
}

#[test]
fn snapshot_io_failure_is_not_reinterpreted_as_an_absent_or_malformed_curve() {
    let raw: PreferenceMap = [(PrefKey::SILENCE_GATE, PrefValue::String(CURVE_V1.into()))].into();
    let (_dir, backend, owner) = prefs(raw.clone());
    backend.fail_snapshot_once();
    assert!(owner.silence().is_err());
    backend.fail_snapshot_once();
    assert!(owner.read_settings().is_err());
    backend.fail_snapshot_once();
    assert!(owner.prepare_capture_preferences(false).is_err());
    assert_eq!(backend.raw(), raw);
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
    let prepared = owner.prepare_capture_preferences(false).unwrap();
    assert!(prepared.silence.enabled);
    assert!(prepared.silence_warning.is_none());
}

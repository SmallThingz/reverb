mod support;
use support::*;
use reverb_core::preferences::*;
use std::{collections::BTreeSet, io};

fn pair(enabled: Option<PrefValue>, slot: Option<PrefValue>) -> PreferenceMap {
    [(PrefKey::AUDIO_MEMORY_ENABLED, enabled), (PrefKey::CAPTURE_BUFFER_SLOT, slot)]
        .into_iter().filter_map(|(key, value)| value.map(|value| (key, value))).collect()
}

#[test]
fn absent_capture_fields_are_defaults_not_malformed_values() {
    for (enabled, slot, expected) in [
        (None, None, CaptureIntent { enabled: false, slot: None }),
        (Some(PrefValue::Boolean(true)), None, CaptureIntent { enabled: true, slot: None }),
        (None, Some(PrefValue::Int(0)), CaptureIntent { enabled: false, slot: Some(BufferSlot::OneShot) }),
    ] {
        let raw = pair(enabled, slot);
        let (_dir, backend, store) = prefs(raw.clone());
        assert_eq!(store.capture_intent().unwrap(), (0, expected));
        assert_eq!(store.capture_fence().unwrap(), (0, Some(expected)));
        assert_eq!(backend.raw(), raw);
        assert!(backend.commits().is_empty());
        assert!(backend.applies().is_empty());
    }
}

#[test]
fn capture_authority_rejects_wrong_types_named_null_and_raw_utf16() {
    use PrefKey::*;
    use PrefValue::*;
    let invalid_enabled = vec![Null, Unsupported, Int(0), Long(0), Float(0.0),
        String("false".into()), StringSet(BTreeSet::new()), Utf16String(vec![0xd800]),
        Utf16StringSet([vec![0xdc00]].into())];
    let invalid_slot = vec![Null, Unsupported, Boolean(false), Long(1), Float(1.0),
        Int(-1), Int(2), Int(256), Int(i32::MIN), Int(i32::MAX), String("looping".into()),
        String("1".into()), String("UNKNOWN".into()), StringSet(BTreeSet::new()),
        Utf16String(vec![0x004c, 0xd800]), Utf16StringSet([vec![0xdc00]].into())];
    for (key, values) in [(AUDIO_MEMORY_ENABLED, invalid_enabled), (CAPTURE_BUFFER_SLOT, invalid_slot)] {
        for value in values {
            let mut raw = pair(Some(Boolean(false)), Some(Int(1)));
            raw.insert(key, value);
            let (_dir, backend, store) = prefs(raw.clone());
            assert_eq!(store.capture_intent().unwrap_err().kind(), io::ErrorKind::InvalidData, "{key:?}: {raw:?}");
            assert_eq!(store.cached_capture_intent().unwrap(), None);
            assert_eq!(store.capture_fence().unwrap(), (0, None));
            assert!(store.change_capture_intent(Some(0), CaptureIntentChange::Select(BufferSlot::OneShot)).is_err());
            assert_eq!(backend.raw(), raw);
            assert!(backend.commits().is_empty());
            assert!(backend.applies().is_empty());
        }
    }
}

#[test]
fn both_deployed_capture_slot_encodings_read_without_rewriting() {
    for (code, legacy, slot) in [(0, "ONE_SHOT", BufferSlot::OneShot), (1, "LOOPING", BufferSlot::Looping)] {
        assert_eq!(slot.code(), code);
        for encoded in [PrefValue::Int(code), PrefValue::String(legacy.into())] {
            let raw = pair(Some(PrefValue::Boolean(true)), Some(encoded));
            let (_dir, backend, store) = prefs(raw.clone());
            let expected = CaptureIntent { enabled: true, slot: Some(slot) };
            assert_eq!(store.capture_intent().unwrap(), (0, expected));
            assert_eq!(store.capture_fence().unwrap(), (0, Some(expected)));
            assert_eq!(BufferSlot::read_preferred(&raw), Some(slot));
            assert_eq!(backend.raw(), raw);
            assert!(backend.commits().is_empty());
            assert!(backend.applies().is_empty());
        }
    }
}

#[test]
fn stable_configuration_codes_and_legacy_spellings_are_read_only() {
    use PrefKey::*;
    let (_dir, backend, store) = prefs(PreferenceMap::new());
    macro_rules! choices {
        ($key:ident, $($field:ident).+, $rows:expr) => {
            for (code, legacy, expected) in $rows {
                assert_eq!(expected.code(), code);
                for encoded in [PrefValue::Int(code), PrefValue::String(legacy.into())] {
                    backend.set_raw($key, Some(encoded));
                    let before = backend.raw();
                    assert_eq!(store.configuration().unwrap().$($field).+, expected);
                    assert_eq!(backend.raw(), before);
                }
            }
        };
    }
    choices!(OUTPUT_FORMAT, output_format, [(1, "wav", ExportFormat::Wav), (2, "flac", ExportFormat::Flac)]);
    choices!(OUTPUT_CODEC, output_codec, [(1, "pcm_16", ExportCodec::Pcm16)]);
    choices!(PCM_SAMPLE_FORMAT, input.sample_format, [(1, "pcm_8", PcmSampleFormat::Pcm8),
        (2, "pcm_16", PcmSampleFormat::Pcm16), (3, "pcm_float", PcmSampleFormat::Float)]);
    choices!(CHANNEL_MODE, input.channel, [(1, "mono", ChannelMode::Mono), (2, "stereo", ChannelMode::Stereo)]);
    choices!(INPUT_ROUTE, input.route, [(0, "auto", InputRouteMode::Auto), (1, "builtin_mic", InputRouteMode::BuiltinMic)]);
    choices!(THEME_MODE, theme, [(0, "system", AppThemeMode::System), (1, "light", AppThemeMode::Light), (2, "dark", AppThemeMode::Dark)]);
    for (code, expected) in [(0, AudioSourceMode::Default), (1, AudioSourceMode::Mic),
        (2, AudioSourceMode::VoiceUplink), (3, AudioSourceMode::VoiceDownlink), (4, AudioSourceMode::VoiceCall),
        (5, AudioSourceMode::Camcorder), (6, AudioSourceMode::VoiceRecognition),
        (7, AudioSourceMode::VoiceCommunication), (8, AudioSourceMode::RemoteSubmix),
        (9, AudioSourceMode::Unprocessed), (10, AudioSourceMode::VoicePerformance)] {
        assert_eq!(expected.code(), code);
        backend.set_raw(AUDIO_SOURCE, Some(PrefValue::Int(code)));
        assert_eq!(store.configuration().unwrap().input.source, expected);
        assert_eq!(backend.raw().get(&AUDIO_SOURCE), Some(&PrefValue::Int(code)));
    }
    // AUDIO_SOURCE was always an Int; unlike the other fields, names are not legacy encodings.
    backend.set_raw(AUDIO_SOURCE, Some(PrefValue::String("mic".into())));
    assert_eq!(store.configuration().unwrap().input.source, AudioSourceMode::VoiceRecognition);
    assert_eq!(backend.raw().get(&AUDIO_SOURCE), Some(&PrefValue::String("mic".into())));
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
}

#[test]
fn missing_and_malformed_optional_configuration_keep_deployed_defaults() {
    use PrefKey::*;
    let expected = RecorderConfiguration {
        input: AudioInput { rate: 44_100, sample_format: PcmSampleFormat::Pcm16,
            channel: ChannelMode::Mono, source: AudioSourceMode::VoiceRecognition, route: InputRouteMode::Auto },
        output_format: ExportFormat::Wav, output_codec: ExportCodec::Pcm16, theme: AppThemeMode::System,
        flac_compression: 5, quick_save_enabled: true, quick_save_seconds: 120, auto_start_after_restart: false,
    };
    let (_dir, backend, store) = prefs(PreferenceMap::new());
    assert_eq!(store.configuration().unwrap(), expected);
    for invalid in [PrefValue::Null, PrefValue::Unsupported, PrefValue::Long(1),
        PrefValue::Utf16String(vec![0xd800]), PrefValue::Utf16StringSet([vec![0xdc00]].into())] {
        for key in [SAMPLE_RATE, PCM_SAMPLE_FORMAT, AUDIO_SOURCE, CHANNEL_MODE, INPUT_ROUTE,
            OUTPUT_FORMAT, OUTPUT_CODEC, THEME_MODE, FLAC_COMPRESSION_LEVEL, QUICK_SAVE_SECONDS,
            QUICK_SAVE_ENABLED, AUTO_START_AFTER_RESTART] {
            backend.set_raw(key, Some(invalid.clone()));
        }
        let before = backend.raw();
        let mut malformed = expected.clone();
        malformed.quick_save_enabled = false; // Missing keeps legacy saving; a malformed named flag does not.
        assert_eq!(store.configuration().unwrap(), malformed);
        assert_eq!(backend.raw(), before);
    }
    for (key, invalid) in [(SAMPLE_RATE, 48_001), (PCM_SAMPLE_FORMAT, 259), (AUDIO_SOURCE, 262),
        (CHANNEL_MODE, 258), (INPUT_ROUTE, 257), (OUTPUT_FORMAT, 258), (OUTPUT_CODEC, 257),
        (THEME_MODE, 258), (FLAC_COMPRESSION_LEVEL, 9), (QUICK_SAVE_SECONDS, 86_401)] {
        backend.set_raw(key, Some(PrefValue::Int(invalid)));
    }
    let before = backend.raw();
    let mut invalid_codes = expected;
    invalid_codes.quick_save_enabled = false;
    assert_eq!(store.configuration().unwrap(), invalid_codes);
    assert_eq!(backend.raw(), before);
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
}

#[test]
fn failed_single_key_capture_writes_restore_the_exact_authority_pair() {
    use PrefKey::*;
    for fail_with_error in [false, true] {
        for (command, written_key, written_value) in [
            (CaptureIntentChange::Select(BufferSlot::OneShot), CAPTURE_BUFFER_SLOT, PrefValue::Int(0)),
            (CaptureIntentChange::Stop(BufferSlot::OneShot), AUDIO_MEMORY_ENABLED, PrefValue::Boolean(false)),
        ] {
            let mut raw = pair(Some(PrefValue::Boolean(true)), Some(PrefValue::String("LOOPING".into())));
            raw.insert(THEME_MODE, PrefValue::String("dark".into()));
            let (_dir, backend, store) = prefs(raw.clone());
            let previous = store.capture_intent().unwrap();
            let primary = if fail_with_error { WriteResult::Error } else { WriteResult::False };
            backend.commit_plan([primary, WriteResult::Ok]);
            let error = store.change_capture_intent(Some(previous.0), command).unwrap_err();
            assert!(error.rollback_errors.is_empty());
            assert_eq!(backend.raw(), raw);
            assert_eq!(store.capture_intent().unwrap(), previous);
            let writes = backend.commits();
            assert_eq!(writes.len(), 2);
            assert_eq!(writes[0], PreferenceChanges::from([(written_key, Some(written_value))]));
            assert_eq!(writes[1], PreferenceChanges::from([(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(true))),
                (CAPTURE_BUFFER_SLOT, Some(PrefValue::String("LOOPING".into())))]));
            assert!(backend.applies().is_empty());
        }
    }
}

#[test]
fn failed_start_repairs_restore_absence_and_every_representable_raw_type() {
    use PrefKey::*;
    use PrefValue::*;
    for (enabled, slot) in [
        (None, None),
        (None, Some(String("looping".into()))),
        (Some(Int(1)), Some(Long(1))),
        (Some(Float(f32::from_bits(0x7fc0_1234))), Some(Float(-0.0))),
        (Some(String("false".into())), Some(String("LOOPING".into()))),
        (Some(StringSet(["keep".into()].into())), Some(StringSet(BTreeSet::new()))),
        (Some(Utf16String(vec![0xd800])), Some(Utf16String(vec![0xdc00]))),
        (Some(Utf16StringSet([vec![0x0041], vec![0xd800]].into())), Some(Utf16StringSet([vec![0xdc00]].into()))),
    ] {
        let mut raw = pair(enabled.clone(), slot.clone());
        raw.insert(QUICK_SAVE_SECONDS, Int(300));
        let (_dir, backend, store) = prefs(raw.clone());
        let (revision, _) = store.capture_fence().unwrap();
        backend.commit_plan([WriteResult::Error, WriteResult::Ok]);
        let error = store.change_capture_intent(Some(revision), CaptureIntentChange::Start(BufferSlot::OneShot)).unwrap_err();
        assert!(error.rollback_errors.is_empty());
        assert_eq!(backend.raw(), raw);
        let writes = backend.commits();
        assert_eq!(writes.len(), 2);
        assert_eq!(writes[0], PreferenceChanges::from([(AUDIO_MEMORY_ENABLED, Some(Boolean(true))), (CAPTURE_BUFFER_SLOT, Some(Int(0)))]));
        assert_eq!(writes[1], PreferenceChanges::from([(AUDIO_MEMORY_ENABLED, enabled), (CAPTURE_BUFFER_SLOT, slot)]));
        assert!(backend.applies().is_empty());
    }
}

#[test]
fn unrepresentable_capture_values_rollback_to_wrong_type_not_absence() {
    use PrefKey::*;
    for value in [PrefValue::Null, PrefValue::Unsupported] {
        let (_dir, backend, store) = prefs(pair(Some(value.clone()), Some(value)));
        let (revision, intent) = store.capture_fence().unwrap();
        assert_eq!(intent, None);
        backend.commit_plan([WriteResult::False, WriteResult::Ok]);
        let error = store.change_capture_intent(Some(revision), CaptureIntentChange::Start(BufferSlot::Looping)).unwrap_err();
        assert!(error.rollback_errors.is_empty());
        let surrogate = PrefValue::StringSet(BTreeSet::new());
        assert_eq!(backend.raw(), pair(Some(surrogate.clone()), Some(surrogate.clone())));
        let writes = backend.commits();
        assert_eq!(writes.len(), 2);
        assert_eq!(writes[1], PreferenceChanges::from([(AUDIO_MEMORY_ENABLED, Some(surrogate.clone())), (CAPTURE_BUFFER_SLOT, Some(surrogate))]));
        assert_eq!(store.capture_intent().unwrap_err().kind(), io::ErrorKind::InvalidData);
        assert!(backend.applies().is_empty());
    }
}

#[test]
fn rejected_noop_stop_reservation_still_restores_both_keys_only() {
    use PrefKey::*;
    let mut raw = pair(Some(PrefValue::Boolean(false)), Some(PrefValue::String("LOOPING".into())));
    raw.insert(QUICK_SAVE_SECONDS, PrefValue::Int(120));
    let (_dir, backend, store) = prefs(raw.clone());
    let previous = store.capture_intent().unwrap();
    let mut reserved = false;
    let error = store.reserve_capture_stop::<()>(Some(previous.0), BufferSlot::OneShot, |next| {
        reserved = true;
        assert_eq!(next, previous.1);
        // An unrelated update accepted during reservation must not be rolled back with capture.
        backend.set_raw(QUICK_SAVE_SECONDS, Some(PrefValue::Int(300)));
        Err(io::Error::other("reservation rejected"))
    }).unwrap_err();
    assert!(reserved);
    assert_eq!(error.primary.to_string(), "reservation rejected");
    assert!(error.rollback_errors.is_empty());
    raw.insert(QUICK_SAVE_SECONDS, PrefValue::Int(300));
    assert_eq!(backend.raw(), raw);
    assert_eq!(store.capture_intent().unwrap(), previous);
    assert_eq!(backend.commits(), vec![PreferenceChanges::from([(AUDIO_MEMORY_ENABLED, Some(PrefValue::Boolean(false))),
        (CAPTURE_BUFFER_SLOT, Some(PrefValue::String("LOOPING".into())))])]);
    assert!(backend.applies().is_empty());
}

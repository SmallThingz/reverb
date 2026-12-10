mod support;
use support::*;
use reverb_core::{atomic_file::DurableDirectory, ownership::ServiceLifetimes, preferences::*};
use std::{fs, os::unix::fs::symlink, path::Path};

// Published v1 vector retained from RetentionRecoveryWireBoundaryTest.kt; not encoder-produced.
const PUBLISHED: [u8; 48] = [
    0x4e, 0x52, 0x54, 0x52, 1, 0, 0, 0, 1, 0, 0, 0,
    0x39, 0x30, 0, 0, 0, 0, 0, 0, 0xb2, 0x68, 0xde, 0x3a, 0, 0, 0, 0,
    0x31, 0xd4, 0, 0, 0, 0, 0, 0, 0xb0, 0x32, 0x79, 0x76, 0, 0, 0, 0,
    0x5d, 0x0a, 0x1d, 0x61,
];
fn published_config() -> RetentionConfiguration {
    RetentionConfiguration { mode: RetentionMode::Time, one_shot_seconds: 12_345,
        one_shot_bytes: 987_654_322, looping_seconds: 54_321, looping_bytes: 1_987_654_320 }
}
fn limits() -> RetentionConfiguration {
    RetentionConfiguration { mode: RetentionMode::Size, one_shot_seconds: 3_601,
        one_shot_bytes: 4_099, looping_seconds: 7_203, looping_bytes: 8_195 }
}
fn raw_retention(c: RetentionConfiguration, digest: bool) -> PreferenceMap {
    use PrefKey::*;
    let mut raw: PreferenceMap = [
        (RETENTION_MODE, PrefValue::Int(c.mode.code())),
        (ONE_SHOT_RETENTION_SECONDS, PrefValue::Long(c.one_shot_seconds)),
        (ONE_SHOT_AUDIO_MEMORY_SIZE, PrefValue::Long(c.one_shot_bytes)),
        (RETENTION_SECONDS, PrefValue::Long(c.looping_seconds)),
        (AUDIO_MEMORY_SIZE, PrefValue::Long(c.looping_bytes)),
        (CHANNEL_MODE, PrefValue::Int(ChannelMode::Stereo.code())),
        (PCM_SAMPLE_FORMAT, PrefValue::Int(PcmSampleFormat::Pcm16.code())),
        (SAMPLE_RATE, PrefValue::Int(48_000)),
    ].into();
    if digest { raw.insert(RETENTION_CONFIG_DIGEST, PrefValue::String(c.digest().unwrap())); }
    raw
}
fn history(root: &Path) {
    fs::create_dir_all(root.join("reverb/chunks")).unwrap();
    fs::write(root.join("reverb/chunks/preserved"), b"retained PCM").unwrap();
}
fn recovery(root: &Path) -> RetentionConfiguration {
    let bytes = DurableDirectory::open(root).unwrap().read(RETENTION_RECOVERY_FILE, 48).unwrap().unwrap();
    RetentionConfiguration::decode(&bytes).unwrap()
}
fn save(p: &RecorderPreferences<MemoryBackend>, next: SettingsSnapshot) -> PreferenceResult<SettingsCommit> {
    let previous = p.read_settings().unwrap();
    let submission = SettingsSubmission::from_host(previous, next);
    p.save_settings(p.settings_barrier.accept().unwrap(), &submission, || Ok(true), |_| {},
        &mut TestRuntime::default(), &ServiceLifetimes::default())
}

#[test]
fn published_wire_digest_and_exact_boundaries_remain_compatible() {
    let config = published_config();
    assert_eq!(RetentionConfiguration::decode(&PUBLISHED).unwrap(), config);
    assert_eq!(config.encode().unwrap(), PUBLISHED);
    for len in 0..PUBLISHED.len() { assert!(RetentionConfiguration::decode(&PUBLISHED[..len]).is_err()); }
    let mut extra = PUBLISHED.to_vec();
    extra.push(0);
    assert!(RetentionConfiguration::decode(&extra).is_err());
    for offset in 0..PUBLISHED.len() {
        for bit in 0..8 {
            let mut corrupt = PUBLISHED;
            corrupt[offset] ^= 1 << bit;
            assert!(RetentionConfiguration::decode(&corrupt).is_err(), "offset {offset}, bit {bit}");
        }
    }
    let zero = RetentionConfiguration { mode: RetentionMode::Size, one_shot_seconds: 0,
        one_shot_bytes: 0, looping_seconds: 0, looping_bytes: 0 };
    assert_eq!(zero.digest().unwrap(), "a410c1c70e35b88a1788c20d9dc5964258c3099f5b3a5491e64dfae252e12402");
    let extreme = RetentionConfiguration { mode: RetentionMode::Time, one_shot_seconds: 123,
        one_shot_bytes: 456, looping_seconds: 789, looping_bytes: i64::MAX };
    assert_eq!(extreme.digest().unwrap(), "802fc0594442c63ed5a472a3140e0071226b46c9e6d485cd5bd9f3a362153013");
}

#[test]
fn missing_recovery_allows_side_effect_free_legacy_read_then_durable_bootstrap() {
    let expected = limits();
    let (dir, backend, p) = prefs(raw_retention(expected, false));
    history(dir.path());
    let raw = backend.raw();
    let resolved = p.operational_retention().unwrap().unwrap();
    assert_eq!(resolved.source, RetentionSource::Preferences);
    assert_eq!(resolved.configuration, expected);
    assert_eq!(backend.raw(), raw);
    assert!(backend.commits().is_empty());
    assert!(!dir.path().join(RETENTION_RECOVERY_FILE).exists());
    let prepared = p.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.retention.configuration, expected);
    assert!(prepared.warning.is_none());
    assert_eq!(recovery(dir.path()), expected);
    assert_eq!(backend.raw().get(&PrefKey::RETENTION_CONFIG_DIGEST),
        Some(&PrefValue::String(expected.digest().unwrap())));
    assert_eq!(fs::read(dir.path().join("reverb/chunks/preserved")).unwrap(), b"retained PCM");
}

#[test]
fn invalid_or_nonregular_recovery_never_bootstraps_digestless_history() {
    for kind in 0..4 {
        let (dir, backend, p) = prefs(raw_retention(limits(), false));
        history(dir.path());
        let path = dir.path().join(RETENTION_RECOVERY_FILE);
        match kind {
            0 => { let mut bytes = PUBLISHED; bytes[20] ^= 1; fs::write(&path, bytes).unwrap(); }
            1 => { let mut bytes = PUBLISHED.to_vec(); bytes.push(0); fs::write(&path, bytes).unwrap(); }
            2 => fs::create_dir(&path).unwrap(),
            _ => symlink("missing-recovery-target", &path).unwrap(),
        }
        let raw = backend.raw();
        assert!(p.operational_retention().unwrap().is_none(), "backing kind {kind}");
        assert!(!p.retention_mutation_safe().unwrap());
        assert!(p.prepare_capture_preferences(false).is_err());
        assert_eq!(backend.raw(), raw);
        assert!(backend.commits().is_empty());
        assert_eq!(fs::read(dir.path().join("reverb/chunks/preserved")).unwrap(), b"retained PCM");
    }
}

#[test]
fn published_recovery_overrides_digestless_preferences_without_losing_inactive_values() {
    let (dir, backend, p) = prefs(raw_retention(limits(), false));
    history(dir.path());
    fs::write(dir.path().join(RETENTION_RECOVERY_FILE), PUBLISHED).unwrap();
    let resolved = p.operational_retention().unwrap().unwrap();
    assert_eq!(resolved.source, RetentionSource::Recovery);
    assert_eq!(resolved.configuration, published_config());
    assert_eq!(p.read_settings().unwrap().snapshot.retention, published_config());
    assert!(backend.commits().is_empty());
    assert_eq!(p.prepare_capture_preferences(false).unwrap().retention.configuration, published_config());
    assert_eq!(backend.raw().get(&PrefKey::ONE_SHOT_AUDIO_MEMORY_SIZE), Some(&PrefValue::Long(987_654_322)));
    assert_eq!(recovery(dir.path()), published_config());
}

#[test]
fn conflicting_verified_copies_require_explicit_resolution_when_history_exists() {
    let (dir, backend, p) = prefs(raw_retention(limits(), true));
    fs::write(dir.path().join(RETENTION_RECOVERY_FILE), PUBLISHED).unwrap();
    // The same mismatch is resolvable from preferences only while history is positively absent.
    assert_eq!(p.operational_retention().unwrap().unwrap().configuration, limits());
    assert!(p.prepare_capture_preferences(true).is_err());
    assert_eq!(fs::read(dir.path().join(RETENTION_RECOVERY_FILE)).unwrap(), PUBLISHED);
    history(dir.path());
    assert!(p.operational_retention().unwrap().is_none());
    assert!(p.prepare_capture_preferences(false).is_err());
    let tiles = p.read_stopped_tile_snapshot().unwrap();
    assert!(!tiles.one_shot_enabled && !tiles.looping_enabled);
    assert!(backend.commits().is_empty());
    let selected = p.read_settings().unwrap().snapshot;
    assert_eq!(selected.retention, published_config());
    save(&p, selected).unwrap();
    assert_eq!(p.prepare_capture_preferences(false).unwrap().retention.configuration, published_config());
    assert_eq!(recovery(dir.path()), published_config());
}

#[test]
fn digest_covers_inactive_values_and_named_null_is_not_legacy_absence() {
    use PrefKey::*;
    for (key, value) in [
        (RETENTION_MODE, PrefValue::Int(RetentionMode::Time.code())),
        (ONE_SHOT_RETENTION_SECONDS, PrefValue::Long(limits().one_shot_seconds + 1)),
        (ONE_SHOT_AUDIO_MEMORY_SIZE, PrefValue::Long(limits().one_shot_bytes + 1)),
        (RETENTION_SECONDS, PrefValue::Long(limits().looping_seconds + 1)),
        (AUDIO_MEMORY_SIZE, PrefValue::Long(limits().looping_bytes + 1)),
        (RETENTION_CONFIG_DIGEST, PrefValue::Null),
        (RETENTION_CONFIG_DIGEST, PrefValue::String("0".repeat(64))),
    ] {
        let mut raw = raw_retention(limits(), true);
        raw.insert(key, value);
        let (dir, backend, p) = prefs(raw);
        history(dir.path());
        assert!(p.operational_retention().unwrap().is_none(), "mutated {key:?}");
        assert!(p.prepare_capture_preferences(false).is_err());
        assert!(backend.commits().is_empty());
    }
    let mut raw = raw_retention(limits(), true);
    raw.insert(RETENTION_CONFIG_DIGEST, PrefValue::String(limits().digest().unwrap().to_ascii_uppercase()));
    let (_dir, _backend, p) = prefs(raw);
    assert_eq!(p.operational_retention().unwrap().unwrap().configuration, limits());
}

#[test]
fn legacy_mode_inference_requires_exactly_one_complete_pair() {
    use PrefKey::*;
    let raw: PreferenceMap = [(ONE_SHOT_AUDIO_MEMORY_SIZE, PrefValue::Long(12)),
        (AUDIO_MEMORY_SIZE, PrefValue::Long(20))].into();
    let (dir, backend, p) = prefs(raw);
    history(dir.path());
    let c = p.operational_retention().unwrap().unwrap().configuration;
    assert_eq!(c.mode, RetentionMode::Size);
    assert_eq!((c.one_shot_bytes, c.looping_bytes), (12, 20));
    assert_eq!((c.one_shot_seconds, c.looping_seconds), (DEFAULT_RETENTION_SECONDS, DEFAULT_RETENTION_SECONDS));
    backend.set_raw(ONE_SHOT_RETENTION_SECONDS, Some(PrefValue::Long(1)));
    backend.set_raw(RETENTION_SECONDS, Some(PrefValue::Long(2)));
    assert!(p.operational_retention().unwrap().is_none());
    backend.set_raw(RETENTION_MODE, Some(PrefValue::Null));
    assert!(p.operational_retention().unwrap().is_none());
    assert!(backend.commits().is_empty());
}

#[test]
fn uncertain_history_blocks_defaults_even_when_live_store_reports_empty() {
    for store in ["reverb", "reverb-one-shot"] {
        for kind in 0..3 {
            let (dir, backend, p) = prefs(PreferenceMap::new());
            fs::create_dir(dir.path().join("empty-target")).unwrap();
            let root = dir.path().join(store);
            if kind == 0 {
                symlink("empty-target", &root).unwrap();
            } else {
                fs::create_dir(&root).unwrap();
                if kind == 1 { symlink("../empty-target", root.join("chunks")).unwrap(); }
                else { fs::write(root.join("chunks"), b"not a directory").unwrap(); }
            }
            assert!(p.operational_retention().unwrap().is_none(), "{store}, kind {kind}");
            assert!(p.prepare_capture_preferences(false).is_err());
            assert!(backend.commits().is_empty());
            assert!(!dir.path().join(RETENTION_RECOVERY_FILE).exists());
        }
    }
    let (dir, backend, p) = prefs(PreferenceMap::new());
    assert!(p.prepare_capture_preferences(true).is_err());
    assert!(backend.commits().is_empty());
    assert!(!dir.path().join(RETENTION_RECOVERY_FILE).exists());
    fs::create_dir_all(dir.path().join("reverb/chunks")).unwrap();
    fs::create_dir_all(dir.path().join("reverb-one-shot/chunks")).unwrap();
    let prepared = p.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.retention.source, RetentionSource::Defaults);
    assert_eq!(recovery(dir.path()), RetentionConfiguration::default());
}

#[test]
fn capture_preparation_uses_one_detached_configuration_silence_and_retention_snapshot() {
    let silence = SilenceGateConfig { enabled: true, clearance_db: 9.0, ..SilenceGateConfig::default() };
    let mut raw = raw_retention(limits(), true);
    raw.insert(PrefKey::SILENCE_GATE, PrefValue::String(silence.encode().unwrap()));
    let (dir, backend, p) = prefs(raw.clone());
    let later_silence = SilenceGateConfig { clearance_db: 12.0, ..SilenceGateConfig::default() };
    let mut later = raw_retention(published_config(), true);
    later.insert(PrefKey::SAMPLE_RATE, PrefValue::Int(96_000));
    later.insert(PrefKey::CHANNEL_MODE, PrefValue::Int(ChannelMode::Mono.code()));
    later.insert(PrefKey::PCM_SAMPLE_FORMAT, PrefValue::Int(PcmSampleFormat::Float.code()));
    later.insert(PrefKey::SILENCE_GATE, PrefValue::String(later_silence.encode().unwrap()));
    let changed = backend.clone();
    let replacement = later.clone();
    backend.after_snapshot_once(move || {
        for (key, value) in replacement { changed.set_raw(key, Some(value)); }
    });
    let reads = backend.snapshots();
    let prepared = p.prepare_capture_preferences(false).unwrap();
    assert_eq!(backend.snapshots(), reads + 1);
    assert_eq!(backend.raw(), later);
    assert_eq!(prepared.configuration, RecorderConfiguration::decode(&raw));
    assert_eq!(prepared.silence, silence);
    assert_eq!(prepared.retention.configuration, limits());
    assert_eq!(prepared.retention.source, RetentionSource::Preferences);
    assert!(prepared.warning.is_none() && prepared.silence_warning.is_none());
    assert_eq!(recovery(dir.path()), limits());
    let next = p.prepare_capture_preferences(false).unwrap();
    assert_eq!(backend.snapshots(), reads + 2);
    assert_eq!(next.configuration, RecorderConfiguration::decode(&later));
    assert_eq!(next.silence, later_silence);
    assert_eq!(next.retention.configuration, published_config());
    assert_eq!(recovery(dir.path()), published_config());
    assert!(backend.commits().is_empty() && backend.applies().is_empty());
}

#[test]
fn prepare_keeps_silence_and_preference_repair_warnings_separate_and_nonfatal() {
    for failure in [WriteResult::False, WriteResult::Error] {
        let mut raw = raw_retention(limits(), false);
        raw.insert(PrefKey::SILENCE_GATE, PrefValue::String("malformed".into()));
        let (dir, backend, p) = prefs(raw.clone());
        backend.commit_plan([failure, WriteResult::Ok]);
        let prepared = p.prepare_capture_preferences(false).unwrap();
        assert!(prepared.silence_warning.is_some());
        assert!(!prepared.silence.enabled);
        assert_eq!(prepared.silence, SilenceGateConfig::default());
        assert!(prepared.warning.unwrap().rollback_errors.is_empty());
        assert_eq!(prepared.retention.configuration, limits());
        assert_eq!(prepared.configuration.input.rate, 48_000);
        assert_eq!(prepared.configuration.input.channel, ChannelMode::Stereo);
        assert_eq!(recovery(dir.path()), limits());
        assert_eq!(backend.raw(), raw);
        assert_eq!(backend.commits().len(), 2);
        assert_eq!(p.operational_retention().unwrap().unwrap().source, RetentionSource::Recovery);
    }
}

#[test]
fn failed_raw_read_cannot_publish_defaults_or_repair_preferences() {
    let (dir, backend, p) = prefs(raw_retention(limits(), true));
    backend.fail_snapshot_once();
    assert!(p.prepare_capture_preferences(false).is_err());
    assert!(backend.commits().is_empty());
    assert!(!dir.path().join(RETENTION_RECOVERY_FILE).exists());
    assert_eq!(p.prepare_capture_preferences(false).unwrap().retention.configuration, limits());
}

#[test]
fn invalid_active_limits_and_nonstandard_rate_fail_before_publication() {
    let (dir, backend, p) = prefs(raw_retention(limits(), true));
    p.prepare_capture_preferences(false).unwrap();
    let original = backend.raw();
    let wire = fs::read(dir.path().join(RETENTION_RECOVERY_FILE)).unwrap();
    let base = p.read_settings().unwrap().snapshot;
    for case in 0..8 {
        let mut next = base.clone();
        match case {
            0 => { next.retention.one_shot_bytes = 0; next.retention.looping_bytes = 0; }
            1 => next.retention.one_shot_bytes = 3, // Stereo PCM16 needs four bytes.
            2 => next.retention.looping_bytes = -1,
            3 => { next.retention.mode = RetentionMode::Time; next.retention.one_shot_seconds = 0; next.retention.looping_seconds = 0; }
            4 => { next.retention.mode = RetentionMode::Time; next.retention.one_shot_seconds = i64::from(i32::MAX) + 1; }
            5 => { next.retention.mode = RetentionMode::Time; next.retention.looping_seconds = -1; }
            6 => next.sample_rate = 50_000,
            _ => next.retention.one_shot_seconds = -1, // Inactive values still obey signed wire bounds.
        }
        assert!(save(&p, next).is_err(), "case {case}");
        assert_eq!(backend.raw(), original);
        assert_eq!(fs::read(dir.path().join(RETENTION_RECOVERY_FILE)).unwrap(), wire);
    }
    assert!(backend.commits().is_empty());
}

#[test]
fn accepted_limits_roundtrip_exactly_and_only_operational_size_is_frame_aligned() {
    for mode in [RetentionMode::Time, RetentionMode::Size] {
        for (seconds, bytes) in [(1, 4), (i64::from(i32::MAX), i64::MAX)] {
            let (dir, _backend, p) = prefs(raw_retention(limits(), true));
            history(dir.path());
            let mut next = p.read_settings().unwrap().snapshot;
            next.retention = RetentionConfiguration { mode, one_shot_seconds: 0,
                one_shot_bytes: 0, looping_seconds: seconds, looping_bytes: bytes };
            let commit = save(&p, next.clone()).unwrap();
            assert!(commit.runtime_failure.is_none());
            assert_eq!(commit.baseline.snapshot, next);
            assert_eq!(p.read_settings().unwrap().snapshot, next);
            assert_eq!(recovery(dir.path()), next.retention);
            let prepared = p.prepare_capture_preferences(false).unwrap();
            assert_eq!(prepared.retention.configuration, next.retention);
            let input = prepared.configuration.input;
            assert_eq!(prepared.retention.configuration.normalized(BufferSlot::OneShot, input), 0);
            let expected = if mode == RetentionMode::Size { bytes / 4 * 4 } else { seconds };
            assert_eq!(prepared.retention.configuration.normalized(BufferSlot::Looping, input), expected);
            let tiles = p.read_stopped_tile_snapshot().unwrap();
            assert!(!tiles.one_shot_enabled && tiles.looping_enabled);
            assert_eq!(fs::read(dir.path().join("reverb/chunks/preserved")).unwrap(), b"retained PCM");
        }
    }
}

#[test]
fn mode_changes_preserve_inactive_text_and_precise_backing_values() {
    let (dir, _backend, p) = prefs(raw_retention(limits(), true));
    let mut draft = SettingsUiDraft::normalized(p.read_settings().unwrap().snapshot);
    // Rounded MiB display must not become the source of exact byte limits.
    assert_eq!(draft.clone().validated().unwrap().snapshot.retention, limits());
    draft.edit_retention(BufferSlot::OneShot, RetentionMode::Time, "0:02:03".into());
    draft.edit_retention(BufferSlot::Looping, RetentionMode::Time, "2,5".into());
    draft.edit_retention(BufferSlot::OneShot, RetentionMode::Size, "unfinished".into());
    draft.edit_retention(BufferSlot::Looping, RetentionMode::Size, "0,125".into());
    draft.snapshot.retention.mode = RetentionMode::Time;
    let active_time = draft.clone().validated().unwrap();
    assert_eq!(active_time.one_shot_size, "unfinished");
    assert_eq!(active_time.looping_size, "0,125");
    let expected = RetentionConfiguration { mode: RetentionMode::Time, one_shot_seconds: 123,
        looping_seconds: 150, one_shot_bytes: 4_099, looping_bytes: 131_072 };
    assert_eq!(active_time.snapshot.retention, expected);
    assert_eq!(save(&p, active_time.snapshot).unwrap().baseline.snapshot.retention, expected);
    assert_eq!(recovery(dir.path()), expected);
    draft.snapshot.retention.mode = RetentionMode::Size;
    assert!(draft.clone().validated().is_err());
    draft.edit_retention(BufferSlot::OneShot, RetentionMode::Size, "0,00390625".into());
    let active_size = draft.validated().unwrap();
    assert_eq!(active_size.one_shot_time, "0:02:03");
    assert_eq!(active_size.looping_time, "2,5");
    let expected = RetentionConfiguration { mode: RetentionMode::Size, one_shot_bytes: 4_096, ..expected };
    assert_eq!(save(&p, active_size.snapshot).unwrap().baseline.snapshot.retention, expected);
    assert_eq!(recovery(dir.path()), expected);
}

#[test]
fn shrink_and_off_fence_old_full_observations_without_resetting_durable_full() {
    for (mode, new_limit) in [(RetentionMode::Size, 2_051), (RetentionMode::Size, 0),
        (RetentionMode::Time, 2_051), (RetentionMode::Time, 0)] {
        let (_dir, backend, p) = prefs(raw_retention(RetentionConfiguration { mode, ..limits() }, true));
        let old_epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        let full = p.tile_full.observe(old_epoch, true).unwrap();
        assert!(p.persist_tile_full_observation(full).unwrap());
        let queued = p.tile_full.observe(old_epoch, false).unwrap();
        let mut next = p.read_settings().unwrap().snapshot;
        match mode {
            RetentionMode::Size => next.retention.one_shot_bytes = new_limit,
            RetentionMode::Time => next.retention.one_shot_seconds = new_limit,
        }
        save(&p, next).unwrap();
        assert_eq!(backend.raw().get(&PrefKey::QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(true)));
        assert!(!p.persist_tile_full_observation(queued).unwrap());
        assert_eq!(p.tile_full.observe(old_epoch, false), None);
        let prepared = p.prepare_capture_preferences(false).unwrap();
        assert_ne!(prepared.tile_full_configuration_epoch, old_epoch);
        let fresh = p.tile_full.observe(prepared.tile_full_configuration_epoch, new_limit != 0).unwrap();
        assert!(p.persist_tile_full_observation(fresh).unwrap());
        assert_eq!(backend.raw().get(&PrefKey::QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(new_limit != 0)));
    }
}

#[test]
fn failed_shrink_preserves_the_old_configuration_epoch_and_recoverable_limits() {
    let (dir, backend, p) = prefs(raw_retention(limits(), true));
    let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let mut next = p.read_settings().unwrap().snapshot;
    next.retention.one_shot_bytes = 2_048;
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    assert!(save(&p, next).is_err());
    assert_eq!(recovery(dir.path()), limits());
    let prepared = p.prepare_capture_preferences(false).unwrap();
    assert_eq!(prepared.retention.configuration, limits());
    assert_eq!(prepared.tile_full_configuration_epoch, epoch);
    let observed = p.tile_full.observe(epoch, true).unwrap();
    assert!(p.persist_tile_full_observation(observed).unwrap());
}

#[test]
fn onboarding_off_fences_full_without_erasing_inactive_retention_or_history() {
    let (dir, _backend, p) = prefs(raw_retention(limits(), true));
    history(dir.path());
    let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let pending = p.tile_full.observe(epoch, true).unwrap();
    let loaded = p.read_onboarding().unwrap();
    let selection = OnboardingSelection { one_shot_enabled: false, looping_enabled: true,
        original_audio: loaded.audio.clone(), audio: loaded.audio };
    let permit = p.onboarding_finish.accept().unwrap();
    assert!(p.finish_onboarding(permit, &selection, &mut TestRuntime::default(),
        &ServiceLifetimes::default()).unwrap().is_none());
    assert_eq!(p.tile_full.observe(epoch, false), None);
    assert!(!p.persist_tile_full_observation(pending).unwrap());
    let expected = RetentionConfiguration { one_shot_bytes: 0, ..limits() };
    assert_eq!(recovery(dir.path()), expected);
    assert_eq!(p.prepare_capture_preferences(false).unwrap().retention.configuration, expected);
    assert_eq!(fs::read(dir.path().join("reverb/chunks/preserved")).unwrap(), b"retained PCM");
}

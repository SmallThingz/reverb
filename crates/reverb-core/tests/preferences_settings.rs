mod support;
use support::*;

use reverb_core::ownership::{ServiceLifetimes, ServiceOwner};
use reverb_core::preferences::*;
use std::{cell::{Cell, RefCell}, rc::Rc};

const GATE: &str = "2;0;20:-50,200:-50,2000:-50,20000:-50;6.0";

fn configured_raw() -> PreferenceMap {
    [(PrefKey::SILENCE_GATE, PrefValue::String(GATE.into()))].into()
}

fn save(prefs: &RecorderPreferences<MemoryBackend>, submission: &SettingsSubmission)
    -> PreferenceResult<SettingsCommit> {
    prefs.save_settings(prefs.settings_barrier.accept().unwrap(), submission, || Ok(true), |_| {},
        &mut TestRuntime::default(), &ServiceLifetimes::default())
}

#[test]
fn committed_baseline_is_the_exact_normalized_submission() {
    let mut raw = configured_raw();
    raw.insert(PrefKey::AUDIO_MEMORY_ENABLED, PrefValue::Boolean(true));
    raw.insert(PrefKey::CAPTURE_BUFFER_SLOT, PrefValue::Int(BufferSlot::OneShot.code()));
    let (_dir, backend, prefs) = prefs(raw);
    let prefs = Rc::new(prefs);
    let original = prefs.read_settings().unwrap();
    let mut newer = original.snapshot.clone();
    newer.format = Some(ExportFormat::Flac);
    newer.auto_start = true;
    save(&prefs, &SettingsSubmission::from_host(original.clone(), newer)).unwrap();

    // Untouched output/auto-start follow the newer durable writer, not this old panel.
    let mut next = original.snapshot.clone();
    next.theme = AppThemeMode::Dark;
    next.sample_rate = 48_000;
    next.codec = None;
    next.export_tree = Some("content://reverb/tree/primary%3aRecordings".into());
    let submission = SettingsSubmission::from_host(original, next.clone());
    let published = Rc::new(RefCell::new(None::<SettingsBaseline>));
    let runtime_publication = published.clone();
    let runtime_prefs = prefs.clone();
    let mut runtime = TestRuntime {
        on_start: Some(Box::new(move || {
            assert_eq!(runtime_publication.borrow().as_ref().unwrap().snapshot.export_tree.as_deref(),
                Some("content://reverb/tree/primary%3ARecordings"));
            // A normal writer during handoff must not redefine the already committed result.
            runtime_prefs.set_export_tree(Some("content://reverb/tree/Later")).unwrap();
        })),
        ..Default::default()
    };
    let commit = prefs.save_settings(prefs.settings_barrier.accept().unwrap(), &submission,
        || panic!("untouched auto-start must not request permission"),
        |baseline| *published.borrow_mut() = Some(baseline.clone()),
        &mut runtime, &ServiceLifetimes::default()).unwrap();
    next.format = Some(ExportFormat::Flac);
    next.codec = Some(ExportCodec::Pcm16);
    next.auto_start = true;
    next.export_tree = Some("content://reverb/tree/primary%3ARecordings".into());
    assert_eq!(commit.baseline.snapshot, next);
    assert_eq!(commit.format, ExportFormat::Flac);
    assert!(commit.auto_start);
    assert!(commit.runtime_failure.is_none());
    assert_eq!(runtime.start_calls, 1);
    let published = published.borrow().clone().unwrap();
    assert_eq!(published.snapshot, commit.baseline.snapshot);
    assert_eq!(published.silence, commit.baseline.silence);
    assert_eq!(commit.baseline.silence.raw, Some(PrefValue::String(GATE.into())));
    assert_eq!(backend.raw().get(&PrefKey::EXPORT_DIRECTORY_URI),
        Some(&PrefValue::String("content://reverb/tree/Later".into())));

    let mut later = commit.baseline.snapshot.clone();
    later.theme = AppThemeMode::Light;
    save(&prefs, &SettingsSubmission::from_host(commit.baseline.clone(), later)).unwrap();
    assert_eq!(prefs.read_settings().unwrap().snapshot.theme, AppThemeMode::Light);
    assert_eq!(commit.baseline.snapshot.theme, AppThemeMode::Dark);
}

#[test]
fn untouched_malformed_silence_survives_success_without_being_blessed() {
    let malformed = PrefValue::Utf16String(vec![0xd800]);
    let (_dir, backend, prefs) = prefs([(PrefKey::SILENCE_GATE, malformed.clone())].into());
    let before = prefs.read_settings().unwrap();
    assert!(!before.silence.valid);
    let mut next = before.snapshot.clone();
    next.theme = AppThemeMode::Dark;
    let commit = save(&prefs, &SettingsSubmission::from_host(before.clone(), next.clone())).unwrap();
    assert_eq!(commit.baseline.snapshot, next);
    assert_eq!(commit.baseline.silence, before.silence);
    assert!(!commit.baseline.silence.valid);
    assert_eq!(backend.raw().get(&PrefKey::SILENCE_GATE), Some(&malformed));
    assert!(!backend.commits().last().unwrap().contains_key(&PrefKey::SILENCE_GATE));
}

#[test]
fn older_commit_does_not_bless_a_newer_draft_revision() {
    let (_dir, _backend, prefs) = prefs(configured_raw());
    let mut draft = SettingsDraftController::new(true, &[]);
    let hydration = draft.begin_hydration().unwrap();
    assert_eq!(draft.finish_hydration(hydration, prefs.read_settings().unwrap(), |value| value),
        SettingsHydration::Applied);
    let mut submitted = draft.displayed.clone().unwrap();
    submitted.snapshot.theme = AppThemeMode::Dark;
    draft.edited(submitted.clone(), false);
    let admission = draft.admission(true, false).unwrap();
    let attempt = draft.begin_persistence(admission).unwrap();
    let submission = draft.submission(attempt, submitted.clone()).unwrap();
    let mut newer = submitted;
    newer.snapshot.theme = AppThemeMode::Light;
    draft.edited(newer.clone(), false);
    let commit = save(&prefs, &submission).unwrap();
    assert!(!draft.committed(&submission, &commit));
    assert_eq!(draft.baseline.as_ref().unwrap().snapshot, commit.baseline.snapshot);
    assert_eq!(draft.displayed.as_ref(), Some(&newer));
    assert!(draft.has_unsaved_changes());
    draft.finish_persistence(attempt);
    assert!(draft.accepts_input(draft.activation(), true));
    assert_eq!(prefs.read_settings().unwrap().snapshot.theme, AppThemeMode::Dark);
}

#[test]
fn accepted_save_invalidates_hydration_tags_even_after_permit_drop() {
    let barrier = SettingsCommitBarrier::default();
    let (old, ()) = barrier.read_settled_tagged(|| Ok(())).unwrap();
    assert!(barrier.is_current(old));
    let first = barrier.accept().unwrap();
    let second = barrier.accept().unwrap();
    assert!(!barrier.is_current(old));
    drop(first);
    assert!(!barrier.is_current(old));
    drop(second);
    assert!(!barrier.is_current(old));
    let (current, value) = barrier.read_settled_tagged(|| Ok(7)).unwrap();
    assert_eq!(value, 7);
    assert_ne!(current, old);
    assert!(barrier.is_current(current));
    assert!(barrier.clone().is_current(current));
}

#[test]
fn settled_hydration_retries_both_success_and_error_crossed_by_a_save() {
    for fail_first_read in [false, true] {
        let (_dir, backend, prefs) = prefs(configured_raw());
        let original = prefs.read_settings().unwrap();
        let mut next = original.snapshot.clone();
        next.theme = AppThemeMode::Dark;
        let mut pending = Some(SettingsSubmission::from_host(original, next));
        let (old, ()) = prefs.settings_barrier.read_settled_tagged(|| Ok(())).unwrap();
        if fail_first_read { backend.fail_snapshot_once(); }
        let mut reads = 0;
        let (tag, loaded) = prefs.settings_barrier.read_settled_tagged(|| {
            reads += 1;
            let sampled = prefs.read_committed_settings();
            // Deterministic crossing: no sleeps, scheduler assumptions, or synthetic epochs.
            if let Some(submission) = pending.take() { save(&prefs, &submission).unwrap(); }
            sampled
        }).unwrap();
        assert_eq!(reads, 2);
        assert_eq!(loaded.snapshot.theme, AppThemeMode::Dark);
        assert!(!prefs.settings_barrier.is_current(old));
        assert!(prefs.settings_barrier.is_current(tag));
    }
}

#[test]
fn foreign_permit_cannot_write_or_hold_the_wrong_barrier() {
    let (_dir, backend, prefs) = prefs(configured_raw());
    let baseline = prefs.read_settings().unwrap();
    let submission = SettingsSubmission::from_host(baseline.clone(), baseline.snapshot);
    let other = SettingsCommitBarrier::default();
    let error = prefs.save_settings(other.accept().unwrap(), &submission, || Ok(true),
        |_| panic!("foreign permit must not publish"), &mut TestRuntime::default(),
        &ServiceLifetimes::default()).unwrap_err();
    assert_eq!(error.primary.kind(), std::io::ErrorKind::InvalidData);
    assert!(backend.commits().is_empty());
    assert!(backend.applies().is_empty());
    let (tag, ()) = other.read_settled_tagged(|| Ok(())).unwrap();
    assert!(other.is_current(tag));
    prefs.read_settings().unwrap();
}

#[test]
fn committed_reload_leases_are_counted_beyond_save_barrier_settlement() {
    let mut raw = configured_raw();
    raw.insert(PrefKey::AUDIO_MEMORY_ENABLED, PrefValue::Boolean(true));
    raw.insert(PrefKey::CAPTURE_BUFFER_SLOT, PrefValue::Int(BufferSlot::OneShot.code()));
    let (_dir, _backend, prefs) = prefs(raw);
    let lifetimes = ServiceLifetimes::default();
    let mut runtime = TestRuntime::default();
    let unrelated = lifetimes.acquire(ServiceOwner::QuickTile).unwrap();
    for theme in [AppThemeMode::Dark, AppThemeMode::Light] {
        let baseline = prefs.read_settings().unwrap();
        let mut next = baseline.snapshot.clone();
        next.theme = theme;
        let commit = prefs.save_settings(prefs.settings_barrier.accept().unwrap(),
            &SettingsSubmission::from_host(baseline, next), || Ok(true), |_| {},
            &mut runtime, &lifetimes).unwrap();
        assert!(commit.runtime_failure.is_none());
        let (tag, loaded) = prefs.settings_barrier.read_settled_tagged(|| prefs.read_committed_settings()).unwrap();
        assert!(prefs.settings_barrier.is_current(tag));
        assert_eq!(loaded.snapshot.theme, theme);
    }
    assert_eq!(runtime.leases.len(), 2);
    drop(unrelated);
    drop(runtime.leases.remove(0));
    assert!(lifetimes.has_owner(ServiceOwner::SettingsApply));
    assert!(!lifetimes.can_stop());
    runtime.leases.clear();
    assert!(lifetimes.can_stop());
}

#[test]
fn failed_save_restores_only_submitted_keys_with_exact_raw_types() {
    use PrefKey::*;
    for failure in [WriteResult::False, WriteResult::Error] {
        let raw = [
            (THEME_MODE, PrefValue::String("system".into())),
            (OUTPUT_FORMAT, PrefValue::String("wav".into())),
            (OUTPUT_CODEC, PrefValue::Float(f32::from_bits(0x7fc0_1234))),
            (FLAC_COMPRESSION_LEVEL, PrefValue::Long(8)),
            (EXPORT_DIRECTORY_URI, PrefValue::Utf16String(vec![0xdc00])),
            (SILENCE_GATE, PrefValue::Utf16String(vec![0xd800])),
            (SILENCE_CALIBRATION_HISTOGRAM, PrefValue::String("broken".into())),
            (QUICK_SAVE_ENABLED, PrefValue::Null),
            (AUTO_START_AFTER_RESTART, PrefValue::Boolean(false)),
            (QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(true)),
            (QUICK_TILE_ONE_SHOT_DURATION_MILLIS, PrefValue::Long(3)),
        ].into();
        let (_dir, backend, prefs) = prefs(raw);
        let epoch = prefs.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        let baseline = prefs.read_settings().unwrap();
        let before = backend.raw();
        let prior_commits = backend.commits().len();
        let mut next = baseline.snapshot.clone();
        next.theme = AppThemeMode::Dark;
        next.auto_start = true;
        let submission = SettingsSubmission::from_host(baseline, next);
        backend.commit_plan([failure, WriteResult::Ok]);
        let observed = Cell::new(None);
        let mut runtime = TestRuntime::default();
        let error = prefs.save_settings(prefs.settings_barrier.accept().unwrap(), &submission, || {
            observed.set(prefs.tile_full.observe(epoch, false));
            prefs.cache_tile_durations(RecordingTileSnapshot {
                duration_counters_known: true, one_shot_seconds: 12.5, looping_seconds: 25.0,
                ..Default::default()
            })?;
            Ok(true)
        }, |_| panic!("failed save must not publish"), &mut runtime,
            &ServiceLifetimes::default()).unwrap_err();
        assert!(error.rollback_errors.is_empty());
        assert_eq!((runtime.bound_calls, runtime.start_calls, runtime.refreshes), (0, 0, 0));
        let commits = backend.commits();
        assert_eq!(commits.len(), prior_commits + 2);
        let attempted = &commits[prior_commits];
        let restored = &commits[prior_commits + 1];
        assert_eq!(attempted.keys().collect::<Vec<_>>(), restored.keys().collect::<Vec<_>>());
        for key in [SILENCE_GATE, QUICK_TILE_ONE_SHOT_FULL, QUICK_TILE_ONE_SHOT_DURATION_MILLIS,
            QUICK_TILE_LOOPING_DURATION_MILLIS] {
            assert!(!attempted.contains_key(&key), "not owned by this save: {key:?}");
        }
        let mut expected = before;
        expected.insert(QUICK_SAVE_ENABLED, PrefValue::StringSet(Default::default()));
        expected.insert(QUICK_TILE_ONE_SHOT_DURATION_MILLIS, PrefValue::Long(12_500));
        expected.insert(QUICK_TILE_LOOPING_DURATION_MILLIS, PrefValue::Long(25_000));
        assert_eq!(backend.raw(), expected);
        assert!(backend.applies().iter().all(|change| !change.contains_key(&QUICK_TILE_ONE_SHOT_FULL)));
        assert!(prefs.persist_tile_full_observation(observed.get().unwrap()).unwrap());
        assert!(!prefs.read_stopped_tile_snapshot().unwrap().one_shot_full);
        prefs.read_settings().unwrap(); // Failed ownership released its accepted-save permit.
    }
}

#[test]
fn failed_resize_reconciles_an_unchanged_deferred_full_generation() {
    use PrefKey::QUICK_TILE_ONE_SHOT_FULL;
    for full in [false, true] {
        let (_dir, backend, prefs) = prefs([(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(!full))].into());
        let epoch = prefs.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        let baseline = prefs.read_settings().unwrap();
        let before = backend.raw();
        let generation = prefs.tile_full.observe(epoch, full).unwrap();
        // Deliberately do not run the persistence worker before the Settings attempt.
        let mut next = baseline.snapshot.clone();
        next.retention.one_shot_bytes += 2;
        backend.commit_plan([WriteResult::False, WriteResult::Ok]);
        let error = save(&prefs, &SettingsSubmission::from_host(baseline, next)).unwrap_err();
        assert!(error.rollback_errors.is_empty());
        assert_eq!(prefs.tile_full.latest(), (generation, full));
        assert_eq!(prefs.tile_full.configuration_epoch(), epoch);
        let mut expected = before;
        expected.insert(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(full));
        assert_eq!(backend.raw(), expected);
        let correction: PreferenceChanges = [(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(full)))].into();
        assert_eq!(backend.applies(), vec![correction]);
        assert_eq!(prefs.read_stopped_tile_snapshot().unwrap().one_shot_full, full);
        assert!(prefs.persist_tile_full_observation(generation).unwrap());
        assert_eq!(backend.applies().len(), 1);
    }
}

#[test]
fn rejected_preference_attempt_does_not_correct_a_deferred_full_observation() {
    use PrefKey::QUICK_TILE_ONE_SHOT_FULL;
    let (_dir, backend, prefs) = prefs([(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(false))].into());
    let epoch = prefs.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let baseline = prefs.read_settings().unwrap();
    let before = backend.raw();
    let prior_commits = backend.commits().len();
    let generation = prefs.tile_full.observe(epoch, true).unwrap();
    let mut next = baseline.snapshot.clone();
    next.retention.one_shot_bytes += 2;
    next.auto_start = true;
    let error = prefs.save_settings(prefs.settings_barrier.accept().unwrap(),
        &SettingsSubmission::from_host(baseline, next), || Ok(false),
        |_| panic!("permission rejection must not publish"), &mut TestRuntime::default(),
        &ServiceLifetimes::default()).unwrap_err();
    assert_eq!(error.primary.kind(), std::io::ErrorKind::InvalidData);
    assert!(error.rollback_errors.is_empty());
    assert_eq!(backend.commits().len(), prior_commits);
    assert!(backend.applies().is_empty());
    assert_eq!(backend.raw(), before);
    assert_eq!(prefs.tile_full.latest(), (generation, true));
    assert_eq!(prefs.tile_full.configuration_epoch(), epoch);
    prefs.read_settings().unwrap();
}

#[test]
fn failed_full_correction_keeps_the_commit_error_and_recovers_authoritatively() {
    use PrefKey::QUICK_TILE_ONE_SHOT_FULL;
    let (_dir, backend, prefs) = prefs([(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(true))].into());
    let epoch = prefs.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let baseline = prefs.read_settings().unwrap();
    let generation = prefs.tile_full.observe(epoch, false).unwrap();
    let mut next = baseline.snapshot.clone();
    next.retention.one_shot_bytes += 2;
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    backend.apply_plan([WriteResult::Error]);
    let error = save(&prefs, &SettingsSubmission::from_host(baseline, next)).unwrap_err();
    assert_eq!(error.primary.to_string(), "SharedPreferences commit returned false");
    assert_eq!(error.rollback_errors.len(), 1);
    let correction = PreferenceChanges::from([(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(false)))]);
    assert_eq!(backend.raw().get(&QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(false)));
    assert_eq!(backend.applies(), vec![correction.clone()]);
    assert!(prefs.read_stopped_tile_snapshot().unwrap().one_shot_full);
    assert!(prefs.persist_tile_full_observation(generation).unwrap());
    assert_eq!(backend.applies(), vec![correction.clone(), correction]);
    assert!(!prefs.read_stopped_tile_snapshot().unwrap().one_shot_full);
    assert_eq!(backend.raw().get(&QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(false)));
}

mod support;
use support::*;
use reverb_core::{ownership::{ServiceLifetimes, ServiceOwner}, preferences::*};
use reverb_core::preferences::PrefKey::*;
use std::{collections::BTreeSet, sync::Arc};

fn selection(prefs: &RecorderPreferences<MemoryBackend>) -> OnboardingSelection {
    let loaded = prefs.read_onboarding().unwrap();
    OnboardingSelection { one_shot_enabled: true, looping_enabled: false,
        original_audio: loaded.audio.clone(), audio: loaded.audio }
}

fn finish(prefs: &RecorderPreferences<MemoryBackend>, selected: &OnboardingSelection,
    runtime: &mut TestRuntime) -> PreferenceResult<Option<std::io::Error>> {
    prefs.finish_onboarding(prefs.onboarding_finish.accept().unwrap(), selected,
        runtime, &ServiceLifetimes::default())
}

fn histogram(input: AudioInput) -> String {
    SilenceHistogram { input, measured_rate: input.rate, peaks: [-65.0; SILENCE_GRAPH_BINS] }.encode().unwrap()
}

#[test]
fn accepted_permit_outlives_its_observer_and_excludes_duplicate_finish() {
    let (_dir, backend, prefs) = prefs(PreferenceMap::new());
    let observer = prefs.onboarding_finish.clone();
    assert_eq!(observer.state(), OnboardingFinishState::Idle);
    let permit = observer.accept().unwrap();
    drop(observer);
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Running);
    assert!(prefs.onboarding_finish.accept().is_none());
    // Android may expose an in-memory map before its commit reaches disk.
    backend.set_raw(ONBOARDING_SHOWN, Some(PrefValue::Boolean(true)));
    assert!(prefs.onboarding_pending().unwrap());
    drop(permit);
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
    assert!(!prefs.onboarding_pending().unwrap());
    backend.set_raw(ONBOARDING_SHOWN, None);
    let selected = selection(&prefs);
    let observer = prefs.onboarding_finish.clone();
    let accepted = observer.accept().unwrap();
    drop(observer);
    let mut runtime = TestRuntime::default();
    assert!(prefs.finish_onboarding(accepted, &selected, &mut runtime,
        &ServiceLifetimes::default()).unwrap().is_none());
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Succeeded);
    assert!(!prefs.onboarding_pending().unwrap());
    assert!(prefs.onboarding_finish.accept().is_none());
}

#[test]
fn simultaneous_finish_admission_has_exactly_one_owner() {
    let coordinator = OnboardingFinishCoordinator::default();
    let start = std::sync::Barrier::new(3);
    let claimed = std::sync::Barrier::new(3);
    let (first, second) = std::thread::scope(|scope| {
        let claim = || {
            start.wait();
            let permit = coordinator.accept();
            claimed.wait();
            permit
        };
        let first = scope.spawn(claim);
        let second = scope.spawn(claim);
        start.wait();
        claimed.wait();
        (first.join().unwrap(), second.join().unwrap())
    });
    assert_ne!(first.is_some(), second.is_some());
    assert_eq!(coordinator.state(), OnboardingFinishState::Running);
    drop((first, second));
    assert_eq!(coordinator.state(), OnboardingFinishState::Idle);
    assert!(coordinator.accept().is_some());
}

#[test]
fn a_foreign_permit_cannot_write_or_release_another_finish_owner() {
    let (_dir, backend, prefs) = prefs(PreferenceMap::new());
    let selected = selection(&prefs);
    let owned = prefs.onboarding_finish.accept().unwrap();
    let foreign = OnboardingFinishCoordinator::default();
    let mut runtime = TestRuntime::default();
    let error = prefs.finish_onboarding(foreign.accept().unwrap(), &selected,
        &mut runtime, &ServiceLifetimes::default()).unwrap_err();
    assert!(error.primary.to_string().contains("different preference owner"));
    assert_eq!(foreign.state(), OnboardingFinishState::Idle);
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Running);
    assert!(backend.commits().is_empty());
    assert_eq!((runtime.bound_calls, runtime.start_calls), (0, 0));
    drop(owned);
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
}

#[test]
fn stopped_finish_requires_a_counted_reload_but_reload_rejection_cannot_undo_commit() {
    for (bound, start) in [(false, true), (true, false), (false, false)] {
        let (_dir, backend, prefs) = prefs(PreferenceMap::new());
        let prefs = Arc::new(prefs);
        let selected = selection(&prefs);
        assert!(!prefs.capture_intent().unwrap().1.enabled);
        let lifetimes = ServiceLifetimes::default();
        let mut runtime = TestRuntime::default();
        runtime.bound = bound;
        runtime.start = start;
        let process = prefs.clone();
        let observed = backend.clone();
        let lifetime = lifetimes.clone();
        runtime.on_start = Some(Box::new(move || {
            assert_eq!(observed.raw().get(&ONBOARDING_SHOWN), Some(&PrefValue::Boolean(true)));
            assert_eq!(process.onboarding_finish.state(), OnboardingFinishState::Running);
            let snapshots = observed.snapshots();
            assert!(process.onboarding_pending().unwrap());
            assert_eq!(observed.snapshots(), snapshots);
            assert!(lifetime.has_owner(ServiceOwner::SettingsApply));
        }));
        let runtime_error = prefs.finish_onboarding(prefs.onboarding_finish.accept().unwrap(),
            &selected, &mut runtime, &lifetimes).unwrap();
        assert_eq!(runtime_error.is_some(), !bound && !start);
        assert_eq!(runtime.bound_calls, 1);
        assert_eq!(runtime.start_calls, usize::from(!bound));
        assert_eq!(runtime.refreshes, usize::from(!bound && !start));
        assert_eq!(lifetimes.has_owner(ServiceOwner::SettingsApply), bound || start);
        assert!(!lifetimes.has_owner(ServiceOwner::Capture));
        assert!(!prefs.capture_intent().unwrap().1.enabled);
        assert_eq!(backend.raw().get(&ONBOARDING_SHOWN), Some(&PrefValue::Boolean(true)));
        assert_eq!(backend.commits().len(), 1);
        assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Succeeded);
        assert!(!prefs.onboarding_pending().unwrap());
        assert!(prefs.onboarding_finish.accept().is_none());
        drop(runtime);
        assert!(lifetimes.can_stop());
    }
}

#[test]
fn snapshot_failure_leaves_hydration_and_finish_retryable() {
    let (_dir, backend, prefs) = prefs(PreferenceMap::new());
    backend.fail_snapshot_once();
    assert!(prefs.read_onboarding().is_err());
    assert!(backend.raw().is_empty());
    let selected = selection(&prefs);
    backend.fail_snapshot_once();
    let mut runtime = TestRuntime::default();
    assert!(finish(&prefs, &selected, &mut runtime).is_err());
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
    assert!(prefs.onboarding_pending().unwrap());
    assert!(backend.commits().is_empty());
    assert!(finish(&prefs, &selected, &mut runtime).unwrap().is_none());
    assert!(!prefs.onboarding_pending().unwrap());
}

#[test]
fn failed_finish_restores_exact_raw_types_and_absence() {
    let raw: PreferenceMap = [
        (OUTPUT_FORMAT, PrefValue::StringSet(BTreeSet::from(["bad-format".into()]))),
        (FLAC_COMPRESSION_LEVEL, PrefValue::Long(7)),
        (SILENCE_GATE, PrefValue::Utf16String(vec![0xd800])),
        (SILENCE_CALIBRATION_HISTOGRAM, PrefValue::Utf16String(vec![0xdc00, 0])),
        (RETENTION_MODE, PrefValue::Float(f32::from_bits(0x7fc0_0123))),
        (ONE_SHOT_RETENTION_SECONDS, PrefValue::String("17".into())),
        (ONE_SHOT_AUDIO_MEMORY_SIZE, PrefValue::Long(-9)),
        (AUDIO_MEMORY_SIZE, PrefValue::Utf16StringSet(BTreeSet::from([vec![0xd801]]))),
        (RETENTION_CONFIG_DIGEST, PrefValue::Boolean(false)),
        (QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(true)),
        (THEME_MODE, PrefValue::Int(AppThemeMode::Dark.code())),
    ].into();
    for (outcome, primary) in [(WriteResult::False, "SharedPreferences commit returned false"),
        (WriteResult::Error, "injected preference write error")] {
        let (_dir, backend, prefs) = prefs(raw.clone());
        let selected = selection(&prefs);
        backend.commit_plan([outcome, WriteResult::Ok]);
        let mut runtime = TestRuntime::default();
        let error = finish(&prefs, &selected, &mut runtime).unwrap_err();
        assert_eq!(error.primary.to_string(), primary);
        assert!(error.rollback_errors.is_empty());
        assert_eq!((runtime.bound_calls, runtime.start_calls), (0, 0));
        assert_eq!(backend.raw(), raw);
        let commits = backend.commits();
        assert_eq!(commits.len(), 2);
        assert_eq!(commits[0].get(&ONBOARDING_SHOWN), Some(&Some(PrefValue::Boolean(true))));
        assert_eq!(commits[1].get(&ONBOARDING_SHOWN), Some(&None));
        assert_eq!(commits[1].get(&RETENTION_SECONDS), Some(&None));
        assert!(!commits[1].contains_key(&QUICK_TILE_ONE_SHOT_FULL));
        assert!(!commits[1].contains_key(&THEME_MODE));
        assert_eq!(prefs.operational_retention().unwrap().unwrap().configuration, RetentionConfiguration::default());
        assert!(prefs.onboarding_pending().unwrap());
        assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
    }
}

#[test]
fn commit_and_rollback_errors_retain_the_primary_failure_and_pending_state() {
    for (first, second, primary, secondary) in [
        (WriteResult::Error, WriteResult::False, "injected preference write error", "SharedPreferences commit returned false"),
        (WriteResult::False, WriteResult::Error, "SharedPreferences commit returned false", "injected preference write error"),
    ] {
        let (_dir, backend, prefs) = prefs(PreferenceMap::new());
        let selected = selection(&prefs);
        backend.commit_plan([first, second]);
        let error = finish(&prefs, &selected, &mut TestRuntime::default()).unwrap_err();
        assert_eq!(error.primary.to_string(), primary);
        assert_eq!(error.rollback_errors.len(), 1);
        assert_eq!(error.rollback_errors[0].to_string(), secondary);
        assert_eq!(backend.commits().len(), 2);
        assert!(backend.raw().is_empty());
        assert!(prefs.onboarding_pending().unwrap());
        assert!(prefs.operational_retention().unwrap().is_none());
        assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
    }
}

#[test]
fn rollback_preserves_present_unrepresentable_values_as_fail_closed_surrogates() {
    let (_dir, backend, prefs) = prefs([
        (ONBOARDING_SHOWN, PrefValue::Null), (SILENCE_GATE, PrefValue::Unsupported),
        (RETENTION_CONFIG_DIGEST, PrefValue::Null),
    ].into());
    let selected = selection(&prefs);
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    let error = finish(&prefs, &selected, &mut TestRuntime::default()).unwrap_err();
    assert!(error.rollback_errors.is_empty());
    let restored = backend.raw();
    for key in [ONBOARDING_SHOWN, SILENCE_GATE, RETENTION_CONFIG_DIGEST] {
        assert_eq!(restored.get(&key), Some(&PrefValue::StringSet(BTreeSet::new())));
    }
    assert_eq!(restored.len(), 3);
    assert!(prefs.onboarding_pending().unwrap());
    assert!(!prefs.read_onboarding().unwrap().silence_valid);
}

#[test]
fn rollback_failure_hides_unproven_audio_and_does_not_reauthorize_its_measurement() {
    let input = RecorderConfiguration::decode(&PreferenceMap::new()).input;
    let measured = histogram(input);
    let (_dir, backend, prefs) = prefs([
        (SILENCE_GATE, PrefValue::String(SilenceGateConfig::default().encode().unwrap())),
        (SILENCE_CALIBRATION_HISTOGRAM, PrefValue::String(measured.clone())),
    ].into());
    let mut selected = selection(&prefs);
    selected.audio.skip_silence = true;
    let curve = selected.audio.silence.as_mut().unwrap();
    curve.enabled = true;
    curve.points[1].db = -60;
    backend.commit_plan([WriteResult::False, WriteResult::False]);
    let error = finish(&prefs, &selected, &mut TestRuntime::default()).unwrap_err();
    assert!(error.primary.to_string().contains("commit returned false"));
    assert_eq!(error.rollback_errors.len(), 1);
    assert!(prefs.onboarding_pending().unwrap());
    assert!(prefs.operational_retention().unwrap().is_none());
    let loaded = prefs.read_onboarding().unwrap();
    assert!(!loaded.silence_valid);
    assert!(!loaded.audio.skip_silence);
    assert_eq!(loaded.audio.silence, Some(SilenceGateConfig::default()));
    assert_eq!(loaded.audio.silence_histogram, None);
    // Even a valid raw histogram cannot validate this unchanged, now-unproven selection.
    let error = finish(&prefs, &selected, &mut TestRuntime::default()).unwrap_err();
    assert!(error.primary.to_string().contains("calibration input changed"));
    assert_eq!(backend.commits().len(), 2);
    let retry = selection(&prefs);
    assert!(finish(&prefs, &retry, &mut TestRuntime::default()).unwrap().is_none());
    let commits = backend.commits();
    assert_eq!(commits.len(), 3);
    assert!(!commits[2].contains_key(&SILENCE_CALIBRATION_HISTOGRAM));
    assert_eq!(backend.raw().get(&SILENCE_CALIBRATION_HISTOGRAM), Some(&PrefValue::String(measured)));
    let loaded = prefs.read_onboarding().unwrap();
    assert!(loaded.silence_valid);
    assert!(!loaded.audio.skip_silence);
    assert_eq!(loaded.audio.silence_histogram, None);
}

#[test]
fn changed_curve_cannot_borrow_a_concurrent_inputs_histogram() {
    let input = RecorderConfiguration::decode(&PreferenceMap::new()).input;
    let gate = SilenceGateConfig { enabled: true, ..SilenceGateConfig::default() };
    let (_dir, backend, prefs) = prefs([
        (SILENCE_GATE, PrefValue::String(gate.encode().unwrap())),
        (SILENCE_CALIBRATION_HISTOGRAM, PrefValue::String(histogram(input))),
    ].into());
    let mut selected = selection(&prefs);
    selected.audio.silence.as_mut().unwrap().points[1].db = -60;
    let replacement = AudioInput { rate: 48_000, ..input };
    let replacement_histogram = histogram(replacement);
    // Interleave a normal Settings commit after onboarding hydration, before Finish.
    let previous = prefs.read_settings().unwrap();
    let mut next = previous.snapshot.clone();
    next.sample_rate = replacement.rate;
    next.silence_histogram = Some(replacement_histogram.clone());
    let submission = SettingsSubmission::from_host(previous, next);
    prefs.save_settings(prefs.settings_barrier.accept().unwrap(), &submission, || Ok(true), |_| {},
        &mut TestRuntime::default(), &ServiceLifetimes::default()).unwrap();
    let before = backend.raw();
    let error = finish(&prefs, &selected, &mut TestRuntime::default()).unwrap_err();
    assert!(error.primary.to_string().contains("calibration input changed"));
    assert_eq!(backend.raw(), before);
    assert_eq!(backend.commits().len(), 1);
    assert_eq!(prefs.onboarding_finish.state(), OnboardingFinishState::Idle);
    // Only an explicitly selected matching measurement can authorize the changed curve.
    selected.audio.silence_histogram = Some(replacement_histogram.clone());
    assert!(finish(&prefs, &selected, &mut TestRuntime::default()).unwrap().is_none());
    assert_eq!(backend.commits().len(), 2);
    let loaded = prefs.read_onboarding().unwrap();
    assert_eq!(loaded.input, replacement);
    assert_eq!(loaded.audio.silence, selected.audio.silence);
    assert_eq!(loaded.audio.silence_histogram, Some(replacement_histogram));
}

#[test]
fn unchanged_proven_histogram_preserves_raw_unicode_without_granting_calibration() {
    for payload in [PrefValue::String("not-a-histogram".into()), PrefValue::Utf16String(vec![0xd800, 0, 0xdc00])] {
        let (_dir, backend, prefs) = prefs([(SILENCE_CALIBRATION_HISTOGRAM, payload.clone())].into());
        let selected = selection(&prefs);
        assert!(finish(&prefs, &selected, &mut TestRuntime::default()).unwrap().is_none());
        assert_eq!(backend.raw().get(&SILENCE_CALIBRATION_HISTOGRAM), Some(&payload));
        assert!(!prefs.read_onboarding().unwrap().audio.skip_silence);
    }
}

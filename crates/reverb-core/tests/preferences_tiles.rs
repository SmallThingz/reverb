mod support;
use support::*;
use reverb_core::{ownership::ServiceLifetimes, preferences::*};
use PrefKey::*;

type Prefs = RecorderPreferences<MemoryBackend>;
const A: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
const B: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
const C: &str = "cccccccccccccccccccccccccccccccc";

fn retention_raw(value: RetentionConfiguration) -> PreferenceMap {
    [
        (RETENTION_MODE, PrefValue::Int(value.mode.code())),
        (ONE_SHOT_RETENTION_SECONDS, PrefValue::Long(value.one_shot_seconds)),
        (RETENTION_SECONDS, PrefValue::Long(value.looping_seconds)),
        (ONE_SHOT_AUDIO_MEMORY_SIZE, PrefValue::Long(value.one_shot_bytes)),
        (AUDIO_MEMORY_SIZE, PrefValue::Long(value.looping_bytes)),
        (RETENTION_CONFIG_DIGEST, PrefValue::String(value.digest().unwrap())),
        (SILENCE_GATE, PrefValue::String(SilenceGateConfig::default().encode().unwrap())),
    ].into()
}

fn save_from(p: &Prefs, previous: SettingsBaseline, next: SettingsSnapshot) -> PreferenceResult<SettingsCommit> {
    p.save_settings(p.settings_barrier.accept().unwrap(),
        &SettingsSubmission::from_host(previous, next), || Ok(true), |_| (),
        &mut TestRuntime::default(), &ServiceLifetimes::default())
}

fn save(p: &Prefs, edit: impl FnOnce(&mut SettingsSnapshot)) -> PreferenceResult<SettingsCommit> {
    let previous = p.read_settings().unwrap();
    let mut next = previous.snapshot.clone();
    edit(&mut next);
    save_from(p, previous, next)
}

fn create(p: &Prefs, revision: &str) -> QuickSaveTileOption {
    p.create_quick_save_tile(revision.into(), BufferSlot::Looping, 2, QuickSaveUnit::Minutes).unwrap()
}

fn bind(p: &Prefs, slot: usize) -> QuickSaveObservationSession {
    let mut session = p.tile_lifetimes.begin_observation(slot).unwrap();
    p.bind_quick_save_observation(&mut session).unwrap();
    session
}

fn observe(p: &Prefs, session: &QuickSaveObservationSession, state: QuickSaveAdded) {
    p.tile_lifetimes.observation_queued(session);
    assert!(p.record_quick_save_observation(session, state).unwrap());
}

fn added_state(p: &Prefs, slot: usize) -> QuickSaveAdded {
    p.read_quick_save_tiles().unwrap().history.observations[&slot].state
}

#[test]
fn committed_geometry_revokes_old_full_observations_and_queued_writes() {
    let (_dir, backend, p) = prefs(retention_raw(RetentionConfiguration::default()));
    for change in 0..8 {
        let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        let queued = p.tile_full.observe(epoch, true).unwrap();
        save(&p, |next| match change {
            0 => next.retention.one_shot_bytes *= 2,
            1 => next.retention.one_shot_bytes /= 2,
            2 => next.retention.one_shot_bytes = 0,
            3 => next.retention.one_shot_bytes = 1024,
            4 => next.sample_rate = 48_000,
            5 => next.channel = Some(ChannelMode::Stereo),
            6 => next.sample_format = PcmSampleFormat::Float,
            _ => next.retention.mode = RetentionMode::Time,
        }).unwrap();
        assert_eq!(p.tile_full.observe(epoch, true), None, "geometry change {change}");
        let writes = backend.applies();
        assert!(!p.persist_tile_full_observation(queued).unwrap());
        assert_eq!(backend.applies(), writes);
        let adopted = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        assert!(adopted > epoch);
        let current = p.tile_full.observe(adopted, false).unwrap();
        assert!(current > queued);
        assert!(p.persist_tile_full_observation(current).unwrap());
        assert!(!p.read_stopped_tile_snapshot().unwrap().one_shot_full);
    }
}

#[test]
fn stale_settings_baseline_cannot_hide_real_capacity_growth() {
    let retention = RetentionConfiguration { mode: RetentionMode::Time,
        one_shot_seconds: 60, looping_seconds: 60, ..RetentionConfiguration::default() };
    let (_dir, _backend, p) = prefs(retention_raw(retention));
    let stale = p.read_settings().unwrap();
    save(&p, |next| next.retention.one_shot_seconds = 30).unwrap();
    let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let queued = p.tile_full.observe(epoch, true).unwrap();
    // The stale editor is unchanged, but its commit grows the actual 30-second limit.
    save_from(&p, stale.clone(), stale.snapshot).unwrap();
    assert_eq!(p.tile_full.observe(epoch, true), None);
    assert!(!p.persist_tile_full_observation(queued).unwrap());
    assert!(!p.read_stopped_tile_snapshot().unwrap().one_shot_full);
}

#[test]
fn onboarding_disable_also_revokes_old_full_configuration() {
    let (_dir, _backend, p) = prefs(retention_raw(RetentionConfiguration::default()));
    let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let queued = p.tile_full.observe(epoch, true).unwrap();
    let current = p.read_onboarding().unwrap();
    let selection = OnboardingSelection { one_shot_enabled: false, looping_enabled: true,
        original_audio: current.audio.clone(), audio: current.audio };
    assert!(p.finish_onboarding(p.onboarding_finish.accept().unwrap(), &selection,
        &mut TestRuntime::default(), &ServiceLifetimes::default()).unwrap().is_none());
    assert_eq!(p.tile_full.observe(epoch, true), None);
    assert!(!p.persist_tile_full_observation(queued).unwrap());
    let stopped = p.read_stopped_tile_snapshot().unwrap();
    assert!(!stopped.one_shot_enabled);
    assert!(stopped.looping_enabled);
    assert!(!stopped.listening);
}

#[test]
fn full_worker_read_or_apply_failure_stays_closed_until_successful_retry() {
    for fail_read in [true, false] {
        let mut raw = retention_raw(RetentionConfiguration::default());
        raw.insert(QUICK_TILE_ONE_SHOT_FULL, PrefValue::String("false".into()));
        let (_dir, backend, p) = prefs(raw);
        let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
        let generation = p.tile_full.observe(epoch, false).unwrap();
        if fail_read { backend.fail_snapshot_once(); }
        else { backend.apply_plan([WriteResult::Error]); }
        assert!(p.persist_tile_full_observation(generation).is_err());
        // Even a locally false value cannot erase the failed worker's uncertainty.
        backend.set_raw(QUICK_TILE_ONE_SHOT_FULL, Some(PrefValue::Boolean(false)));
        assert!(p.read_stopped_tile_snapshot().unwrap().one_shot_full);
        let writes = backend.applies();
        assert!(p.persist_tile_full_observation(generation).unwrap());
        assert_ne!(backend.applies(), writes);
        assert!(!p.read_stopped_tile_snapshot().unwrap().one_shot_full);
        assert_eq!(backend.raw().get(&QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(false)));
    }
}

#[test]
fn equal_full_observations_advance_authority_but_do_not_repeat_valid_cache_writes() {
    let (_dir, backend, p) = prefs([(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Int(0))].into());
    let epoch = p.tile_full.configuration_epoch();
    let first = p.tile_full.observe(epoch, false).unwrap();
    assert!(p.persist_tile_full_observation(first).unwrap());
    assert_eq!(backend.raw().get(&QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(false)));
    let writes = backend.applies();
    let second = p.tile_full.observe(epoch, false).unwrap();
    assert!(second > first);
    assert!(!p.persist_tile_full_observation(first).unwrap());
    assert!(p.persist_tile_full_observation(second).unwrap());
    assert_eq!(backend.applies(), writes);
}

#[test]
fn failed_resize_restores_latest_full_even_when_observation_predates_commit() {
    let mut raw = retention_raw(RetentionConfiguration::default());
    raw.insert(QUICK_TILE_ONE_SHOT_FULL, PrefValue::Boolean(false));
    let (_dir, backend, p) = prefs(raw);
    let epoch = p.prepare_capture_preferences(false).unwrap().tile_full_configuration_epoch;
    let generation = p.tile_full.observe(epoch, true).unwrap();
    // Its IO publication is delayed until after the failed Settings transaction.
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    let failure = save(&p, |next| next.retention.one_shot_bytes *= 2).unwrap_err();
    assert!(failure.rollback_errors.is_empty());
    assert_eq!(p.tile_full.configuration_epoch(), epoch);
    assert_eq!(backend.raw().get(&QUICK_TILE_ONE_SHOT_FULL), Some(&PrefValue::Boolean(true)));
    assert!(p.persist_tile_full_observation(generation).unwrap());
}

#[test]
fn stopped_preferred_slot_is_independent_of_malformed_listening_intent() {
    for (stored, expected) in [(PrefValue::Int(0), BufferSlot::OneShot),
        (PrefValue::String("LOOPING".into()), BufferSlot::Looping)] {
        let mut raw = retention_raw(RetentionConfiguration::default());
        raw.extend([(CAPTURE_BUFFER_SLOT, stored), (AUDIO_MEMORY_ENABLED, PrefValue::Int(1)),
            (QUICK_TILE_ONE_SHOT_DURATION_MILLIS, PrefValue::Long(1250)),
            (QUICK_TILE_LOOPING_DURATION_MILLIS, PrefValue::Long(-1))]);
        let (_dir, backend, p) = prefs(raw);
        let before = backend.raw();
        let commits = backend.commits();
        let applies = backend.applies();
        assert!(p.capture_intent().is_err());
        let stopped = p.read_stopped_tile_snapshot().unwrap();
        assert_eq!(stopped.active, Some(expected));
        assert!(!stopped.listening);
        assert!(!stopped.capture_pending);
        assert_eq!(stopped.command_generation, None);
        assert!(stopped.one_shot_enabled && stopped.looping_enabled);
        assert!(stopped.duration_counters_known);
        assert_eq!((stopped.one_shot_seconds, stopped.looping_seconds), (1.25, 0.0));
        assert_eq!(backend.raw(), before);
        assert_eq!(backend.commits(), commits);
        assert_eq!(backend.applies(), applies);
    }
}

#[test]
fn stopped_reconciliation_borrows_only_known_live_duration_counters() {
    let retention = RetentionConfiguration { one_shot_bytes: 0, ..RetentionConfiguration::default() };
    let mut raw = retention_raw(retention);
    raw.insert(CAPTURE_BUFFER_SLOT, PrefValue::Int(1));
    raw.insert(QUICK_TILE_LOOPING_DURATION_MILLIS, PrefValue::Long(3000));
    let (_dir, _backend, p) = prefs(raw);
    let persisted = p.read_stopped_tile_snapshot().unwrap();
    let live = RecordingTileSnapshot { listening: true, active: Some(BufferSlot::OneShot),
        one_shot_enabled: true, one_shot_full: true, looping_enabled: false,
        one_shot_seconds: 1.5, looping_seconds: 2.5, duration_counters_known: true,
        command_generation: Some(7), capture_pending: true };
    let merged = persisted.stopped(Some(live));
    assert_eq!(merged.active, Some(BufferSlot::Looping));
    assert!(!merged.listening && !merged.capture_pending && !merged.one_shot_enabled);
    assert!(!merged.one_shot_full && merged.looping_enabled);
    assert_eq!(merged.command_generation, None);
    assert_eq!((merged.one_shot_seconds, merged.looping_seconds), (1.5, 2.5));
    assert_eq!(persisted.stopped(Some(RecordingTileSnapshot { duration_counters_known: false, ..live })), persisted);
}

#[test]
fn unknown_duration_placeholder_never_overwrites_retained_cache() {
    let (_dir, backend, p) = prefs([
        (QUICK_TILE_ONE_SHOT_DURATION_MILLIS, PrefValue::Long(1000)),
        (QUICK_TILE_LOOPING_DURATION_MILLIS, PrefValue::Long(2000)),
    ].into());
    let before = backend.raw();
    let applies = backend.applies();
    p.cache_tile_durations(RecordingTileSnapshot::default()).unwrap();
    assert_eq!(backend.raw(), before);
    assert_eq!(backend.applies(), applies);
    p.cache_tile_durations(RecordingTileSnapshot { duration_counters_known: true,
        one_shot_seconds: 1.25, looping_seconds: f32::NAN, ..RecordingTileSnapshot::default() }).unwrap();
    let stopped = p.read_stopped_tile_snapshot().unwrap();
    assert_eq!((stopped.one_shot_seconds, stopped.looping_seconds), (1.25, 0.0));
    assert!(!stopped.listening);
}

#[test]
fn recycled_slot_rejects_old_sessions_and_add_results_before_reading_storage() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let first = create(&p, A);
    let old = bind(&p, first.slot);
    let mut unbound = p.tile_lifetimes.begin_observation(first.slot).unwrap();
    let old_add = p.tile_lifetimes.begin_add_request(first.clone()).unwrap();
    let epoch = p.tile_lifetimes.definition_epoch(first.slot).unwrap();
    p.remove_quick_save_tile(&first).unwrap();
    let replacement = create(&p, B);
    assert_eq!(replacement.slot, first.slot);
    assert!(p.tile_lifetimes.definition_epoch(first.slot).unwrap() > epoch);
    assert_eq!(added_state(&p, replacement.slot), QuickSaveAdded::Unknown);
    let current_add = p.tile_lifetimes.begin_add_request(replacement.clone()).unwrap();
    backend.fail_snapshot_once();
    p.bind_quick_save_observation(&mut unbound).unwrap();
    assert!(!p.record_quick_save_observation(&old, QuickSaveAdded::NotAdded).unwrap());
    assert!(!p.record_quick_save_add_result(&old_add, true).unwrap());
    assert!(p.read_quick_save_tiles().is_err(), "stale callbacks must not consume the read failure");
    p.tile_lifetimes.observation_queued(&old);
    assert!(p.record_quick_save_add_result(&current_add, true).unwrap());
    let current = p.read_quick_save_tiles().unwrap();
    assert!(current.observation_error.is_none());
    assert_eq!(current.history.observations[&replacement.slot].state, QuickSaveAdded::Added);
}

#[test]
fn queued_system_observation_supersedes_add_dialog_result() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let option = create(&p, A);
    let mut session = p.tile_lifetimes.begin_observation(option.slot).unwrap();
    let main_thread_ticket = session.clone();
    p.bind_quick_save_observation(&mut session).unwrap();
    let add = p.tile_lifetimes.begin_add_request(option.clone()).unwrap();
    let commits = backend.commits();
    backend.fail_snapshot_once();
    p.tile_lifetimes.observation_queued(&main_thread_ticket);
    assert!(!p.record_quick_save_add_result(&add, true).unwrap());
    assert!(p.read_quick_save_tiles().is_err(), "memory-only ticket must not read preferences");
    assert!(p.record_quick_save_observation(&session, QuickSaveAdded::NotAdded).unwrap());
    assert_eq!(added_state(&p, option.slot), QuickSaveAdded::NotAdded);
    assert_eq!(backend.commits(), commits);
}

#[test]
fn declined_or_already_added_results_do_not_rewrite_observations() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let option = create(&p, A);
    observe(&p, &bind(&p, option.slot), QuickSaveAdded::Added);
    let request = p.tile_lifetimes.begin_add_request(option.clone()).unwrap();
    let commits = backend.commits();
    assert!(!p.record_quick_save_add_result(&request, false).unwrap());
    assert_eq!(added_state(&p, option.slot), QuickSaveAdded::Added);
    assert!(p.record_quick_save_add_result(&request, true).unwrap());
    assert_eq!(backend.commits(), commits);
}

#[test]
fn failed_definition_edits_with_exact_rollback_preserve_observation_proof() {
    for remove in [true, false] {
        for failure in [WriteResult::False, WriteResult::Error] {
            let (_dir, backend, p) = prefs(PreferenceMap::new());
            let option = create(&p, A);
            let session = bind(&p, option.slot);
            observe(&p, &session, QuickSaveAdded::Added);
            let before = backend.raw();
            let epoch = p.tile_lifetimes.definition_epoch(option.slot);
            backend.commit_plan([failure, WriteResult::Ok]);
            let error = if remove { p.remove_quick_save_tile(&option).unwrap_err() }
                else { p.create_quick_save_tile(B.into(), BufferSlot::OneShot, 1, QuickSaveUnit::Seconds).unwrap_err() };
            assert!(error.rollback_errors.is_empty());
            assert_eq!(backend.raw(), before);
            assert_eq!(p.tile_lifetimes.definition_epoch(option.slot), epoch);
            let config = p.read_quick_save_tiles().unwrap();
            assert_eq!(config.options, vec![option.clone()]);
            assert!(config.observation_error.is_none());
            assert_eq!(config.history.observations[&option.slot].state, QuickSaveAdded::Added);
            observe(&p, &session, QuickSaveAdded::NotAdded);
        }
    }
}

#[test]
fn uncertain_definition_rollback_never_reopens_slot_or_capture_action_defaults() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let option = create(&p, A);
    backend.commit_plan([WriteResult::False, WriteResult::Error]);
    assert!(!p.remove_quick_save_tile(&option).unwrap_err().rollback_errors.is_empty());
    assert!(p.read_quick_save_tiles().is_err());
    assert!(p.load_quick_save_tiles().is_err());
    let commits = backend.commits();
    assert!(p.create_quick_save_tile(B.into(), BufferSlot::OneShot, 1, QuickSaveUnit::Seconds).is_err());
    assert_eq!(backend.commits(), commits);
}

#[test]
fn accepted_observation_failures_stay_unknown_until_durable_repair_and_a_new_fact() {
    for failure in 0..3 {
        let (_dir, backend, p) = prefs(PreferenceMap::new());
        let option = create(&p, A);
        let session = bind(&p, option.slot);
        observe(&p, &session, QuickSaveAdded::Added);
        let before = backend.raw();
        if failure == 0 { backend.fail_snapshot_once(); }
        else { backend.commit_plan([if failure == 1 { WriteResult::False } else { WriteResult::Error }, WriteResult::Ok]); }
        p.tile_lifetimes.observation_queued(&session);
        assert!(p.record_quick_save_observation(&session, QuickSaveAdded::NotAdded).is_err());
        assert_eq!(backend.raw(), before);
        for _ in 0..2 {
            let read = p.read_quick_save_tiles().unwrap();
            assert!(read.observation_error.is_some());
            assert_eq!(read.history.observations[&option.slot].state, QuickSaveAdded::Unknown);
        }
        let repaired = p.load_quick_save_tiles().unwrap();
        assert!(repaired.observation_error.is_none());
        assert_eq!(repaired.history.observations[&option.slot].state, QuickSaveAdded::Unknown);
        assert!(p.read_quick_save_tiles().unwrap().observation_error.is_none());
        observe(&p, &session, QuickSaveAdded::NotAdded);
        assert_eq!(added_state(&p, option.slot), QuickSaveAdded::NotAdded);
    }
}

#[test]
fn failed_bind_and_failed_repair_do_not_restore_old_added_authority() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let option = create(&p, A);
    observe(&p, &bind(&p, option.slot), QuickSaveAdded::Added);
    let mut session = p.tile_lifetimes.begin_observation(option.slot).unwrap();
    backend.fail_snapshot_once();
    assert!(p.bind_quick_save_observation(&mut session).is_err());
    backend.commit_plan([WriteResult::False, WriteResult::Ok]);
    let failed = p.load_quick_save_tiles().unwrap();
    assert!(failed.observation_error.is_some());
    assert_eq!(failed.history.observations[&option.slot].state, QuickSaveAdded::Unknown);
    assert!(p.read_quick_save_tiles().unwrap().observation_error.is_some());
    assert!(p.load_quick_save_tiles().unwrap().observation_error.is_none());
    p.bind_quick_save_observation(&mut session).unwrap();
    observe(&p, &session, QuickSaveAdded::Added);
    assert_eq!(added_state(&p, option.slot), QuickSaveAdded::Added);
}

#[test]
fn current_add_result_read_failure_cannot_leave_prior_not_added_authoritative() {
    let (_dir, backend, p) = prefs(PreferenceMap::new());
    let option = create(&p, A);
    let request = p.tile_lifetimes.begin_add_request(option.clone()).unwrap();
    backend.fail_snapshot_once();
    assert!(p.record_quick_save_add_result(&request, true).is_err());
    let read = p.read_quick_save_tiles().unwrap();
    assert!(read.observation_error.is_some());
    assert_eq!(read.history.observations[&option.slot].state, QuickSaveAdded::Unknown);
    let repaired = p.load_quick_save_tiles().unwrap();
    assert!(repaired.observation_error.is_none());
    assert_eq!(repaired.history.observations[&option.slot].state, QuickSaveAdded::Unknown);
    observe(&p, &bind(&p, option.slot), QuickSaveAdded::Added);
    assert_eq!(added_state(&p, option.slot), QuickSaveAdded::Added);
}

#[test]
fn observation_encoding_failure_is_sticky_but_rejected_definition_is_not() {
    // Both legacy records decode independently. Reconciliation of slot 1 synthesizes
    // lifetime B, which collides with slot 0's retained legacy lifetime B.
    let raw: PreferenceMap = [
        (QUICK_SAVE_TILE_OPTIONS, PrefValue::String(format!("1\n0|{A}|1|2|MINUTES\n1|{B}|0|1|SECONDS"))),
        (QUICK_SAVE_TILE_ADDED_STATES, PrefValue::String(format!("1\n0|{A}|{B}|ADDED\n1|USED"))),
    ].into();
    for add_result in [false, true] {
        let (_dir, backend, p) = prefs(raw.clone());
        let commits = backend.commits();
        assert!(p.create_quick_save_tile(C.into(), BufferSlot::Looping, 1, QuickSaveUnit::Seconds).is_err());
        assert_eq!(added_state(&p, 0), QuickSaveAdded::Added);
        assert!(p.read_quick_save_tiles().unwrap().observation_error.is_none());
        if add_result {
            let option = p.read_quick_save_tiles().unwrap().options[1].clone();
            let request = p.tile_lifetimes.begin_add_request(option).unwrap();
            assert!(p.record_quick_save_add_result(&request, true).is_err());
        } else {
            let session = bind(&p, 0);
            p.tile_lifetimes.observation_queued(&session);
            assert!(p.record_quick_save_observation(&session, QuickSaveAdded::NotAdded).is_err());
        }
        let failed = p.read_quick_save_tiles().unwrap();
        assert!(failed.observation_error.is_some());
        assert!(failed.history.observations.values().all(|o| o.state == QuickSaveAdded::Unknown));
        assert!(p.load_quick_save_tiles().unwrap().observation_error.is_some());
        assert_eq!(backend.commits(), commits);
        assert_eq!(backend.raw(), raw);
    }
}

#[test]
fn missing_legacy_history_never_claims_a_previously_used_slot_is_absent() {
    let raw = [(QUICK_SAVE_TILE_OPTIONS,
        PrefValue::String(format!("1\n0|{A}|1|2|MINUTES")))].into();
    let (_dir, _backend, p) = prefs(raw);
    let loaded = p.load_quick_save_tiles().unwrap();
    assert_eq!(loaded.history.used_slots.len(), QUICK_SAVE_TILE_COUNT);
    assert_eq!(loaded.history.observations[&0].state, QuickSaveAdded::Unknown);
    let created = create(&p, B);
    assert_eq!(created.slot, 1);
    assert_eq!(added_state(&p, created.slot), QuickSaveAdded::Unknown);
}

#[test]
fn capacities_keep_fractional_retention_separate_from_container_limit() {
    let retention = RetentionConfiguration { one_shot_bytes: 192_000, looping_bytes: 768_000,
        ..RetentionConfiguration::default() };
    let mut raw = retention_raw(retention);
    raw.extend([(SAMPLE_RATE, PrefValue::Int(48_000)),
        (CHANNEL_MODE, PrefValue::Int(2)), (PCM_SAMPLE_FORMAT, PrefValue::Int(3))]);
    let (_dir, backend, p) = prefs(raw);
    let before = backend.raw();
    let commits = backend.commits();
    let applies = backend.applies();
    let snapshots = backend.snapshots();
    let capacity = p.read_quick_tile_capacities().unwrap();
    assert_eq!(backend.snapshots(), snapshots + 1);
    assert_eq!(capacity.maximum_seconds, 11_184); // Whole float/stereo WAV frames, then whole seconds.
    assert_eq!(capacity.retained_seconds, [Some(0.5), Some(2.0)]);
    assert_eq!(backend.raw(), before);
    assert_eq!(backend.commits(), commits);
    assert_eq!(backend.applies(), applies);
    backend.fail_snapshot_once();
    assert!(p.read_quick_tile_capacities().is_err());
    assert_eq!(p.read_quick_tile_capacities().unwrap(), capacity);
    let changed = backend.clone();
    backend.after_snapshot_once(move || changed.set_raw(SAMPLE_RATE, Some(PrefValue::Int(96_000))));
    let snapshots = backend.snapshots();
    // A later backend value cannot mix into either capacity from the detached read.
    assert_eq!(p.read_quick_tile_capacities().unwrap(), capacity);
    assert_eq!(backend.snapshots(), snapshots + 1);
    let newer = p.read_quick_tile_capacities().unwrap();
    assert_eq!(newer.maximum_seconds, 5_592);
    assert_eq!(newer.retained_seconds, [Some(0.25), Some(1.0)]);
}

#[test]
fn time_capacities_preserve_disabled_buffer_and_enforce_day_cap() {
    let retention = RetentionConfiguration { mode: RetentionMode::Time,
        one_shot_seconds: 90, looping_seconds: 0, ..RetentionConfiguration::default() };
    let mut raw = retention_raw(retention);
    raw.extend([(OUTPUT_FORMAT, PrefValue::Int(2)), (SAMPLE_RATE, PrefValue::Int(96_000))]);
    let (_dir, _backend, p) = prefs(raw);
    let capacity = p.read_quick_tile_capacities().unwrap();
    assert_eq!(capacity.maximum_seconds, 86_400);
    assert_eq!(capacity.retained_seconds, [Some(90.0), None]);
    let stopped = p.read_stopped_tile_snapshot().unwrap();
    assert!(stopped.one_shot_enabled);
    assert!(!stopped.looping_enabled);
}

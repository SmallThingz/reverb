mod support;
use support::*;
use reverb_core::incidents::*;
use std::{io, sync::{Arc, Mutex}};

const DAY: i64 = 86_400_000;
type Store = RecordingIncidentStore<TestPlatform>;

fn process(pid: i32, wall: i64, elapsed: i64, exits: bool) -> ProcessIdentity {
    ProcessIdentity { pid, started_wall_ms: wall, started_elapsed_ms: elapsed, supports_exit_evidence: exits }
}
fn clock(wall: i64) -> IncidentClock {
    IncidentClock { wall_ms: wall, elapsed_ms: wall - 90, boot_count: 1, package_last_update_ms: 1 }
}
fn open(dir: &TestDir, platform: &TestPlatform, identity: ProcessIdentity) -> Store {
    RecordingIncidentStore::open(dir.path(), identity, platform.clone()).unwrap()
}
fn toggle(store: &Store, incident: &RecordingIncident, at_ms: i64) -> bool {
    store.apply_history_mutation(HistoryMutation::Toggle { incident: incident.clone(), at_ms }).unwrap()
}
struct Formatter;
impl IncidentFormatter for Formatter {
    fn local_time(&mut self, wall_ms: i64) -> io::Result<IncidentLocalTime> {
        Ok(IncidentLocalTime { epoch_day: wall_ms / DAY, date: format!("date:{}", wall_ms / DAY),
            time: format!("time:{wall_ms}") })
    }
    fn day_title(&mut self, _: i64) -> io::Result<String> {
        // Equal labels must not collapse different local dates.
        Ok("same displayed day".into())
    }
}
fn present(snapshot: &IncidentHistorySnapshot) -> IncidentHistoryPresentation {
    prepare_incident_history(snapshot, &mut Formatter).unwrap()
}
fn exit(pid: i32) -> ProcessExitEvidence {
    ProcessExitEvidence { pid, timestamp_ms: 350, reason: 9, status: 0, importance: 100,
        pss_kb: 1, rss_kb: 2, description: Some("Android resource limit".into()) }
}

#[test]
fn immutable_delete_snapshot_preserves_arrivals_and_checked_state_survives_reopen() {
    let dir = TestDir::new("incident-exact-delete");
    let platform = TestPlatform::new(clock(200));
    let identity = process(7, 100, 10, false);
    let store = open(&dir, &platform, identity);
    store.record_unexpected_error("same message").unwrap();
    store.record_unexpected_error("same message").unwrap();
    let accepted = store.read_history().unwrap().incidents;
    store.record_unexpected_error("same message").unwrap();
    let before = store.revision();
    let mut targets = accepted.clone();
    targets.push(accepted[0].clone());
    targets.push(RecordingIncident::new(IncidentKind::UnexpectedError, 999));
    assert!(store.apply_history_mutation(HistoryMutation::Delete(targets)).unwrap());
    assert_eq!(store.revision(), before + 1, "one accepted batch is one history mutation");
    let history = store.read_history().unwrap();
    assert_eq!(history.incidents.len(), 1);
    let survivor = history.incidents[0].clone();
    assert_eq!(survivor.occurred_at, 202);
    assert!(history.has_alert());
    let before = store.revision();
    assert!(!toggle(&store, &accepted[0], 300), "a deleted occurrence cannot be unchecked");
    assert_eq!(store.revision(), before);
    assert!(toggle(&store, &survivor, 0));
    let checked = store.read_history().unwrap();
    assert_eq!(checked.incidents[0].acknowledged_at, 1);
    assert!(!checked.has_alert());
    assert!(!present(&checked).has_alert);
    assert_eq!(present(&checked).rows().count(), 1, "checked rows remain visible");
    drop(store);
    let store = open(&dir, &platform, identity);
    assert!(store.read_history().unwrap().incidents[0].acknowledged());
    // The old unchecked snapshot toggles the current durable state, not its stale flag.
    assert!(toggle(&store, &survivor, 400));
    assert_eq!(store.read_history().unwrap().incidents[0].acknowledged_at, 0);
}

#[test]
fn known_session_conflicts_do_not_fall_back_to_equal_occurrence_time() {
    let dir = TestDir::new("incident-session-conflicts");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_capture_interrupted("first arm").unwrap();
    // A new arm and both outage boundaries can fall in the same wall-clock millisecond.
    store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_capture_interrupted("second arm").unwrap();
    let history = store.read_history().unwrap();
    assert_eq!(history.incidents.len(), 2);
    assert!(history.incidents.iter().all(|r| r.occurred_at == 300));
    let first = history.incidents.iter().find(|r| r.capture_armed_at == 200).unwrap().clone();
    let second = history.incidents.iter().find(|r| r.capture_armed_at == 300).unwrap().clone();
    assert_ne!(incident_presentation_key(&first), incident_presentation_key(&second));
    assert!(!first.reference_matches(&second));
    for conflict in [
        RecordingIncident { pid: 8, ..first.clone() },
        RecordingIncident { process_started_at: 150, ..first.clone() },
        RecordingIncident { capture_armed_at: 201, ..first.clone() },
        RecordingIncident::new(IncidentKind::UnexpectedShutdown, 300),
    ] {
        let before = store.revision();
        assert!(!toggle(&store, &conflict, 400));
        assert_eq!(store.revision(), before);
    }
    assert!(toggle(&store, &first, 400));
    let rows = store.read_history().unwrap().incidents;
    assert!(rows.iter().find(|r| r.capture_armed_at == 200).unwrap().acknowledged());
    assert!(!rows.iter().find(|r| r.capture_armed_at == 300).unwrap().acknowledged());
    let before = store.revision();
    assert!(!store.apply_history_mutation(HistoryMutation::Delete(vec![
        RecordingIncident::new(IncidentKind::UnexpectedShutdown, 300),
        RecordingIncident { process_started_at: 150, ..first },
    ])).unwrap());
    assert_eq!(store.revision(), before);
    assert_eq!(store.read_history().unwrap().incidents.len(), 2);
}

#[test]
fn accepted_legacy_reference_survives_session_enrichment_and_key_remount() {
    let dir = TestDir::new("incident-legacy-target");
    // Deployed v1: RIH1, version 1, count 1, shutdown kind 1, occurred_at 300.
    const LEGACY: &[u8] = b"RIH1\x01\x00\x01\x01\x00\x00\x00\x00\x00\x00\x01\x2c";
    std::fs::write(dir.path().join("recording-incidents.bin"), LEGACY).unwrap();
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    let legacy = store.read_history().unwrap().incidents.remove(0);
    assert_eq!(incident_presentation_key(&legacy), "1:occurrence:300:0:0");
    assert!(toggle(&store, &legacy, 310));
    let token = store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_owned_service_stop(&token, "capture stopped").unwrap();
    let history = store.read_history().unwrap();
    assert_eq!(history.incidents.len(), 1);
    let enriched = &history.incidents[0];
    assert_eq!(incident_presentation_key(enriched), "1:session:7:200:100");
    assert!(enriched.reference_matches(&legacy));
    assert_eq!(enriched.acknowledged_at, 310);
    assert!(store.apply_history_mutation(HistoryMutation::Delete(vec![legacy])).unwrap());
    store.record_owned_service_stop(&token, "later service evidence").unwrap();
    assert!(store.read_history().unwrap().incidents.is_empty());
}

#[test]
fn checked_session_keeps_identity_and_acknowledgement_when_android_enriches_it() {
    let dir = TestDir::new("incident-checked-enrichment");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, true));
    let token = store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_owned_service_stop(&token, "provisional outage").unwrap();
    let target = store.read_history().unwrap().incidents.remove(0);
    assert!(toggle(&store, &target, 320));
    drop(store);
    platform.set_clock(clock(500));
    platform.set_evidence(vec![exit(7)]);
    let store = open(&dir, &platform, process(8, 400, 310, true));
    let history = store.read_history().unwrap();
    assert_eq!(history.incidents.len(), 1);
    let enriched = &history.incidents[0];
    assert_eq!(incident_presentation_key(enriched), incident_presentation_key(&target));
    assert_eq!(enriched.occurred_at, 300, "preserve the earlier outage boundary");
    assert_eq!(enriched.exit_reason, 9);
    assert_eq!(enriched.acknowledged_at, 320);
    assert!(!present(&history).has_alert);
    assert!(toggle(&store, &target, 600));
    assert!(store.read_history().unwrap().has_alert());
}

#[test]
fn deleted_session_stays_hidden_through_pending_recovery_and_late_exit_replay() {
    let dir = TestDir::new("incident-tombstone-replay");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, true));
    let token = store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_owned_service_stop(&token, "outage").unwrap();
    let target = store.read_history().unwrap().incidents.remove(0);
    assert!(store.apply_history_mutation(HistoryMutation::Delete(vec![target.clone()])).unwrap());
    store.record_owned_service_stop(&token, "outage repeated").unwrap();
    assert!(store.read_history().unwrap().incidents.is_empty());
    drop(store);
    platform.set_clock(clock(500));
    let identity = process(8, 400, 310, true);
    let store = open(&dir, &platform, identity);
    let pending = store.read_history().unwrap();
    assert!(pending.pending_capture_evidence);
    assert!(pending.incidents.is_empty());
    // Appending unrelated history may compact tombstones, but this capture owner can replay.
    store.record_unexpected_error("new arrival").unwrap();
    platform.set_evidence(vec![exit(7)]);
    let resolved = store.read_history().unwrap();
    assert!(!resolved.pending_capture_evidence);
    assert_eq!(resolved.incidents.len(), 1);
    assert_eq!(resolved.incidents[0].description.as_ref().unwrap().display(), "new arrival");
    assert!(!toggle(&store, &target, 600));
    drop(store);
    let store = open(&dir, &platform, identity);
    assert_eq!(store.read_history().unwrap().incidents.len(), 1);
}

#[test]
fn observation_targets_distinguish_equal_time_episodes_and_survive_duration_completion() {
    let dir = TestDir::new("incident-observation-target");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    let first = store.admit_capture_observation(200, CaptureInputObservationReason::PolicySilenced, Some(110)).unwrap();
    let second = store.admit_capture_observation(200, CaptureInputObservationReason::PolicySilenced, Some(110)).unwrap();
    for token in [&first, &second] {
        assert_eq!(store.persist_capture_observation(token).unwrap(), CaptureObservationProgress::AwaitingEnd);
    }
    let history = store.read_history().unwrap();
    let first_row = history.incidents.iter().find(|r| r.observation_id == 1).unwrap().clone();
    let second_row = history.incidents.iter().find(|r| r.observation_id == 2).unwrap().clone();
    assert!(!first_row.reference_matches(&second_row));
    assert!(toggle(&store, &first_row, 300));
    assert!(store.apply_history_mutation(HistoryMutation::Delete(vec![second_row])).unwrap());
    let live = present(&store.read_history().unwrap());
    let row = live.rows().next().unwrap();
    assert_eq!(row.ongoing_label_at(2_110, &Formatter).as_deref(), Some("time:200 · Ongoing · 0:02"));
    assert!(!live.has_alert);
    for token in [&first, &second] {
        assert!(store.end_capture_observation(token, 1_611).unwrap());
        assert_eq!(store.persist_capture_observation(token).unwrap(), CaptureObservationProgress::Finished);
    }
    let complete = present(&store.read_history().unwrap());
    assert_eq!(complete.rows().count(), 1, "duration completion must not resurrect deleted episodes");
    let row = complete.rows().next().unwrap();
    assert_eq!(row.key, incident_presentation_key(&first_row));
    assert_eq!(row.incident.resumed_at, 1_701);
    assert_eq!(row.duration_label, "0:02", "completed partial seconds round up");
    assert_eq!(row.ongoing_elapsed_start, None);
    assert_eq!(row.incident.acknowledged_at, 300);
}

#[test]
fn grouping_uses_raw_utf16_and_fallback_identity_not_equal_display_titles() {
    let dir = TestDir::new("incident-raw-topic");
    let platform = TestPlatform::new(clock(200));
    let identity = process(7, 100, 10, false);
    let store = open(&dir, &platform, identity);
    let prefix = "x".repeat(383);
    // Production truncation keeps the high surrogate at UTF-16 unit 384.
    let a = format!("{prefix}\u{10000}");
    let b = format!("{prefix}\u{10400}");
    let replacement = format!("{prefix}\u{fffd}");
    for message in [&a, &b, &replacement, &a] { store.record_unexpected_error(message).unwrap(); }
    store.record_unexpected_error("").unwrap();
    store.record_unexpected_error("Unexpected error").unwrap();
    drop(store);
    let store = open(&dir, &platform, identity);
    let history = store.read_history().unwrap();
    let presentation = present(&history);
    let groups = &presentation.days[0].groups;
    assert_eq!(groups.len(), 5);
    assert_eq!(groups[0].title, groups[1].title);
    assert_eq!(groups[0].key, "message:Unexpected error");
    assert_eq!(groups[1].key, "kind:2:0");
    assert_eq!(groups[2].occurrences.len(), 2);
    assert_eq!(groups[2].occurrences.iter().map(|r| r.incident.occurred_at).collect::<Vec<_>>(), [203, 200]);
    let raw = &groups[2..];
    assert!(raw.iter().all(|group| group.title == replacement));
    assert_ne!(raw[0].key, raw[1].key);
    assert_ne!(raw[0].key, raw[2].key);
    assert_ne!(raw[1].key, raw[2].key);
    assert_eq!(raw[0].occurrences[0].incident.description.as_ref().unwrap().utf16()[383], 0xd800);
    assert_eq!(raw[1].occurrences[0].incident.description.as_ref().unwrap().utf16()[383], 0xfffd);
    assert_eq!(raw[2].occurrences[0].incident.description.as_ref().unwrap().utf16()[383], 0xd801);
}

#[test]
fn days_and_topics_follow_their_newest_occurrence_with_newest_rows_within_each_topic() {
    let dir = TestDir::new("incident-group-order");
    let platform = TestPlatform::new(clock(DAY + 100));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    for (at, message) in [(DAY + 100, "A"), (DAY + 200, "B"), (DAY + 300, "A"), (2 * DAY + 100, "A")] {
        platform.set_clock(clock(at));
        store.record_unexpected_error(message).unwrap();
    }
    let mut history = store.read_history().unwrap();
    history.incidents.reverse();
    let p = present(&history);
    assert_eq!(p.days.iter().map(|d| d.epoch_day).collect::<Vec<_>>(), [2, 1]);
    assert_eq!(p.days[0].label, p.days[1].label);
    assert_eq!(p.days[0].groups.len(), 1);
    assert_eq!(p.days[1].groups.iter().map(|g| g.title.as_str()).collect::<Vec<_>>(), ["A", "B"]);
    assert_eq!(p.days[1].groups[0].occurrences.iter().map(|r| r.incident.occurred_at).collect::<Vec<_>>(), [DAY + 300, DAY + 100]);
    assert_eq!(p.days[1].groups[1].occurrences[0].incident.occurred_at, DAY + 200);
}

#[test]
fn equal_time_rows_use_presentation_key_tiebreak_and_messages_group_across_kinds() {
    let dir = TestDir::new("incident-key-order");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    let reason = CaptureInputObservationReason::InputRestarted;
    for _ in 0..10 {
        let token = store.admit_capture_observation(200, reason, None).unwrap();
        assert_eq!(store.persist_capture_observation(&token).unwrap(), CaptureObservationProgress::Finished);
    }
    store.record_unexpected_error(reason.description()).unwrap();
    let p = present(&store.read_history().unwrap());
    assert_eq!(p.days[0].groups.len(), 1);
    let rows = &p.days[0].groups[0].occurrences;
    assert_eq!(rows.len(), 11);
    assert_eq!(rows[0].incident.kind, IncidentKind::UnexpectedError);
    assert_eq!(rows[1..].iter().map(|r| r.incident.observation_id).collect::<Vec<_>>(), [1, 10, 2, 3, 4, 5, 6, 7, 8, 9]);
    assert!(rows.windows(2).all(|pair| pair[0].key < pair[1].key));
}

#[test]
fn ambiguous_visible_keys_are_rejected_and_tombstones_never_enter_prepared_rows() {
    let dir = TestDir::new("incident-visible-validation");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    store.record_unexpected_error("visible").unwrap();
    let mut history = store.read_history().unwrap();
    let row = history.incidents[0].clone();
    history.incidents.push(row.clone());
    assert_eq!(prepare_incident_history(&history, &mut Formatter).unwrap_err().kind(), io::ErrorKind::InvalidData);
    history.incidents[1].acknowledged_at = i64::MIN;
    assert_eq!(present(&history).rows().count(), 1);
    history.incidents = (0..=MAX_VISIBLE_INCIDENTS).map(|n| RecordingIncident {
        occurred_at: 200 + n as i64, ..row.clone()
    }).collect();
    assert_eq!(prepare_incident_history(&history, &mut Formatter).unwrap_err().kind(), io::ErrorKind::InvalidData);
}

#[test]
fn history_read_keeps_its_entry_watermark_when_resume_is_admitted_during_recovery() {
    let dir = TestDir::new("incident-read-watermark");
    let platform = TestPlatform::new(clock(200));
    let store = Arc::new(open(&dir, &platform, process(7, 100, 10, false)));
    store.record_capture_started(false).unwrap();
    platform.set_clock(clock(300));
    store.record_capture_interrupted("interrupted").unwrap();
    platform.set_clock(clock(400));
    let token = Mutex::new(store.record_capture_started(false).unwrap());
    let weak = Arc::downgrade(&store);
    // read_history has passed retry_resume before sampling the current armed marker's clock.
    // Only the public memory-only admission runs inside this hook; no store-lock reentry.
    platform.on_clock_once(move || {
        assert!(weak.upgrade().unwrap().record_capture_admitted(&mut token.lock().unwrap(), 450).unwrap());
    });
    let before = store.revision();
    let old = store.read_history().unwrap();
    assert_eq!(old.revision, before);
    assert!(store.revision() > old.revision);
    assert_eq!(old.incidents[0].resumed_at, 0);
    let mut controller = IncidentHistoryController::default();
    assert!(controller.begin_observing());
    let ticket = controller.begin_load(old.revision, "UTC".into()).unwrap();
    assert!(matches!(controller.complete_load(ticket, store.revision(), Ok((old.revision, present(&old)))),
        HistoryLoadOutcome::RefreshRequired));
    assert!(!controller.can_mutate());
    // This read flushes the admitted resume and itself advances the durable revision.
    let flushed = store.read_history().unwrap();
    assert_eq!(flushed.incidents[0].resumed_at, 450);
    assert!(flushed.revision < store.revision());
    let settled = store.read_history().unwrap();
    assert_eq!(settled.revision, store.revision());
    let ticket = controller.begin_load(settled.revision, "UTC".into()).unwrap();
    assert!(matches!(controller.complete_load(ticket, store.revision(), Ok((settled.revision, present(&settled)))),
        HistoryLoadOutcome::Applied));
    assert!(controller.can_mutate());
    assert_eq!(controller.history.rows().next().unwrap().incident.resumed_at, 450);
}

#[test]
fn controller_retains_history_during_failure_and_hands_off_owned_targets_before_disposal() {
    let dir = TestDir::new("incident-controller-ownership");
    let platform = TestPlatform::new(clock(200));
    let store = open(&dir, &platform, process(7, 100, 10, false));
    store.record_unexpected_error("same topic").unwrap();
    let snapshot = store.read_history().unwrap();
    let original = snapshot.incidents[0].clone();
    let mut controller = IncidentHistoryController::default();
    assert!(controller.begin_observing());
    let first = controller.begin_load(snapshot.revision, "UTC".into()).unwrap();
    assert!(!controller.toggle(&original, 300, |_| panic!("loading must not submit")).unwrap());
    assert!(matches!(controller.complete_load(first, store.revision(), Ok((snapshot.revision, present(&snapshot)))),
        HistoryLoadOutcome::Applied));
    let changed_zone = controller.begin_load(snapshot.revision, "new zone".into()).unwrap();
    assert!(matches!(controller.complete_load(changed_zone, store.revision(), Err(io::Error::other("read unavailable"))),
        HistoryLoadOutcome::RetryAfter { delay_ms: 500, .. }));
    assert_eq!(controller.status, HistoryLoadStatus::Unavailable);
    assert_eq!(controller.history.rows().count(), 1);
    assert!(controller.history.has_alert);
    assert!(!controller.delete(&[original.clone()], |_| panic!("stale history must not mutate")).unwrap());
    assert!(matches!(controller.complete_load(first, store.revision(), Ok((snapshot.revision, present(&snapshot)))),
        HistoryLoadOutcome::Retired));
    assert!(matches!(controller.complete_load(changed_zone, store.revision(), Ok((snapshot.revision, present(&snapshot)))),
        HistoryLoadOutcome::Applied));
    let mut accepted = None;
    let mut selection = vec![original];
    assert!(controller.delete(&selection, |mutation| { accepted = Some(mutation); Ok(()) }).unwrap());
    selection.clear();
    controller.stop_observing();
    store.record_unexpected_error("same topic").unwrap();
    assert!(store.apply_history_mutation(accepted.unwrap()).unwrap());
    let remaining = store.read_history().unwrap();
    assert_eq!(remaining.incidents.len(), 1);
    assert_eq!(remaining.incidents[0].occurred_at, 201);
    assert!(matches!(controller.complete_load(changed_zone, store.revision(), Ok((remaining.revision, present(&remaining)))),
        HistoryLoadOutcome::Retired));
}

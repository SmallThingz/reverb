mod support;
use support::*;

use reverb_core::incidents::{
    IncidentClock, IncidentKind, KnownCaptureStopResult, ProcessExitEvidence, ProcessIdentity,
    RecordingIncidentStore,
};
use reverb_core::preferences::{BufferSlot, PrefKey, PrefValue};
use std::fs;

const SESSION: &str = "recording-session.bin";
const HISTORY: &str = "recording-incidents.bin";
const PROCESS: ProcessIdentity = ProcessIdentity {
    pid: 42, started_elapsed_ms: 100, started_wall_ms: 9_600, supports_exit_evidence: true,
};

fn clock(wall_ms: i64, elapsed_ms: i64) -> IncidentClock {
    IncidentClock { wall_ms, elapsed_ms, boot_count: 3, package_last_update_ms: 7 }
}

// Released v2 session: armed, PID 42, process uptime 100, arm wall 10000,
// arm uptime 500, package update 7; no BOOT_COUNT field. Not produced by the codec under test.
const LEGACY_ARM: &[u8] = &[
    0x52, 0x49, 0x53, 0x31, 2, 1,
    0, 0, 0, 42,
    0, 0, 0, 0, 0, 0, 0, 100,
    0, 0, 0, 0, 0, 0, 0x27, 0x10,
    0, 0, 0, 0, 0, 0, 1, 0xf4,
    0, 0, 0, 0, 0, 0, 0, 7,
];

#[test]
fn preference_stop_reserves_exact_arm_until_completed_drain() {
    let (dir, backend, preferences) = prefs([
        (PrefKey::AUDIO_MEMORY_ENABLED, PrefValue::Boolean(true)),
        (PrefKey::CAPTURE_BUFFER_SLOT, PrefValue::Int(BufferSlot::Looping.code())),
    ].into());
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    let session = incidents.record_capture_started(false).unwrap();
    let armed_bytes = fs::read(dir.path().join(SESSION)).unwrap();
    let revision = preferences.capture_intent().unwrap().0;
    let (stopped_revision, intent, mut stop) = preferences.reserve_capture_stop(
        Some(revision), BufferSlot::Looping, |_| incidents.begin_owned_capture_stop(&session),
    ).unwrap().unwrap();

    assert!(!intent.enabled);
    assert_eq!(intent.slot, Some(BufferSlot::Looping));
    assert_eq!(backend.raw().get(&PrefKey::AUDIO_MEMORY_ENABLED), Some(&PrefValue::Boolean(false)));
    assert_eq!(preferences.capture_intent().unwrap(), (stopped_revision, intent));
    assert!(stop.armed());
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), armed_bytes);
    assert!(incidents.preflight_capture_start(None).is_err());
    assert!(incidents.record_capture_started(false).is_err());
    assert!(incidents.record_capture_interrupted("drain still owned").is_err());
    incidents.record_owned_service_stop(&session, "teardown during accepted drain").unwrap();
    assert!(incidents.read_history().unwrap().incidents.is_empty());

    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Durable));
    assert!(incidents.preflight_capture_start(Some(&session)).is_err());
    assert!(incidents.read_history().unwrap().incidents.is_empty());
    platform.set_clock(clock(11_000, 1_500));
    incidents.preflight_capture_start(None).unwrap();
    let next = incidents.record_capture_started(false).unwrap();
    let next_bytes = fs::read(dir.path().join(SESSION)).unwrap();
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Superseded));
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), next_bytes);
    incidents.preflight_capture_start(Some(&next)).unwrap();
}

#[test]
fn equal_clock_markers_do_not_authorize_foreign_or_superseded_tokens() {
    let dir = TestDir::new("incident-token-owner");
    let other_dir = TestDir::new("incident-token-foreign");
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    let other = RecordingIncidentStore::open(other_dir.path(), PROCESS, platform).unwrap();
    let old = incidents.record_capture_started(false).unwrap();
    let foreign = other.record_capture_started(false).unwrap();
    assert_eq!(old.marker, foreign.marker);
    assert!(incidents.begin_owned_capture_stop(&foreign).is_err());
    assert!(incidents.preflight_capture_start(Some(&foreign)).is_err());
    assert!(incidents.begin_known_capture_stop().is_err());

    let bytes = fs::read(dir.path().join(SESSION)).unwrap();
    incidents.preflight_capture_start(Some(&old)).unwrap();
    let continuous = incidents.record_capture_started(true).unwrap();
    assert_eq!(continuous.marker, old.marker);
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), bytes);
    assert!(incidents.read_history().unwrap().incidents.is_empty());
    let mut stop = incidents.begin_owned_capture_stop(&continuous).unwrap();
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Durable));
    let next = incidents.record_capture_started(false).unwrap();
    // No clock advance: only the opaque publication epoch distinguishes these arms.
    assert_eq!(old.marker, next.marker);
    assert!(incidents.begin_owned_capture_stop(&old).is_err());
    assert!(incidents.preflight_capture_start(Some(&old)).is_err());
    assert!(incidents.preflight_capture_start(Some(&continuous)).is_err());
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Superseded));
    incidents.record_owned_service_stop(&old, "stale service callback").unwrap();
    incidents.record_automatic_stop_failure(&old, "stale failure callback").unwrap();
    incidents.preflight_capture_start(Some(&next)).unwrap();
    assert!(incidents.read_history().unwrap().incidents.is_empty());
}

#[test]
fn abandoning_unaccepted_stop_preserves_the_live_arm() {
    let dir = TestDir::new("incident-stop-abandon");
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS,
        TestPlatform::new(clock(10_000, 500))).unwrap();
    let session = incidents.record_capture_started(false).unwrap();
    let bytes = fs::read(dir.path().join(SESSION)).unwrap();
    let stop = incidents.begin_owned_capture_stop(&session).unwrap();
    assert!(incidents.abandon_unaccepted_stop(stop).unwrap());
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), bytes);
    incidents.preflight_capture_start(Some(&session)).unwrap();
    let mut stop = incidents.begin_owned_capture_stop(&session).unwrap();
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Durable));
    assert!(!incidents.abandon_unaccepted_stop(stop).unwrap());
}

#[test]
fn failed_stop_publishes_history_before_marker_read_error_and_retries_retirement() {
    let dir = TestDir::new("incident-failed-stop");
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    let session = incidents.record_capture_started(false).unwrap();
    let mut stop = incidents.begin_owned_capture_stop(&session).unwrap();
    let marker = dir.path().join(SESSION);
    let saved = dir.path().join("held-session");
    fs::rename(&marker, &saved).unwrap();
    fs::create_dir(&marker).unwrap(); // Nonregular backing is unreadable, not absence.
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::FailedUncertain(_)));
    platform.set_clock(clock(11_000, 1_500));
    assert!(incidents.record_known_stop_failure(&stop, "accepted prefix seal failed").is_err());

    // Inspect only the published history through a separate normal store. The original
    // store's history barrier must still fail while its retirement proof is unavailable.
    assert!(incidents.read_history().is_err());
    let published = TestDir::new("incident-published-stop");
    fs::copy(dir.path().join(HISTORY), published.path().join(HISTORY)).unwrap();
    let reader = RecordingIncidentStore::open(published.path(), PROCESS, platform.clone()).unwrap();
    let durable = reader.read_history().unwrap().incidents;
    assert_eq!(durable.len(), 1);
    assert_eq!(durable[0].kind, IncidentKind::UnexpectedShutdown);
    assert_eq!(durable[0].pid, session.marker.pid);
    assert_eq!(durable[0].capture_armed_at, session.marker.armed_wall);
    assert_eq!(durable[0].occurred_at, 11_000);
    assert_eq!(durable[0].description.as_ref().unwrap().display(), "accepted prefix seal failed");

    fs::remove_dir(&marker).unwrap();
    fs::rename(saved, &marker).unwrap();
    platform.set_clock(clock(12_000, 2_500));
    let recovered = incidents.read_history().unwrap().incidents;
    assert_eq!(recovered, durable);
    assert!(!marker.exists());
    assert!(incidents.preflight_capture_start(Some(&session)).is_err());
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Superseded));
    incidents.preflight_capture_start(None).unwrap();
    let next = incidents.record_capture_started(false).unwrap();
    incidents.preflight_capture_start(Some(&next)).unwrap();
}

#[test]
fn unresolved_service_stop_and_exact_interruption_fold_preserving_first_outage() {
    let dir = TestDir::new("incident-boundary-fold");
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    let session = incidents.record_capture_started(false).unwrap();
    let marker = dir.path().join(SESSION);
    let saved = dir.path().join("held-session");
    fs::rename(&marker, &saved).unwrap();
    fs::create_dir(&marker).unwrap();
    platform.set_clock(clock(11_000, 1_500));
    assert!(incidents.record_capture_service_stopped("first service outage").is_err());
    let revision = incidents.revision();
    platform.set_clock(clock(12_000, 2_500));
    assert!(incidents.record_capture_service_stopped("duplicate outage").is_err());
    assert_eq!(incidents.revision(), revision);
    assert!(incidents.record_automatic_stop_failure(&session, "later terminal interruption").is_err());
    assert!(incidents.record_capture_started(false).is_err());
    fs::remove_dir(&marker).unwrap();
    fs::rename(saved, &marker).unwrap();

    let rows = incidents.read_history().unwrap().incidents;
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].occurred_at, 11_000);
    assert_eq!(rows[0].capture_armed_at, session.marker.armed_wall);
    assert_eq!(rows[0].description.as_ref().unwrap().display(), "first service outage");
    assert!(!marker.exists(), "folded interruption must still retire the service-stop arm");
    let revision = incidents.revision();
    assert_eq!(incidents.read_history().unwrap().incidents, rows);
    assert_eq!(incidents.revision(), revision);
}

#[test]
fn failed_stop_survives_clock_failure_without_losing_its_reservation_transfer() {
    let dir = TestDir::new("incident-clock-retry");
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    let session = incidents.record_capture_started(false).unwrap();
    let mut stop = incidents.begin_owned_capture_stop(&session).unwrap();
    let bytes = fs::read(dir.path().join(SESSION)).unwrap();
    platform.fail_clock(true);
    assert!(incidents.record_known_stop_failure(&stop, "seal failed while clock unavailable").is_err());
    assert!(incidents.read_history().is_err());
    assert!(incidents.preflight_capture_start(None).is_err());
    assert!(incidents.record_capture_started(false).is_err());
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), bytes);

    platform.set_clock(clock(11_000, 1_500));
    platform.fail_clock(false);
    let rows = incidents.read_history().unwrap().incidents;
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].occurred_at, 11_000); // First successful sample, not a fabricated zero.
    assert_eq!(rows[0].capture_armed_at, 10_000);
    assert!(!dir.path().join(SESSION).exists());
    assert!(matches!(incidents.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Superseded));
    platform.set_clock(clock(12_000, 2_500));
    assert_eq!(incidents.read_history().unwrap().incidents, rows);
    incidents.record_capture_started(false).unwrap();
}

#[test]
fn clock_failure_does_not_replace_an_armed_session() {
    let dir = TestDir::new("incident-clock-arm");
    let platform = TestPlatform::new(clock(10_000, 500));
    let incidents = RecordingIncidentStore::open(dir.path(), PROCESS, platform.clone()).unwrap();
    platform.fail_clock(true);
    assert!(incidents.record_capture_started(false).is_err());
    assert!(!dir.path().join(SESSION).exists());
    platform.fail_clock(false);
    let session = incidents.record_capture_started(false).unwrap();
    let bytes = fs::read(dir.path().join(SESSION)).unwrap();
    platform.fail_clock(true);
    assert!(incidents.preflight_capture_start(Some(&session)).is_err());
    assert!(incidents.begin_owned_capture_stop(&session).is_err());
    assert!(incidents.record_capture_started(false).is_err());
    assert_eq!(fs::read(dir.path().join(SESSION)).unwrap(), bytes);
    platform.fail_clock(false);
    incidents.preflight_capture_start(Some(&session)).unwrap();
    assert!(incidents.read_history().unwrap().incidents.is_empty());
}

#[test]
fn legacy_arm_survives_package_update_and_delayed_unknown_exit_enrichment() {
    let dir = TestDir::new("incident-legacy-enrichment");
    fs::write(dir.path().join(SESSION), LEGACY_ARM).unwrap();
    let process = ProcessIdentity { pid: 77, started_elapsed_ms: 1_000,
        started_wall_ms: 10_500, supports_exit_evidence: true };
    let platform = TestPlatform::new(IncidentClock { package_last_update_ms: 99, ..clock(11_000, 1_500) });
    let incidents = RecordingIncidentStore::open(dir.path(), process, platform.clone()).unwrap();
    platform.fail_exits(true);
    assert!(incidents.recover_prior_session().unwrap());
    let provisional = incidents.read_history().unwrap();
    assert!(provisional.pending_capture_evidence);
    assert!(provisional.has_alert());
    assert_eq!(provisional.incidents.len(), 1);
    let old = &provisional.incidents[0];
    assert_eq!((old.pid, old.capture_armed_at, old.process_started_at), (42, 10_000, 9_600));
    assert_eq!(old.occurred_at, 11_000);
    assert_eq!(old.resumed_at, 0);
    assert!(!old.observed_exit());
    assert!(!dir.path().join(SESSION).exists());

    platform.set_clock(clock(12_000, 2_500));
    let mut resumed = incidents.record_capture_started(false).unwrap();
    platform.set_clock(clock(12_020, 2_520));
    assert!(incidents.record_capture_admitted(&mut resumed, 12_010).unwrap());
    assert!(!incidents.record_capture_admitted(&mut resumed, 12_020).unwrap());
    incidents.flush_capture_resume().unwrap();
    platform.fail_exits(false);
    let exit = ProcessExitEvidence { pid: 42, timestamp_ms: 10_200, reason: 0, status: 0,
        importance: 400, pss_kb: 32, rss_kb: 64, description: None };
    platform.set_evidence(vec![
        ProcessExitEvidence { timestamp_ms: 10_600, reason: 4, ..exit.clone() }, // Beyond prior-process bound.
        ProcessExitEvidence { timestamp_ms: 9_999, reason: 4, ..exit.clone() }, // Before capture arm.
    ]);
    assert!(incidents.retry_pending_capture_evidence().unwrap());
    platform.set_evidence(vec![exit]);
    assert!(!incidents.retry_pending_capture_evidence().unwrap());
    let enriched = incidents.read_history().unwrap();
    assert!(!enriched.pending_capture_evidence);
    assert_eq!(enriched.incidents.len(), 1);
    let row = &enriched.incidents[0];
    assert!(row.shares_capture_session(old));
    assert_eq!((row.occurred_at, row.resumed_at), (10_200, 12_010));
    assert!(row.observed_exit(), "UNKNOWN with status zero is resolved Android evidence");
    assert_eq!((row.exit_reason, row.exit_status, row.importance, row.pss_kb, row.rss_kb), (0, 0, 400, 32, 64));
    assert!(row.description.is_none());
    incidents.preflight_capture_start(Some(&resumed)).unwrap();
}

#[test]
fn legacy_arm_recovers_without_android_exit_support() {
    let dir = TestDir::new("incident-legacy-pre-r");
    fs::write(dir.path().join(SESSION), LEGACY_ARM).unwrap();
    let process = ProcessIdentity { pid: 77, started_elapsed_ms: 1_000,
        started_wall_ms: 10_500, supports_exit_evidence: false };
    let incidents = RecordingIncidentStore::open(dir.path(), process,
        TestPlatform::new(clock(11_000, 1_500))).unwrap();
    assert!(!incidents.recover_prior_session().unwrap());
    let snapshot = incidents.read_history().unwrap();
    assert!(!snapshot.pending_capture_evidence);
    assert_eq!(snapshot.incidents.len(), 1);
    let row = &snapshot.incidents[0];
    assert_eq!(row.kind, IncidentKind::UnexpectedShutdown);
    assert_eq!((row.occurred_at, row.pid, row.capture_armed_at), (11_000, 42, 10_000));
    assert_eq!(row.resumed_at, 0);
    assert!(!row.observed_exit());
    assert!(!dir.path().join(SESSION).exists());
    assert_eq!(incidents.read_history().unwrap().incidents, snapshot.incidents);
}

#[test]
fn legacy_arm_uses_uptime_reset_as_reboot_evidence() {
    let dir = TestDir::new("incident-legacy-reboot");
    fs::write(dir.path().join(SESSION), LEGACY_ARM).unwrap();
    let process = ProcessIdentity { pid: 77, started_elapsed_ms: 50,
        started_wall_ms: 19_950, supports_exit_evidence: true };
    let incidents = RecordingIncidentStore::open(dir.path(), process,
        TestPlatform::new(clock(20_000, 100))).unwrap();
    assert!(!incidents.recover_prior_session().unwrap());
    let snapshot = incidents.read_history().unwrap();
    assert_eq!(snapshot.incidents.len(), 1);
    let row = &snapshot.incidents[0];
    assert_eq!((row.occurred_at, row.pid, row.capture_armed_at), (19_900, 42, 10_000));
    assert_eq!(row.description.as_ref().unwrap().display(), "Device restarted while capture was running");
    assert!(!snapshot.pending_capture_evidence);
    assert!(!dir.path().join(SESSION).exists());
}

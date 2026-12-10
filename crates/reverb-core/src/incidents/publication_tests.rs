//! Logical post-rename uncertainty through real Store entrypoints. These sources
//! are unexecuted and do not prove actual kernel fsync/close failure handling.
use super::*;
use std::fs;
#[allow(dead_code)]
mod support {
    use crate as test_core;
    include!("../../tests/support/body.rs");
}
use support::{TestDir, TestPlatform};

fn identity(exits: bool) -> ProcessIdentity {
    ProcessIdentity { pid: 99, started_elapsed_ms: 100, started_wall_ms: 10_000, supports_exit_evidence: exits }
}
fn clock() -> IncidentClock {
    IncidentClock { wall_ms: 10_400, elapsed_ms: 500, boot_count: 7, package_last_update_ms: 1 }
}
fn store(dir: &TestDir, exits: bool) -> RecordingIncidentStore<TestPlatform> {
    RecordingIncidentStore::open(dir.path(), identity(exits), TestPlatform::new(clock())).unwrap()
}
fn legacy_process(pid: i32, started: i64) -> Vec<u8> {
    let mut bytes = vec![0x52, 0x49, 0x50, 0x32, 1];
    bytes.extend_from_slice(&pid.to_be_bytes());
    bytes.extend_from_slice(&started.to_be_bytes());
    bytes
}

#[test]
fn process_uncertain_publication_accepts_exact_visible_target_and_reopens() {
    let dir = TestDir::new("process-target-retry");
    let store = store(&dir, true);
    store.dir.test_fail_next_publication_directory_sync(PROCESS).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    let published = fs::read(dir.path().join(PROCESS)).unwrap();
    store.dir.test_fail_next_publication_directory_sync(PROCESS).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err(), "visible target must cross publication again");
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), published);
    assert!(!store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), published);
    let reopened = RecordingIncidentStore::open(dir.path(), identity(true), TestPlatform::new(clock())).unwrap();
    assert!(!reopened.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), published);
}

#[test]
fn process_uncertain_publication_accepts_only_original_old_or_exact_target() {
    let dir = TestDir::new("process-old-retry");
    let old = legacy_process(11, 1_000);
    fs::write(dir.path().join(PROCESS), &old).unwrap();
    let store = store(&dir, true);
    store.dir.test_fail_next_publication_directory_sync(PROCESS).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    let target = fs::read(dir.path().join(PROCESS)).unwrap();
    let replacement = legacy_process(12, 2_000);
    fs::write(dir.path().join(PROCESS), &replacement).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), replacement);
    fs::write(dir.path().join(PROCESS), &old).unwrap();
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), target);
}

#[test]
fn process_retry_keeps_full_legacy_proof_not_only_retained_shortlist() {
    let dir = TestDir::new("process-discarded-proof");
    let mut old = legacy_process(11, 1_000);
    old[4] = 2;
    old.extend_from_slice(&33i32.to_be_bytes());
    for n in 0..33i32 {
        old.extend_from_slice(&(200 + n).to_be_bytes());
        old.extend_from_slice(&(2_000 + i64::from(n)).to_be_bytes());
        old.extend_from_slice(&(3_000 + i64::from(n)).to_be_bytes());
    }
    fs::write(dir.path().join(PROCESS), &old).unwrap();
    let store = store(&dir, true);
    store.dir.test_fail_next_publication_directory_sync(PROCESS).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    let target = fs::read(dir.path().join(PROCESS)).unwrap();
    let mut replacement = old.clone();
    // Only the oldest discarded owner's PID differs; retained 32 remain identical.
    replacement[21..25].copy_from_slice(&900i32.to_be_bytes());
    fs::write(dir.path().join(PROCESS), &replacement).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), replacement);
    fs::write(dir.path().join(PROCESS), &old).unwrap();
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(dir.path().join(PROCESS)).unwrap(), target);
}

#[test]
fn history_uncertain_publication_retries_once_without_duplicate_error() {
    let dir = TestDir::new("history-target-retry");
    let store = store(&dir, false);
    store.dir.test_fail_next_publication_directory_sync(HISTORY).unwrap();
    assert!(store.record_unexpected_error("one accepted error").is_err());
    assert!(dir.path().join(HISTORY).is_file());
    store.dir.test_fail_next_publication_directory_sync(HISTORY).unwrap();
    assert!(store.read_history().is_err(), "visible target is not a durability acknowledgement");
    let recovered = store.read_history().unwrap();
    assert_eq!(recovered.incidents.len(), 1);
    assert_eq!(recovered.incidents[0].description.as_ref().unwrap().display(), "one accepted error");
    assert_eq!(store.read_history().unwrap().incidents, recovered.incidents);
    let reopened = RecordingIncidentStore::open(dir.path(), identity(false), TestPlatform::new(clock())).unwrap();
    assert_eq!(reopened.read_history().unwrap().incidents, recovered.incidents);
}

#[test]
fn history_retry_rejects_a_different_valid_publication_and_preserves_it() {
    let dir = TestDir::new("history-replaced");
    let store = store(&dir, false);
    store.dir.test_fail_next_publication_directory_sync(HISTORY).unwrap();
    assert!(store.record_unexpected_error("first accepted error").is_err());
    let target = fs::read(dir.path().join(HISTORY)).unwrap();
    let other = TestDir::new("history-replacement");
    let other_store = RecordingIncidentStore::open(other.path(), identity(false), TestPlatform::new(clock())).unwrap();
    other_store.record_unexpected_error("different error").unwrap();
    let replacement = fs::read(other.path().join(HISTORY)).unwrap();
    fs::write(dir.path().join(HISTORY), &replacement).unwrap();
    assert!(store.read_history().is_err());
    assert_eq!(fs::read(dir.path().join(HISTORY)).unwrap(), replacement);
    fs::write(dir.path().join(HISTORY), &target).unwrap();
    let rows = store.read_history().unwrap().incidents;
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].description.as_ref().unwrap().display(), "first accepted error");
}

#[test]
fn uncertain_first_arm_is_owned_by_retry_not_an_invisible_running_session() {
    let dir = TestDir::new("arm-uncertain");
    let store = store(&dir, false);
    store.dir.test_fail_next_publication_directory_sync(SESSION).unwrap();
    assert!(store.record_capture_started(false).is_err());
    assert!(dir.path().join(SESSION).is_file());
    let rows = store.read_history().unwrap().incidents;
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].kind, IncidentKind::UnexpectedShutdown);
    assert_eq!(rows[0].pid, identity(false).pid);
    assert_eq!(rows[0].capture_armed_at, clock().wall_ms);
    assert!(!dir.path().join(SESSION).exists());
    store.preflight_capture_start(None).unwrap();
    let next = store.record_capture_started(false).unwrap();
    store.preflight_capture_start(Some(&next)).unwrap();
}

#[test]
fn known_stop_uses_durable_removal_after_uncertain_disarm_publication() {
    let dir = TestDir::new("stop-disarm-uncertain");
    let store = store(&dir, false);
    let session = store.record_capture_started(false).unwrap();
    let mut stop = store.begin_owned_capture_stop(&session).unwrap();
    store.dir.test_fail_next_publication_directory_sync(SESSION).unwrap();
    assert!(matches!(store.complete_known_capture_stop(&mut stop), KnownCaptureStopResult::Durable));
    assert!(!dir.path().join(SESSION).exists());
    assert!(store.read_history().unwrap().incidents.is_empty());
    store.preflight_capture_start(None).unwrap();
}

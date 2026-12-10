mod support;
use support::*;

use reverb_core::incidents::{IncidentClock, IncidentKind, ProcessExitEvidence, ProcessIdentity, RecordingIncidentStore};
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::Path;

const PROCESS: &str = "app-process.bin";
const HISTORY: &str = "recording-incidents.bin";
const CURRENT: ProcessIdentity = ProcessIdentity {
    pid: 99, started_elapsed_ms: 100, started_wall_ms: 10_000, supports_exit_evidence: true,
};
// Released Java DataOutputStream format: RIP2, version, signed big-endian pid/wall.
const V1_OLD: [u8; 17] = [
    b'R', b'I', b'P', b'2', 1, 0, 0, 0, 7, 0, 0, 0, 0, 0, 0, 3, 232,
];
const V2_CURRENT: [u8; 21] = [
    b'R', b'I', b'P', b'2', 2, 0, 0, 0, 99, 0, 0, 0, 0, 0, 0, 39, 16, 0, 0, 0, 0,
];
const OLD_OWNER: [u8; 20] = [
    0, 0, 0, 7, 0, 0, 0, 0, 0, 0, 3, 232, 0, 0, 0, 0, 0, 0, 7, 208,
];
const NEW_OWNER: [u8; 20] = [
    0, 0, 0, 8, 0, 0, 0, 0, 0, 0, 3, 232, 0, 0, 0, 0, 0, 0, 35, 40,
];

fn platform() -> TestPlatform {
    TestPlatform::new(IncidentClock {
        wall_ms: 11_000, elapsed_ms: 1_100, boot_count: 1, package_last_update_ms: 1,
    })
}

fn owner(pid: i32, started: i64, ended: i64) -> [u8; 20] {
    let mut bytes = [0; 20];
    bytes[..4].copy_from_slice(&pid.to_be_bytes());
    bytes[4..12].copy_from_slice(&started.to_be_bytes());
    bytes[12..].copy_from_slice(&ended.to_be_bytes());
    bytes
}

fn v2(owners: &[[u8; 20]]) -> Vec<u8> {
    let mut bytes = V2_CURRENT.to_vec();
    bytes[17..21].copy_from_slice(&i32::try_from(owners.len()).unwrap().to_be_bytes());
    for row in owners { bytes.extend_from_slice(row); }
    bytes
}

fn no_publication_debris(root: &Path) {
    assert!(!root.join("app-process.bin.new").exists());
    assert!(!root.join("app-process.bin.bak").exists());
}

// The large legacy payload is written only when this regression is eventually run;
// no checked-in blob or fixture-generation command is needed. Memory stays bounded.
fn write_large_v2(path: &Path, discarded: usize, last: [u8; 20]) -> io::Result<()> {
    let mut output = BufWriter::new(File::create(path)?);
    let mut header = V2_CURRENT;
    header[17..].copy_from_slice(&i32::try_from(discarded + 33).unwrap().to_be_bytes());
    output.write_all(&header)?;
    let block = OLD_OWNER.repeat(1024);
    for _ in 0..discarded / 1024 { output.write_all(&block)?; }
    for _ in 0..discarded % 1024 { output.write_all(&OLD_OWNER)?; }
    for _ in 0..32 { output.write_all(&NEW_OWNER)?; }
    output.write_all(&last)?;
    output.flush()?;
    output.get_ref().sync_all()
}

#[test]
fn legacy_v1_enqueues_the_previous_process_once_and_writes_v2() {
    let dir = TestDir::new("process-v1-migration");
    let path = dir.path().join(PROCESS);
    fs::write(&path, V1_OLD).unwrap();
    let platform = platform();
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform.clone()).unwrap();
    let expected = v2(&[owner(7, 1_000, 10_000)]);
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), expected);
    let snapshot = store.read_history().unwrap();
    assert!(snapshot.pending_app_evidence);
    assert!(snapshot.incidents.is_empty());
    drop(store);
    let reopened = RecordingIncidentStore::open(dir.path(), CURRENT, platform).unwrap();
    assert!(reopened.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), expected, "reopening must not enqueue the old marker twice");
    no_publication_debris(dir.path());
}

#[test]
fn legacy_v1_of_this_process_is_not_rewritten_or_misread_as_v2() {
    let dir = TestDir::new("process-v1-current");
    let path = dir.path().join(PROCESS);
    let mut bytes = V2_CURRENT[..17].to_vec();
    bytes[4] = 1;
    fs::write(&path, &bytes).unwrap();
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
    assert!(!store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(path).unwrap(), bytes);
    assert!(!dir.path().join(HISTORY).exists());
}

#[test]
fn bounded_v2_keeps_wire_order_and_retains_unresolved_owners() {
    for count in [0, 1, 32] {
        let dir = TestDir::new("process-v2-bounded");
        let rows: Vec<_> = (0..count).rev().map(|i| owner(20 + i, 1_000, 5_000 + i64::from(i))).collect();
        let bytes = v2(&rows);
        let path = dir.path().join(PROCESS);
        fs::write(&path, &bytes).unwrap();
        let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
        // Repeated passes must not rotate or evict a queue just because evidence is absent.
        for _ in 0..5 {
            assert_eq!(store.recover_unexpected_process_exit().unwrap(), count != 0);
            assert_eq!(fs::read(&path).unwrap(), bytes);
        }
        no_publication_debris(dir.path());
    }
}

#[test]
fn oversized_rotated_v2_compacts_by_age_not_file_position() {
    let dir = TestDir::new("process-v2-compaction");
    let mut ascending = Vec::new();
    for ended in [5_000, 6_000] {
        for started in [1_000, 1_100, 1_200, 1_300] {
            for pid in [29, 30, 31, 32] { ascending.push(owner(pid, started, ended)); }
        }
    }
    let mut rotated: Vec<_> = ascending.iter().rev().copied().collect();
    rotated.push(OLD_OWNER); // The newest wire position is the oldest exit owner.
    let path = dir.path().join(PROCESS);
    fs::write(&path, v2(&rotated)).unwrap();
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), v2(&ascending));
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), v2(&ascending));
    no_publication_debris(dir.path());
}

#[test]
fn streaming_over_sixteen_mib_validates_even_the_last_discarded_owner() {
    let dir = TestDir::new("process-v2-streaming");
    let path = dir.path().join(PROCESS);
    let invalid_oldest = owner(7, 1_000, 0);
    write_large_v2(&path, 840_000, invalid_oldest).unwrap();
    let length = fs::metadata(&path).unwrap().len();
    assert!(length > 16 * 1024 * 1024);
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
    assert_eq!(store.recover_unexpected_process_exit().unwrap_err().kind(), io::ErrorKind::InvalidData);
    assert_eq!(fs::metadata(&path).unwrap().len(), length, "corruption cannot authorize compaction");
    let mut file = OpenOptions::new().read(true).write(true).open(&path).unwrap();
    file.seek(SeekFrom::End(-20)).unwrap();
    let mut tail = [0; 20];
    file.read_exact(&mut tail).unwrap();
    assert_eq!(tail, invalid_oldest);
    no_publication_debris(dir.path());
    assert!(!dir.path().join(HISTORY).exists());
    // Repair only the deliberately invalid last owner, retaining the >16 MiB input.
    file.seek(SeekFrom::End(-20)).unwrap();
    file.write_all(&OLD_OWNER).unwrap();
    file.write_all(&[0xff]).unwrap();
    file.sync_all().unwrap();
    assert!(store.recover_unexpected_process_exit().is_err(), "large valid prefix plus trailing byte is still corrupt");
    assert_eq!(fs::metadata(&path).unwrap().len(), length + 1);
    file.set_len(length).unwrap();
    file.sync_all().unwrap();
    drop(file);
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), v2(&[NEW_OWNER; 32]));
    no_publication_debris(dir.path());
}

#[test]
fn corrupt_process_payloads_are_preserved_not_treated_as_absent() {
    let valid = v2(&[OLD_OWNER]);
    let mut v1_trailing = V1_OLD.to_vec();
    v1_trailing.push(0);
    let mut v2_trailing = valid.clone();
    v2_trailing.push(0);
    let mut negative_count = V2_CURRENT;
    negative_count[17..].copy_from_slice(&(-1i32).to_be_bytes());
    let mut impossible_length = V2_CURRENT;
    impossible_length[17..].copy_from_slice(&i32::MAX.to_be_bytes());
    let mut unknown_version = V2_CURRENT;
    unknown_version[4] = 3;
    let mut invalid_current = V2_CURRENT;
    invalid_current[5..9].fill(0);
    let cases = [
        V1_OLD[..16].to_vec(), v1_trailing, valid[..valid.len() - 1].to_vec(), v2_trailing,
        negative_count.to_vec(), impossible_length.to_vec(), unknown_version.to_vec(), invalid_current.to_vec(),
    ];
    for bytes in cases {
        let dir = TestDir::new("process-wire-corrupt");
        let path = dir.path().join(PROCESS);
        fs::write(&path, &bytes).unwrap();
        let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
        assert!(store.recover_unexpected_process_exit().is_err());
        assert_eq!(fs::read(&path).unwrap(), bytes);
        assert!(store.recover_unexpected_process_exit().is_err(), "retry cannot bless corrupt state");
        assert_eq!(fs::read(&path).unwrap(), bytes);
        assert!(!dir.path().join(HISTORY).exists());
        no_publication_debris(dir.path());
    }
}

#[test]
fn invalid_evicted_marker_fields_fail_closed_before_compaction() {
    for invalid in [owner(0, 1_000, 2_000), owner(7, 0, 2_000), owner(7, 1_000, 0)] {
        let dir = TestDir::new("process-invalid-eviction");
        let mut rows = vec![NEW_OWNER; 32];
        rows.push(invalid);
        let bytes = v2(&rows);
        let path = dir.path().join(PROCESS);
        fs::write(&path, &bytes).unwrap();
        let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform()).unwrap();
        assert_eq!(store.recover_unexpected_process_exit().unwrap_err().kind(), io::ErrorKind::InvalidData);
        assert_eq!(fs::read(path).unwrap(), bytes);
        no_publication_debris(dir.path());
    }
}

fn exit(pid: i32, reason: i32) -> ProcessExitEvidence {
    ProcessExitEvidence {
        pid, timestamp_ms: 1_500, reason, status: 0, importance: 100,
        pss_kb: 20, rss_kb: 30, description: Some("legacy process exit".into()),
    }
}

#[test]
fn legacy_owner_evidence_publishes_one_incident_before_retirement() {
    let dir = TestDir::new("process-evidence");
    let path = dir.path().join(PROCESS);
    fs::write(&path, v2(&[OLD_OWNER])).unwrap();
    let platform = platform();
    platform.set_evidence(vec![exit(7, 4)]);
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform.clone()).unwrap();
    assert!(!store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), V2_CURRENT);
    let snapshot = store.read_history().unwrap();
    assert!(!snapshot.pending_app_evidence);
    assert_eq!(snapshot.incidents.len(), 1);
    let row = &snapshot.incidents[0];
    assert_eq!((row.kind, row.pid, row.process_started_at, row.occurred_at, row.exit_reason),
        (IncidentKind::UnexpectedError, 7, 1_000, 1_500, 4));
    drop(store);
    let reopened = RecordingIncidentStore::open(dir.path(), CURRENT, platform).unwrap();
    assert_eq!(reopened.read_history().unwrap().incidents, snapshot.incidents);
}

#[test]
fn checked_retirement_rejects_changed_process_bytes_then_retries_new_snapshot() {
    let dir = TestDir::new("process-checked-conflict");
    let path = dir.path().join(PROCESS);
    fs::write(&path, v2(&[OLD_OWNER])).unwrap();
    let replacement = v2(&[NEW_OWNER]);
    let platform = platform();
    platform.set_evidence(vec![exit(7, 3)]); // Modeled clean exit: no history write obscures the process CAS.
    let changed_path = path.clone();
    let changed_bytes = replacement.clone();
    platform.on_exit_query_once(move |pid| {
        assert_eq!(pid, 7);
        fs::write(&changed_path, &changed_bytes).unwrap();
    });
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform.clone()).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    assert_eq!(fs::read(&path).unwrap(), replacement, "stale retirement cannot erase another owner");
    assert!(!dir.path().join(HISTORY).exists());
    no_publication_debris(dir.path());
    platform.set_evidence(Vec::new());
    assert!(store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(&path).unwrap(), replacement);
    platform.set_evidence(vec![exit(8, 4)]);
    assert!(!store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(path).unwrap(), V2_CURRENT);
    let snapshot = store.read_history().unwrap();
    assert_eq!(snapshot.incidents.len(), 1);
    assert_eq!(snapshot.incidents[0].pid, 8);
}

#[test]
fn failed_checked_retirement_preserves_owners_until_backing_is_available() {
    let dir = TestDir::new("process-checked-unavailable");
    let path = dir.path().join(PROCESS);
    let original = v2(&[OLD_OWNER]);
    fs::write(&path, &original).unwrap();
    let platform = platform();
    platform.set_evidence(vec![exit(7, 3)]);
    let pending = dir.path().join("app-process.bin.new");
    let obstruction = pending.clone();
    platform.on_exit_query_once(move |_| fs::create_dir(&obstruction).unwrap());
    let store = RecordingIncidentStore::open(dir.path(), CURRENT, platform).unwrap();
    assert!(store.recover_unexpected_process_exit().is_err());
    assert_eq!(fs::read(&path).unwrap(), original);
    assert!(pending.is_dir(), "unavailable backing must not be deleted as a failed owned write");
    assert!(!dir.path().join(HISTORY).exists());
    fs::remove_dir(pending).unwrap(); // Remove only this test's deliberately created obstruction.
    assert!(!store.recover_unexpected_process_exit().unwrap());
    assert_eq!(fs::read(path).unwrap(), V2_CURRENT);
    no_publication_debris(dir.path());
}

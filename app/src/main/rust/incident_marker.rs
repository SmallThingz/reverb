//! Fixed-width RIS/Pending marker tail, separate from Android AtomicFile,
//! process identity and publication barriers.
use crate::jni::{Env, Object};

const LEGACY: usize = 37;
const CURRENT: usize = 41;
const WORDS: usize = 7;

fn encode(armed: bool, pid: i32, elapsed: i64, started: i64, armed_elapsed: i64,
    package_update: i64, boot: i32) -> [u8; CURRENT] {
    let mut bytes = [0; CURRENT];
    bytes[0] = u8::from(armed);
    bytes[1..5].copy_from_slice(&pid.to_be_bytes());
    for (index, value) in [elapsed, started, armed_elapsed, package_update].into_iter().enumerate() {
        let start = 5 + index * 8;
        bytes[start..start + 8].copy_from_slice(&value.to_be_bytes());
    }
    bytes[37..41].copy_from_slice(&boot.to_be_bytes());
    bytes
}

fn decode(bytes: &[u8; CURRENT], has_boot: bool) -> Option<[i64; WORDS]> {
    let mut fields = [0; WORDS];
    fields[0] = i64::from(bytes[0] != 0);
    fields[1] = i64::from(i32::from_be_bytes(bytes[1..5].try_into().ok()?));
    for (field, word) in fields[2..6].iter_mut().zip(bytes[5..37].chunks_exact(8)) {
        *field = i64::from_be_bytes(word.try_into().ok()?);
    }
    fields[6] = if has_boot { i64::from(i32::from_be_bytes(bytes[37..].try_into().ok()?)) } else { -1 };
    if fields[1] <= 0 || fields[2] < 0 || fields[3] <= 0 || fields[4] < 0 || fields[6] < -1 {
        return None;
    }
    Some(fields)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_encode(
    env: Env, _receiver: Object, buffer: Object, armed: u8, pid: i32,
    elapsed: i64, started: i64, armed_elapsed: i64, package_update: i64, boot: i32,
) -> u8 {
    let jni = &**env;
    if buffer.is_null() || (jni.get_array_length)(env, buffer) != CURRENT as i32 { return 0; }
    let bytes = encode(armed != 0, pid, elapsed, started, armed_elapsed, package_update, boot);
    (jni.set_byte_region)(env, buffer, 0, CURRENT as i32, bytes.as_ptr().cast());
    u8::from((jni.exception_check)(env) == 0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_decode(
    env: Env, _receiver: Object, buffer: Object, has_boot: u8, output: Object,
) -> u8 {
    let jni = &**env;
    if buffer.is_null() || output.is_null() || (jni.get_array_length)(env, buffer) != CURRENT as i32 ||
        (jni.get_array_length)(env, output) != WORDS as i32
    { return 0; }
    let mut bytes = [0; CURRENT];
    let length = if has_boot != 0 { CURRENT } else { LEGACY };
    (jni.get_byte_region)(env, buffer, 0, length as i32, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0 { return 0; }
    let Some(fields) = decode(&bytes, has_boot != 0) else { return 0 };
    (jni.set_long_region)(env, output, 0, WORDS as i32, fields.as_ptr());
    u8::from((jni.exception_check)(env) == 0)
}

// Legacy app-process queues can exceed today's bounded shortlist. Android's
// adapter still hashes every original row and verifies EOF, not just the winners.
const KEEP_OWNERS: usize = 32;
const OWNER_BYTES: usize = 20;
const OWNERS_PER_BLOCK: usize = 64;
type Owner = [i64; 3];

fn key(owner: &Owner) -> (i64, i64, i64) {
    (owner[2], owner[1], owner[0])
}

fn newest_process_owners(
    wire: &[u8], retained: &mut [Owner; KEEP_OWNERS], mut count: usize,
) -> Option<usize> {
    if count > retained.len() || wire.len() % OWNER_BYTES != 0 { return None; }
    for row in wire.chunks_exact(OWNER_BYTES) {
        let pid = i64::from(i32::from_be_bytes(row[..4].try_into().ok()?));
        let started = i64::from_be_bytes(row[4..12].try_into().ok()?);
        let ended = i64::from_be_bytes(row[12..].try_into().ok()?);
        if pid <= 0 || started <= 0 || ended <= 0 { return None; }
        let owner = [pid, started, ended];
        if count == KEEP_OWNERS {
            if key(&owner) <= key(&retained[0]) { continue; }
            retained.copy_within(1..count, 0);
            count -= 1;
        }
        let index = retained[..count].partition_point(|row| key(row) <= key(&owner));
        retained.copy_within(index..count, index + 1);
        retained[index] = owner;
        count += 1;
    }
    Some(count)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_selectProcessOwners(
    env: Env, _receiver: Object, block: Object, rows: i32, output: Object, previous: i32,
) -> i32 {
    let jni = &**env;
    if block.is_null() || output.is_null() || !(1..=OWNERS_PER_BLOCK as i32).contains(&rows) ||
        !(0..=KEEP_OWNERS as i32).contains(&previous) ||
        (jni.get_array_length)(env, block) != (OWNERS_PER_BLOCK * OWNER_BYTES) as i32 ||
        (jni.get_array_length)(env, output) != (KEEP_OWNERS * 3) as i32
    { return -1; }
    let mut bytes = [0u8; OWNERS_PER_BLOCK * OWNER_BYTES];
    let mut retained = [[0i64; 3]; KEEP_OWNERS];
    let length = rows * OWNER_BYTES as i32;
    (jni.get_byte_region)(env, block, 0, length, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0 { return -1; }
    if previous != 0 {
        (jni.get_long_region)(env, output, 0, previous * 3, retained.as_mut_ptr().cast());
        if (jni.exception_check)(env) != 0 { return -1; }
    }
    let Some(count) = newest_process_owners(&bytes[..length as usize], &mut retained, previous as usize)
        else { return -1 };
    (jni.set_long_region)(env, output, 0, (count * 3) as i32, retained.as_ptr().cast());
    if (jni.exception_check)(env) == 0 { count as i32 } else { -1 }
}

struct IncidentIdentity {
    kind: i32,
    pid: i32,
    started: i64,
    armed: i64,
    occurred: i64,
    observation: i64,
}

impl IncidentIdentity {
    fn has_capture_session(&self) -> bool { self.pid > 0 && self.armed > 0 }
}

fn matches(left: &IncidentIdentity, right: &IncidentIdentity) -> i32 {
    const ERROR: i32 = 2;
    const OBSERVATION: i32 = 3;
    let process_matches = left.started <= 0 || right.started <= 0 || left.started == right.started;
    let same_session = left.kind != OBSERVATION && right.kind != OBSERVATION &&
        left.has_capture_session() && left.pid == right.pid && left.armed == right.armed && process_matches;
    let shared_reference = if left.kind != right.kind {
        false
    } else if left.kind == OBSERVATION {
        left.pid == right.pid && left.started == right.started && left.observation > 0 &&
            left.observation == right.observation
    } else if same_session {
        true
    } else if left.kind == ERROR && ((!process_matches) ||
        (left.pid > 0 && right.pid > 0 && left.pid != right.pid))
    {
        false
    } else {
        // Only a legacy record can fall back to the exact occurrence time.
        !(left.has_capture_session() && right.has_capture_session()) && left.occurred == right.occurred
    };
    let exact = shared_reference && left.pid == right.pid && left.started == right.started &&
        left.armed == right.armed && left.occurred == right.occurred;
    i32::from(same_session) | (i32::from(shared_reference) << 1) | (i32::from(exact) << 2)
}

#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_matchIncident(
    _env: Env, _receiver: Object, left_kind: i32, left_pid: i32, left_started: i64, left_armed: i64,
    left_occurred: i64, left_observation: i64, right_kind: i32, right_pid: i32,
    right_started: i64, right_armed: i64, right_occurred: i64, right_observation: i64,
) -> i32 {
    matches(
        &IncidentIdentity { kind: left_kind, pid: left_pid, started: left_started, armed: left_armed,
            occurred: left_occurred, observation: left_observation },
        &IncidentIdentity { kind: right_kind, pid: right_pid, started: right_started, armed: right_armed,
            occurred: right_occurred, observation: right_observation },
    )
}

// The first proof runs before pass zero. A failed proof can still own an armed
// marker; a pending queue needs only ExitInfo. Even a settled capture must
// allow the independent process marker to be published on pass zero.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_startupPass(
    _: Env, _: Object, pass: i32, capture: i32, process_pending: u8,
) -> i32 {
    if !(0..=5).contains(&pass) || (pass > 0 && capture == 0 && process_pending == 0) {
        return 0;
    }
    let delay = if pass == 0 { 0 } else { 500 << (pass - 1) };
    let action = match capture {
        0 => 0, // Skip the capture absence barrier.
        1 => 1, // Inspect pending exits.
        _ => 2, // Retry full marker proof.
    };
    // A nonzero process token distinguishes immediate process-only work from stop.
    (delay << 8) | 4 | action | if pass == 5 { 8 } else { 0 }
}

// Six-bit fields: successor in the original queue, then up to eight ordered
// 1-based slots. One call selects all slots without allocation. The adapter
// commits the compacted cursor only after any retirement write succeeds.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_processSweep(
    _: Env, _: Object, count: i32, cursor: i32,
) -> i64 {
    if !(1..=KEEP_OWNERS as i32).contains(&count) || cursor < 0 {
        return 0;
    }
    let mut next = cursor % count;
    let mut visits = 0;
    for slot in 1..=count.min(8) {
        visits |= i64::from(next + 1) << (6 * slot);
        next = (next + 1) % count;
    }
    visits | i64::from(next)
}

// ApplicationExitInfo for an unarmed process only. Armed capture publishes
// every observed interruption, including UNKNOWN and normal process exits.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_unexpectedAppExit(
    _: Env, _: Object, reason: i32, status: i32,
) -> u8 {
    u8::from(match reason {
        4..=7 | 18 => true, // crash, native crash, ANR, initialization failure, anomaly
        2 => matches!(status, 4 | 6..=8 | 11), // SIGILL, SIGABRT, SIGBUS, SIGFPE, SIGSEGV
        _ => false,
    })
}

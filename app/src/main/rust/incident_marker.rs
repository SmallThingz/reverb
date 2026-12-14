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

// RIP1 pending capture owners. The marker grew a boot count in v3; v1
// has no known-dead boundary. Neither missing field can be inferred.
const BLOCK: usize = 16;
const PENDING_WORDS: usize = WORDS + 2;
const MAX_ROW: usize = CURRENT + 16;
const HEADER: usize = 7;

fn pending_width(version: i32) -> Option<usize> {
    match version {
        1 => Some(LEGACY + 8),
        2 => Some(LEGACY + 16),
        3 => Some(MAX_ROW),
        _ => None,
    }
}

// Return version:8, bytes per record:8, unsigned count:16. A write always
// emits the current schema; the caller retains exact EOF and fsync ownership.
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_pendingHeader(
    env: Env, _: Object, bytes: Object, write_count: i32, max: i32,
) -> i32 {
    let jni = &**env;
    if bytes.is_null() || (jni.get_array_length)(env, bytes) != HEADER as i32 { return -1; }
    let mut header = *b"RIP1\x03\0\0";
    if write_count == -1 {
        (jni.get_byte_region)(env, bytes, 0, HEADER as i32, header.as_mut_ptr().cast());
        if (jni.exception_check)(env) != 0 || &header[..4] != b"RIP1" { return -1; }
    } else {
        let Ok(count) = u16::try_from(write_count) else { return -3 };
        header[5..].copy_from_slice(&count.to_be_bytes());
    }
    let version = i32::from(header[4]);
    let Some(width) = pending_width(version) else { return -2 };
    let count = i32::from(u16::from_be_bytes([header[5], header[6]]));
    if count > max { return -3; }
    if write_count != -1 {
        (jni.set_byte_region)(env, bytes, 0, HEADER as i32, header.as_ptr().cast());
        if (jni.exception_check)(env) != 0 { return -1; }
    }
    version << 24 | (width as i32) << 16 | count
}

fn pending_record(bytes: &mut [u8], words: &mut [i64], version: i32, write: bool) -> bool {
    if write {
        if words[8] < 0 { return false; }
        bytes[..CURRENT].copy_from_slice(&encode(words[0] != 0, words[1] as i32, words[2],
            words[3], words[4], words[5], words[6] as i32));
        bytes[CURRENT..CURRENT + 8].copy_from_slice(&words[7].to_be_bytes());
        bytes[CURRENT + 8..].copy_from_slice(&words[8].to_be_bytes());
    } else {
        let len = if version == 3 { CURRENT } else { LEGACY };
        let mut marker = [0; CURRENT];
        marker[..len].copy_from_slice(&bytes[..len]);
        let Some(fields) = decode(&marker, version == 3) else { return false };
        words[..WORDS].copy_from_slice(&fields);
        for (dst, src) in words[WORDS..].iter_mut().zip(bytes[len..].chunks_exact(8)) {
            let mut word = [0; 8];
            word.copy_from_slice(src);
            *dst = i64::from_be_bytes(word);
        }
        if version == 1 { words[8] = 0; }
        if words[8] < 0 { return false; }
    }
    true
}

// No array pinning or heap allocation. Validate every row in the block
// before publishing any output to the JVM, including the final short block.
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_pendingBlock(
    env: Env, _: Object, wire: Object, fields: Object, version: i32, count: i32, encode: u8,
) -> u8 {
    let Some(width) = pending_width(version) else { return 0 };
    let write = encode != 0;
    if (write && version != 3) || !(1..=BLOCK as i32).contains(&count) ||
        wire.is_null() || fields.is_null() { return 0; }
    let jni = &**env;
    let len = count * width as i32;
    let n = count * PENDING_WORDS as i32;
    if (jni.get_array_length)(env, wire) < len || (jni.get_array_length)(env, fields) < n { return 0; }
    let mut bytes = [0u8; MAX_ROW * BLOCK];
    let mut words = [0i64; PENDING_WORDS * BLOCK];
    if write {
        (jni.get_long_region)(env, fields, 0, n, words.as_mut_ptr());
    } else {
        (jni.get_byte_region)(env, wire, 0, len, bytes.as_mut_ptr().cast());
    }
    if (jni.exception_check)(env) != 0 { return 0; }
    let rows = bytes[..len as usize].chunks_exact_mut(width);
    for (row, values) in rows.zip(words.chunks_exact_mut(PENDING_WORDS)) {
        if !pending_record(row, values, version, write) { return 0; }
    }
    if write {
        (jni.set_byte_region)(env, wire, 0, len, bytes.as_ptr().cast());
    } else {
        (jni.set_long_region)(env, fields, 0, n, words.as_ptr());
    }
    u8::from((jni.exception_check)(env) == 0)
}

//! Fixed-width RIS/Pending marker tail, separate from Android AtomicFile,
//! process identity and publication barriers.
use crate::jni::{Env, Object, Value};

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
        let owner = process_owner(row)?;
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

// The Kotlin owner keeps AtomicFile, descriptor identity and exact EOF. Rust
// owns RIP2 framing and all records; only oversized v2 calls platform SHA-256.
const PROCESS_HEADER: usize = 21;
const PROCESS_BLOCK: usize = OWNERS_PER_BLOCK * OWNER_BYTES;
const PROCESS_FIELDS: usize = 4; // version, pid, start time, retained count
const DIGEST_WORDS: usize = 4;

fn process_marker(bytes: &[u8]) -> Option<(i32, i64)> {
    let pid = i32::from_be_bytes(bytes.get(..4)?.try_into().ok()?);
    let started = i64::from_be_bytes(bytes.get(4..12)?.try_into().ok()?);
    (pid > 0 && started > 0).then_some((pid, started))
}

fn process_owner(bytes: &[u8]) -> Option<Owner> {
    let (pid, started) = process_marker(bytes)?;
    let ended = i64::from_be_bytes(bytes.get(12..20)?.try_into().ok()?);
    (ended > 0).then_some([i64::from(pid), started, ended])
}

struct ProcessStream {
    env: Env,
    stream: Object,
    method: Object,
}

impl ProcessStream {
    unsafe fn new(env: Env, stream: Object, name: &core::ffi::CStr) -> Option<Self> {
        let j = &**env;
        if stream.is_null() { return None; }
        let class = (j.get_object_class)(env, stream);
        if class.is_null() { return None; }
        let method = (j.get_method_id)(env, class, name.as_ptr(), c"([BII)V".as_ptr());
        (!method.is_null()).then_some(Self { env, stream, method })
    }

    unsafe fn run(&self, buffer: Object, size: usize) -> Option<()> {
        let j = &**self.env;
        let args = [Value { object: buffer }, Value { int: 0 }, Value { int: size as i32 }];
        (j.call_void_a)(self.env, self.stream, self.method, args.as_ptr());
        ((j.exception_check)(self.env) == 0).then_some(())
    }

    unsafe fn read(&self, buffer: Object, bytes: &mut [u8]) -> Option<()> {
        self.run(buffer, bytes.len())?;
        let j = &**self.env;
        (j.get_byte_region)(self.env, buffer, 0, bytes.len() as i32, bytes.as_mut_ptr().cast());
        ((j.exception_check)(self.env) == 0).then_some(())
    }
}

struct ProcessDigest {
    object: Object,
    update: Object,
    finish: Object,
}

impl ProcessDigest {
    unsafe fn new(env: Env) -> Option<Self> {
        let j = &**env;
        let class = (j.find_class)(env, c"java/security/MessageDigest".as_ptr());
        if class.is_null() { return None; }
        let factory = (j.get_static_method_id)(env, class, c"getInstance".as_ptr(),
            c"(Ljava/lang/String;)Ljava/security/MessageDigest;".as_ptr());
        if factory.is_null() { return None; }
        let update = (j.get_method_id)(env, class, c"update".as_ptr(), c"([BII)V".as_ptr());
        if update.is_null() { return None; }
        let finish = (j.get_method_id)(env, class, c"digest".as_ptr(), c"()[B".as_ptr());
        if finish.is_null() { return None; }
        let algorithm = [83u16, 72, 65, 45, 50, 53, 54]; // SHA-256
        let name = (j.new_string)(env, algorithm.as_ptr(), algorithm.len() as i32);
        if name.is_null() { return None; }
        let object = (j.call_static_object_method_a)(env, class, factory, &Value { object: name });
        if (j.exception_check)(env) != 0 || object.is_null() { return None; }
        Some(Self { object, update, finish })
    }

    unsafe fn update(&self, env: Env, buffer: Object, size: usize) -> Option<()> {
        let j = &**env;
        let args = [Value { object: buffer }, Value { int: 0 }, Value { int: size as i32 }];
        (j.call_void_a)(env, self.object, self.update, args.as_ptr());
        ((j.exception_check)(env) == 0).then_some(())
    }

    unsafe fn finish(self, env: Env, out: &mut [i64]) -> Option<()> {
        let j = &**env;
        let raw = (j.call_object_method_a)(env, self.object, self.finish, core::ptr::null());
        if (j.exception_check)(env) != 0 || raw.is_null() { return None; }
        let mut bytes = [0u8; DIGEST_WORDS * 8];
        if (j.get_array_length)(env, raw) != bytes.len() as i32 { return None; }
        (j.get_byte_region)(env, raw, 0, bytes.len() as i32, bytes.as_mut_ptr().cast());
        if (j.exception_check)(env) != 0 { return None; }
        for (word, bytes) in out.iter_mut().zip(bytes.chunks_exact(8)) {
            *word = i64::from_be_bytes(bytes.try_into().ok()?);
        }
        Some(())
    }
}

unsafe fn read_process_state(env: Env, stream: Object) -> Option<Object> {
    let j = &**env;
    let input = ProcessStream::new(env, stream, c"readFully")?;
    let header = (j.new_byte_array)(env, 12);
    if header.is_null() { return None; }
    let mut bytes = [0; PROCESS_BLOCK];
    input.read(header, &mut bytes[..5])?;
    if &bytes[..4] != b"RIP2" || !matches!(bytes[4], 1 | 2) { return None; }
    let version = bytes[4];
    input.read(header, &mut bytes[..12])?;
    let (pid, started) = process_marker(&bytes[..12])?;
    let count = if version == 1 { 0 } else {
        input.read(header, &mut bytes[..4])?;
        usize::try_from(i32::from_be_bytes(bytes[..4].try_into().ok()?)).ok()?
    };
    let mut owners = [[0; 3]; KEEP_OWNERS];
    let mut digest = if count > KEEP_OWNERS { Some(ProcessDigest::new(env)?) } else { None };
    let mut kept = 0;
    if count != 0 {
        let buffer = (j.new_byte_array)(env, (count.min(OWNERS_PER_BLOCK) * OWNER_BYTES) as i32);
        if buffer.is_null() { return None; }
        let mut remaining = count;
        while remaining != 0 {
            let rows = remaining.min(OWNERS_PER_BLOCK);
            let data = &mut bytes[..rows * OWNER_BYTES];
            input.read(buffer, data)?;
            if let Some(sha) = &digest {
                sha.update(env, buffer, data.len())?;
                kept = newest_process_owners(data, &mut owners, kept)?;
            } else {
                for (dst, row) in owners.iter_mut().zip(data.chunks_exact(OWNER_BYTES)) {
                    *dst = process_owner(row)?;
                }
                kept = rows;
            }
            remaining -= rows;
        }
    }
    let length = PROCESS_FIELDS + kept * 3 + if digest.is_some() { DIGEST_WORDS } else { 0 };
    let mut result = [0; PROCESS_FIELDS + KEEP_OWNERS * 3 + DIGEST_WORDS];
    result[..PROCESS_FIELDS].copy_from_slice(&[i64::from(version), i64::from(pid), started, kept as i64]);
    for (out, owner) in result[PROCESS_FIELDS..].chunks_exact_mut(3).zip(owners.iter().take(kept)) {
        out.copy_from_slice(owner);
    }
    if let Some(sha) = digest.take() { sha.finish(env, &mut result[length - DIGEST_WORDS..])?; }
    let array = (j.new_long_array)(env, length as i32);
    if array.is_null() { return None; }
    (j.set_long_region)(env, array, 0, length as i32, result.as_ptr());
    ((j.exception_check)(env) == 0).then_some(array)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_readProcessState(
    env: Env, _: Object, stream: Object,
) -> Object {
    read_process_state(env, stream).unwrap_or(core::ptr::null_mut())
}

unsafe fn write_process_state(env: Env, stream: Object, pid: i32, started: i64, owners: Object) -> Option<()> {
    let j = &**env;
    if owners.is_null() { return None; }
    let fields = (j.get_array_length)(env, owners) as usize;
    if fields > KEEP_OWNERS * 3 || fields % 3 != 0 { return None; }
    let count = fields / 3;
    let mut rows = [0i64; KEEP_OWNERS * 3];
    (j.get_long_region)(env, owners, 0, fields as i32, rows.as_mut_ptr());
    if (j.exception_check)(env) != 0 { return None; }
    // Preserve the old writer's permissive marker fields; readers validate.
    let mut bytes = [0u8; PROCESS_HEADER + KEEP_OWNERS * OWNER_BYTES];
    bytes[..5].copy_from_slice(b"RIP2\x02");
    bytes[5..9].copy_from_slice(&pid.to_be_bytes());
    bytes[9..17].copy_from_slice(&started.to_be_bytes());
    bytes[17..21].copy_from_slice(&(count as i32).to_be_bytes());
    for (out, row) in bytes[PROCESS_HEADER..].chunks_exact_mut(OWNER_BYTES).zip(rows[..fields].chunks_exact(3)) {
        out[..4].copy_from_slice(&(row[0] as i32).to_be_bytes());
        out[4..12].copy_from_slice(&row[1].to_be_bytes());
        out[12..].copy_from_slice(&row[2].to_be_bytes());
    }
    let length = PROCESS_HEADER + count * OWNER_BYTES;
    let buffer = (j.new_byte_array)(env, length as i32);
    if buffer.is_null() { return None; }
    (j.set_byte_region)(env, buffer, 0, length as i32, bytes.as_ptr().cast());
    if (j.exception_check)(env) != 0 { return None; }
    ProcessStream::new(env, stream, c"write")?.run(buffer, length)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RecordingMarkerWire_writeProcessState(
    env: Env, _: Object, stream: Object, pid: i32, started: i64, owners: Object,
) -> u8 {
    u8::from(write_process_state(env, stream, pid, started, owners).is_some())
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

//! Retention v1 wire format and the authority rules that protect existing audio.
//! Android owns SHA-256, AtomicFile, fsync, descriptor identity and preference I/O.
use crate::capture_writer::chunk_crc;
use crate::jni::{Env, Object};

const MAGIC: i32 = 0x5254524e;
const VERSION: i32 = 1;
const PAYLOAD: usize = 44;
const FILE: usize = 48;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionBytes"]
pub unsafe extern "system" fn encode(
    env: Env,
    _: Object,
    mode: i32,
    one_time: i64,
    one_size: i64,
    loop_time: i64,
    loop_size: i64,
    journal: u8,
) -> Object {
    let fields = [one_time, one_size, loop_time, loop_size];
    if !(0..=1).contains(&mode) || fields.iter().any(|&v| v < 0) {
        return core::ptr::null_mut();
    }
    let mut bytes = [0; FILE];
    bytes[..4].copy_from_slice(&MAGIC.to_le_bytes());
    bytes[4..8].copy_from_slice(&VERSION.to_le_bytes());
    bytes[8..12].copy_from_slice(&mode.to_le_bytes());
    for (slot, value) in bytes[12..PAYLOAD].chunks_exact_mut(8).zip(fields) {
        slot.copy_from_slice(&value.to_le_bytes());
    }
    if journal == 0 {
        return super::copy_policy(env, &bytes[..PAYLOAD]);
    }
    let crc = chunk_crc(&bytes[..PAYLOAD]);
    bytes[PAYLOAD..].copy_from_slice(&crc.to_le_bytes());
    super::copy_policy(env, &bytes)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_readRetention"]
pub unsafe extern "system" fn decode(env: Env, _: Object, input: Object, values: Object) -> i32 {
    let jni = &**env;
    if input.is_null()
        || values.is_null()
        || (jni.get_array_length)(env, input) != FILE as i32
        || (jni.get_array_length)(env, values) != 4
    {
        return -1;
    }
    let mut bytes = [0u8; FILE];
    (jni.get_byte_region)(env, input, 0, FILE as i32, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0
        || bytes[..4] != MAGIC.to_le_bytes()
        || bytes[4..8] != VERSION.to_le_bytes()
        || bytes[PAYLOAD..] != chunk_crc(&bytes[..PAYLOAD]).to_le_bytes()
    {
        return -1;
    }
    let mode = i32::from_le_bytes(bytes[8..12].try_into().unwrap());
    if !(0..=1).contains(&mode) {
        return -1;
    }
    let mut out = [0i64; 4];
    for (value, slot) in out.iter_mut().zip(bytes[12..PAYLOAD].chunks_exact(8)) {
        *value = i64::from_le_bytes(slot.try_into().unwrap());
        if *value < 0 {
            return -1;
        }
    }
    // Corruption never publishes even a valid-looking partial configuration.
    (jni.set_long_region)(env, values, 0, 4, out.as_ptr());
    mode
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionMode"]
pub extern "system" fn preference_mode(
    _: Env,
    _: Object,
    explicit: u8,
    code: i32,
    size: u8,
    time: u8,
    one_time: i64,
    one_size: i64,
    loop_time: i64,
    loop_size: i64,
    digest: u8,
    legacy: u8,
) -> i32 {
    if (digest == 0 && legacy == 0)
        || [one_time, one_size, loop_time, loop_size]
            .iter()
            .any(|&v| v < 0)
    {
        return -1;
    }
    match (explicit != 0, code, size != 0, time != 0) {
        (true, 0, true, _) | (false, _, true, false) => 0,
        (true, 1, _, true) | (false, _, false, true) => 1,
        _ => -1,
    }
}

// A disagreement with surviving history must stop operational configuration.
// Settings may display the journal instead, but cannot authorize data loss.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionSource"]
pub extern "system" fn source(
    _: Env,
    _: Object,
    primary: u8,
    journal: u8,
    equal: u8,
    history: u8,
    display: u8,
) -> i32 {
    match (primary != 0, journal != 0, history != 0) {
        (true, true, true) if equal == 0 => {
            if display != 0 {
                2
            } else {
                0
            }
        }
        (true, _, _) => 1,
        (_, true, _) => 2,
        (false, false, false) if display == 0 => 3,
        _ => 0,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionPublication"]
pub extern "system" fn publication(
    _: Env,
    _: Object,
    preferences: u8,
    current: u8,
    equal: u8,
    complete: u8,
) -> i32 {
    if preferences == 0 {
        3
    }
    // journal first, then repair the preferences
    else if current != 0 && equal != 0 && complete != 0 {
        0
    } else {
        1
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionValue"]
pub extern "system" fn limit(
    _: Env,
    _: Object,
    size: u8,
    seconds: i64,
    bytes: i64,
    frame: i32,
) -> i64 {
    if size == 0 {
        seconds.max(0)
    } else if frame <= 0 || bytes <= 0 {
        0
    } else {
        bytes - bytes % i64::from(frame)
    }
}

// A failed journal write still needs journal rollback. Once preferences were
// attempted, both rollback effects must run, even if the first one failed.
// Java captures Throwable identities, preserving suppression order.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionCommit"]
pub unsafe extern "system" fn transaction(env: Env, _: Object, callback: Object) -> u8 {
    let Some(effect) = crate::recorder::predicate(env, callback) else {
        return 0;
    };
    let written = match effect(0) {
        Some(ok) => ok,
        None => return 0,
    };
    if written {
        match effect(1) {
            Some(true) => return 1,
            Some(false) => (),
            None => return 0,
        }
    }
    if effect(2).is_some() && written {
        effect(3);
    }
    0
}

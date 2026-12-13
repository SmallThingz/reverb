//! Buffer retirement and lease-aware retention scheduling. The JVM owns
//! monitors, FutureTask, fsync and notification effects. No native references
//! survive a call or a thrown exception.
use crate::jni::{Env, Object};
use crate::recorder::predicate;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_clearEligible"]
pub extern "system" fn eligible(
    _: Env,
    _: Object,
    cancel: u8,
    destroying: u8,
    same: u8,
    enabled: u8,
    accepted: i64,
    current: i64,
) -> u8 {
    (cancel == 0 && destroying == 0 && accepted == current && (enabled == 0 || same == 0)) as u8
}

// BufferClearPhase 0..5 publish; 6 user, 7 platform, 8 teardown,
// 9 sample terminal on the worker before acquiring publication ownership.
// State columns: cancel, failure, admission closed, service destroying.
// No JNI calls during progress publication, storage or cancellation.
const fn clear_owner(event: usize, state: usize) -> u8 {
    const CANCELLING: u8 = 3; // phase ordinal + 1; zero rejects
    const CANCEL: u8 = 8;
    const FAILURE: u8 = 16;
    const ACK: u8 = 32;
    const RELEASE: u8 = 64;
    const CANCEL_TILE: u8 = 128;
    let cancelled = state & 1 != 0;
    let failed = state & 2 != 0;
    let destroying = state & 8 != 0;
    match event {
        0..=2 if cancelled => CANCELLING,
        0..=2 => event as u8 + 1,
        3 => 4 | RELEASE, // completed retirement wins over concurrent cancellation
        4 | 5 => (event as u8 + 1) | RELEASE | CANCEL_TILE,
        6 if destroying || state & 4 != 0 => 0,
        6 => CANCELLING | CANCEL | ACK | if failed { FAILURE } else { 0 },
        7 => CANCELLING | CANCEL | FAILURE | ACK,
        8 if !cancelled && !failed => CANCELLING | CANCEL | FAILURE | ACK,
        8 => CANCELLING | CANCEL | if failed { FAILURE } else { 0 },
        9 if failed || (destroying && !cancelled) => 6,
        9 => 5,
        _ => 0,
    }
}

const fn owner_table() -> [u8; 288] {
    let mut table = [0; 288];
    let mut i = 0;
    while i < 160 {
        table[i] = clear_owner(i / 16, i % 16);
        i += 1;
    }
    // Service admission samples a snapshot, never destructive authority.
    // The audio fence and every retirement still revalidate the generation.
    i = 0;
    while i < 128 {
        let closed = i & 1 != 0;
        let ready = i & 2 != 0;
        let destroying = i & 4 != 0;
        let executor = i & 8 != 0;
        let occupied = i & 16 != 0;
        let enabled = i & 32 != 0;
        let same = i & 64 != 0;
        table[160 + i] = (!closed && ready && !destroying && executor && !occupied
            && (!enabled || !same)) as u8;
        i += 1;
    }
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_clearOwnerTable"]
pub unsafe extern "system" fn owner(env: Env, _: Object) -> Object {
    static TABLE: [u8; 288] = owner_table();
    super::copy_policy(env, &TABLE)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_clearProgress"]
pub extern "system" fn progress(
    _: Env,
    _: Object,
    complete: u8,
    total: i64,
    left: i64,
    chunks: i32,
    remaining: i32,
) -> f32 {
    if complete != 0 {
        1.0
    } else if total > 0 {
        ((total - left.clamp(0, total)) as f64 / total as f64) as f32
    } else if chunks > 0 {
        (chunks - remaining.clamp(0, chunks)) as f32 / chunks as f32
    } else {
        -1.0
    }
}

const CANCELLED: i32 = 1;
const COMPLETED: i32 = 2;
const ADMISSION_REJECTED: i32 = 3;

fn clear(effect: impl Fn(i32) -> Option<bool>) -> Option<i32> {
    // CURRENT, AWAIT, ADMITTED, SNAPSHOT, RETIRE, PUBLISH.
    if !effect(0)? {
        return Some(CANCELLED);
    }
    if !effect(1)? {
        return Some(ADMISSION_REJECTED);
    }
    if !effect(2)? {
        return Some(CANCELLED);
    }
    if !effect(3)? {
        return Some(COMPLETED);
    }
    // A Cancel observed after retirement may stop the next step, never
    // suppress publication of the completed step or supersede its failure.
    while effect(0)? && effect(4)? {
        if effect(5)? {
            return Some(COMPLETED);
        }
    }
    Some(CANCELLED)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_runClear"]
pub unsafe extern "system" fn run_clear(env: Env, _: Object, callback: Object) -> i32 {
    predicate(env, callback).and_then(clear).unwrap_or(0)
}

use crate::retention_scheduler::{LEASE_ONLY, MORE, STORE_BLOCKED};

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionSummary"]
pub extern "system" fn summary(
    _: Env,
    _: Object,
    a: u8,
    ab: u8,
    ap: u8,
    al: u8,
    b: u8,
    bb: u8,
    bp: u8,
    bl: u8,
) -> i32 {
    let mut flags = 0;
    if a != 0 || b != 0 {
        flags |= MORE;
        // A lease on one store cannot park work in the other store.
        if (a == 0 || (ab != 0 && ap == 0 && al != 0))
            && (b == 0 || (bb != 0 && bp == 0 && bl != 0))
        {
            flags |= LEASE_ONLY;
        }
    }
    if ab != 0 || bb != 0 {
        flags |= STORE_BLOCKED;
    }
    flags
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionAdmission"]
pub unsafe extern "system" fn admit(env: Env, _: Object, callback: Object) -> i32 {
    let Some(effect) = predicate(env, callback) else {
        return -1;
    };
    // Revalidate the same owner after platform promotion, which can reenter.
    for check in [0, 1, 2, 0, 1] {
        match effect(check) {
            Some(true) => (),
            Some(false) if check == 0 => return 0, // stale, do not retire a successor
            _ => return -1,
        }
    }
    1
}

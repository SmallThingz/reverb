//! Buffer retirement and lease-aware retention scheduling. The JVM owns
//! monitors, FutureTask, fsync and notification effects. No native references
//! survive a call or a thrown exception.
use crate::jni::{Env, Object};
use crate::recorder::predicate;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_clearStart"]
pub extern "system" fn start(
    _: Env,
    _: Object,
    closed: u8,
    ready: u8,
    destroying: u8,
    executor: u8,
    occupied: u8,
    enabled: u8,
    same: u8,
) -> u8 {
    (closed == 0
        && ready != 0
        && destroying == 0
        && executor != 0
        && occupied == 0
        && (enabled == 0 || same == 0)) as u8
}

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

// The cancellation request can race a sampled progress update. Terminal
// success or failure of an already-started durable step is never relabelled.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_clearStatus"]
pub extern "system" fn status(
    _: Env,
    _: Object,
    phase: i32,
    cancel: u8,
    destroying: u8,
    failure: u8,
) -> i32 {
    match phase {
        -2 => (cancel == 0 && failure == 0) as i32, // teardown begins a failure
        -1 if failure != 0 || (destroying != 0 && cancel == 0) => 5, // failed
        -1 => 4,                                    // cancelled
        0..=2 if cancel != 0 => 2,                  // cancelling
        _ => phase,
    }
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

const MORE: i32 = 1;
const BLOCKED: i32 = 2;
const LEASE_ONLY: i32 = 4;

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
        flags |= BLOCKED;
    }
    flags
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionWake"]
pub extern "system" fn wake(_: Env, _: Object, completion: i32, summary: i32, active: u8) -> i32 {
    match completion {
        0 => 0,                                       // Stale: release only our own lifetime.
        3 => 1,                                       // Park on release, no timer.
        _ if summary & MORE == 0 || active == 0 => 2, // Re-observe after a completed pass.
        _ if summary & BLOCKED != 0 => 3,             // Blocked retry.
        _ => 4,                                       // Immediate continuation.
    }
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

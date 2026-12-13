//! Durable Save publication decisions. Receipts, leases and provider callbacks
//! are Android objects. Neither a UI row nor an old scan grants file authority.
use crate::jni::{critical, Env, Object};

// Persisted DurableSaveStage codes. Ignore currently owned records even on
// startup, and never activate a materializer from the passive hydration path.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_scanSave"]
pub extern "system" fn scan(
    _: Env,
    _: Object,
    stage: i32,
    owned: u8,
    active: u8,
    error: u8,
) -> i32 {
    match stage {
        _ if owned != 0 => 0,
        1 | 9 => 1, // PINNING or CANCELLED: write cancellation before retirement
        2..=8 if active != 0 => 2, // recovery scan
        2..=8 if error == 0 => 3, // queued on startup
        2..=8 => 4, // failed on startup
        _ => -1,
    }
}

// Retiring requires unchanged authority. Only a row absent at scan time
// may adopt a newer passive hydration; no active publisher can be displaced.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveReceipt"]
pub extern "system" fn receipt(
    _: Env,
    _: Object,
    owned: u8,
    retired: u8,
    same: u8,
    absent: u8,
    hydrated: u8,
    recovering: u8,
) -> i32 {
    if owned != 0 {
        return 0;
    }
    let mut flags = (same != 0) as i32;
    if retired == 0 && (same != 0 || (absent != 0 && hydrated != 0)) {
        flags |= 2;
        if recovering != 0 {
            flags |= 4;
        }
    }
    flags
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveDelivery"]
pub extern "system" fn delivery(
    _: Env,
    _: Object,
    before: u8,
    destroying: u8,
    timeout: u8,
    generation: i64,
    current: i64,
    receipt: u8,
) -> i32 {
    if before != 0 {
        1
    }
    // No queued job to release UI ownership.
    else if destroying == 0 && timeout == 0 && generation == current && receipt != 0 {
        2
    }
    // Claim under the publication lock.
    else {
        0
    } // Stale: acknowledge admission only.
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveProgressDue"]
pub extern "system" fn progress(_: Env, _: Object, forced: u8, now: i64, previous: i64) -> u8 {
    due(forced != 0, now, previous) as u8
}

fn due(forced: bool, now: i64, previous: i64) -> bool {
    forced || now.wrapping_sub(previous) >= 150
}

// Old survivors precede incoming rows; ties preserve that order. The scratch
// contains timestamps then indices. No Java references, callbacks or allocation
// while pinned. The ordinary one-row progress path is linear and allocation-free
// here, with one immutable result list allocated by the Android publisher.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_orderSaves"]
pub unsafe extern "system" fn order(env: Env, _: Object, array: Object, count: i32) -> u8 {
    if array.is_null()
        || count < 0
        || count as usize > isize::MAX as usize / 16
        || count > ((**env).get_array_length)(env, array) / 2
    {
        return 0;
    }
    let n = count as usize;
    critical(env, array, true, |data| {
        let words = core::slice::from_raw_parts_mut(data.cast::<i64>(), 2 * n);
        let (times, indices) = words.split_at_mut(n);
        for (i, slot) in indices.iter_mut().enumerate() {
            *slot = i as i64;
        }
        if n < 2 {
            return;
        }
        if times[..n - 1].windows(2).all(|pair| pair[0] >= pair[1]) {
            let pos = times[..n - 1].partition_point(|t| *t >= times[n - 1]);
            indices[pos..].rotate_right(1);
        } else {
            indices.sort_unstable_by(|&a, &b| {
                times[b as usize]
                    .cmp(&times[a as usize])
                    .then_with(|| a.cmp(&b))
            });
        }
    })
    .is_some() as u8
}

// Materialization is resumable only from a persisted stage. An interrupted
// writer must return to QUEUED and verify again. A PUBLISHING receipt is
// probed before any rename. Even COMPLETE replay must prove the current
// revision before suppressions, staging metadata or source pins are released.
const BEGIN: i32 = 0;
const RESET: i32 = 1;
const WRITE: i32 = 2;
const PUBLISH: i32 = 3;
const REPLAY: i32 = 4;
const CATALOG: i32 = 5;
const COMMIT: i32 = 6;
const PROVE: i32 = 7;
const REBIND: i32 = 8;
const UNSUPPRESS: i32 = 9;
const UNMARK: i32 = 10;
const UNPIN: i32 = 11;
const RETIRE: i32 = 12;
const DONE: i32 = 13;
const SUPPRESSION_PENDING: i32 = 14;
const MARKER_PENDING: i32 = 15;
const INVALID: i32 = 16;
const FAILED: i32 = 0;
const OK: i32 = 1;
const REVISED: i32 = 2;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveStep"]
pub extern "system" fn next(_: Env, _: Object, previous: i32, stage: i32, signal: i32) -> i32 {
    match (previous, stage, signal) {
        (BEGIN, 3, OK) => RESET,
        (BEGIN | RESET, 2, OK) => WRITE,
        (BEGIN | WRITE, 4, OK) => PUBLISH,
        (BEGIN, 5, OK) => REPLAY,
        (BEGIN, 6 | 7, OK) | (PUBLISH | REPLAY, 6, OK) => CATALOG,
        (CATALOG, 6 | 7, OK) => COMMIT,
        (COMMIT, 7, OK) => PROVE,
        // A fresh identity must reach the catalog before releasing anything.
        (PROVE, 7, REVISED) => REBIND,
        (PROVE, 7, OK) | (REBIND, 7, OK) => UNSUPPRESS,
        (UNSUPPRESS, 7, OK) => UNMARK,
        (UNSUPPRESS, 7, FAILED) => SUPPRESSION_PENDING,
        (UNMARK, 7, OK) => UNPIN,
        (UNMARK, 7, FAILED) => MARKER_PENDING,
        (UNPIN, 7, OK) => RETIRE,
        (RETIRE, 7, OK) => DONE,
        _ => INVALID,
    }
}

// WRITING replay is synchronous: each effect must finish before the next
// authority can be acquired. A pending Java exception aborts the sequence.
#[repr(i32)]
enum WritingEffect {
    Attempt,
    Missing,
    ConfirmMissing,
    Slot,
    Identify,
    Prove,
    Recheck,
    Preserve,
    Persist,
    Cleanup,
    Queue,
}

fn replay_writing(
    storage: i32,
    attempted: bool,
    created: bool,
    saved: bool,
    run: impl Fn(WritingEffect) -> Option<bool>,
) -> Option<bool> {
    use WritingEffect::*;
    // Storage codes: no receipt, file, document, or MediaStore row.
    let retired = match storage {
        0 => !attempted || run(Attempt)?,
        1..=3 if run(Missing)? => {
            (storage != 1 || run(ConfirmMissing)?) && (!saved || run(Cleanup)?)
        }
        1..=3 => {
            let identified = run(Slot)?;
            // A descriptor cannot replace a missing row identity. If even
            // a fresh attempt would lack one, wait instead of leaking rows.
            let proven = if saved {
                true
            } else if storage == 3 && (!created || !identified) {
                if !created && !identified && !run(Identify)? {
                    return Some(false);
                }
                false
            } else {
                run(Prove)?
            };
            // Reobserve the slot after any provider read, even with a saved
            // proof. Persist new evidence before attempting destructive IO.
            run(Recheck)?
                && if proven {
                    (saved || run(Persist)?) && run(Cleanup)?
                } else {
                    run(Preserve)?
                }
        }
        _ => false,
    };
    Some(retired && run(Queue)?)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recoverWriting"]
pub unsafe extern "system" fn recover_writing(
    env: Env,
    _: Object,
    stage: i32,
    storage: i32,
    attempted: u8,
    created: u8,
    saved: u8,
    effect: Object,
) -> u8 {
    if stage != 3 {
        return 0;
    }
    let Some(run) = crate::recorder::predicate(env, effect) else {
        return 0;
    };
    replay_writing(storage, attempted != 0, created != 0, saved != 0, |op| {
        run(op as i32)
    })
    .unwrap_or(false) as u8
}

// Sampled counters keep the original f32 rounding. Forced milestones must
// remain visible even when an adjacent counter update just consumed its tick.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveProgress"]
pub extern "system" fn save_progress(
    _: Env,
    _: Object,
    step: i32,
    now: i64,
    previous: i64,
    done: i64,
    total: f64,
) -> f32 {
    let sampled = matches!(step, 0 | 1 | 4 | 6);
    if sampled && !due(false, now, previous) {
        return -1.;
    }
    let fraction = || ((done as f64 / total) as f32).clamp(0., 1.);
    match step {
        0 => 0.10 * done as f32 / total as f32,
        1 => 0.10 + 0.55 * fraction(),
        2 => 0.70,
        3 => 0.80,
        4 => 0.80 + 0.10 * done as f32 / total as f32,
        5 => 0.90,
        6 => 0.90 + 0.03 * fraction(),
        7 => 0.94,
        8 => 0.96,
        9 => 0.98,
        _ => -1.,
    }
}

// Until the journal is retired, no foreground row may imply 100% completion.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_savePercent"]
pub extern "system" fn percent(_: Env, _: Object, value: f32) -> i32 {
    if !value.is_finite() {
        return -1;
    }
    (value.clamp(0., 0.99) * 100.) as i32
}

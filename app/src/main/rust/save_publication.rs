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
    (forced != 0 || now.wrapping_sub(previous) >= 150) as u8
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

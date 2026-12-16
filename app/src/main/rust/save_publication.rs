//! Durable Save publication decisions. Receipts, leases and provider callbacks
//! are Android objects. Neither a UI row nor an old scan grants file authority.
use crate::jni::{critical, Env, Object};

// Persisted DurableSaveStage codes. Ignore currently owned records even on
// startup, and never activate a materializer from the passive hydration path.
// Invalid persisted codes share row 0 and preserve the previous invalid plan.
const fn scan(stage: usize, facts: usize) -> u8 {
    match stage {
        _ if facts & 1 != 0 => 0, // skip
        1 | 9 => 1, // PINNING or CANCELLED: write cancellation before retirement
        2..=8 if facts & 2 != 0 => 2, // active recovery scan
        2..=8 if facts & 4 == 0 => 3, // queued on startup
        2..=8 => 4, // failed on startup
        _ => 15, // invalid
    }
}

// Retiring requires unchanged authority. Only a row absent at scan time
// may adopt a newer passive hydration; no active publisher can be displaced.
const fn receipt(facts: usize) -> u8 {
    let owned = facts & 1 != 0;
    let retired = facts & 2 != 0;
    let same = facts & 4 != 0;
    let absent = facts & 8 != 0;
    let hydrated = facts & 16 != 0;
    let recovering = facts & 32 != 0;
    if owned {
        return 0;
    }
    let mut flags = same as u8;
    if !retired && (same || (absent && hydrated)) {
        flags |= 2;
        if recovering {
            flags |= 4;
        }
    }
    flags
}

const fn delivery(facts: usize) -> u8 {
    if facts & 1 != 0 {
        1 // direct before admission
    } else if facts & 14 == 0 && facts & 16 != 0 {
        2 // claim under the publication monitor
    } else {
        0 // stale: acknowledge admission only
    }
}

// Four retire effects (present row and published ID) and four receipt
// preflights (exact current receipt and already delivered). JVM owns the
// map entries, monitor and mutable StateFlow, not these transitions.
const fn lifecycle(facts: usize) -> u8 {
    if facts & 4 != 0 {
        return (facts & 3 == 1) as u8;
    }
    match facts & 3 {
        1 => 1, // remove only the unpublished row
        3 => 2, // keep a bounded terminal row until catalog acknowledgment
        _ => 0, // no row
    }
}

// Appended to the already loaded save-policy byte array; one nibble per
// decision. No JNI per scanned row or receipt and no second JVM table.
pub(super) const PUBLICATION_BYTES: usize = 93;
pub(super) const fn publish_policy(table: &mut [u8], base: usize) {
    let mut i = 0;
    while i < 80 + 64 + 32 + 8 {
        let plan = match i {
            0..=79 => scan(i / 8, i % 8),
            80..=143 => receipt(i - 80),
            144..=175 => delivery(i - 144),
            _ => lifecycle(i - 176),
        };
        table[base + i / 2] |= plan << (4 * (i & 1));
        i += 1;
    }
    table[base + 92] = 128; // retain completed handoffs only, never active or failed source rows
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
        order_indices(times, indices);
    })
    .is_some() as u8
}

fn order_indices(times: &[i64], indices: &mut [i64]) {
    for (i, slot) in indices.iter_mut().enumerate() {
        *slot = i as i64;
    }
    let n = times.len();
    if n < 2 {
        return;
    }
    if times[..n - 1].windows(2).all(|pair| pair[0] >= pair[1]) {
        let pos = times[..n - 1].partition_point(|t| *t >= times[n - 1]);
        indices[pos..].rotate_right(1);
    } else {
        order_batch(times, indices);
    }
}

#[inline(never)] // Batch scratch must not enter the ordinary progress path.
fn order_batch(times: &[i64], indices: &mut [i64]) {
    let n = times.len();
    if times.windows(2).all(|pair| pair[0] <= pair[1]) {
        // Keep reverse-ordered recovery linear as well. Reverse the equal
        // time groups, not their original order within each group.
        let (mut end, mut dst) = (n, 0);
        while end > 0 {
            let mut first = end - 1;
            while first > 0 && times[first - 1] == times[end - 1] {
                first -= 1;
            }
            for i in first..end {
                indices[dst] = i as i64;
                dst += 1;
            }
            end = first;
        }
        return;
    }
    if n <= 256 {
        // Up to 128 journal jobs plus 128 completed presentation rows.
        // Merge only unsettled pairs of runs. Left wins ties: its input
        // ordinals all came before the right run's, even after earlier merges.
        let mut left = [0u8; 128];
        let at = |i: i64| times[i as usize];
        let mut width = 1;
        while width < n {
            for run in indices.chunks_mut(2 * width) {
                if run.len() <= width || at(run[width - 1]) >= at(run[width]) {
                    continue;
                }
                for (dst, &src) in left[..width].iter_mut().zip(&run[..width]) {
                    *dst = src as u8;
                }
                let (mut a, mut b) = (0, width);
                for dst in 0..run.len() {
                    if a == width {
                        break; // The rest of the right run is already in place.
                    }
                    let index = i64::from(left[a]);
                    if b == run.len() || at(index) >= at(run[b]) {
                        run[dst] = index;
                        a += 1;
                    } else {
                        run[dst] = run[b];
                        b += 1;
                    }
                }
            }
            width *= 2;
        }
        return;
    }

    // Preserve the full pre-existing JNI length contract, not just the common
    // bounded presentation case. Use the same constant-space heap shape as
    // capture_writer::sort_ids; rank indices by signed time then input ordinal.
    let later = |a: i64, b: i64| {
        times[b as usize]
            .cmp(&times[a as usize])
            .then_with(|| a.cmp(&b))
            .is_gt()
    };
    let sift = |heap: &mut [i64], mut root: usize| {
        while root < heap.len() / 2 {
            let mut child = root * 2 + 1;
            if child + 1 < heap.len() && later(heap[child + 1], heap[child]) {
                child += 1;
            }
            if !later(heap[child], heap[root]) {
                break;
            }
            heap.swap(root, child);
            root = child;
        }
    };
    for root in (0..n / 2).rev() {
        sift(indices, root);
    }
    for end in (1..n).rev() {
        indices.swap(0, end);
        sift(&mut indices[..end], 0);
    }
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
    next_save(previous, stage, signal)
}

fn next_save(previous: i32, stage: i32, signal: i32) -> i32 {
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

// Each synchronous Android effect must return its actual persisted stage
// and signal. An exception stops dispatch immediately and remains pending.
fn materialize_save(stage: i32, mut apply: impl FnMut(i32) -> Option<i32>) -> bool {
    let mut action = next_save(BEGIN, stage, OK);
    // The durable graph is acyclic. Keep a closed upper bound even if a future
    // transition mistakenly links backwards.
    for _ in 0..17 {
        if action == DONE {
            return true;
        }
        let Some(result) = apply(action) else { return false };
        if action >= SUPPRESSION_PENDING || result < 0 {
            return false;
        }
        action = next_save(action, result >> 2, result & 3);
    }
    false
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveMaterialize"]
unsafe extern "system" fn save_materialize(env: Env, _: Object, stage: i32, effect: Object) -> u8 {
    use crate::jni::Value;
    if effect.is_null() {
        return 0;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, effect);
    if class.is_null() {
        return 0;
    }
    let method = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    (j.delete_local_ref)(env, class);
    if method.is_null() {
        return 0;
    }
    materialize_save(stage, |action| {
        let result = (j.call_int_a)(env, effect, method, &Value { int: action });
        ((j.exception_check)(env) == 0).then_some(result)
    }) as u8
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

#[cfg(test)]
mod materialization_tests {
    use super::*;

    #[test]
    fn order_save_indices_preserves_signed_time_and_equal_input_ordinals() {
        let compare = |times: &[i64]| {
            let mut actual = vec![-1; times.len()];
            let mut expected: Vec<i64> = (0..times.len() as i64).collect();
            expected.sort_unstable_by(|&a, &b| {
                times[b as usize]
                    .cmp(&times[a as usize])
                    .then_with(|| a.cmp(&b))
            });
            order_indices(times, &mut actual);
            assert_eq!(actual, expected);
        };

        // Exhaust all short sequences crossing the signed range and ties.
        let hostile = [i64::MIN, -1, 0, 1, i64::MAX];
        for n in 0..=6 {
            for mut ord in 0..5usize.pow(n as u32) {
                let mut times = [0; 6];
                for t in &mut times[..n] {
                    *t = hostile[ord % 5];
                    ord /= 5;
                }
                compare(&times[..n]);
            }
        }

        // Exercise real recovery counts and both sides of the scratch bound.
        let mut seed = 71u64;
        for n in [7, 31, 63, 64, 65, 127, 128, 129, 255, 256, 257, 4096] {
            let mut times: Vec<_> = (0..n as i64).rev().collect();
            compare(&times);
            times[n - 1] = i64::MAX;
            compare(&times);
            times.reverse();
            compare(&times);
            for buckets in [1, 2, 9, u64::MAX] {
                for _ in 0..16 {
                    for t in &mut times {
                        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                        *t = (seed.rotate_right(24) % buckets) as i64;
                    }
                    compare(&times);
                }
            }
        }
    }

    #[test]
    fn every_persisted_entry_and_effect_failure_barrier() {
        for stage in 0..=9 {
            for rebind in [false, true] {
                for failure in [0, UNSUPPRESS, UNMARK] {
                    let mut expected = match stage {
                        2 => vec![WRITE, PUBLISH],
                        3 => vec![RESET, WRITE, PUBLISH],
                        4 => vec![PUBLISH],
                        5 => vec![REPLAY],
                        6 | 7 => vec![],
                        _ => vec![INVALID],
                    };
                    let accepted = (2..=7).contains(&stage);
                    if accepted {
                        expected.extend([CATALOG, COMMIT, PROVE]);
                        if rebind {
                            expected.push(REBIND);
                        }
                        expected.push(UNSUPPRESS);
                        if failure == UNSUPPRESS {
                            expected.push(SUPPRESSION_PENDING);
                        } else {
                            expected.push(UNMARK);
                            if failure == UNMARK {
                                expected.push(MARKER_PENDING);
                            } else {
                                expected.extend([UNPIN, RETIRE]);
                            }
                        }
                    }
                    for interrupt in 0..=expected.len() {
                        let mut effects = Vec::new();
                        let mut stored = stage;
                        let result = materialize_save(stage, |action| {
                            effects.push(action);
                            if effects.len() == interrupt + 1 {
                                return None;
                            }
                            stored = match action {
                                RESET => 2,
                                WRITE => 4,
                                PUBLISH | REPLAY => 6,
                                COMMIT => 7,
                                _ => stored,
                            };
                            let signal = if action == PROVE && rebind {
                                REVISED
                            } else if failure != 0 && action == failure {
                                FAILED
                            } else {
                                OK
                            };
                            Some(stored << 2 | signal)
                        });
                        assert_eq!(effects, expected[..expected.len().min(interrupt + 1)]);
                        assert_eq!(result, accepted && interrupt == expected.len() && failure == 0);
                    }
                }
            }
        }
    }

    #[test]
    fn a_nonadvancing_android_effect_fails_closed_before_the_next_effect() {
        let mut effects = Vec::new();
        assert!(!materialize_save(2, |op| {
            effects.push(op);
            Some((2 << 2) | OK)
        }));
        assert_eq!(effects, vec![WRITE, INVALID]);
    }
}

// NotificationManager calls are optional platform effects, never save
// durability evidence. A thrown effect leaves the render pass unadvanced.
#[repr(i32)]
enum Notice {
    Ensure, Select, CancelMissing, Orphans, PruneRendered, Allowed, Publish, RetireLegacy,
    LegacyPresent, LegacyActive, ResultsBlocked, DeleteLegacy,
}

fn notice_pass(mode: i32, loaded: bool, call: impl Fn(Notice) -> Option<bool>) -> Option<()> {
    use Notice::*;
    match mode {
        0 => {
            call(Ensure)?;
            call(Select)?;
            call(CancelMissing)?;
            if loaded {
                call(Orphans)?;
                call(PruneRendered)?;
            }
            if call(Allowed)? {
                call(Publish)?;
            }
            call(RetireLegacy)?;
        }
        1 => {
            if call(LegacyPresent)? && (!call(LegacyActive)? || call(ResultsBlocked)?) {
                call(DeleteLegacy)?;
            }
        }
        _ => return None,
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveNoticePass"]
pub unsafe extern "system" fn save_notice_pass(env: Env, _: Object, mode: i32, loaded: u8, callback: Object) {
    if let Some(test) = crate::recorder::predicate(env, callback) {
        let _ = notice_pass(mode, loaded != 0, |op| test(op as i32));
    }
}

#[cfg(test)]
mod notice_tests {
    use super::*;
    use std::cell::RefCell;

    #[test]
    fn refresh_orders_authoritative_retirement_before_optional_delivery() {
        fn run(mode: i32, loaded: bool, facts: &[i32], expected: &[i32]) {
            for limit in 0..=expected.len() {
                let seen = RefCell::new(Vec::new());
                let success = notice_pass(mode, loaded, |effect| {
                    let op = effect as i32;
                    let mut seen = seen.borrow_mut();
                    seen.push(op);
                    (seen.len() <= limit).then(|| facts.contains(&op))
                });
                assert_eq!(success.is_some(), limit == expected.len());
                assert_eq!(seen.into_inner(), expected[..expected.len().min(limit + 1)]);
            }
        }
        run(0, false, &[], &[0, 1, 2, 5, 7]);
        run(0, false, &[5], &[0, 1, 2, 5, 6, 7]);
        run(0, true, &[], &[0, 1, 2, 3, 4, 5, 7]);
        run(0, true, &[5], &[0, 1, 2, 3, 4, 5, 6, 7]);
        run(1, false, &[], &[8]);
        run(1, false, &[8], &[8, 9, 11]);
        run(1, false, &[8, 9], &[8, 9, 10]);
        run(1, false, &[8, 9, 10], &[8, 9, 10, 11]);
    }
}

// Main revalidates the scan's generation before adopting any receipts,
// and grants foreground lifetime once for the whole batch. Kotlin retains
// both Handler/Executor admission boundaries and the terminal finally.
#[repr(u8)]
#[derive(Clone, Copy)]
enum RecoveryStep {
    Received,
    Drop,
    Adopt,
    Protect,
    Fail,
    Queue,
    Done,
}

const fn recovery_step(previous: u8, accepted: bool) -> RecoveryStep {
    use RecoveryStep::*;
    match (previous, accepted) {
        (x, false) if x == Received as u8 => Drop,
        (x, true) if x == Received as u8 => Adopt,
        (x, true) if x == Adopt as u8 => Protect,
        (x, true) if x == Protect as u8 => Fail,
        (x, false) if x == Protect as u8 => Queue,
        _ => Done,
    }
}

const fn recovery_table() -> [u8; 14] {
    let mut table = [0; 14];
    let mut i = 0;
    while i < table.len() {
        table[i] = recovery_step((i / 2) as u8, i & 1 != 0) as u8;
        i += 1;
    }
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveRecoveryPlan"]
unsafe extern "system" fn save_recovery_plan(env: Env, _: Object) -> Object {
    static TABLE: [u8; 14] = recovery_table();
    super::copy_policy(env, &TABLE)
}

#[cfg(test)]
mod recovery_tests {
    use super::*;

    #[test]
    fn recovery_does_not_adopt_stale_or_enqueue_unprotected_receipts() {
        let table = recovery_table();
        let next = |phase: usize, result| usize::from(table[phase * 2 + usize::from(result)]);
        for current in [false, true] {
            for has_jobs in [false, true] {
                for failure in [false, true] {
                    let mut actual = Vec::new();
                    let mut phase = next(0, current);
                    loop {
                        actual.push(phase);
                        phase = match phase {
                            2 => next(phase, has_jobs),
                            3 => next(phase, failure),
                            _ => break,
                        };
                    }
                    let expected = if !current { vec![1] }
                        else if !has_jobs { vec![2, 6] }
                        else { vec![2, 3, if failure { 4 } else { 5 }] };
                    assert_eq!(actual, expected);
                }
            }
        }
        for event in [1, 4, 5, 6] {
            assert_eq!(next(event, true), 6);
            assert_eq!(next(event, false), 6);
        }
    }
}

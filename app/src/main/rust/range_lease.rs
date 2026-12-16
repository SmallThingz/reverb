//! Retained PCM range admission, bounded halo clipping and reference transaction.
//! The caller still owns the monitor, exact ChunkRecord identities, and all I/O.
use crate::jni::{Env, Object, Value};

const HEADER: usize = 6;
const ROW: usize = 6;
const ROWS: usize = 32;
const WORDS: usize = HEADER + ROWS * ROW;
const EXACT_INTEGER_LIMIT: i64 = 9_007_199_254_740_992;
const INTERRUPT_BATCH: usize = 256;
type Tile = [i64; WORDS];

#[derive(Default)]
struct Clock {
    rate: i64,
    frames: i64,
}

impl Clock {
    // Live zero/invalid rows do not affect the uniform clock. Preserve the
    // partial count on fallback, even though the mixed walker ignores it.
    fn add(&mut self, rows: &[i64]) -> bool {
        for row in rows.chunks_exact(2) {
            let (frames, rate) = (row[0], row[1]);
            if frames <= 0 || rate <= 0 { continue; }
            if (self.rate != 0 && self.rate != rate) || frames > EXACT_INTEGER_LIMIT - self.frames {
                self.rate = 0;
                return false;
            }
            self.rate = rate;
            self.frames += frames;
        }
        true
    }
}

// Use ordered comparisons, not min/max, so -0.0 and NaN bounds have the
// same behavior as Kotlin Double.coerceIn. Negative duration is distinct.
fn clamp(value: f64, low: f64, high: f64) -> f64 {
    if value < low { low } else if value > high { high } else { value }
}

fn bounds(start: f64, end: f64, duration: f64, clock: Clock, live: bool, tile: &mut Tile) -> i32 {
    if !start.is_finite() || !end.is_finite() { return 0; }
    let duration = if live && clock.rate > 0 { clock.frames as f64 / clock.rate as f64 } else { duration };
    if live && duration <= 0.0 { return 0; }
    if duration < 0.0 { return -2; }
    let start = clamp(start, 0.0, duration);
    let end = clamp(end, start, duration);
    if end <= start { return 0; }
    tile[0] = start.to_bits() as i64;
    tile[1] = end.to_bits() as i64;
    tile[2] = clock.rate;
    let full = start == 0.0 && end == duration && clock.rate > 0;
    tile[3] = if end == duration && (live || clock.rate > 0) { clock.frames } else { -1 };
    if full { 2 } else { 1 }
}

struct Bridge {
    env: Env,
    tile: Object,
    owner: Object,
    method: Object,
}

impl Bridge {
    unsafe fn new(env: Env, tile: Object, owner: Object) -> Option<Self> {
        let j = &**env;
        if tile.is_null() || (j.get_array_length)(env, tile) != WORDS as i32 { return None; }
        let method = if owner.is_null() {
            core::ptr::null_mut()
        } else {
            let class = (j.get_object_class)(env, owner);
            if class.is_null() { return None; }
            let method = (j.get_method_id)(env, class, c"applyAsLong".as_ptr(), c"(JJ)J".as_ptr());
            (j.delete_local_ref)(env, class);
            if method.is_null() { return None; }
            method
        };
        Some(Self { env, tile, owner, method })
    }

    unsafe fn call(&self, command: i64, arg: i64) -> Option<i64> {
        if self.method.is_null() { return None; }
        let j = &**self.env;
        let args = [Value { long: command }, Value { long: arg }];
        let result = (j.call_long_a)(self.env, self.owner, self.method, args.as_ptr());
        ((j.exception_check)(self.env) == 0 && result >= 0).then_some(result)
    }

    unsafe fn read(&self, output: &mut [i64]) -> bool {
        let j = &**self.env;
        (j.get_long_region)(self.env, self.tile, 0, output.len() as i32, output.as_mut_ptr());
        (j.exception_check)(self.env) == 0
    }

    unsafe fn write(&self, input: &[i64]) -> bool {
        let j = &**self.env;
        (j.set_long_region)(self.env, self.tile, 0, input.len() as i32, input.as_ptr());
        (j.exception_check)(self.env) == 0
    }
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_rangeAdmission"]
unsafe extern "system" fn admission(
    env: Env, _: Object, scratch: Object, start: f64, end: f64, duration: f64,
    rate: i32, frames: i64, live_rows: i32, source: Object,
) -> i32 {
    if !start.is_finite() || !end.is_finite() { return 0; }
    let Some(io) = Bridge::new(env, scratch, source) else { return -1; };
    let live = live_rows >= 0;
    let mut clock = if live { Clock::default() } else { Clock { rate: i64::from(rate), frames } };
    let mut tile = [0; WORDS];
    if live {
        for base in (0..live_rows as usize).step_by(WORDS / 2) {
            let rows = (WORDS / 2).min(live_rows as usize - base);
            if io.call(base as i64, rows as i64).is_none() || !io.read(&mut tile[..rows * 2]) { return -1; }
            if !clock.add(&tile[..rows * 2]) { break; }
        }
    }
    let result = bounds(start, end, duration, clock, live, &mut tile);
    if result > 0 && !io.write(&tile[..4]) { return -1; }
    result
}

#[repr(i64)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Step {
    Admit, LeftEndpoint, RightEndpoint, LeftRead, RightRead, LeftPin, RightPin, FinishLeft, Publish,
    UndoSelected, UndoLeft, UndoRight, InvalidFrame, FailedRead, AdmitPublish,
}

#[derive(Clone, Copy)]
struct End {
    id: u32,
    rate: i64,
    layout: i64,
    continues: bool,
}

impl End {
    fn get(row: &[i64]) -> Self {
        Self { id: row[0] as u32, rate: row[1], layout: row[2], continues: row[3] != 0 }
    }
    fn precedes(self, next: Self) -> bool {
        next.continues && next.id == self.id.wrapping_add(1) && self.rate == next.rate && self.layout == next.layout
    }
}

fn halo(
    before: bool, size: usize, radius: i64, tile: &mut Tile,
    effect: &mut impl FnMut(Step, i64, &mut Tile) -> Option<i64>,
) -> bool {
    use Step::*;
    // Even an empty candidate view verifies the endpoint geometry in the
    // original phase, before deciding whether any additional pin is needed.
    if effect(if before { LeftEndpoint } else { RightEndpoint }, 0, tile).is_none() { return false; }
    let mut end = End::get(tile);
    let own = if before {
        tile[6]
    } else {
        if tile[5] == 0 { effect(InvalidFrame, 0, tile); return false; }
        tile[4].wrapping_div(tile[5]).wrapping_sub(tile[6]).wrapping_sub(tile[7])
    };
    let mut remaining = radius.wrapping_sub(own).max(0);
    if size == 0 || remaining == 0 { return true; }
    let mut base = 0;
    while base < size && remaining > 0 {
        // An ordinary neighboring chunk either fills the halo or proves a
        // discontinuity immediately. Batch only genuinely fragmented spans.
        let cap = if base == 0 { 1 } else { ROWS };
        let rows = cap.min(size - base).min(INTERRUPT_BATCH - base % INTERRUPT_BATCH);
        let Some(filled) = effect(if before { LeftRead } else { RightRead }, ((base as i64) << 32) | rows as i64, tile)
            .and_then(|n| usize::try_from(n).ok().filter(|&n| n <= rows))
        else { return false; };
        let mut count = 0;
        let mut invalid = false;
        for i in 0..filled {
            let at = HEADER + i * ROW;
            let candidate = End::get(&tile[at..]);
            if !(if before { candidate.precedes(end) } else { end.precedes(candidate) }) { break; }
            let divisor = tile[at + 5];
            if divisor == 0 { invalid = true; break; }
            let available = tile[at + 4].wrapping_div(divisor);
            if available <= 0 { break; }
            let keep = remaining.min(available);
            tile[2 * count] = if before { available - keep } else { 0 };
            tile[2 * count + 1] = keep;
            count += 1;
            remaining -= keep;
            end = candidate;
            if remaining == 0 { break; }
        }
        if count != 0 &&
            effect(if before { LeftPin } else { RightPin }, ((base as i64) << 32) | count as i64, tile).is_none()
        { return false; }
        if invalid { effect(InvalidFrame, 0, tile); return false; }
        // A later observation failure must not override an earlier gap or
        // quota stop, nor preempt references admitted before that failure.
        if remaining == 0 || count != filled { break; }
        if filled != rows { effect(FailedRead, 0, tile); return false; }
        base += count;
    }
    !before || effect(FinishLeft, 0, tile).is_some()
}

fn transaction(
    left: usize, right: usize, radius: i64, known_right_frame: i32, tile: &mut Tile,
    mut effect: impl FnMut(Step, i64, &mut Tile) -> Option<i64>,
) -> bool {
    use Step::*;
    // An ordinary whole history has no candidates. Only the nonzero,
    // immutable endpoint divisor permits fusing admission with publication.
    if left == 0 && right == 0 && known_right_frame != 0 {
        if effect(AdmitPublish, 0, tile).is_some() { return true; }
        effect(UndoSelected, 0, tile);
        return false;
    }
    if effect(Admit, 0, tile).is_none() {
        effect(UndoSelected, 0, tile);
        return false;
    }
    if !halo(true, left, radius, tile, &mut effect) {
        effect(UndoLeft, 0, tile);
        effect(UndoSelected, 0, tile);
        return false;
    }
    if !halo(false, right, radius, tile, &mut effect) {
        effect(UndoRight, 0, tile);
        effect(UndoSelected, 0, tile);
        effect(UndoLeft, 0, tile);
        return false;
    }
    if effect(Publish, 0, tile).is_some() { return true; }
    for step in [UndoSelected, UndoLeft, UndoRight] { effect(step, 0, tile); }
    false
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_rangeTransaction"]
unsafe extern "system" fn transaction_jni(
    env: Env, _: Object, scratch: Object, left: i32, right: i32, radius: i32, known_right_frame: i32, owner: Object,
) -> u8 {
    if left < 0 || right < 0 || radius <= 0 || owner.is_null() { return 0; }
    let Some(io) = Bridge::new(env, scratch, owner) else { return 0; };
    let mut tile = [0; WORDS];
    u8::from(transaction(left as usize, right as usize, i64::from(radius), known_right_frame, &mut tile, |step, arg, tile| {
        let n = arg as u32 as usize;
        if matches!(step, Step::LeftPin | Step::RightPin) && !io.write(&tile[..2 * n]) { return None; }
        let result = io.call(step as i64, arg)?;
        let copied = match step {
            Step::LeftEndpoint | Step::RightEndpoint => io.read(&mut tile[..8]),
            Step::LeftRead | Step::RightRead if result <= n as i64 => io.read(&mut tile[..HEADER + result as usize * ROW]),
            Step::LeftRead | Step::RightRead => false,
            _ => true,
        };
        copied.then_some(result)
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;

    fn row(id: u32, rate: i64, layout: i64, follows: bool, frames: i64) -> [i64; ROW] {
        [i64::from(id), rate, layout, i64::from(follows), frames * 2, 2]
    }

    #[test]
    fn clock_preserves_fallback_prefix_and_double_edge_bits() {
        let mut clock = Clock::default();
        assert!(clock.add(&[0, 8000, 50, -1, 5, 8000, 0, 32000, 11, 8000]));
        assert_eq!((clock.rate, clock.frames), (8000, 16));
        let mut tile = [0; WORDS];
        assert_eq!(bounds(-0.0, f64::MAX, 2.0, clock, true, &mut tile), 2);
        assert_eq!(tile[..4], [(-0.0f64).to_bits() as i64, 0.002f64.to_bits() as i64, 8000, 16]);
        assert_eq!(bounds(0.0, 10.0, -1.0, Clock::default(), false, &mut tile), -2);
        assert_eq!(bounds(0.0, f64::INFINITY, -1.0, Clock::default(), false, &mut tile), 0);

        let mut clock = Clock::default();
        assert!(clock.add(&[EXACT_INTEGER_LIMIT - 1, 47_999, 1, 47_999]));
        assert!(!clock.add(&[1, 47_999]));
        assert_eq!((clock.rate, clock.frames), (0, EXACT_INTEGER_LIMIT));
        assert_eq!(bounds(1.5, 9.0, 2.0, clock, true, &mut tile), 1);
        assert_eq!(tile[..4], [1.5f64.to_bits() as i64, 2.0f64.to_bits() as i64, 0, EXACT_INTEGER_LIMIT]);

        let mut mixed = Clock::default();
        assert!(!mixed.add(&[5, 8_000, 10, 12_000, 1, 8_000]));
        assert_eq!((mixed.rate, mixed.frames), (0, 5));
        let frozen = Clock { rate: 12_000, frames: i64::MIN + 1 };
        assert_eq!(bounds(0.125, 2.0, 2.0, frozen, false, &mut tile), 1);
        assert_eq!(tile[..4], [0.125f64.to_bits() as i64, 2.0f64.to_bits() as i64, 12_000, i64::MIN + 1]);
    }

    fn scalar(before: bool, endpoint: &[i64; 8], rows: &[[i64; ROW]], radius: i64) -> Vec<(usize, i64, i64)> {
        let own = if before { endpoint[6] } else { endpoint[4] / endpoint[5] - endpoint[6] - endpoint[7] };
        let mut remaining = (radius - own).max(0);
        let mut previous = &endpoint[..ROW];
        let mut admitted = Vec::new();
        for (at, row) in rows.iter().enumerate() {
            if remaining <= 0 { break; }
            let (older, newer) = if before { (&row[..], previous) } else { (previous, &row[..]) };
            if newer[3] == 0 || older[0].wrapping_add(1) & 0xffffffff != newer[0]
                || older[1] != newer[1] || older[2] != newer[2] { break; }
            let available = row[4] / row[5];
            if available <= 0 { break; }
            let count = remaining.min(available);
            admitted.push((at, if before { available - count } else { 0 }, count));
            previous = row;
            remaining -= count;
        }
        if before { admitted.reverse(); }
        admitted
    }

    #[test]
    fn halos_match_scalar_prefixes_wrap_gaps_layout_changes_and_clip() {
        let mut seed = 0x54537e2cf26069b3u64;
        let mut next = || {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            seed
        };
        for _ in 0..40_000 {
            let before = next() & 1 != 0;
            let id = (next() % 8) as u32;
            let frames = (next() % 71 + 1) as i64;
            let start = (next() % frames as u64) as i64;
            let endpoint = [id as i64, 8_000, 2, 1, 2 * frames, 2, start, frames - start];
            let size = (next() % 300) as usize;
            let radius = (next() % 4096 + 1) as i64;
            let defect = (next() % (size + 1) as u64) as usize;
            let cause = next() % 5;
            let mut rows = Vec::with_capacity(size);
            for i in 0..size {
                let step = i as u32 + 1;
                let id = if before { id.wrapping_sub(step) } else { id.wrapping_add(step) };
                let mut row = row(id, 8_000, 2, true, (next() % 19 + 1) as i64);
                if i == defect {
                    match cause {
                        0 => row[0] = (id ^ 8) as i64,
                        1 => row[1] = 32_000,
                        2 => row[2] = 3,
                        3 => row[3] = 0,
                        _ => row[4] = 0,
                    }
                }
                rows.push(row);
            }

            let mut actual = Vec::new();
            assert!(halo(before, size, radius, &mut [0; WORDS], &mut |step, arg, tile| {
                let base = (arg >> 32) as usize;
                let count = arg as u32 as usize;
                match step {
                    Step::LeftEndpoint | Step::RightEndpoint => tile[..8].copy_from_slice(&endpoint),
                    Step::LeftRead | Step::RightRead => {
                        assert!(count <= ROWS && base % 256 + count <= 256);
                        for (i, values) in rows[base..base + count].iter().enumerate() {
                            let at = HEADER + i * ROW;
                            tile[at..at + ROW].copy_from_slice(values);
                        }
                        return Some(count as i64);
                    }
                    Step::LeftPin | Step::RightPin => {
                        actual.extend((0..count).map(|i| (base + i, tile[2 * i], tile[2 * i + 1])));
                    }
                    Step::FinishLeft => actual.reverse(),
                    _ => panic!("unexpected {step:?}"),
                }
                Some(0)
            }));
            assert_eq!(actual, scalar(before, &endpoint, &rows, radius));
        }
    }

    #[test]
    fn reference_failure_releases_partial_then_selected_then_completed_context() {
        use Step::*;
        let successful = [Admit, LeftEndpoint, LeftRead, LeftPin, FinishLeft, RightEndpoint, RightRead, RightPin, Publish];
        for (index, &failure) in successful.iter().enumerate() {
            let mut trace = Vec::new();
            assert!(!transaction(1, 1, 1, 0, &mut [0; WORDS], |step, _, tile| {
                trace.push(step);
                if step == failure { return None; }
                match step {
                    LeftEndpoint | RightEndpoint => tile[..8].copy_from_slice(&[1, 8000, 2, 1, 2, 2, 0, 1]),
                    LeftRead | RightRead => {
                        let id = if step == LeftRead { 0 } else { 2 };
                        tile[HEADER..HEADER + ROW].copy_from_slice(&row(id, 8000, 2, true, 1));
                        return Some(1);
                    }
                    _ => (),
                }
                Some(0)
            }));
            let cleanup: &[Step] = match index {
                0 => &[UndoSelected],
                1..=4 => &[UndoLeft, UndoSelected],
                5..=7 => &[UndoRight, UndoSelected, UndoLeft],
                _ => &[UndoSelected, UndoLeft, UndoRight],
            };
            assert_eq!(&trace[..=index], &successful[..=index]);
            assert_eq!(&trace[index + 1..], cleanup);
        }
    }

    #[test]
    fn no_halo_fuses_success_and_rolls_back_without_extra_callbacks() {
        use Step::*;
        for succeed in [false, true] {
            let mut trace = Vec::new();
            let result = transaction(0, 0, 4096, 2, &mut [0; WORDS], |step, _, _| {
                trace.push(step);
                if !succeed && step == AdmitPublish { None } else { Some(0) }
            });
            assert_eq!(result, succeed);
            if succeed { assert_eq!(trace, [AdmitPublish]); }
            else { assert_eq!(trace, [AdmitPublish, UndoSelected]); }
        }
    }

    #[test]
    fn empty_views_still_validate_right_endpoint_in_original_order() {
        use Step::*;
        let mut trace = Vec::new();
        assert!(!transaction(0, 0, 4096, 0, &mut [0; WORDS], |step, _, _| {
            trace.push(step);
            if step == InvalidFrame { None } else { Some(0) }
        }));
        assert_eq!(trace, [Admit, LeftEndpoint, RightEndpoint, InvalidFrame, UndoRight, UndoSelected, UndoLeft]);
    }

    #[test]
    fn speculative_error_follows_committed_rows_and_never_overrides_gap_or_quota() {
        use Step::*;
        for (gap, radius, success, expected) in [
            (true, 100, true, vec![RightEndpoint, RightRead, RightPin, RightRead]),
            (false, 2, true, vec![RightEndpoint, RightRead, RightPin, RightRead, RightPin]),
            (false, 100, false, vec![RightEndpoint, RightRead, RightPin, RightRead, RightPin, FailedRead]),
        ] {
            let mut trace = Vec::new();
            let result = halo(false, 40, radius, &mut [0; WORDS], &mut |step, arg, tile| {
                trace.push(step);
                match step {
                    RightEndpoint => tile[..8].copy_from_slice(&[0, 8000, 2, 1, 2, 2, 0, 1]),
                    RightRead => {
                        let base = (arg >> 32) as u32;
                        let id = if base != 0 && gap { 3 } else { base + 1 };
                        tile[HEADER..HEADER + ROW].copy_from_slice(&row(id, 8000, 2, true, 1));
                        return Some(1);
                    }
                    FailedRead => return None,
                    _ => (),
                }
                Some(0)
            });
            assert_eq!(result, success);
            assert_eq!(trace, expected);
        }
    }
}

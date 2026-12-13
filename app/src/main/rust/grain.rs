//! Variable-rate projection, phase handoff and source-grain admission.
//! The worker still owns the AudioTrack, buffer lifetime and all callbacks.
const OVERLAP: f64 = 0.008;
const GRAIN: f64 = 0.024;
const HOP: f64 = GRAIN - OVERLAP;
pub const WAIT: i32 = 1;
const FRESH: i32 = 2;
const RESET: i32 = 4;
const FINISH: i32 = 8;
const SHORT_WAIT: i32 = 16;
const BOUNDARY: i32 = 32;
const ISOLATE: i32 = 64;

/// The three optional inputs use NaN for no position. Waits have no payload.
pub fn plan(
    target: f64, lower: f64, upper: f64, rate: f32, pitch: f32, continuous: bool,
    age: i64, since_write: i64, primed: bool, previous: f64, handoff: f64, settled: f64,
) -> (i32, [f64; 4]) {
    if !(lower <= target && target <= upper) || !rate.is_finite() || rate == 0.0 {
        return (WAIT | FINISH, [0.0; 4]);
    }
    let rate = f64::from(rate);
    let speed = rate.abs();
    let forward = rate > 0.0;
    let direction = if forward { 1.0 } else { -1.0 };
    let pitch = f64::from(pitch);
    let sparse = speed < 1.0 && !continuous;
    let cadenced = continuous || sparse;
    let fresh = (0..24_000_000).contains(&age);
    let projected = if cadenced && fresh {
        (target + age as f64 / 1e9 * rate).clamp(lower, upper)
    } else { target };
    let mut flags = if fresh { FRESH } else { 0 };
    let distant = (projected - previous) * direction > 4.0 * HOP;
    // End the old waveform first, unless the transition explicitly owns a tail.
    let reset = fresh && !handoff.is_finite() && distant;
    if reset { flags |= RESET; }
    let has_prior = !reset && previous.is_finite();
    let has_edge = !reset && settled.is_finite();
    let boundary = has_edge && if forward { settled >= upper } else { settled <= lower };
    let anchor = if boundary || (!fresh && primed) {
        None
    } else if handoff.is_finite() {
        Some(handoff.clamp(lower, upper))
    } else if has_edge {
        let lead = if cadenced { OVERLAP * speed } else { 0.0 };
        ((settled - projected) * direction <= lead).then_some(settled)
    } else if !has_prior {
        Some(projected)
    } else if cadenced {
        // A new grain must contribute at least one overlap of new material.
        let hop = (HOP * speed).max(OVERLAP * pitch);
        let distance = (projected - previous) * direction;
        (distance + 1e-9 >= hop - OVERLAP * speed)
            .then(|| (previous + direction * hop).clamp(lower, upper))
    } else {
        let distance = (target - previous) * direction;
        if distance + 1e-9 < HOP { None }
        else if distant { Some(target) }
        else { Some(previous + direction * distance.min(HOP * speed.max(1.0))) }
    };
    let too_late = |from: f64, to: f64| {
        let progress = ((to - from) * direction).max(0.0);
        OVERLAP * pitch - progress > 2.0 * OVERLAP * speed
    };
    let Some(anchor) = anchor else {
        if !fresh || (sparse && has_prior && since_write >= 8_000_000 && too_late(previous, projected)) {
            flags |= FINISH;
        }
        if cadenced && fresh { flags |= SHORT_WAIT; }
        return (flags | WAIT, [0.0; 4]);
    };
    let length = GRAIN * pitch;
    let preserve = handoff.is_finite() || has_edge || (cadenced && has_prior);
    let (start, end) = if forward {
        let start = if preserve { anchor } else { anchor.min(upper - length).max(lower) };
        (start, (start + length).min(upper))
    } else {
        let end = if preserve { anchor } else { anchor.max(lower + length).min(upper) };
        ((anchor - length).max(lower), end)
    };
    // Retain selection-relative rounding; the completed comparison is observable.
    let duration = upper - lower;
    let completed = lower + if forward && end - lower >= duration { duration }
        else if !forward && start - lower <= 0.0 { 0.0 } else { anchor - lower };
    let boundary = completed != anchor || if forward { end >= upper } else { start <= lower };
    if boundary { flags |= BOUNDARY; }
    if !fresh || boundary || (sparse && too_late(anchor, projected + rate * OVERLAP)) {
        flags |= ISOLATE;
    }
    (flags, [anchor, start, end, completed])
}

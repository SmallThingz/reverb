//! Variable-rate projection, phase handoff and source-grain admission.
//! The worker still owns the AudioTrack, buffer lifetime and all callbacks.
const OVERLAP: f64 = 0.008;
const GRAIN: f64 = 0.024;
const HOP: f64 = GRAIN - OVERLAP;
pub const WAIT: i32 = 1;
const FRESH: i32 = 2;
pub const RESET: i32 = 4;
const FINISH: i32 = 8;
const SHORT_WAIT: i32 = 16;
const BOUNDARY: i32 = 32;
const ISOLATE: i32 = 64;
pub const PARK: i32 = 128;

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
        // A stale, primed gesture cannot advance with time alone. After
        // FINISH drains any tail, only a new command or retirement can act.
        if primed && age >= 24_000_000 { flags |= PARK; }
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

/// A cache belongs to just one source and transport. Reuse the *actual* PCM span
/// within half a frame; a short read never earns the full requested span.
pub fn window(
    [anchor, start, end, _]: [f64; 4], lower: f64, upper: f64, hz: i32,
    native_rate: bool, cached_start: f64, cached_end: f64,
    rate: f32, pitch: f32, continuous: bool, tail: f64,
) -> (f64, f64, i32) {
    const HALF_SPAN: f64 = HOP * 4.0 + GRAIN * 3.0;
    let hz = f64::from(hz);
    let tolerance = 0.5 / hz;
    let hit = start >= cached_start - tolerance && end <= cached_end + tolerance;
    let (origin, limit) = if hit {
        (cached_start, f64::NAN)
    } else {
        let mut first = (anchor - HALF_SPAN).max(lower);
        if native_rate {
            let aligned = unsafe { floor(first * hz).max(ceil(lower * hz)) } / hz;
            // Rounding inward must not cut away the requested grain.
            if aligned >= lower && aligned <= start { first = aligned; }
        }
        (first, (anchor + HALF_SPAN).min(upper))
    };
    let speed = rate.abs();
    let retained = if continuous && tail.is_finite() {
        let edge = if rate >= 0.0 { start } else { end };
        let frame = (edge - origin) * hz;
        // Kotlin roundToInt breaks exact halves toward +infinity. Adding 0.5
        // before floor would also round the representable value just below it.
        let base = unsafe { floor(frame) };
        let nominal = (base + f64::from(frame - base >= 0.5)) as i32;
        ((tail - origin) * hz - f64::from(nominal)).abs()
    } else { 0.0 };
    let shift = if continuous && (speed != 1.0 || retained >= 0.5) {
        // Preserve the Float subtraction before projecting the slip into frames.
        let slip = f64::from((speed - pitch).abs()) * HOP * hz;
        (unsafe { ceil((slip * 2.0).max(retained)) } as i32).wrapping_add(2)
    } else { 0 };
    (if hit { f64::NAN } else { origin }, limit, shift)
}

/// One worker's two independent physical-track pressure histories. Clearing
/// transport measurements never reverses a physical adaptation already made.
/// Layout: grain flags, added lookahead, unity flags, previous underruns,
/// previous slow render, previous observed low-queue underrun.
pub fn pressure(
    state: &mut [i64; 6], rate: i32, event: i32, now: i64, age: i64, queued: i64, sample: i64,
) -> bool {
    const DISABLED: i64 = 1;
    const OBSERVED: i64 = 1;
    const PRESSURE: i64 = 2;
    let [grain, extra, unity, underruns, slow_at, low_at] = state;
    let frames = |ms: i64| (i64::from(rate) * ms + 500).div_euclid(1000);
    let repeated = |flags: i64, last| {
        flags & PRESSURE != 0 && (0..=250_000_000).contains(&now.wrapping_sub(last))
    };
    let fresh = (0..=24_000_000).contains(&age);
    let scarce = (0..=frames(4)).contains(&queued);
    match event {
        0 => *unity = 0,
        1 if *grain & DISABLED == 0 => {
            if !fresh { *grain = 0; }
            else if scarce && sample >= 16_000_000 {
                let disable = repeated(*grain, *slow_at);
                *slow_at = now;
                *grain = if disable { DISABLED } else { PRESSURE };
                return disable;
            }
        }
        2 if *extra == 0 => {
            if !fresh { *unity = 0; }
            else {
                let increased = *unity & OBSERVED != 0 && sample > *underruns;
                *underruns = sample;
                *unity |= OBSERVED;
                if increased && scarce {
                    let expand = repeated(*unity, *low_at);
                    *low_at = now;
                    *unity |= PRESSURE;
                    if expand { *extra = frames(8); }
                    return expand;
                }
            }
        }
        _ => {}
    }
    false
}

#[link(name = "m")]
unsafe extern "C" {
    fn log(x: f64) -> f64;
    fn floor(x: f64) -> f64;
    fn ceil(x: f64) -> f64;
}

/// One immutable source-gesture decision. Preserve a zero-crossing's last
/// queued direction until a real reversal. The standalone renderer also
/// accepts rates outside the gesture clamp (without changing its 3x pitch cap).
pub fn command(
    source: f32, bounded: bool, start: f64, end: f64,
    old_start: f64, old_end: f64, previous: i32,
) -> i64 {
    let rate = if !source.is_finite() { 0.0 }
        else if bounded { source.clamp(-4096.0, 4096.0) }
        else { source };
    let direction = if rate > 0.0 { 1 } else if rate < 0.0 { -1 } else { previous };
    let reverses = previous != 0 && direction != previous;
    let retires = reverses || start > old_start || end < old_end;

    let speed = rate.abs();
    let pitch = if speed <= 1.0 { 1.0 } else {
        // Match Float.log2: round once after the double log quotient.
        let octaves = unsafe { log(f64::from(speed)) } / core::f64::consts::LN_2;
        (1.0 + octaves as f32 * 0.06).min(3.0)
    };
    let unity = (speed - 1.0).abs() <= 0.0001;
    let continuous = (f64::from(speed) - f64::from(pitch)).abs() * HOP <= f64::from(pitch) * OVERLAP;
    // Lower word: exact signed rate. Upper word: the pitch offset in [0, 0xc00000]
    // plus one flag byte. No second managed object, array or retained JNI handle.
    let flags = (direction + 1) | (retires as i32) << 2 | (reverses as i32) << 3
        | (unity as i32) << 4 | (continuous as i32) << 5;
    let offset = pitch.to_bits() - 1.0_f32.to_bits();
    (i64::from(flags) << 56) | (i64::from(offset) << 32) | i64::from(rate.to_bits())
}

/// Build from last resort to first choice. Each 16-bit lane is the exact
/// rate in tens of Hz plus output flags. Music at 48 kHz is not a duplicate
/// of the 48 kHz low-latency speech fallback, even without a shared session.
pub fn track_plan(preferred_min: i32, source_rate: i32, ordinary: bool, session: bool) -> i64 {
    const MUSIC: i64 = 1 << 14;
    const SHARE: i64 = 1 << 15;
    let mut plan = 48_000 / 10;
    if preferred_min > 0 {
        plan = (plan << 16) | (96_000 / 10);
    }
    if ordinary && matches!(source_rate, 44_100 | 48_000) {
        let native = MUSIC | i64::from(source_rate / 10);
        plan = (plan << 16) | native;
        if session {
            plan = (plan << 16) | native | SHARE;
        }
    }
    plan
}

//! Inline waveform input, in milliseconds. Playback and file access remain
//! platform-owned. No allocations on pointer movement. The same boundaries
//! serve touch drags, fine seek and accessibility actions.
pub mod inline;

const PLAYHEAD: i32 = 0;
const START: i32 = 1;
const END: i32 = 2;

fn pair(start: i32, end: i32) -> i64 {
    ((start as i64) << 32) | end as u32 as i64
}

fn bounds(duration: i32, target: i32) -> (i32, i32) {
    let gap = duration.min(50);
    match target {
        START => (0, duration - gap),
        END => (gap, duration),
        _ => (0, duration),
    }
}

fn adjust(duration: i32, start: i32, end: i32, target: i32, request: i32) -> i64 {
    let start = start.clamp(0, duration);
    let end = end.clamp(start, duration);
    if target == PLAYHEAD {
        return pair(start, end);
    }
    // Normalize malformed and collapsed drafts without overflowing i32::MAX.
    let gap = duration.min(50);
    let end = end.max(start.saturating_add(gap).min(duration));
    let start = start.min(end - gap);
    let (lo, hi) = bounds(duration, target);
    let next = request.clamp(lo, hi);
    if target == START {
        pair(next, end.max(next + gap))
    } else {
        pair(start.min(next - gap), next)
    }
}

fn hit(pointer: i32, start: i32, end: i32, threshold: i32, active: i32) -> i32 {
    let threshold = threshold.max(0) as u32;
    let first = pointer.abs_diff(start);
    let last = pointer.abs_diff(end);
    if first <= threshold && first <= last {
        START
    } else if last <= threshold {
        END
    } else {
        active
    }
}

/// Keep the exact submillisecond remainder only if playback still reports
/// our last rounded sample. Advancing past an edge introduces no reverse debt.
/// The host invalidates the carry when duration, target or gesture changes.
fn fine(target: i32, duration: i32, previous: f64, current: i32, seconds: f32) -> f64 {
    let (lo, hi) = bounds(duration, target);
    // Both half-integer boundaries are exactly representable for all i32s.
    let rounded_here = (current as f64 - 0.5..current as f64 + 0.5).contains(&previous);
    let origin = if rounded_here && (lo as f64..=hi as f64).contains(&previous) {
        previous
    } else {
        current as f64
    };
    let delta = if seconds.is_finite() {
        seconds as f64 * 1000.0
    } else {
        0.0
    };
    (origin + delta).clamp(lo as f64, hi as f64)
}

/// The low two operation bits select playhead/start/end. Output is usually
/// a (start, end) pair, high word first. The other return types are noted below.
pub fn project(op: i32, duration: i32, start: i32, end: i32, value: i32, aux: i32) -> i64 {
    let target = op & 3;
    let d = duration.max(1);
    match op & !3 {
        0 => adjust(d, start, end, target, value),
        4 => {
            let current = if target == START { start } else { end };
            adjust(d, start, end, target, current.saturating_add(value))
        }
        8 => value.clamp(0, d).saturating_add(aux).clamp(0, d) as i64, // cursor + delta
        12 => hit(value, start, end, aux, target) as i64,
        16 => {
            (if target == END {
                end.saturating_sub(3000).max(start)
            } else {
                start
            }) as i64
        }
        20 | 24 if duration <= 0 || target == PLAYHEAD => -1,
        20 => {
            let (lo, hi) = bounds(d, target);
            pair(lo, hi)
        }
        24 => {
            // Float accessibility endpoints must retain exact millisecond
            // bounds even when they cannot represent every integer tick.
            let seconds = f32::from_bits(value as u32);
            if !seconds.is_finite() {
                return -1;
            }
            let (lo, hi) = bounds(d, target);
            let ms = if seconds <= lo as f32 / 1000.0 {
                lo as f64
            } else if seconds >= hi as f32 / 1000.0 {
                hi as f64
            } else {
                seconds as f64 * 1000.0
            };
            ms.to_bits() as i64
        }
        28 => {
            let x = f32::from_bits(value as u32);
            let width = f32::from_bits(aux as u32);
            let fraction = (x / width).clamp(0.0, 1.0);
            let ms = ((duration as f32 * fraction) as i32).clamp(0, duration.max(0));
            if target == PLAYHEAD {
                ms as i64
            } else {
                adjust(d, start, end, target, ms)
            }
        }
        // The two endpoint words carry an exact f64, not rounded endpoints.
        32 => fine(
            target,
            d,
            f64::from_bits(pair(start, end) as u64),
            value,
            f32::from_bits(aux as u32),
        )
        .to_bits() as i64,
        36 | 40 | 44 | 48 if target < 2 => crate::range::project(
            op,
            f32::from_bits(duration as u32),
            f32::from_bits(start as u32),
            f32::from_bits(end as u32),
            f32::from_bits(value as u32),
            f32::from_bits(aux as u32),
        ),
        52 if target == 0 => crate::range::restore(
            f32::from_bits(duration as u32),
            pair(start, end),
            pair(value, aux),
        ),
        52 if target == 1 || target == 2 => crate::range::rebind(
            target == 1,
            f32::from_bits(duration as u32),
            f32::from_bits(start as u32),
            f32::from_bits(end as u32),
            f32::from_bits(value as u32),
            f32::from_bits(aux as u32),
        ),
        56 if target == 0 => crate::range::transport(duration, start, end),
        56 if target == 1 || target == 2 => crate::range::preview_window(
            f32::from_bits(start as u32), f32::from_bits(end as u32), target == 2,
        ),
        _ => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fine_seek_drops_residuals_on_external_movement_and_at_the_edge() {
        let first = fine(START, 1000, f64::NAN, 500, 0.0004);
        let second = fine(START, 1000, first, 500, 0.0004);
        assert!(first < 500.5 && second > 500.5);
        assert_eq!(fine(START, 1000, second, 700, 0.), 700.);
        assert_eq!(fine(START, 1000, second, 501, 1.), 950.);
        assert_eq!(fine(END, 1000, 71.2, 71, f32::NAN), 71.2);
        assert_eq!(fine(END, 1000, 71.2, 71, -1.), 50.);
    }

    #[test]
    fn crossing_a_boundary_pushes_the_other_without_overflow() {
        assert_eq!(project(START, 900, 50, 200, 190, 0), pair(190, 240));
        assert_eq!(project(END, 900, 50, 200, 60, 0), pair(10, 60));
        assert_eq!(project(START, 41, 1, 40, 0, 0), pair(0, 41));
        let last = i32::MAX;
        assert_eq!(
            project(4 | START, last, last, last, last, 0),
            pair(last - 50, last)
        );
        assert_eq!(
            project(4 | END, last, last, last, last, 0),
            pair(last - 50, last)
        );
        assert_eq!(project(8, last, 0, 0, last, last), last as i64);
    }

    #[test]
    fn handles_and_playhead_share_the_physical_projection() {
        assert_eq!(hit(10, 0, 20, 10, END), START);
        assert_eq!(hit(10, 0, 20, 9, END), END);
        let at_half = |target| {
            project(
                28 | target,
                400,
                0,
                200,
                50f32.to_bits() as i32,
                100f32.to_bits() as i32,
            )
        };
        assert_eq!(at_half(START), pair(200, 250));
        assert_eq!(at_half(END), pair(0, 200));
        assert_eq!(at_half(PLAYHEAD), 200);
        let last = i32::MAX;
        let raw = ((last - 50) as f32 / 1000.0).to_bits() as i32;
        assert_eq!(
            f64::from_bits(project(24 | START, last, 0, 0, raw, 0) as u64),
            (last - 50) as f64
        );
    }
}

const PREPARED: i32 = 1;
const TRIM: i32 = 2;
const SAVING: i32 = 4;
const RELEASED: i32 = 8;
const VISIBLE: i32 = 16;
const RESUMED: i32 = 32;
const SCRUB: i32 = 64;
const SHUTTLE: i32 = 128;
const BACK: i32 = 256;
const STARTING: i32 = 512;
const PLAYING: i32 = 1024;
const PREPARING: i32 = 2048;
const CAN_SCRUB: i32 = 4096;

/// Match the service's recording before adopting its clock. A retained
/// nonmatching expansion must never keep that service's 250ms timer running.
/// Waveform permission is independent of playback: deferred restoration
/// requires catalog proof and a started, visible owner. Explicit expansion
/// can still read the verified file before the window resumes.
pub fn source(facts: i32) -> i32 {
    let matching = facts & (1 | 16) == 1;
    let ready = !matching || facts & 2 != 0;
    let pause = matching && facts & (4 | 8) != 0;
    let preparing = matching && facts & (4 | 8) == 8;
    let adopt = matching && facts & 32 == 0;
    let observe = matching && facts & (64 | 128) == 64 | 128;
    let deferred = facts & 512 != 0;
    let owns_started_row = facts & (64 | 1024 | 2048) == 64 | 1024 | 2048;
    let waveform = facts & 256 != 0 && (!deferred || owns_started_row);
    i32::from(ready)
        | (i32::from(pause) << 1)
        | (i32::from(preparing) << 2)
        | (i32::from(adopt) << 3)
        | (i32::from(observe) << 4)
        | (i32::from(waveform) << 5)
}

#[test]
fn source_observes_only_the_current_foreground_transport() {
    let visible = 64 | 128;
    let playing = 1 | 2 | 4;
    assert_eq!(source(visible), 1);
    assert_eq!(source(playing | visible), 1 | 2 | 8 | 16);
    assert_eq!(source(playing | visible | 32), 1 | 2 | 16);
    assert_eq!(source(playing | visible | 16), 1);
    assert_eq!(source(playing | 64), 1 | 2 | 8);
    assert_eq!(source(1 | 8 | visible), 2 | 4 | 8 | 16);
    let deferred = 256 | 512 | 64 | 1024 | 2048;
    assert_eq!(source(256), 1 | 32);
    assert_eq!(source(deferred), 1 | 32);
    for gate in [256, 64, 1024, 2048] {
        assert_eq!(source(deferred & !gate), 1);
    }
}

/// Admission at input edges, not paint time. VISIBLE includes the current
/// row check. An ordinary service can accept a command before preparing;
/// trim and shuttle preview require an active local playback owner.
pub fn controls(facts: i32) -> i32 {
    const REQUESTED: i32 = 1 << 13;
    const PENDING: i32 = 1 << 14;
    let active = facts & (VISIBLE | RESUMED | SAVING) == VISIBLE | RESUMED;
    let ordinary = active && facts & TRIM == 0;
    let trim = active && facts & (TRIM | PREPARED | RELEASED) == TRIM | PREPARED;
    let shuttle = (ordinary || trim) && facts & (RELEASED | SHUTTLE) == 0;
    // Bind can occur before RESUMED. Keep that grant until a later resume.
    let arm = facts & (VISIBLE | TRIM | REQUESTED | SAVING) == VISIBLE;
    let start = arm && facts & (PREPARED | RESUMED | PENDING) == PREPARED | RESUMED | PENDING;
    i32::from(ordinary)
        | (i32::from(trim) << 1)
        | (i32::from(shuttle) << 2)
        | (i32::from(arm) << 3)
        | (i32::from(facts & VISIBLE == 0) << 4)
        | (i32::from(start) << 5)
}

#[test]
fn playback_grants_follow_the_visible_expansion_not_its_paint_state() {
    let active = VISIBLE | RESUMED;
    assert_eq!(controls(0), 16);
    assert_eq!(controls(VISIBLE), 8);
    assert_eq!(controls(active | RELEASED), 1 | 8);
    assert_eq!(controls(active | TRIM), 0);
    assert_eq!(controls(active | TRIM | PREPARED), 2 | 4);
    assert_eq!(controls(active | TRIM | PREPARED | SHUTTLE), 2);
    assert_eq!(controls(active | SAVING), 0);
    let pending = active | PREPARED | 1 << 14;
    assert_eq!(controls(pending), 1 | 4 | 8 | 32);
    assert_eq!(controls(pending | 1 << 13), 1 | 4);
}

/// Projection of the active recording revision. For a real boundary callback,
/// the host supplies live row ownership and window focus as the VISIBLE bit.
pub fn player(facts: i32) -> i32 {
    let active = facts & (VISIBLE | RESUMED) == VISIBLE | RESUMED;
    let ready = facts & PREPARED != 0;
    let trim = facts & TRIM != 0;
    let dragging = facts & (SCRUB | SHUTTLE) != 0;
    let fine = facts & SAVING == 0 && (ready || !trim);
    let edit = active && trim && fine && !dragging && facts & (BACK | RELEASED) == 0;
    let preparing = facts & STARTING != 0 || (!trim && facts & PREPARING != 0);
    let clock = if dragging {
        0
    } else if trim {
        8
    } else {
        16
    };
    let seek = if trim { ready } else { facts & CAN_SCRUB != 0 };
    i32::from(edit)
        | (i32::from(active) << 1)
        | (i32::from(preparing) << 2)
        | clock
        | (i32::from(seek) << 5)
        | (i32::from(fine) << 6)
        | (i32::from(facts & (PLAYING | STARTING) != 0) << 7)
}

/// Keep gesture identity and pointer-tree invalidation on the same decision as chrome.
/// A change in preparation while trimming must not reset a live gesture or consume
/// the ordinary preparation transition when the playhead returns.
pub fn binding(facts: i32) -> i32 {
    let chrome = player(facts);
    let trim = facts & TRIM != 0;
    let target = if trim { (facts >> 14) & 3 } else { PLAYHEAD };
    let previous = (facts >> 16) & 7;
    let next = target | ((facts & PREPARED) << 2);
    let (token, key) = if previous & 3 == target && (trim || previous == next) {
        (previous, 0)
    } else if trim {
        (next, 1)
    } else {
        (next, 2)
    };
    // Node membership depends only on fine-seek enablement, trim mode and error presence.
    let nodes = ((chrome >> 6) & 1) | (facts & TRIM) | ((facts >> 11) & 4);
    chrome | (nodes << 8) | (key << 11) | (token << 16)
}

#[test]
fn a_gesture_owns_the_clock_but_back_alone_only_blocks_trim_input() {
    let ready = 1 | 2 | 16 | 32;
    assert_eq!(player(ready), 1 | 2 | 8 | 32 | 64);
    assert_eq!(player(ready | 64), 2 | 32 | 64);
    assert_eq!(player(ready | 128), 2 | 32 | 64);
    assert_eq!(player(ready | 256), 2 | 8 | 32 | 64);
    assert_eq!(player(ready | 4), 2 | 8 | 32);
    assert_eq!(player(2048 | 4096), 4 | 16 | 32 | 64);
}

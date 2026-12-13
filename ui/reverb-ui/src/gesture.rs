//! Pointer policies only. The host retains stream identities and dispatches
//! consumption to the original platform change, never a copied pointer.
//! Pull tension adapted from AndroidX Material3 1.4.0 PullToRefresh.kt,
//! Copyright 2023 The Android Open Source Project, Apache-2.0.

const OUTSIDE: i64 = 1;
const SLOP: i64 = 2;
const DRAG: i64 = 3;
const WAIT_UP: i64 = 4;
const FIRST_MAIN: i64 = 8;
const VERIFY_FINAL: i64 = 16;
const CONSUME: i64 = 32;
const TRANSFER: i64 = 64;
const DISMISS: i64 = 128;

const CONSUMED: i32 = 1;
const LIFTED: i32 = 2;
const REPLACEMENT: i32 = 4;
const MISSING: i32 = 8;

fn pack(value: f32, bits: i64) -> i64 {
    ((value.to_bits() as i64) << 32) | bits
}

fn down(x: f32, width: f32) -> i64 {
    let edge = width * 0.13;
    if x.is_finite() && width.is_finite() && width > 0.0 && (x <= edge || x >= width - edge) {
        SLOP | FIRST_MAIN
    } else {
        OUTSIDE
    }
}

// Before slop the high word is signed travel. After crossing, it is only
// the accepted downward distance, never the initial touch slop.
fn movement(state: i64, flags: i32, delta: f32, limit: f32) -> i64 {
    let phase = state & 7;
    let held = f32::from_bits((state >> 32) as u32);
    let consumed = flags & CONSUMED != 0;
    if state & FIRST_MAIN != 0 {
        return SLOP;
    }
    if flags & MISSING != 0 || (phase == SLOP && consumed) {
        return WAIT_UP;
    }
    if flags & LIFTED != 0 {
        if flags & REPLACEMENT != 0 {
            return pack(held, phase | TRANSFER);
        }
        return if phase == DRAG && !consumed && held >= limit {
            WAIT_UP | DISMISS
        } else {
            WAIT_UP
        };
    }
    match phase {
        SLOP => {
            let travel = held + delta;
            if travel.abs() >= limit {
                if travel > limit {
                    pack(travel - limit, DRAG | CONSUME)
                } else {
                    // Reserved upward or exact-slop crossings cancel clicks
                    // but restart accumulation instead of scrolling the list.
                    SLOP | CONSUME
                }
            } else {
                pack(travel, SLOP | VERIFY_FINAL)
            }
        }
        DRAG if delta == 0.0 => pack(held, DRAG),
        DRAG if consumed => WAIT_UP,
        DRAG => pack((held + delta).max(0.0), DRAG | CONSUME),
        _ => phase,
    }
}

fn pull(held: f32, delta: f32, threshold: f32) -> i64 {
    let distance = (held + delta).max(0.0);
    let adjusted = distance * 0.5;
    let offset = if adjusted <= threshold {
        adjusted
    } else {
        let t = ((adjusted / threshold).abs() - 1.0).clamp(0.0, 2.0);
        threshold + threshold * (t - t * t / 4.0)
    };
    pack(distance, offset.to_bits() as i64)
}

fn reanchor(held: f32, anchor: f32, raw: f32) -> f32 {
    if raw == anchor {
        held
    } else if raw == 1.0 {
        1.0
    } else if raw < anchor {
        held * raw / anchor
    } else {
        held + (1.0 - held) * (raw - anchor) / (1.0 - anchor)
    }
}

// Panel target in the high word; low bit is snap vs tween. The host keeps
// the frame subscription, not a new animation per raw drag sample.
fn panel(previous: i64, facts: i32, drag: f32, presented: f32) -> i64 {
    const VISIBLE: i32 = 1;
    const DRAGGING: i32 = 2;
    const COMMITTED: i32 = 4;
    const BACK_OWNER: i32 = 8;
    const RUNNING: i32 = 16;
    let visible = facts & VISIBLE != 0;
    let dragging = facts & DRAGGING != 0;
    let snap = dragging || (!visible && facts & COMMITTED != 0);
    let target = if dragging {
        drag
    } else {
        u8::from(visible) as f32
    };
    let running = facts & RUNNING != 0;
    let was_snap = previous & 1 != 0;
    let old = f32::from_bits((previous >> 32) as u32);
    let command = if facts & BACK_OWNER != 0 || (running && old == target && was_snap == snap) {
        0 // retain the current owner
    } else if target == presented {
        2 // retire an obsolete target, no frame needed
    } else if running && was_snap && snap {
        4 // coalesce into the outstanding snap
    } else {
        6 // replace
    };
    pack(target, command | i64::from(snap))
}

/// Predictive starts and ordinary Back can both interrupt an in-flight panel
/// opening or cancellation. Only the live Android callback owns the channel.
fn back(facts: i32) -> i64 {
    let enabled = facts & 1 != 0;
    let panel = facts & 2 != 0;
    let animate = facts & 4 != 0;
    let cancelling = facts & 8 != 0;
    let active = facts & 16 != 0;
    let moved = facts & 32 != 0;
    let predictive_channel = facts & 64 != 0;
    let committed = facts & 128 != 0;
    // A start or press can be fresh (0), reverse the old settle (1),
    // take a panel's exact pose (2), or finish the live channel (3).
    let origin = if enabled && panel {
        2
    } else {
        i64::from(cancelling)
    };
    let start = if origin == 1 && !animate { 0 } else { origin };
    let press = if predictive_channel { 3 } else { origin };
    let cancel = if cancelling {
        1
    } else if enabled && animate && active && moved {
        2
    } else {
        0
    };
    let retire = enabled && !committed && (panel || animate);
    start | (cancel << 2) | (press << 4) | (i64::from(retire) << 6)
}

/// Keep both reveal fractions in the same order throughout the gesture.
/// Begin uses the visible poses; subsequent updates preserve physical pixels.
fn reveal(poses: i64, routes: i32, delta: f32, height: f32) -> i64 {
    let update = |route, held| {
        let fraction = if routes & route == 0 {
            0.0
        } else if routes & 4 != 0 {
            held
        } else if height <= 0.0 {
            0.0
        } else if route == 1 {
            (held * height + delta) / height
        } else {
            (held * height - delta) / height
        };
        fraction.clamp(0.0, 1.0)
    };
    pack(
        update(1, f32::from_bits((poses >> 32) as u32)),
        update(2, f32::from_bits(poses as u32)).to_bits() as i64,
    )
}

pub fn step(event: i32, state: i64, flags: i32, a: f32, b: f32) -> i64 {
    match event {
        0 => down(a, b),
        1 => movement(state, flags, a, b),
        2 => pull(a, b, flags as f32),
        3 => reanchor(a, b, f32::from_bits(flags as u32)).to_bits() as i64,
        4 => panel(state, flags, a, b),
        5 => back(flags),
        6 => reveal(state, flags, a, b),
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drag_bursts_share_one_frame_until_cancelled_or_replaced() {
        let pending = panel(0, 2, 0.25, 0.0);
        assert_eq!(pending, pack(0.25, 7));
        assert_eq!(panel(pending, 18, 0.5, 0.0), pack(0.5, 5));
        assert_eq!(panel(pending, 18, 0.25, 0.0), pack(0.25, 1));
        assert_eq!(panel(pending, 18, 0.0, 0.0), pack(0.0, 3));
        assert_eq!(panel(pending, 17, 0.5, 0.0), pack(1.0, 6));
        assert_eq!(panel(pending, 24, 0.5, 0.0), pack(0.0, 0));
        assert_eq!(panel(0, 4, 0.0, 0.5), pack(0.0, 7));
    }

    #[test]
    fn cancellation_never_settles_twice_or_clears_a_commit() {
        assert_eq!(back(1 | 4 | 16 | 32), 8 | 64);
        assert_eq!(back(1 | 4 | 16 | 32 | 8), 1 | 4 | 16 | 64);
        assert_eq!(back(1 | 2 | 64 | 128), 2 | 48);
        assert_eq!(back(2 | 4 | 16 | 32), 0);
    }

    #[test]
    fn reveal_preserves_accepted_pose_and_reverses_for_library() {
        let poses = pack(0.3, 0.8f32.to_bits() as i64);
        let start = reveal(poses, 6, 0.0, 0.0);
        assert_eq!(start, pack(0.0, 0.8f32.to_bits() as i64));
        assert_eq!(reveal(start, 2, 30.0, 100.0), 0.5f32.to_bits() as i64);
        assert_eq!(reveal(poses, 1, 20.0, 100.0), pack(0.5, 0));
        assert_eq!(reveal(poses, 1, 20.0, 0.0), 0);
    }

    #[test]
    fn replacement_keeps_post_slop_travel_but_consumed_release_never_commits() {
        let first = movement(down(13.0, 100.0), 0, 1.0, 4.0);
        assert_eq!(first, SLOP);
        let rejected = movement(first, 0, -8.0, 4.0);
        assert_eq!(rejected, SLOP | CONSUME);
        let drag = movement(rejected, 0, 10.0, 4.0);
        let next = movement(drag, LIFTED | REPLACEMENT, 0.0, 0.0);
        assert_eq!(next, pack(6.0, DRAG | TRANSFER));
        assert_eq!(movement(next, LIFTED, 0.0, 6.0), WAIT_UP | DISMISS);
        assert_eq!(movement(next, LIFTED | CONSUMED, 0.0, 6.0), WAIT_UP);
        assert_eq!(movement(next, LIFTED, 0.0, 6.1), WAIT_UP);
        assert_eq!(movement(next, 0, -12.0, 4.0), DRAG | CONSUME);
    }

    #[test]
    fn real_edges_only_and_tension_plateau() {
        assert_eq!(down(87.0, 100.0), SLOP | FIRST_MAIN);
        assert_eq!(down(86.99, 100.0), OUTSIDE);
        assert_eq!(down(f32::NAN, 100.0), OUTSIDE);
        assert_eq!(down(0.0, 0.0), OUTSIDE);
        assert_eq!(
            pull(320.0, 680.0, 80.0),
            pack(1000.0, 160f32.to_bits() as i64)
        );
        assert_eq!(reanchor(0.5, 1.0, 1.0), 0.5);
        assert_eq!(reanchor(0.5, 0.0, 0.5), 0.75);
    }
}

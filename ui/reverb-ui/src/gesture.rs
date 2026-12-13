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

pub fn step(event: i32, state: i64, flags: i32, a: f32, b: f32) -> i64 {
    match event {
        0 => down(a, b),
        1 => movement(state, flags, a, b),
        2 => pull(a, b, flags as f32),
        3 => reanchor(a, b, f32::from_bits(flags as u32)).to_bits() as i64,
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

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

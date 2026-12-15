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

/// Shared lifecycle for Library selection/row, Range and retained Main
/// panels. Android owns Back callbacks, native jobs, channels and frame
/// subscriptions. A suspended/retired job never writes this word again.
fn back_owner(state: i64, event: i32, facts: i32) -> i64 {
    const ACTIVE: i64 = 1;
    const COMMITTED: i64 = 2;
    const CANCELLING: i64 = 4;
    const PREDICTIVE: i64 = 8;
    const STARTED: i64 = 16;
    const ENABLED: i64 = 32;
    const DO: i64 = 64;
    const RESET_PROGRESS: i64 = 128;
    const RESET_EDGE: i64 = 256;
    let s = state & 63;
    let flag = facts & 1 != 0;
    match event {
        // Android callback enabled, panel handoff, animate, progress > 0, channel.
        0 => back(
            (facts & 7)
                | i32::from(s & CANCELLING != 0) << 3
                | i32::from(s & ACTIVE != 0) << 4
                | ((facts & 8) << 2)
                | i32::from(s & PREDICTIVE != 0 && facts & 16 != 0) << 6
                | i32::from(s & COMMITTED != 0) << 7,
        ),
        1 => s & !COMMITTED, // forward motion
        2 => {
            let next = if flag { s | ENABLED } else { s & !ENABLED };
            if s != next {
                next | DO
            } else {
                s
            }
        }
        // A native enabled-effect runs after the published callback state;
        // its captured input, not a later event, controls the visible reset.
        3 if flag => (s & !COMMITTED) | if s & ACTIVE == 0 { RESET_PROGRESS } else { 0 },
        3 if s & COMMITTED == 0 => (s & !ACTIVE) | RESET_PROGRESS | RESET_EDGE,
        3 => s,
        4 => (s & !(STARTED | PREDICTIVE | CANCELLING)) | if flag { CANCELLING } else { 0 },
        5 => s | PREDICTIVE, // unconsumed platform predictive channel
        6 => (s & !PREDICTIVE) | if flag && s & PREDICTIVE == 0 { DO } else { 0 },
        7 => {
            let started = if flag { s | STARTED } else { s }; // current Job
            if facts & 2 != 0 {
                (started & !COMMITTED) | ACTIVE | DO
            } else {
                started
            }
        }
        8 => s | COMMITTED,
        9 => (s & !PREDICTIVE) | if s & STARTED == 0 { DO } else { 0 },
        10 => {
            let clear = ACTIVE | CANCELLING | PREDICTIVE | STARTED;
            (s & !(clear | if flag { 0 } else { COMMITTED })) | RESET_EDGE
        }
        11 => s & !STARTED,
        12 => s | STARTED,
        _ => s,
    }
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

/// Incidents captures a partially open panel rather than treating every
/// gesture as a dismissal from 100%. State high word is that captured pose;
/// low nibble is open, Back permitted, gesture active, dismissal committed.
fn incident(state: i64, event: i32, settled: f32, progress: f32) -> i64 {
    const OPEN: i64 = 1;
    const ALLOW: i64 = 2;
    const ACTIVE: i64 = 4;
    const COMMITTED: i64 = 8;
    const RESET: i64 = 16;
    const REVOKE: i64 = 32;
    const RETARGET: i64 = 64;

    let mut bits = state & 15;
    let origin = f32::from_bits((state >> 32) as u32);
    match event {
        0..=3 => {
            let requested = if event == 3 {
                OPEN | ALLOW
            } else {
                event as i64 & OPEN
            };
            let changed = requested ^ bits;
            bits = (bits & (ACTIVE | COMMITTED)) | requested;
            if changed & OPEN != 0 {
                bits |= RETARGET;
            }
            if changed & ALLOW != 0 {
                if requested & ALLOW != 0 {
                    bits &= !COMMITTED;
                    if bits & ACTIVE == 0 {
                        bits |= RESET;
                    }
                } else if bits & COMMITTED == 0 {
                    // Continue closing or reopening from the interrupted pose.
                    bits = (bits & !ACTIVE) | REVOKE | RESET | RETARGET;
                }
            }
        }
        4 => return pack(settled.clamp(0.0, 1.0), (bits | ACTIVE) & !COMMITTED),
        5 => bits |= COMMITTED,
        6 => bits &= !ACTIVE,
        7 => bits &= !(ACTIVE | COMMITTED),
        8 => {
            let pose = if bits & ACTIVE != 0 {
                origin * (1.0 - progress.clamp(0.0, 1.0))
            } else if bits & (COMMITTED | OPEN) == COMMITTED {
                0.0
            } else {
                settled.clamp(0.0, 1.0)
            };
            let visible = bits & OPEN != 0 || settled > 0.0;
            let input = bits == (OPEN | ALLOW) && settled == 1.0;
            return pack(pose, i64::from(visible) | (i64::from(input) << 1));
        }
        _ => {}
    }
    pack(origin, bits)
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
        7 => incident(state, flags, a, b),
        8 => back_owner(state, flags & 255, flags >> 8),
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn back_owner_query_runs_existing_pinned_plan_without_changing_pose_math() {
        for previous in 0..64 {
            for facts in 0..32 {
                let before = (facts & 7)
                    | (if previous & 4 != 0 { 8 } else { 0 })
                    | (if previous & 1 != 0 { 16 } else { 0 })
                    | (if facts & 8 != 0 { 32 } else { 0 })
                    | (if previous & 8 != 0 && facts & 16 != 0 {
                        64
                    } else {
                        0
                    })
                    | (if previous & 2 != 0 { 128 } else { 0 });
                assert_eq!(back_owner(previous, 0, facts), back(before));
            }
        }
    }

    #[test]
    fn delayed_enable_and_commit_do_not_snap_an_active_back_gesture() {
        let queued = back_owner(0, 2, 1);
        assert_eq!(queued, 32 | 64);
        assert_eq!(back_owner(queued, 2, 1), 32);
        let enabled = back_owner(queued, 3, 1);
        assert_eq!(enabled, 32 | 128);
        let predictive = back_owner(enabled, 5, 0);
        let started = back_owner(predictive, 7, 3);
        assert_eq!(started, 32 | 16 | 8 | 1 | 64);
        assert_eq!(back_owner(started, 3, 1), started & 63);
        let pressed = back_owner(started, 6, 1);
        assert_eq!(pressed, 32 | 16 | 1);
        let committed = back_owner(pressed, 8, 0);
        let disabled = back_owner(committed, 2, 0);
        assert_eq!(back_owner(disabled, 3, 0), committed & 31);
        assert_eq!(back_owner(committed, 10, 1), 256 | 32 | 2);
        assert_eq!(back_owner(committed, 10, 0), 256 | 32);
    }

    #[test]
    fn cancelling_an_unentered_job_still_finishes_and_replacement_starts_fresh() {
        let unentered = back_owner(32, 5, 0);
        assert_eq!(back_owner(unentered, 9, 0), 32 | 64);
        assert_eq!(back_owner(unentered, 10, 0), 32 | 256);
        let entered = back_owner(unentered, 7, 3);
        assert_eq!(back_owner(entered, 9, 0), 32 | 16 | 1);
        let settling = back_owner(entered, 4, 1);
        assert_eq!(settling, 32 | 4 | 1);
        assert_eq!(back_owner(settling, 0, 5) & 15, 5);
        let replaced = back_owner(settling, 4, 0);
        assert_eq!(replaced, 32 | 1);
        assert_eq!(back_owner(replaced, 7, 1), 32 | 16 | 1); // callback disabled
        assert_eq!(back_owner(replaced, 6, 1), 32 | 1 | 64); // obsolete nonpredictive channel
    }

    #[test]
    fn incidents_keep_the_actual_return_pose_and_gate_actions_until_settled() {
        let open = incident(0, 3, 0.0, 0.0);
        assert_eq!(open, 3 | 16 | 64);
        assert_eq!(incident(open, 8, 1.0, 0.0), pack(1.0, 3));
        let start = incident(open, 4, 0.5, 0.0);
        assert_eq!(incident(start, 8, 0.5, 0.5), pack(0.25, 1));
        let disabled = incident(start, 1, 0.0, 0.0);
        assert_eq!(disabled & 255, 1 | 16 | 32 | 64);
        let committed = incident(start, 5, 0.0, 0.0);
        let close = incident(committed, 0, 0.0, 0.0);
        assert_eq!(close & 255, 4 | 8 | 64);
        assert_eq!(incident(close, 8, 0.0, 1.0), 0);
        let finished = incident(close, 6, 0.0, 0.0);
        assert_eq!(incident(finished, 8, 0.5, 0.0), pack(0.0, 1));
        assert_eq!(incident(finished, 3, 0.0, 0.0) & 255, open);
    }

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

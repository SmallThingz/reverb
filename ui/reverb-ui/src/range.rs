//! Range editor handles and preview control. No audio, clock or snapshot
//! references cross the boundary. Endpoints stay raw f32 seconds.
fn pair(start: f32, end: f32) -> i64 {
    ((start.to_bits() as i64) << 32) | end.to_bits() as i64
}

// Kotlin coerceIn preserves negative zero and unordered inputs. A NaN
// request must not become an edit to one of the two finite endpoints.
fn bound(value: f32, lo: f32, hi: f32) -> f32 {
    if value < lo {
        lo
    } else if value > hi {
        hi
    } else {
        value
    }
}

fn at_most(value: f32, hi: f32) -> f32 {
    if value > hi {
        hi
    } else {
        value
    }
}

fn nonnegative(value: f32) -> f32 {
    if value < 0. {
        0.
    } else {
        value
    }
}

// At long offsets a positive gap can disappear on conversion to Float.
// Keep the fixed handle where possible and move one representable step.
fn positive(start: f32, end: f32, duration: f32, gap: f32, move_start: bool) -> i64 {
    if duration <= 0.0 || !start.is_finite() || !end.is_finite() || start < end {
        return pair(start, end);
    }
    if (move_start && end > 0.0) || start >= duration {
        let earlier = nonnegative(end - gap);
        pair(
            if earlier < end {
                earlier
            } else {
                end.next_down()
            },
            end,
        )
    } else {
        let later = at_most(start + gap, duration);
        pair(
            start,
            if later > start {
                later
            } else {
                start.next_up()
            },
        )
    }
}

/// Restore seconds from the two exact signed millisecond preferences.
/// Compute the offset in f64 before rounding each visible endpoint once.
pub(crate) fn restore(seconds: f32, length_ms: i64, offset_ms: i64) -> i64 {
    let d = if seconds.is_finite() {
        nonnegative(seconds)
    } else {
        0.
    };
    let length = length_ms as f64 / 1000.;
    if d <= 0. || length_ms <= 0 || offset_ms < 0 || length >= d as f64 {
        return pair(0., d);
    }
    let offset = (offset_ms as f64 / 1000.).min(d as f64 - length);
    let end = d as f64 - offset;
    let start = (end - length).max(0.);
    positive(start as f32, end as f32, d, length as f32, true)
}

/// No active drag here. Sample the old edge before binding the snapshot,
/// then read the actual start again after its synchronous UI notification.
pub(crate) fn rebind(start_handle: bool, d: f32, start: f32, end: f32, old: f32, edge: f32) -> i64 {
    let handle = if start_handle {
        bound(start, 0., nonnegative(d - 0.05))
    } else if (edge - old).abs() <= 0.15 {
        d
    } else {
        bound(end, at_most(start + 0.05, d), d)
    };
    i64::from(handle.to_bits())
}

pub(crate) fn project(
    op: i32,
    seconds: f32,
    mut start: f32,
    mut end: f32,
    request: f32,
    minimum: f32,
) -> i64 {
    let first = op & 1 == 0;
    let action = op & !1;
    if action == 48 {
        if !seconds.is_finite() || seconds <= 0.0 {
            return -1;
        }
        let gap = 0.05_f32.min(seconds);
        let latest = seconds - gap;
        return if first {
            pair(
                0.0,
                if latest < seconds {
                    latest
                } else {
                    seconds.next_down()
                },
            )
        } else {
            pair(gap, seconds)
        };
    }
    if action == 44 {
        return positive(start, end, seconds, minimum, first);
    }
    let d = if seconds.is_finite() {
        bound(seconds, 0.0, f32::MAX)
    } else {
        0.0
    };
    let gap = bound(minimum, 0.0, d);
    start = bound(start, 0.0, d);
    end = bound(end, start, d);
    if action == 40 {
        // A wheel resize keeps the opposite endpoint fixed, unlike dragging.
        let requested = if request.is_finite() {
            request
        } else {
            end - start
        };
        let length = if requested < gap { gap } else { requested };
        if first {
            start = bound(end - length, 0., nonnegative(end - gap));
        } else {
            end = bound(start + length, at_most(start + gap, d), d);
        }
        return positive(start, end, d, gap, first);
    }
    if end - start < gap {
        end = at_most(start + gap, d);
        start = nonnegative(end - gap);
    }
    if first {
        start = bound(request, 0., nonnegative(d - gap));
        if start > end - gap {
            end = at_most(start + gap, d);
        }
    } else {
        end = bound(request, gap, d);
        if end < start + gap {
            start = nonnegative(end - gap);
        }
    }
    positive(start, end, d, gap, !first)
}

/// Audition the final three seconds at the end handle. Kotlin coerceAtLeast
/// preserves -0.0 when equal. Reject non-finite endpoints before subtraction.
pub(crate) fn preview_window(start: f32, end: f32, last: bool) -> i64 {
    let lo = if start.is_finite() {
        nonnegative(start)
    } else {
        0.
    };
    let hi = if end.is_finite() && end >= lo {
        end
    } else {
        lo
    };
    pair(if last && hi - 3. >= lo { hi - 3. } else { lo }, hi)
}

/// Discrete editor transport. Low six bits persist, high bits are single-use
/// effects. The platform publishes the new word before invoking the player.
/// Clock epochs remain full-width identities; neither PCM nor ticks call here.
pub(crate) fn transport(state: i32, event: i32, facts: i32) -> i64 {
    const ALLOWED: i32 = 1;
    const QUEUED: i32 = 2;
    const RESUME: i32 = 4;
    const SHUTTLE: i32 = 8;
    const PLAYING: i32 = 16;
    const SCRUB: i32 = 32;
    const STOP: i32 = 64;
    const PLAY: i32 = 128;
    const HANDOFF: i32 = 256;
    const PRIME: i32 = 512;
    const RETIRE: i32 = 1024;
    const AUDITION: i32 = 2048;
    const EDIT: i32 = 4096;
    let s = state & 63;
    let allowed = s & ALLOWED != 0;
    let active = s & (QUEUED | PLAYING) != 0;
    let snapshot = facts & 1 != 0;
    let play = |word| {
        if allowed && snapshot && facts & 2 != 0 {
            word & !(QUEUED | PLAYING | SCRUB) | PLAY
        } else {
            word
        }
    };
    let next = match event {
        // Stop only an active transport: an obsolete queued UI bit is not audio.
        0 if active && facts & 4 != 0 => (s & ALLOWED) | STOP,
        0 => play(s),
        // A boundary drag silences even a short audition. A fine gesture
        // inherits resume intent but only stops an active preview.
        1 | 2 if event == 1 || allowed => {
            let mut word = (s & !(PLAYING | RESUME | QUEUED)) | SCRUB | HANDOFF;
            if active {
                word |= RESUME;
            }
            if active || event == 1 {
                word |= STOP;
            }
            if event == 2 {
                word |= SHUTTLE;
                if snapshot {
                    word |= PRIME;
                }
            }
            word
        }
        3 | 4 => {
            let mut word = s & !(RESUME | SCRUB);
            if event == 4 && s & SHUTTLE != 0 {
                word = (word & !SHUTTLE) | RETIRE;
            }
            if s & RESUME != 0 {
                play(word)
            } else {
                word
            }
        }
        5 => (s & ALLOWED) | STOP, // pause
        6 => STOP,                 // revoke, including a second revoke
        7 => s | ALLOWED,          // restore, never autoplay
        8 => s | QUEUED,           // accepted by the current controller
        9 => (s & !QUEUED) | PLAYING,
        10 => s & !(QUEUED | PLAYING),
        11 if allowed && snapshot && s & SHUTTLE == 0 => s | AUDITION,
        _ => s,
    };
    // isScrubbing is an observed Android property; read it at the call
    // site so its synchronous publication still invalidates the action.
    (if next & (ALLOWED | SHUTTLE) == ALLOWED {
        next | EDIT
    } else {
        next
    }) as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn queued_scrub_resumes_once_and_pause_or_detach_revokes_it() {
        let step = |s: i64, e| transport(s as i32, e, 3);
        let queued = step(1, 8);
        for live in [queued, step(queued, 9)] {
            for (begin, end) in [(1, 3), (2, 4)] {
                let held = step(live, begin);
                assert_eq!(held & (64 | 32 | 4), 64 | 32 | 4);
                assert_eq!(held & 512 != 0, begin == 2);
                let release = step(held, end);
                assert_eq!(release & 128, 128);
                assert_eq!(release & 1024 != 0, end == 4);
                assert_eq!(step(release, end) & 128, 0);
                for cancel in [5, 6] {
                    let paused = step(held, cancel);
                    assert_eq!(paused & (64 | 4 | 8 | 32), 64);
                    assert_eq!(step(step(paused, 7), end) & 128, 0);
                }
                assert_eq!(transport(held as i32, end, 0) & 128, 0);
            }
        }
    }

    #[test]
    fn audition_shuttle_and_real_controller_liveness() {
        assert_eq!(transport(1, 1, 3) & 64, 64); // stop short audition
        assert_eq!(transport(1, 2, 3) & 64, 0);
        assert_eq!(transport(1, 2, 0) & (512 | 8), 8);
        assert_eq!(transport(0, 2, 3) & (256 | 512 | 8), 0);
        assert_eq!(transport(9, 11, 3) & 2048, 0);
        assert_eq!(transport(1, 11, 3) & 2048, 2048);
        assert_eq!(transport(3, 0, 7) & (128 | 64), 64);
        assert_eq!(transport(3, 0, 3) & (128 | 64), 128);
    }

    #[test]
    fn preview_windows_preserve_seconds_and_zero_signs() {
        assert_eq!(preview_window(2., 7., true), pair(4., 7.));
        assert_eq!(preview_window(5., 7., true), pair(5., 7.));
        assert_eq!(preview_window(-0., -0., true), pair(-0., -0.));
        assert_eq!(preview_window(f32::NAN, f32::INFINITY, true), pair(0., 0.));
        assert_eq!(preview_window(7., 2., false), pair(7., 7.));
    }

    #[test]
    fn memory_keeps_full_width_and_rebinding_keeps_the_old_live_edge() {
        assert_eq!(restore(10., 1000, 1 << 32), pair(0., 1.));
        assert_eq!(restore(10., (1 << 32) + 1, 0), pair(0., 10.));
        assert_eq!(restore(10., 1000, -1), pair(0., 10.));
        assert_eq!(restore(-0., 20, 0), pair(0., -0.));
        assert_eq!(restore(16777216., 1, 0), pair(16777215., 16777216.));
        let end = |edge| f32::from_bits(rebind(false, 8., 1., 2., 4., edge) as u32);
        assert_eq!(end(3.85_f32.next_up()), 8.);
        assert_eq!(end(3.85_f32.next_down()), 2.);
        assert_eq!(rebind(true, 0.02, 1., 2., 4., 2.), 0);
    }

    #[test]
    fn moving_can_push_but_resizing_holds_the_other_endpoint() {
        assert_eq!(project(36, 10., 1., 4., 5., 1.), pair(5., 6.));
        assert_eq!(project(37, 10., 2., 4., 1., 1.), pair(0., 1.));
        assert_eq!(project(40, 10., 1., 4., 5., 1.), pair(0., 4.));
        assert_eq!(project(41, 10., 1., 4., 5., 1.), pair(1., 6.));
    }

    #[test]
    fn collapsed_50_ms_handles_and_limits_share_the_last_usable_float() {
        let d = 16_777_216_f32;
        for action in [36, 37, 40, 41, 44, 45] {
            let request = if action == 40 || action == 41 {
                0.05
            } else {
                d
            };
            assert_eq!(
                project(action, d, d, d, request, 0.05),
                pair(d.next_down(), d)
            );
        }
        assert_eq!(project(48, d, 0., 0., 0., 0.), pair(0., d.next_down()));
        assert_eq!(project(49, 0.01, 0., 0., 0., 0.), pair(0.01, 0.01));
        assert_eq!(project(48, f32::NAN, 0., 0., 0., 0.), -1);
    }
}

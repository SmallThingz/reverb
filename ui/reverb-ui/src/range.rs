//! Range editor handles in the original f32 seconds. No snapshot, export,
//! storage or playback policy. Return raw endpoint bits without allocating.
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

#[cfg(test)]
mod tests {
    use super::*;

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

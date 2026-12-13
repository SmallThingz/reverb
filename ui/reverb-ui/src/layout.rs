//! Reverb physical-pixel slots. Children still measure text and draw with
//! their host APIs. No heap, handles, density-dependent tables or callbacks.
#[derive(Clone, Copy)]
pub struct Frame {
    pub width: i32,
    pub height: i32,
    pub density: f32,
    pub left: i32,
    pub top: i32,
    pub right: i32,
    pub bottom: i32,
}

// The low 30 bits are a nonnegative extent. Tags 01 and 10 distinguish
// fixed size and maximum size, directly consumable by Android MeasureSpec.
const EXACT: i32 = 1 << 30;
const LIMIT: i32 = 2 << 30;
fn packed(x: i32, y: i32) -> i64 {
    ((x as i64) << 32) | (y as u32 as i64)
}
fn center(space: i32) -> i32 {
    // Round .5 toward positive infinity, including oversized children.
    (space + 1) >> 1
}

impl Frame {
    /// A negative child width requests constraints. Otherwise return the
    /// placed origin. Reserved space is the measured sibling (footer/header),
    /// except for Main feedback, which takes the layer plan's geometry bits.
    /// On that slot only, -2 returns physical side and bottom padding.
    pub fn slot(self, slot: i32, reserved: i32, child_w: i32, child_h: i32) -> i64 {
        // Clamp untrusted demo values, leaving ample headroom for arithmetic.
        let px = |v: i32| v.clamp(0, 0x00ff_ffff);
        let (w, h) = (px(self.width), px(self.height));
        let (l, t, r, b) = (px(self.left), px(self.top), px(self.right), px(self.bottom));
        let reserved = px(reserved);
        let (cw, ch) = (px(child_w), px(child_h));
        let dp = |points: f32| {
            let value = points * self.density.clamp(0.0, 1024.0);
            let whole = value as i32;
            whole + i32::from(value - whole as f32 >= 0.5)
        };
        let bounds = |x, y, width: i32, height: i32, horizontal, vertical| {
            if child_w < 0 {
                packed(width.max(0) | horizontal, height.max(0) | vertical)
            } else {
                packed(x, y)
            }
        };
        match slot {
            0 => bounds(0, 0, w, h, EXACT, EXACT), // Full canvas
            1 => {
                // Capture range
                let side = dp(18.0);
                bounds(side, 0, w - 2 * side, h, EXACT, EXACT)
            }
            2 => {
                // Save cue, above the fixed controls
                let bottom = (h - dp(142.0)).max(0);
                bounds(
                    center(w - cw),
                    bottom - ch,
                    w - 2 * dp(18.0),
                    bottom,
                    LIMIT,
                    LIMIT,
                )
            }
            3 => {
                // Startup spinner
                let size = w.min(h).min(dp(40.0));
                bounds(center(w - cw), center(h - ch), size, size, EXACT, EXACT)
            }
            4 => {
                // Feedback above onboarding
                let side = dp(18.0);
                let bottom = h - b - dp(84.0);
                let content = (w - l - r - 2 * side).max(0);
                bounds(
                    l + side + center(content - cw),
                    bottom - ch,
                    content,
                    bottom - t,
                    LIMIT,
                    LIMIT,
                )
            }
            5 | 6 => {
                // Page area and its stationary footer
                let (side, vertical) = (dp(24.0), dp(20.0));
                let width = w - l - r - 2 * side;
                let height = h - t - b - 2 * vertical;
                let page = (height - reserved).max(0);
                if slot == 5 {
                    bounds(l + side, t + vertical, width, page, EXACT, EXACT)
                } else {
                    bounds(l + side, t + vertical + page, width, height, EXACT, LIMIT)
                }
            }
            7 => bounds(0, 0, w, dp(58.0), EXACT, EXACT), // Compact library header
            8 => bounds(l, reserved, w - l - r, h - reserved - b, EXACT, EXACT),
            9 => bounds(center(w - cw), 0, w, h, LIMIT, LIMIT), // Refresh
            10 => {
                let pad = dp(12.0);
                bounds(
                    center(w - cw),
                    h - pad - ch,
                    w - 2 * dp(16.0),
                    h - 2 * pad,
                    EXACT,
                    LIMIT,
                )
            }
            11 => {
                // Main feedback: physical center in both layout directions.
                // Only Library/Incidents add the navigation inset, after rounding.
                let side = dp(((reserved >> 13) & 31) as f32);
                let inset = if reserved & 32 != 0 { b } else { 0 };
                let pad = dp(((reserved >> 6) & 127) as f32) + inset;
                if child_w == -2 {
                    return packed(side, pad);
                }
                let bottom = h - pad;
                bounds(center(w - cw), bottom - ch, w - 2 * side, bottom, LIMIT, LIMIT)
            }
            _ => 0,
        }
    }
}

/// Minimum-aware semantic clipping, in the current layer's coordinates.
/// `outside` is shared across axes: an offscreen child may not use the
/// half-target overhang. Preserve JVM min/max for signed zero and NaN.
/// Adapted from AndroidX UI 1.11.2 NodeCoordinator, Apache-2.0.
pub fn touch_axis(start: f32, end: f32, extent: f32, minimum: f32, outside: bool) -> i64 {
    fn max(a: f32, b: f32) -> f32 {
        if a.is_nan() || b.is_nan() || (a == 0. && b == 0.) {
            a + b
        } else {
            a.max(b)
        }
    }
    let min = |a: f32, b: f32| -max(-a, -b);
    let under = (minimum - (end - start)) * 0.5;
    let limit = -minimum * 0.5;
    let lower = if outside {
        0.
    } else if under > 0. {
        start - under
    } else if start < limit {
        limit
    } else {
        start
    };
    let upper = min(extent + minimum, max(extent, lower + minimum));
    packed(
        max(start, lower).to_bits() as i32,
        min(end, upper).to_bits() as i32,
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn touch_clip_preserves_half_target_only_for_overlapping_controls() {
        let edges = |start: f32, end: f32| packed(start.to_bits() as i32, end.to_bits() as i32);
        assert_eq!(touch_axis(-25., 25., 100., 48., false), edges(-24., 25.));
        assert_eq!(touch_axis(-25., 25., 100., 48., true), edges(0., 25.));
        assert_eq!(touch_axis(-1., 47., 46., 48., false), edges(-1., 47.));
    }

    const PHONE: Frame = Frame {
        width: 1081,
        height: 2321,
        density: 2.625,
        left: 3,
        top: 91,
        right: 4,
        bottom: 89,
    };

    #[test]
    fn first_run_reserves_measured_footer_behind_system_insets() {
        let footer = PHONE.slot(6, 0, -1, 0);
        assert_eq!(footer, packed(EXACT | 948, LIMIT | 2035));
        assert_eq!(PHONE.slot(5, 128, -1, 0), packed(EXACT | 948, EXACT | 1907));
        assert_eq!(PHONE.slot(5, 128, 948, 1907), packed(66, 144));
        assert_eq!(PHONE.slot(6, 128, 948, 128), packed(66, 2051));
    }

    #[test]
    fn capture_and_library_round_like_platform_even_on_odd_pixels() {
        assert_eq!(PHONE.slot(2, 0, 400, 100), packed(341, 1848));
        assert_eq!(PHONE.slot(7, 0, -1, 0), packed(EXACT | 1081, EXACT | 152));
        assert_eq!(
            PHONE.slot(8, 152, -1, 0),
            packed(EXACT | 1074, EXACT | 2080)
        );
        assert_eq!(PHONE.slot(10, 0, 997, 128), packed(42, 2161));
        assert_eq!(PHONE.slot(9, 0, 1084, 40), packed(-1, 0));
    }

    #[test]
    fn main_feedback_follows_the_overlay_not_the_delivery_gate() {
        let plan = |facts| crate::layers::project(facts) as i32 & 0x3ffe0;
        assert_eq!(PHONE.slot(11, plan(0), -2, 0), packed(47, 273));
        assert_eq!(PHONE.slot(11, plan(1), -2, 0), packed(47, 53));
        for facts in [2, 4, 32, 32 | 8] {
            let key = plan(facts);
            assert_eq!(PHONE.slot(11, key, -2, 0), packed(47, 142));
            assert_eq!(PHONE.slot(11, key, -1, 0), packed(LIMIT | 987, LIMIT | 2179));
            assert_eq!(PHONE.slot(11, key, 1084, 100), packed(-1, 2079));
        }
    }

    #[test]
    fn narrow_or_ime_occluded_windows_never_emit_negative_constraints() {
        let tiny = Frame {
            width: 17,
            height: 30,
            ..PHONE
        };
        assert_eq!(tiny.slot(1, 0, -1, 0), packed(EXACT, EXACT | 30));
        assert_eq!(tiny.slot(4, 0, -1, 0), packed(LIMIT, LIMIT));
        assert_eq!(tiny.slot(5, 42, -1, 0), packed(EXACT, EXACT));
        assert_eq!(tiny.slot(10, 0, -1, 0), packed(EXACT, LIMIT));
    }
}

//! Retained main shell. Compute discrete membership and ordering, not motion:
//! the platform retains the live view, focus and animator for each token.
const SETTINGS: i32 = 1;
const LIBRARY: i32 = 2;
const INCIDENTS: i32 = 4;
const DELIVERY: i32 = 8;
const SELECTING: i32 = 16;
const REVEALED: i32 = 32;
const PREVIEW: i32 = 64;
const HAS_SETTINGS: i32 = 128;
const HAS_LIBRARY: i32 = 256;
const MODAL: i32 = 512;
const BACKDROP: i32 = 1024;

/// Six 3-bit tokens in back-to-front order; zero terminates an incomplete row.
fn order(facts: i32, above: bool, toolbar: bool, layer: i64, behind_backdrop: bool) -> i64 {
    let mut bits = 0;
    let mut offset = 0;
    let mut push = |token: i64| {
        bits |= token << offset;
        offset += 3;
    };
    let library = facts & HAS_LIBRARY != 0;
    let tucked = toolbar && library && behind_backdrop;
    if library && !above {
        if tucked {
            push(5);
        }
        push(4);
    }
    if facts & HAS_SETTINGS != 0 {
        push(1);
    }
    push(2); // Home
    if layer == 0 {
        push(3);
    }
    if library && above {
        if tucked {
            push(5);
        }
        push(4);
    }
    if toolbar && !tucked {
        push(5);
    }
    if layer == 1 {
        push(3);
    }
    push(6); // Incidents
    if layer == 2 {
        push(3);
    }
    bits
}

pub fn project(facts: i32) -> i64 {
    let above = facts & (LIBRARY | REVEALED) != 0;
    let toolbar = facts & (SETTINGS | SELECTING) == 0
        && (facts & REVEALED != 0 || facts & (LIBRARY | PREVIEW) == LIBRARY | PREVIEW);
    let layer = if facts & INCIDENTS != 0 {
        2
    } else {
        i64::from(above)
    };
    let bottom = if layer != 0 || facts & SETTINGS != 0 {
        20
    } else {
        104
    };
    let controls = i64::from(toolbar)
        | (i64::from(above) << 1)
        | (layer << 2)
        | (i64::from(facts & DELIVERY != 0) << 4)
        | (i64::from(layer != 0) << 5)
        | (bottom << 6)
        | (18 << 13);
    let paint = order(facts, above, toolbar, layer, facts & BACKDROP != 0);
    // A retiring backdrop is still painted but must no longer intercept input.
    let input = if facts & (BACKDROP | MODAL) == BACKDROP {
        order(facts, above, toolbar, layer, false)
    } else {
        paint
    };
    controls | (paint << 18) | (input << 36)
}

/// Route the Activity's single foreground branch. A mounted page with the
/// same environment can update in place: children own their own layout,
/// palette changes and platform insets still take the full binding path.
pub fn activity(facts: i32) -> i32 {
    const ONBOARDING: i32 = 1;
    const PAGE: i32 = 2;
    const DENIED: i32 = 4;
    const RESTART: i32 = 8;
    const MAIN_MOUNTED: i32 = 16;
    const PAGER_MOUNTED: i32 = 32;
    const SHOWN: i32 = 64;
    const ATTACHED: i32 = 128;
    const SAME_THEME: i32 = 256;
    const FEEDBACK_MOUNTED: i32 = 512;
    if facts & ONBOARDING != 0 {
        if facts & PAGE == 0 {
            return 1;
        }
        let stable = PAGER_MOUNTED | SAME_THEME | FEEDBACK_MOUNTED;
        return if facts & (stable | MAIN_MOUNTED) == stable {
            3
        } else {
            2
        };
    }
    let fade = facts & (MAIN_MOUNTED | SHOWN | ATTACHED) == SHOWN | ATTACHED;
    let modal = if facts & DENIED != 0 {
        DENIED
    } else {
        facts & RESTART
    };
    modal | (i32::from(fade) << 4)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn first_run_suppresses_main_modals_and_does_not_reenter_a_retained_shell() {
        let stable = 1 | 2 | 32 | 256 | 512;
        assert_eq!(activity(stable | 4 | 8), 3);
        assert_eq!(activity(stable & !2), 1);
        for changed in [32, 256, 512] {
            assert_eq!(activity(stable & !changed), 2);
        }
        assert_eq!(activity(4 | 8 | 64 | 128), 4 | 16);
        assert_eq!(activity(8 | 16 | 64 | 128), 8);
        assert_eq!(activity(64), 0);
    }

    #[test]
    fn every_live_view_appears_once_in_both_orders() {
        for facts in 0..2048 {
            let plan = project(facts);
            let expected = (1 << 2)
                | (1 << 3)
                | (1 << 6)
                | (i32::from(facts & HAS_SETTINGS != 0) << 1)
                | (i32::from(facts & HAS_LIBRARY != 0) << 4)
                | (((plan & 1) as i32) << 5);
            for shift in [18, 36] {
                let mut row = (plan >> shift) & 0x3ffff;
                let mut seen = 0;
                while row != 0 {
                    let token = row & 7;
                    assert_eq!(seen & (1 << token), 0);
                    seen |= 1 << token;
                    row >>= 3;
                }
                assert_eq!(seen, expected);
            }
        }
    }

    #[test]
    fn dismissal_restores_toolbar_hits_before_backdrop_finishes_fading() {
        let visible = HAS_LIBRARY | LIBRARY | REVEALED;
        let exiting = project(visible | BACKDROP);
        let active = project(visible | BACKDROP | MODAL);
        assert_eq!((exiting >> 18) & 0x3ffff, (active >> 18) & 0x3ffff);
        assert_eq!(exiting >> 36, project(visible) >> 36);
        assert_ne!(exiting >> 36, active >> 36);
    }
}

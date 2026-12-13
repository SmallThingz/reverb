//! Quick-tile views consume one immutable decision per bind. Sheet identity,
//! gesture ownership, the fresh platform read and writes stay with Android.
const READY: i32 = 1;
const RESUMED: i32 = 2;
const IDLE: i32 = 4;
const ALLOWED: i32 = 8;

fn bit(yes: bool, position: u32) -> i32 {
    (yes as i32) << position
}

/// -1 means that no option snapshot has arrived. An observation failure is
/// separate from a load failure: a stale pin state must not disable deletion.
pub fn section(count: i32, limit: i32, facts: i32) -> i32 {
    const ACTIVE: i32 = 16;
    const CURRENT: i32 = 32;
    const OPEN: i32 = 64;
    const FAILED: i32 = 128;
    const LIVE: i32 = READY | RESUMED | IDLE | ACTIVE | CURRENT;
    let interactive = facts & LIVE == LIVE;
    let rows = interactive && facts & (OPEN | FAILED) == 0;
    let create = facts & FAILED == 0 && (0..limit).contains(&count);
    // Project up to eight revision-qualified pin controls in this same bind.
    // The host keeps the actual button identities and revalidates on activation.
    const ADDED: i32 = 1;
    const NOT_ADDED: i32 = 2;
    let mut pins = 0;
    let mut observations = (facts >> 8) & 0xffff;
    let mut slot = 0;
    while observations != 0 {
        let state = observations & 3;
        let current = facts & (1 << (24 + slot)) != 0;
        if state != 0 && !(current && state == ADDED) {
            pins |= 1 << (8 + slot);
            if current && state == NOT_ADDED {
                pins |= 1 << (16 + slot);
            }
        }
        observations >>= 2;
        slot += 1;
    }
    pins | bit(interactive, 0)
        | bit(rows, 1)
        | bit(create, 2)
        | bit(create && rows && facts & ALLOWED != 0, 3)
        | bit(count < 0 && facts & FAILED == 0, 4)
        | bit(facts & ALLOWED == 0, 5)
}

/// Keep an old wheel visible during refresh, but do not accept its input.
/// The wheel maximum is already quantized once by the capacity loader.
pub fn editor(seconds: i32, maximum: i32, facts: i32) -> i32 {
    const ENTERED: i32 = 16;
    const FRESH: i32 = 32;
    const PENDING: i32 = 64;
    const MESSAGE: i32 = 128;
    const CONFIRM: i32 = 256;
    const LIVE: i32 = READY | RESUMED | IDLE | ALLOWED | ENTERED;
    let enabled = facts & LIVE == LIVE;
    let wheel = facts & ALLOWED != 0 && maximum >= 1;
    let fresh = enabled && facts & FRESH != 0;
    let wheel_maximum = facts >> 9;
    bit(enabled, 0)
        | bit(wheel, 1)
        | bit(wheel && fresh, 2)
        | bit(fresh && facts & PENDING == 0 && seconds <= maximum, 3)
        | bit(facts & (ENTERED | IDLE) == ENTERED | IDLE, 4)
        | bit(
            facts & ALLOWED != 0 && maximum < 0 && facts & MESSAGE == 0,
            5,
        )
        | bit(facts & ALLOWED != 0 && maximum == 0, 6)
        | bit(wheel && seconds > wheel_maximum, 7)
        | (facts & CONFIRM)
}

/// The user confirms one exact snapshot. No approval carries over when a
/// later read changes either retention or the output format limit.
pub fn review(seconds: i32, maximum: i32, retained: i32, confirmed: bool) -> i32 {
    if seconds > maximum {
        1 // exceeds format limit
    } else if retained < 0 {
        2 // disabled buffer
    } else if seconds > retained && !confirmed {
        3 // ask about reduced duration
    } else {
        4 // ready for host validation and creation
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recycled_slots_never_suppress_setup_or_claim_add() {
        // Slot 0 previously added, slot 7 previously absent. No other options.
        let stale = 63 | (1 << 8) | (2 << 22);
        assert_eq!(section(2, 8, stale), 15 | (0x81 << 8));
        let current = stale | (0x81u32 << 24) as i32;
        assert_eq!(section(2, 8, current), 15 | (0x80 << 8) | (0x80 << 16));
    }

    #[test]
    fn stale_capacity_and_retiring_editor_are_visible_but_inert() {
        let visible = 31 | (120 << 9);
        assert_eq!(editor(120, 120, visible), 1 | 2 | 16);
        assert_eq!(editor(120, 120, visible | 32), 1 | 2 | 4 | 8 | 16);
        assert_eq!(editor(120, 120, visible | 32 | 64), 1 | 2 | 4 | 16);
        assert_eq!(editor(120, 120, (visible | 32) & !16), 2);
        assert_eq!(editor(121, 120, visible | 32), 1 | 2 | 4 | 16 | 128);
    }

    #[test]
    fn failure_keeps_retry_but_no_row_or_creation_actions() {
        assert_eq!(section(1, 8, 63), 15);
        assert_eq!(section(8, 8, 63), 3);
        assert_eq!(section(1, 8, 63 | 128), 1);
        assert_eq!(section(-1, 8, 63), 1 | 2 | 16);
        assert_eq!(section(1, 8, 63 & !32), 4);
    }

    #[test]
    fn confirmation_never_overrides_a_hard_limit() {
        assert_eq!(review(60, 59, 30, true), 1);
        assert_eq!(review(60, 60, -1, true), 2);
        assert_eq!(review(60, 60, 0, false), 3);
        assert_eq!(review(60, 60, 0, true), 4);
        assert_eq!(review(60, 60, 60, false), 4);
    }
}

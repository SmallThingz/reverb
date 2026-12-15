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

/// One small, caller-owned frame per retained creation draft. The platform can
/// read its scalars when rendering without JNI or allocation. It does not
/// manufacture gesture epochs or accept a duration by writing those slots.
pub mod creation {
    use super::review;
    use crate::duration::{tile_floor, unit};

    pub const WORDS: usize = 5;
    pub const SELECT_BUFFER: i32 = 0;
    pub const EDIT: i32 = 1;
    pub const WHEEL: i32 = 2;
    pub const SAVE: i32 = 3;
    pub const RESTORE: i32 = 4;

    const VALUES: usize = 0;
    const DRAFT_REV: usize = 1;
    const PARENT_REV: usize = 2;
    const WHEEL_DRAFT_REV: usize = 3;
    const WHEEL_REV: usize = 4;
    const SECONDS: i64 = u32::MAX as i64;
    const LOOPING: i64 = 1 << 32;
    const BUSY: i64 = 1 << 33;
    const WHEEL_KNOWN: i64 = 1 << 34;

    fn renew_wheel(frame: &mut [i64; WORDS], parent: i64) {
        if frame[VALUES] & WHEEL_KNOWN == 0
            || frame[PARENT_REV] != parent
            || frame[WHEEL_DRAFT_REV] != frame[DRAFT_REV]
        {
            frame[VALUES] |= WHEEL_KNOWN;
            frame[PARENT_REV] = parent;
            frame[WHEEL_DRAFT_REV] = frame[DRAFT_REV];
            frame[WHEEL_REV] = frame[WHEEL_REV].wrapping_add(1);
        }
    }

    pub fn dispatch(frame: &mut [i64; WORDS], op: i32, value: i32, maximum: i32, parent: i64, facts: i32) -> i32 {
        match op {
            SELECT_BUFFER if matches!(value, 0 | 1)
                && frame[VALUES] & BUSY == 0
                && (frame[VALUES] & LOOPING) >> 32 != i64::from(value) => {
                frame[VALUES] = (frame[VALUES] & !LOOPING) | (i64::from(value) << 32);
                frame[DRAFT_REV] = frame[DRAFT_REV].wrapping_add(1);
                1
            }
            EDIT if (1..=maximum).contains(&value) => {
                // The source wheel has already quantized the event. An accepted
                // same-value edit still changes gesture ownership.
                frame[DRAFT_REV] = frame[DRAFT_REV].wrapping_add(1);
                frame[VALUES] = (frame[VALUES] & !SECONDS) | i64::from(value);
                renew_wheel(frame, parent);
                1
            }
            WHEEL => {
                renew_wheel(frame, parent);
                1
            }
            SAVE if frame[VALUES] & BUSY == 0 && facts != 0 => {
                frame[VALUES] |= BUSY;
                1
            }
            RESTORE if matches!(maximum, 0 | 1) && (1..=86_400).contains(&value) && tile_floor(value) == value => {
                frame[VALUES] = (frame[VALUES] & !(LOOPING | SECONDS))
                    | (i64::from(maximum) << 32) | i64::from(value);
                1
            }
            SELECT_BUFFER | EDIT | SAVE | RESTORE => 0,
            _ => -1,
        }
    }

    /// A read token remains a platform identity. Once its receipt is current,
    /// compute the renderable cap without a second duration round trip.
    pub fn loaded_maximum(matches: bool, revision: i64, live: i64, maximum: i32) -> i32 {
        if !matches || revision != live { 0 } else { tile_floor(maximum) }
    }

    /// Java's nullable boxed Double equality, not approximate time or a
    /// comparison of the truncated seconds. NaNs compare equal, signed zeros
    /// do not. Separately perform the source's saturating JVM toInt.
    fn same(a: f64, b: f64) -> bool {
        a.to_bits() == b.to_bits() || (a.is_nan() && b.is_nan())
    }

    /// Low byte: above maximum, disabled, ask, create (second/minute/hour).
    /// High int: confirmation's displayed seconds or a ready create amount.
    pub fn fresh(
        seconds: i32,
        maximum: i32,
        retained: f64,
        prior_maximum: i32,
        prior_retained: f64,
        facts: i32,
    ) -> i64 {
        let present = facts & 1 != 0;
        let prior_present = facts & 4 != 0;
        let confirmed = facts & 2 != 0 && maximum == prior_maximum
            && present == prior_present && (!present || same(retained, prior_retained));
        let retained = if present { retained as i32 } else { -1 };
        match review(seconds, maximum, retained, confirmed) {
            decision @ (1 | 2) => decision.into(),
            3 => (i64::from(retained) << 32) | 3,
            _ => match unit(seconds) {
                Some(1) => (i64::from(seconds) << 32) | 4,
                Some(60) => (i64::from(seconds / 60) << 32) | 5,
                Some(3600) => (i64::from(seconds / 3600) << 32) | 6,
                _ => -1,
            },
        }
    }
}

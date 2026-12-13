//! Home and range presentation only. No recorder, permissions or jobs.
const RESOLVED: i32 = 1;
const ONCE: i32 = 2;
const FULL: i32 = 4;
const LOOP: i32 = 8;
const BASELINE: i32 = 16;
const SELECTED: i32 = 32;
const WAS_LISTENING: i32 = 64;
const LISTENING: i32 = 128;
const ACTIVE: i32 = 256;
const SWITCHED: i32 = 512;

pub const FOLLOW_ACTIVE: i32 = 16;
pub const STARTUP: i32 = 32;

/// Snapshot delivery can race a connection change or a newer command. A
/// restored or explicitly chosen page survives the first accepted sample.
/// Subsequent starts and buffer switches follow the recorder, polls do not.
pub fn snapshot(connection: i64, current: i64, generation: i64, latest: i64, facts: i32) -> i32 {
    if connection != current || generation < latest {
        return -1;
    }
    let has = |bits| facts & bits == bits;
    let mut result = 0;
    if has(RESOLVED | ONCE) {
        result |= ONCE | (facts & FULL);
    }
    if has(RESOLVED | LOOP) {
        result |= LOOP;
    }
    if !has(BASELINE) {
        if !has(SELECTED) {
            result |= if has(ACTIVE) { FOLLOW_ACTIVE } else { STARTUP };
        }
    } else if has(LISTENING | ACTIVE) && (!has(WAS_LISTENING) || has(SWITCHED)) {
        result |= FOLLOW_ACTIVE;
    }
    result
}

/// Sixteen immutable two-bit poses for native flip frames. Compute once; no
/// allocations, per-frame JNI, or duplicated Android state decision.
pub const fn poses() -> i32 {
    let mut table = 0;
    let mut i = 0;
    while i < 16 {
        let pose = if i & 1 == 0 {
            3 // disabled
        } else if i & 2 != 0 {
            1 // recording
        } else if i & 12 == 12 {
            2 // one-shot full
        } else {
            0 // ready
        };
        table |= pose << (i * 2);
        i += 1;
    }
    table
}

/// Discrete Home/Range ownership; no continuously changing motion facts.
pub fn surface(facts: i32) -> i32 {
    let range = facts & 1 != 0;
    let pending = facts & 2 != 0;
    let visible = facts & 4 != 0;
    let entering = range && facts & 8 != 0;
    let redundant_home = !range && facts & 0x70 == 0x70;
    let lease = visible && facts & 0x780 == 0x780;
    i32::from(range && visible && !pending)
        | (i32::from(entering) << 1)
        | (i32::from(entering && !pending) << 2)
        | (i32::from(redundant_home) << 3)
        | (i32::from(lease) << 4)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restored_page_is_not_a_recorder_command() {
        let playing = ACTIVE | LISTENING;
        assert_eq!(snapshot(5, 4, 8, 1, playing), -1);
        assert_eq!(snapshot(4, 4, 0, 1, playing), -1);
        assert_eq!(snapshot(4, 4, 0, i64::MIN, playing), FOLLOW_ACTIVE);
        assert_eq!(snapshot(4, 4, 1, 1, SELECTED | playing), 0);
        let poll = BASELINE | WAS_LISTENING | playing;
        assert_eq!(snapshot(4, 4, 1, 1, poll), 0);
        assert_eq!(snapshot(4, 4, 1, 1, poll | SWITCHED), FOLLOW_ACTIVE);
        assert_eq!(snapshot(4, 4, 1, 1, 0), STARTUP);
    }

    #[test]
    fn inactive_buffers_cannot_appear_full() {
        for facts in 0..1024 {
            let plan = snapshot(1, 1, 1, 1, facts);
            assert!(plan & FULL == 0 || plan & ONCE != 0);
            assert!(facts & RESOLVED != 0 || plan & (ONCE | FULL | LOOP) == 0);
        }
    }

    #[test]
    fn flip_table_preserves_priority() {
        for (i, pose) in [3, 0, 3, 1, 3, 0, 3, 1, 3, 0, 3, 1, 3, 2, 3, 1]
            .into_iter()
            .enumerate()
        {
            assert_eq!((poses() >> (2 * i)) & 3, pose);
        }
    }

    #[test]
    fn no_visualization_without_the_complete_mount() {
        for flags in 0..2048 {
            let plan = surface(flags);
            assert_eq!(plan & 16 != 0, flags & 0x784 == 0x784);
            assert!(plan & 8 == 0 || flags & 1 == 0);
            assert!(plan & 4 == 0 || plan & 2 != 0);
            assert!(flags & 2 == 0 || plan & 5 == 0);
        }
    }
}

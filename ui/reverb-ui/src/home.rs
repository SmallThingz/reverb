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
    // Export presentation shares the same freshness check. Query the service's
    // cancellation lock only on a cancellable or newly discovered active save.
    let exporting = has(1024);
    let attached = has(2048);
    let status = facts >> 12 & 3;
    let saving = status == 1 || status == 2;
    let feedback = match (exporting, status) {
        (true, 0) => 1,                   // discovered save
        (true, 1) => 2,                   // cancellable; may become locked, never the reverse
        (false, 1 | 2) if !attached => 3, // no receiver remains to clear the chip
        _ => 0,
    };
    result | (feedback << 6) | (i32::from(exporting || attached && saving) << 8)
}

/// No background UI heartbeat. A connection callback explicitly hydrates
/// immediately, so only view reattachment or foregrounding needs a prompt poll.
pub fn clock(facts: i32) -> i32 {
    if facts & 15 != 15 {
        return 0;
    }
    let refresh = facts & 16 == 0;
    500 | (100 << 10) | (i32::from(refresh) << 20)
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
    // The mounted owner supplies effective visibility to its window observer.
    // Only edges may change registration: each change invalidates an analyzer epoch.
    let display = visible && facts & 0x1c00 == 0x1c00;
    let registered = facts & 0x2000 != 0;
    i32::from(range && visible && !pending)
        | (i32::from(entering) << 1)
        | (i32::from(entering && !pending) << 2)
        | (i32::from(redundant_home) << 3)
        | (i32::from(lease) << 4)
        | (i32::from(display && !registered) << 5)
        | (i32::from(!display && registered) << 6)
}

/// Ordered foreground/visualization effects, cached once by the Android owner.
/// Live index: resumed, focus, visual lane, unregister owed (low to high).
/// Retire index: 8 plus the visual/owed pair; never reachable for live foreground.
pub const fn lease_actions() -> i32 {
    let mut table = 0;
    let mut facts = 0;
    while facts < 16 {
        let action = match facts {
            3 | 7 => 1,        // foreground true / register
            9 => 3,            // retirement of an unregistered visual receipt: clear blobs
            11 | 12..=14 => 2, // unregister, then clear blobs
            _ => 0,            // foreground false / no change to visual registration
        };
        table |= action << (facts * 2);
        facts += 1;
    }
    table
}

const CLEAR_SLOT: i32 = 3;
const PREPARING: i32 = 4;
const SAVE_PENDING: i32 = 8;
const CLAMP: i32 = 16;
const CUSTOM: i32 = 3 << 5;
const WORK: i32 = 128;
const UNAVAILABLE: i32 = 256;
const RETIRE: i32 = 512;
const CONNECTED: i32 = 1;
const HYDRATED: i32 = 2;
const SAVING: i32 = 4;

/// One retained Home screen activity word. The host owns snapshot/receipt
/// objects and samples exact (not truncated) generations and IDs. Effects
/// above the low seven bits are synchronous commands, never saved state.
pub fn control(event: i32, input: i32) -> i32 {
    let state = input & 127;
    let facts = input >> 7;
    let slot = (facts >> 4) & 3;
    let idle = facts & (CONNECTED | HYDRATED | SAVING) == CONNECTED | HYDRATED;
    match event {
        0 if idle && facts & 8 == 0 => (state & !CLEAR_SLOT) | slot | WORK, // show clear
        1 => state & !CLEAR_SLOT, // hide even when platform rejects clear
        2 => 0,                   // disconnect
        3 => state & !(CUSTOM | PREPARING), // invalidate request
        4 | 5 if idle && state & PREPARING == 0 => {
            if event == 5 && facts & 8 != 0 {
                state | UNAVAILABLE // reported duration <= 0
            } else {
                let custom = if event == 5 {
                    slot << 5
                } else {
                    state & CUSTOM
                };
                (state & !CUSTOM) | PREPARING | custom | WORK
            }
        }
        6 => {
            // Exact request generation matches (1); for custom (2) the
            // sampled selection (4) and requested/live slot must also match.
            if facts & 1 == 0 {
                state
            } else if facts & 2 != 0 && (facts & 4 == 0 || state & CUSTOM != slot << 5) {
                state | RETIRE
            } else {
                let cleared = if facts & 2 != 0 {
                    CUSTOM | PREPARING
                } else {
                    PREPARING
                };
                (state & !cleared) | WORK
            }
        }
        7 => {
            // Snapshot present (2), custom (4), positive (8), nonpositive (16).
            // The Kotlin full-export comparison treated NaN differently from
            // the custom path. Preserve that even on an impossible snapshot.
            if facts & 1 == 0 {
                state | RETIRE
            } else if facts & 2 == 0
                || (facts & 4 != 0 && facts & 8 == 0)
                || (facts & 4 == 0 && facts & 16 != 0)
            {
                state | UNAVAILABLE
            } else {
                state | WORK
            }
        }
        8 if facts & SAVING == 0 && state & SAVE_PENDING == 0 => state | WORK,
        9 => (state & !(PREPARING | CUSTOM)) | SAVE_PENDING,
        10 => state | CLAMP,
        11 => state & !CLAMP,
        12 if state & SAVE_PENDING != 0 => (state & !SAVE_PENDING) | RETIRE,
        13 if state & SAVE_PENDING == 0 => state | WORK,
        14 => {
            // Immutable clear status table. STARTING/RUNNING/CANCELLING
            // publish without retiring; completed/failed/cancelled fetch
            // fresh recorder state. Missing/mismatched is the last slot.
            0x2a62000
        }
        15 if idle => state | WORK, // live recorder tap
        16 if state & CUSTOM != 0 && state & CUSTOM != slot << 5 => state | RETIRE,
        _ => state,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn step(event: i32, state: i32, facts: i32) -> i32 {
        control(event, state & 127 | facts << 7)
    }

    #[test]
    fn full_and_custom_requests_keep_snapshot_epochs_and_identity_external() {
        for slot in 1..=2 {
            for custom in [false, true] {
                for state in 0..128 {
                    for gate in 0..16 {
                        let begun = step(if custom { 5 } else { 4 }, state, gate | (slot << 4));
                        let admitted = gate & 7 == 3 && state & PREPARING == 0;
                        let empty = custom && gate & 8 != 0;
                        assert_eq!(begun & WORK != 0, admitted && !empty);
                        assert_eq!(begun & UNAVAILABLE != 0, admitted && empty);

                        if begun & WORK == 0 {
                            assert_eq!(begun & 127, state);
                            continue;
                        }
                        let matches_generation = 1;
                        let matches_slot = 4;
                        let facts = (slot << 4) | if custom { 2 } else { 0 };

                        // A stale callback disowns only its incoming object.
                        assert_eq!(step(6, begun, facts), begun & 127);

                        let live = step(6, begun, facts | matches_generation | matches_slot);
                        assert_ne!(live & WORK, 0);
                        assert_eq!(live & PREPARING, 0);
                        if custom {
                            assert_eq!(live & CUSTOM, 0);
                            let late = step(6, begun, facts | matches_generation);
                            assert_eq!(late, (begun & 127) | RETIRE);
                            assert_eq!(step(3, late, 0) & (CUSTOM | PREPARING), 0);
                            assert_eq!(step(16, begun, slot << 4) & RETIRE, 0);
                            assert_ne!(step(16, begun, (3 - slot) << 4) & RETIRE, 0);
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn rejected_or_late_snapshots_never_transfer_the_current_lease() {
        for facts in 0..32 {
            let command = step(7, 127, facts) & (WORK | UNAVAILABLE | RETIRE);
            let present = facts & 2 != 0;
            let current = facts & 1 != 0;
            let ready = if facts & 4 != 0 {
                facts & 8 != 0
            } else {
                facts & 16 == 0
            };
            assert_eq!(
                command,
                if !current {
                    RETIRE
                } else if present && ready {
                    WORK
                } else {
                    UNAVAILABLE
                }
            );
        }
    }

    #[test]
    fn clamp_and_terminal_save_do_not_reopen_a_retired_editor() {
        let admitted = step(8, 0, 3);
        assert_eq!(admitted, WORK);
        let detached = step(9, PREPARING | CUSTOM, 0);
        assert_eq!(detached, SAVE_PENDING);
        assert_eq!(step(8, detached, 3), detached);
        assert_eq!(step(13, detached, 0), detached);
        let clamp = step(10, detached, 0);
        assert_eq!(clamp, CLAMP | SAVE_PENDING);
        assert_eq!(step(11, clamp, 0), detached);
        assert_eq!(step(12, detached, 0), RETIRE);
        assert_eq!(step(12, RETIRE, 0), 0);
        assert_eq!(step(13, RETIRE, 0), WORK);
        assert_eq!(step(2, 127, 0), 0);
    }

    #[test]
    fn clear_screen_waits_for_exact_terminal_receipt_and_only_reports_once() {
        assert_eq!(step(0, 0, 3 | (1 << 4)), WORK | 1);
        assert_eq!(step(0, 0, 3 | 8 | (1 << 4)), 0);
        assert_eq!(step(0, 0, 3 | SAVING | (1 << 4)), 0);
        assert_eq!(step(1, 127, 0), 124);
        let plans = step(14, 0, 0);
        // starting, running, cancelling, completed, cancelled, failed, missing
        for (phase, expected) in [0, 0, 0, 2, 6, 10, 2].into_iter().enumerate() {
            assert_eq!((plans >> (phase * 4)) & 15, expected);
        }
    }

    #[test]
    fn no_timer_for_retired_background_detached_or_disconnected_home() {
        for flags in 0..32 {
            let period = clock(flags);
            if flags & 15 != 15 {
                assert_eq!(period, 0);
            } else {
                assert_eq!(period & 1023, 500);
                assert_eq!((period >> 10) & 1023, 100);
                assert_eq!(period >> 20 != 0, flags & 16 == 0);
            }
        }
    }

    #[test]
    fn feedback_never_unlocks_or_clobbers_a_saved_receipt() {
        for status in 0..4 {
            for flags in 0..4 {
                let sample = (status << 12) | (flags << 10);
                let plan = snapshot(0, 0, 0, 0, sample);
                let saving = matches!(status, 1 | 2);
                let busy = flags & 1 != 0 || flags & 2 != 0 && saving;
                assert_eq!(plan & 256 != 0, busy);
                assert_eq!(
                    plan >> 6 & 3,
                    if flags & 1 != 0 && status < 2 {
                        status + 1
                    } else if flags == 0 && saving {
                        3
                    } else {
                        0
                    }
                );
                assert_eq!(snapshot(0, 1, 0, 0, sample), -1);
            }
        }
    }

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
        for flags in 0..16384 {
            let plan = surface(flags);
            assert_eq!(plan & 16 != 0, flags & 0x784 == 0x784);
            let display =
                flags & 4 != 0 && flags & 1024 != 0 && flags & 2048 != 0 && flags & 4096 != 0;
            let registered = flags & 8192 != 0;
            assert_eq!(plan & 32 != 0, display && !registered);
            assert_eq!(plan & 64 != 0, !display && registered);
            assert!(plan & 8 == 0 || flags & 1 == 0);
            assert!(plan & 4 == 0 || plan & 2 != 0);
            assert!(flags & 2 == 0 || plan & 5 == 0);
        }
    }
}

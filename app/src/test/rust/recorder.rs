//! Standalone: rustc --edition=2021 --test app/src/test/rust/recorder.rs -o /tmp/recorder-test
#![allow(dead_code)]
#[path = "../../main/rust/capture_policy.rs"]
mod capture_policy;
#[path = "../../main/rust/capture_writer.rs"]
mod capture_writer;
#[path = "../../main/rust/jni.rs"]
mod jni;
#[path = "../../main/rust/pcm_reference.rs"]
mod pcm_reference;
#[path = "../../main/rust/save_manifest.rs"]
mod save_manifest;
#[path = "../../main/rust/pin_publication.rs"]
mod pin_publication;
#[path = "../../main/rust/range_lease.rs"]
mod range_lease;
#[path = "../../main/rust/quick_tiles.rs"]
mod quick_tiles;
#[path = "../../main/rust/recorder.rs"]
mod recorder;
#[path = "../../main/rust/retention_scheduler.rs"]
mod retention_scheduler;
#[path = "../../main/rust/service_command.rs"]
mod service_command;
#[path = "../../main/rust/utf16.rs"]
mod utf16;
#[path = "../../main/rust/wav.rs"]
mod wav;

use recorder::{start_input, terminate, transition, InputEffect as I, Terminal as T};
use std::cell::RefCell;

// Check the entire effect sequence and inject an exception into every
// reachable call. No explicit rollback may follow a pending Java exception.
fn trace(
    expected: &[i32],
    status: i32,
    accepts: impl Fn(i32) -> bool,
    run: impl Fn(&dyn Fn(i32) -> Option<bool>) -> Option<i32>,
) {
    for cut in 0..=expected.len() {
        let seen = RefCell::new(Vec::new());
        let result = run(&|op| {
            let mut seen = seen.borrow_mut();
            seen.push(op);
            (seen.len() - 1 != cut).then(|| accepts(op))
        });
        assert_eq!(result, (cut == expected.len()).then_some(status));
        assert_eq!(seen.into_inner(), expected[..expected.len().min(cut + 1)]);
    }
}

#[test]
fn compare_preference_transactions_and_reentrant_publication() {
    for kind in 0..4 {
        for b in 0..256 {
            let bit = |mask| b & mask != 0;
            let (valid, enabled, stored, active) = (bit(1), bit(2), bit(4), bit(8));
            let (commit, reserve, restore, live) = (bit(16), bit(32), bit(64), bit(128));
            let select = kind == 0;
            let start = kind == 1;
            let stop = kind == 2;
            let handoff = kind == 3;
            let destination = select || handoff;
            let changed = !active || (select && !stored);
            let needs_write = if destination {
                valid && !stored && changed
            } else {
                !valid || enabled != start || (start && !stored)
            };
            let mut actions = Vec::new();
            let status = if destination && !valid {
                0
            } else {
                if needs_write {
                    actions.push(if destination {
                        1
                    } else if stop && valid {
                        2
                    } else {
                        3
                    });
                }
                let write_failed = needs_write && !commit;
                if !write_failed && stop {
                    actions.push(4);
                }
                if write_failed || (stop && !reserve) {
                    actions.push(5);
                    if !handoff {
                        actions.push(15);
                    }
                    if restore {
                        0
                    } else if write_failed {
                        -1
                    } else {
                        -2
                    }
                } else if stop {
                    actions.extend([7, 8]);
                    if !valid {
                        actions.push(10);
                    }
                    actions.push(11);
                    if enabled {
                        actions.push(12);
                    }
                    actions.extend([14, 15, 6]);
                    1
                } else if start {
                    if needs_write {
                        actions.push(8);
                    }
                    actions.extend([9, 10, if needs_write || !active { 12 } else { 13 }, 14, 15]);
                    4
                } else {
                    if changed {
                        actions.push(if select { 16 } else { 17 });
                        if select || live {
                            actions.push(12);
                        }
                        if live {
                            actions.push(18);
                        }
                    } else if select {
                        actions.push(13);
                    }
                    if select {
                        actions.push(19);
                    }
                    if select || changed {
                        actions.push(15);
                    }
                    if !changed {
                        1
                    } else if live {
                        3
                    } else {
                        2
                    }
                }
            };
            trace(
                &actions,
                status,
                |op| match op {
                    1..=3 => commit,
                    4 => reserve,
                    5 => restore,
                    16 | 17 => live,
                    _ => true,
                },
                |effect| transition(kind, valid, enabled, stored, active, effect),
            );
        }
    }
}

#[test]
fn full_buffer_and_fatal_stop_differ_on_rollback_and_ownership() {
    for bits in 0..16 {
        let full = bits & 1 != 0;
        let committed = bits & 2 != 0;
        let reserved = bits & 4 != 0;
        let handled = bits & 8 != 0;
        let mut ops = vec![T::Commit];
        if !committed {
            ops.extend([
                T::Rollback,
                if full {
                    T::BlockPersistence
                } else {
                    T::RevokeAuthority
                },
            ]);
        }
        if full && committed {
            ops.push(T::Reserve);
            if reserved {
                ops.push(T::OwnDrain);
            }
        }
        if !full || committed {
            ops.push(T::Disable);
        }
        ops.push(if committed {
            T::NoticeCleared
        } else {
            T::NoticeRetained
        });
        if committed && !handled {
            ops.push(T::Dismiss);
        }
        ops.push(T::Publish);
        if full && (!committed || !reserved) {
            ops.push(if committed { T::LostMarker } else { T::LostIntent });
        }
        let status = if !committed {
            1
        } else if full && !reserved {
            2
        } else {
            0
        };
        let codes: Vec<_> = ops.into_iter().map(|op| op as i32).collect();
        trace(
            &codes,
            status,
            |op| {
                if op == T::Commit as i32 {
                    committed
                } else if op == T::Reserve as i32 {
                    reserved
                } else {
                    handled
                }
            },
            |effect| terminate(full, |op| effect(op as i32)),
        );
    }
}

#[test]
fn restart_never_arms_before_draining_and_rechecking_the_live_intent() {
    use I::*;
    for b in 0..16 {
        let pending = b & 1 != 0;
        let writable = b & 2 != 0;
        let current = b & 4 != 0;
        let retry = b & 8 != 0;
        let mut ops = vec![PendingStop];
        if pending {
            ops.push(SealStop);
        }
        ops.extend([
            RetireStop,
            Ready,
            Configure,
            Current,
            SelectTarget,
            PublishReady,
            Writable,
            SampleGeneration,
        ]);
        let fences = ops[1..ops.len() - 2].to_vec();
        let status = if !writable {
            ops.push(Pause);
            0
        } else if !current {
            ops.push(RetryAllowed);
            if retry {
                ops.push(Retry);
            }
            0
        } else {
            ops.extend([
                Trim,
                Create,
                Install,
                Current,
                Initialized,
                Prepare,
                Current,
                Start,
                Current,
                Recording,
                Arm,
                Ready,
                Queue,
                Activate,
            ]);
            1
        };
        let codes: Vec<_> = ops.into_iter().map(|op| op as i32).collect();
        let allow = |op| {
            if op == PendingStop as i32 {
                pending
            } else if op == Writable as i32 {
                writable
            } else if op == SampleGeneration as i32 {
                current
            } else if op == RetryAllowed as i32 {
                retry
            } else {
                true
            }
        };
        let run = |effect: &dyn Fn(i32) -> Option<bool>| start_input(false, |op| effect(op as i32));
        trace(&codes, status, allow, run);
        for (index, fence) in fences.into_iter().enumerate() {
            trace(&codes[..index + 2], 0, |op| op != fence as i32 && allow(op), run);
        }
    }
}

#[test]
fn matched_foreground_attempts_do_not_revive_stale_commands_or_admissions() {
    use core::ptr::null_mut;
    for b in 0..128 {
        let bit = |mask| b & mask != 0;
        let (closing, enabled, timeout, failure, focused) = (bit(1), bit(2), bit(4), bit(8), bit(16));
        let current = if bit(32) {
            i64::MIN
        } else {
            i64::MIN + (1_i64 << 32)
        };
        let ticket = if bit(64) {
            i64::MAX
        } else {
            i64::MAX - (1_i64 << 32)
        };
        for phase in 0..8 {
            for event in 0..3 {
                let valid = bit(32) && bit(64) && !closing;
                let allowed = enabled && !failure;
                let expected = match event {
                    _ if !valid => -1,
                    0 if allowed && phase & 4 == 0 && !timeout => phase,
                    1 if allowed && focused && (timeout || phase == 5) => 2,
                    2 if focused || phase & 3 > 1 => 6,
                    2 => 5,
                    _ => -1,
                };
                assert_eq!(
                    expected,
                    recorder::foreground_step(
                        null_mut(),
                        null_mut(),
                        event,
                        phase,
                        closing as u8,
                        enabled as u8,
                        timeout as u8,
                        failure as u8,
                        focused as u8,
                        i64::MIN,
                        current,
                        ticket,
                        i64::MAX
                    )
                );
            }
        }
    }
}

#[test]
fn only_rejected_shutdown_or_early_init_allows_off_writer_close() {
    for b in 0..256 {
        let bit = |mask| b & mask != 0;
        let (initialized, writer, ready, listening, attached) = (bit(1), bit(2), bit(4), bit(8), bit(16));
        let mut expected = vec![];
        let status = if !initialized {
            0
        } else {
            expected.push(0);
            if !bit(32) {
                2
            } else {
                if !writer && ready && (listening || attached) {
                    expected.push(3);
                    if !bit(64) {
                        expected.extend([-1, 1]);
                        if !bit(128) {
                            expected.push(-2);
                        }
                    }
                }
                1
            }
        };
        trace(
            &expected,
            status,
            |code| match code {
                0 => bit(32),
                3 => bit(64),
                1 => bit(128),
                _ => true,
            },
            |effect| recorder::shutdown(initialized, writer, ready, listening, attached, effect),
        );
    }
}

#[test]
fn started_service_effects_and_failed_android_handoffs() {
    let start = |command: i32, accepted: &[i32], ops: &[i32], sticky: bool| {
        trace(
            ops,
            sticky as i32,
            |op| accepted.contains(&op),
            |run| service_command::dispatch_start(command, |op| run(op as i32)).map(i32::from),
        );
    };
    start(0, &[], &[2, 14, 17], false);
    start(0, &[14], &[2, 14, 15], false);
    start(0, &[14, 15], &[2, 14, 15, 16, 17], false);
    start(0, &[14, 15, 16], &[2, 14, 15, 16, 13], true);
    start(1, &[18], &[0, 18], true);
    start(2, &[], &[1, 18], false);
    start(3, &[], &[2, 3, 18], false);
    for (command, guard) in [(4, 4), (5, 5), (7, 8), (8, 9)] {
        start(command, &[guard], &[guard, 18], false);
        start(command, &[18], &[guard, 17, 18], true);
    }
    start(6, &[7], &[6, 7, 18], false);
    start(6, &[], &[6, 7, 17, 18], false);
    start(9, &[10], &[2, 10, 18], false);
    start(9, &[], &[2, 10, 3, 18], false);
    start(10, &[11, 14, 15, 16], &[11, 12, 2, 14, 15, 16, 13], true);
    start(10, &[], &[11, 2, 14, 17], false);
    start(11, &[], &[13], false);
    start(12, &[], &[], false);
}

#[test]
fn foreground_owner_order_and_restoration() {
    let work = |event: i32, facts: &[i32], ops: &[i32]| {
        trace(
            ops,
            0,
            |op| facts.contains(&op),
            |run| service_command::work(event, |op| run(op as i32)).map(|_| 0),
        );
    };
    for guard in 0..5 {
        work(0, &[guard], &[0, 1, 2, 3, 4][..=guard as usize]);
    }
    work(0, &[], &[0, 1, 2, 3, 4, 5, 6, 14]);
    work(0, &[5, 6], &[0, 1, 2, 3, 4, 5, 0, 5, 7, 11]);
    work(0, &[5, 7], &[0, 1, 2, 3, 4, 5, 0, 5, 7]);
    work(0, &[6, 8, 9], &[0, 1, 2, 3, 4, 5, 6, 0, 6, 8, 9]);
    work(0, &[6, 7, 10], &[0, 1, 2, 3, 4, 5, 6, 0, 6, 8, 7, 10]);
    work(0, &[6, 7], &[0, 1, 2, 3, 4, 5, 6, 0, 6, 8, 7, 10, 13]);
    work(0, &[6], &[0, 1, 2, 3, 4, 5, 6, 0, 6, 8, 7, 10, 12]);
    work(1, &[5], &[0, 5]);
    work(2, &[6], &[0, 6]);
    work(1, &[15, 16, 17], &[0, 5, 15, 16, 17, 18, 19]);
    work(1, &[16, 17], &[0, 5, 15, 16, 17, 18, 20]);
    work(2, &[16, 17], &[0, 6, 15, 16, 17, 18, 5, 21]);
    work(2, &[5, 16, 17], &[0, 6, 15, 16, 17, 18, 5, 22]);
    work(2, &[1, 16, 17, 18], &[0, 6, 15, 16, 17, 18, 0, 1]);
    work(3, &[23, 26], &[23, 24, 26, 28]);
    work(4, &[23, 27], &[23, 25, 27, 29]);
    work(3, &[], &[23, 26]);
    work(4, &[], &[23, 27]);
}

#[test]
fn foreground_timeout_drain_and_idle_protection() {
    for flags in 0..16 {
        let (retention, sync, cancel, visible) = (
            flags & 1 != 0,
            flags & 2 != 0,
            flags & 4 != 0,
            flags & 8 != 0,
        );
        let mut ops = vec![0];
        if retention {
            ops.push(1);
        }
        if sync {
            ops.extend([2, 3, 4]);
            if cancel {
                ops.push(5);
                if !visible {
                    ops.push(6);
                }
            }
            if retention {
                ops.push(7);
            }
        }
        ops.extend([8, 9, 10]);
        trace(
            &ops,
            0,
            |op| match op {
                0 => retention,
                4 => cancel,
                5 => visible,
                _ => false,
            },
            |run| service_command::expire(flags & 2, |op| run(op as i32)).map(|_| 0),
        );
    }
    let idle = |retention: bool, facts: &[i32], ops: &[i32]| {
        trace(
            ops,
            0,
            |op| facts.contains(&op),
            |run| service_command::idle(retention, |op| run(op as i32)).map(|_| 0),
        );
    };
    idle(true, &[0], &[0]);
    idle(true, &[2], &[0, 1, 2]);
    idle(true, &[4], &[0, 1, 2, 3, 4]);
    idle(false, &[], &[3, 4, 5]);
}

#[test]
fn stop_episode_releases_only_its_own_authority_and_preserves_throw_frontiers() {
    let stop = |episode: i32, facts: &[i32], ops: &[i32], success: bool| {
        trace(ops, success as i32, |op| facts.contains(&op), |run| {
            recorder::stop_episode(episode, |op| run(op as i32)).map(i32::from)
        });
    };
    // Existing/published marker excludes another reservation; no unarmed
    // marker may be published without draining proof.
    stop(0, &[0], &[0], true);
    stop(0, &[2], &[0, 1, 2, 4], true);
    stop(0, &[], &[0, 1, 2, 3], false);
    // Seal may be only a partial prefix; failure keeps evidence.
    stop(1, &[], &[5], true);
    stop(1, &[5], &[5, 6, 8], false);
    stop(1, &[5, 6], &[5, 6, 7], true);
    // Pending native read gets a watchdog before the queue attempt, even on
    // duplicates; an already-claimed drain never posts a second writer.
    stop(2, &[9, 11, 12], &[9, 10, 11, 12], true);
    stop(2, &[11], &[9, 11, 12, 13], true);
    stop(2, &[], &[9, 11], true);
    stop(3, &[14], &[14], true);
    stop(3, &[], &[14, 15], true);
    stop(3, &[15], &[14, 15, 16], true);
    stop(3, &[15, 16], &[14, 15, 16, 17, 18, 19], true);
    stop(3, &[15, 16, 17], &[14, 15, 16, 17, 19], true);
    stop(4, &[], &[15], false);
    stop(4, &[15], &[15, 20], true);
    stop(5, &[14], &[14], false);
    stop(5, &[], &[14, 21], false);
    stop(5, &[21], &[14, 21, 22], true);
    stop(5, &[21, 22], &[14, 21, 22, 23, 24], true);
    // Shutdown revokes the sampled input; a timed-out Stop has to claim
    // the exact old reader, not simply capture the currently open input.
    stop(6, &[], &[25, 26, 28, 29], true);
    stop(6, &[26], &[25, 26, 27], false);
    stop(6, &[26, 27], &[25, 26, 27, 29], true);
}

//! Retention worker ownership. The private JVM monitor serializes transitions
//! with owner queries. No native heap, persistent handles, platform calls or I/O.
const ACTIVE: i64 = 1;
const QUEUED: i64 = 2;
const BLOCKED: i64 = 4;
const RECHECK: i64 = 8;

// JNI passes five initialized i64 words. Flags, not sentinel IDs, distinguish
// unowned work even when a generation or ticket wraps through zero.
#[repr(C)]
pub struct Scheduler {
    flags: i64,
    pass: i64,
    generation: i64,
    admission: i64,
    claimed_admission: i64,
}

impl Scheduler {
    fn retire(&mut self) {
        self.flags &= BLOCKED;
    }

    fn claim(&mut self) -> i32 {
        self.pass = self.pass.wrapping_add(1);
        self.claimed_admission = self.admission;
        self.flags = (self.flags | QUEUED) & !RECHECK;
        1
    }

    fn observe(&mut self, needed: bool) -> i32 {
        if self.flags & BLOCKED != 0 {
            return 0;
        }
        if self.flags & QUEUED != 0 {
            // A release, Clear or changed limit may race the worker's store probe.
            // Even a negative observation must prevent this pass from parking.
            self.flags |= ACTIVE | RECHECK;
            return 0;
        }
        if self.flags & ACTIVE == 0 {
            if !needed {
                return 0;
            }
            self.flags |= ACTIVE;
            self.generation = self.generation.wrapping_add(1);
        }
        // A stale negative probe can't retire a proven backlog.
        self.claim()
    }

    fn settle(&mut self, owns: bool, more: bool) -> i32 {
        // RetentionPassCompletion order. WAIT_FOR_LEASE is a candidate: Kotlin
        // samples live capture under the same lock, after publishing this state.
        if !owns {
            return 0; // stale
        }
        let recheck = self.flags & RECHECK != 0 || self.claimed_admission != self.admission;
        self.retire();
        if !more || self.flags & BLOCKED != 0 {
            return 1; // complete
        }
        self.flags |= ACTIVE;
        if recheck {
            2
        } else {
            3
        }
    }

    fn fail(&mut self, owns: bool) -> i32 {
        // RetentionPassFailure order. A stale failure cannot poison a newer config.
        if !owns {
            return 3; // ignored
        }
        self.retire();
        if self.flags & BLOCKED != 0 {
            return 1; // already blocked
        }
        if self.claimed_admission != self.admission {
            self.flags |= ACTIVE;
            return 2; // superseded: retain lifetime for a fresh worker
        }
        self.flags |= BLOCKED;
        0
    }
}

pub(crate) const MORE: i32 = 1;
pub(crate) const STORE_BLOCKED: i32 = 2;
pub(crate) const LEASE_ONLY: i32 = 4;

// Encode both answers, not a pre-sampled active bit. The live recorder may
// reenter after state publication and the service rechecks activity afterwards.
// Nibbles: inactive, active, optional idle-lease override. Wake ordinal + 1
// reserves zero for "no override" and rejects a mismatched transition ABI.
fn wake_plan(completion: i32, summary: i32) -> i32 {
    const STALE: i32 = 1;
    const PARK: i32 = 2;
    const INSPECT: i32 = 3;
    const DELAY: i32 = 4;
    const IMMEDIATE: i32 = 5;
    if completion == 0 {
        return STALE | (STALE << 4);
    }
    let active = if summary & MORE == 0 {
        INSPECT
    } else if summary & STORE_BLOCKED != 0 {
        DELAY
    } else {
        IMMEDIATE
    };
    let idle = if completion == 3 && summary & LEASE_ONLY != 0 { PARK | (PARK << 4) } else { 0 };
    INSPECT | (active << 4) | (idle << 8)
}

// IDs mirror the event constants in RetentionMaintenanceScheduler.kt.
fn reverb_retention_transition(state: &mut Scheduler, event: i32, id: i64, flag: u8) -> i32 {
    let owns = state.flags & QUEUED != 0 && state.pass == id;
    match event {
        0 => {
            // Only completed configuration reopens failed maintenance. A queued
            // worker retains physical ownership until its terminal callback.
            state.admission = state.admission.wrapping_add(1);
            state.flags &= !BLOCKED;
            if state.flags & ACTIVE != 0 {
                state.flags |= RECHECK;
            }
        }
        1 if id == state.admission && state.flags & BLOCKED == 0 => {
            state.flags |= BLOCKED;
            if state.flags & QUEUED == 0 {
                state.flags &= !ACTIVE;
            }
        }
        2 => {
            state.retire();
            state.admission = state.admission.wrapping_add(1);
        }
        3 => return state.observe(flag != 0),
        4 if id == state.admission => return state.observe(flag != 0),
        5 if state.flags & (BLOCKED | ACTIVE | QUEUED) == ACTIVE => return state.claim(),
        6 => return state.settle(owns, flag != 0),
        7 if owns => state.retire(),
        8 => return state.fail(owns),
        9 if state.flags & ACTIVE != 0 && id == state.generation => state.retire(),
        16..=23 => {
            let summary = event - 16;
            return wake_plan(state.settle(owns, summary & MORE != 0), summary);
        }
        _ => return 0,
    }
    1
}

use crate::jni::{Env, Object};
const _: () = assert!(core::mem::size_of::<Scheduler>() == 5 * core::mem::size_of::<i64>());

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionTransition"]
pub unsafe extern "system" fn transition(
    env: Env,
    _: Object,
    state: Object,
    event: i32,
    id: i64,
    flag: u8,
) -> i32 {
    let jni = &**env;
    if state.is_null() || (jni.get_array_length)(env, state) != 5 {
        return -1;
    }
    // The service monitor owns this fixed state. Scheduler is five contiguous i64s,
    // all bit patterns valid. No pinned arrays or persistent native handles.
    let mut scheduler: Scheduler = core::mem::zeroed();
    (jni.get_long_region)(env, state, 0, 5, core::ptr::addr_of_mut!(scheduler).cast());
    if (jni.exception_check)(env) != 0 {
        return -1;
    }
    let result = reverb_retention_transition(&mut scheduler, event, id, flag);
    (jni.set_long_region)(env, state, 0, 5, core::ptr::addr_of!(scheduler).cast());
    result
}

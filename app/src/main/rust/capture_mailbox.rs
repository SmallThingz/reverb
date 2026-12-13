//! The mailbox outlives input epochs. Its monitor serializes mutations and the
//! corresponding VM reference updates. Nothing here enters Android or executes work.
use crate::jni::{Env, Object};
use core::mem;

const SLOTS: usize = 68;
const NORMAL: usize = 0;
const TERMINAL: usize = 4;

// Wire operations in CaptureControlMailbox.
const PROBE: i32 = 1;
const COMMIT: i32 = 2;
const CLOSE: i32 = 3;
const FALLBACK: i32 = 4;
const CLAIM: i32 = 5;
const BEGIN: i32 = 6;
const CANDIDATE: i32 = 7;
const START_WAITING: i32 = 8;
const FINISH: i32 = 9;
const FAIL: i32 = 10;
const REJECT: i32 = 11;
const REQUEST_WRITER: i32 = 12;
const ENTER_WRITER: i32 = 13;
const CLAIM_CLEANUP: i32 = 14;
const PROBE_CONTROL: i32 = 15;

const FREE: u8 = 0;
const WAITING: u8 = 1;
const CLAIMED: u8 = 2;
const RUNNING: u8 = 3;
const REJECT_READY: u8 = 4;
const REJECT_RUNNING: u8 = 5;

const NONE: i32 = -1;
const INVALID: i32 = -2;

// All-zero (allocateDirect) is an open, empty mailbox. Only byte fields,
// so any direct buffer alignment is sufficient. Order holds live slot indices,
// *including* claimed and running commands, until settlement. Failure drains
// this same order without scanning sequence numbers or allocating a second list.
#[repr(C)]
pub(crate) struct Mailbox {
    failed: u8,
    pending: u8,
    occupied: u8,
    phase: [u8; SLOTS],
    active: u8, // slot + 1, or 0
    closed: u8,
    terminal: u8,
    writer_posted: u8,
    cleanup_started: u8,
    counts: [u8; 5],
    kind: [u8; SLOTS],
    order: [u8; SLOTS],
}

const _: () = {
    assert!(mem::align_of::<Mailbox>() == 1);
    assert!(mem::size_of::<Mailbox>() < 256);
    assert!(mem::offset_of!(Mailbox, phase) == 3);
};

impl Mailbox {
    fn live(&self) -> &[u8] {
        &self.order[..self.occupied as usize]
    }

    fn first(&self, phase: u8) -> Option<usize> {
        self.live()
            .iter()
            .map(|&i| i as usize)
            .find(|&i| self.phase[i] == phase)
    }

    // Admission ordinal; factory refusal (BUSY) never reaches commit.
    fn probe(&self, kind: usize) -> i32 {
        if kind > TERMINAL {
            INVALID
        } else if self.failed != 0 {
            3
        } else if self.terminal != 0 || (self.closed != 0 && kind != TERMINAL) {
            1
        } else if self.counts[kind] >= if kind == NORMAL { 64 } else { 1 } {
            2
        } else {
            0
        }
    }

    // One probe reserves no resources. Return admission, kind and both fence
    // plans in successive bytes. The VM samples Input identity only after the
    // probe, still under this mailbox monitor, before reserving a ring fence.
    fn probe_control(&self, flags: i32) -> i32 {
        let pause = flags & 1 != 0;
        let deferred = flags & 2 != 0;
        let optional = flags & 4 != 0;
        let stop = flags & 8 != 0;
        let conditional = flags & 16 != 0;
        let kind = match flags >> 5 {
            0 => NORMAL,
            1 => 1, // Stop command
            2 => 2, // Stop drain
            4 => 3, // Emergency
            8 => TERMINAL,
            _ => return NONE, // Multiple mandatory owners.
        };
        if (conditional && !stop)
            || (deferred && !pause)
            || (optional && pause)
            || ((deferred || optional) && (stop || kind >= 3))
        {
            return NONE;
        }
        let result = self.probe(kind);
        if result != 0 {
            return result;
        }
        // Ring command modes are the normal fence bits (2, 3, 7), optional
        // observation (8), exact Stop (9), conditional Stop (10), or no PCM.
        let ordinary = if deferred {
            7
        } else if optional {
            8
        } else if pause {
            3
        } else {
            2
        };
        let matching = if conditional {
            10
        } else if stop {
            9
        } else {
            ordinary
        };
        let stale = if stop && !conditional { 0 } else { ordinary };
        ((kind as i32) << 8) | (matching << 16) | (stale << 24)
    }

    fn commit(&mut self, kind: usize) -> i32 {
        if self.probe(kind) != 0 {
            return INVALID;
        }
        let Some(slot) = self.phase.iter().position(|&p| p == FREE) else {
            return INVALID;
        };
        self.order[self.occupied as usize] = slot as u8;
        self.occupied += 1;
        self.counts[kind] += 1;
        self.kind[slot] = kind as u8;
        self.phase[slot] = WAITING;
        if kind == TERMINAL {
            self.closed = 1;
            self.terminal = 1;
        }
        slot as i32
    }

    fn claim(&mut self) -> i32 {
        if self.active != 0 {
            return i32::from(self.active) - 1;
        }
        let Some(slot) = self.first(WAITING) else {
            return NONE;
        };
        self.active = slot as u8 + 1;
        self.phase[slot] = CLAIMED;
        slot as i32
    }

    // Negative filter encodes the parked head -(slot + 1); only a still
    // claimed head can be overtaken. Otherwise select a waiting kind.
    fn candidate(&self, filter: i32, cursor: usize) -> i32 {
        if self.failed != 0 {
            return NONE;
        }
        if filter < 0
            && (self.active as i32 != -filter || self.phase[self.active as usize - 1] != CLAIMED)
        {
            return NONE;
        }
        for (index, &slot) in self.live().iter().enumerate().skip(cursor) {
            let i = slot as usize;
            if self.phase[i] == WAITING && (filter < 0 || i32::from(self.kind[i]) == filter) {
                return ((index as i32 + 1) << 8) | i32::from(slot);
            }
        }
        NONE
    }

    fn finish(&mut self, slot: usize) -> i32 {
        if !matches!(self.phase[slot], RUNNING | REJECT_RUNNING) {
            return INVALID;
        }
        let Some(at) = self.live().iter().position(|&i| i as usize == slot) else {
            return INVALID;
        };
        self.order.copy_within(at + 1..self.occupied as usize, at);
        self.occupied -= 1;
        self.counts[self.kind[slot] as usize] -= 1;
        self.phase[slot] = FREE;
        if self.active as usize == slot + 1 {
            self.active = 0;
        }
        1
    }

    fn fail(&mut self) -> i32 {
        if self.failed != 0 {
            return 0;
        }
        self.failed = 1;
        self.writer_posted = 0;
        self.closed = 1;
        for (slot, phase) in self.phase.iter_mut().enumerate() {
            if matches!(*phase, WAITING | CLAIMED) {
                *phase = REJECT_READY;
                if self.active as usize == slot + 1 {
                    self.active = 0;
                }
            }
        }
        1
    }

    pub(crate) fn idle_for_empty_read(&self) -> bool {
        self.occupied == 0 && self.closed == 0 && self.failed == 0
    }

    pub(crate) fn request_writer(&mut self) -> i32 {
        self.apply(REQUEST_WRITER, 0, 0)
    }

    pub(crate) fn enter_idle_writer(&mut self) -> bool {
        self.pending == 0 && self.failed == 0 && self.apply(ENTER_WRITER, 0, 0) == 1
    }

    fn apply(&mut self, op: i32, a: i32, b: i32) -> i32 {
        let slot = a as usize;
        let result = match op {
            // A writer post covers all wakes until the runnable starts.
            // Clear the claim before callbacks so reentrant posts survive.
            REQUEST_WRITER => {
                if self.failed != 0 {
                    return 0;
                }
                if self.writer_posted != 0 {
                    return 1;
                }
                self.writer_posted = 1;
                return 2;
            }
            ENTER_WRITER => return core::mem::take(&mut self.writer_posted) as i32,
            CLAIM_CLEANUP => {
                if self.failed == 0 || self.cleanup_started != 0 {
                    return 0;
                }
                self.cleanup_started = 1;
                return 1;
            }
            PROBE_CONTROL => return self.probe_control(a),
            PROBE => return self.probe(slot),
            COMMIT => self.commit(slot),
            CLOSE => {
                self.closed = 1;
                return 1;
            }
            FALLBACK => {
                if self.failed == 0 || self.terminal != 0 {
                    return 0;
                }
                self.terminal = 1;
                return 1;
            }
            CLAIM => self.claim(),
            BEGIN if slot < SLOTS => {
                if self.phase[slot] != CLAIMED {
                    return 0;
                }
                self.phase[slot] = RUNNING;
                return 1;
            }
            CANDIDATE if a >= -(SLOTS as i32) => return self.candidate(a, b as usize),
            START_WAITING if slot < SLOTS && self.phase[slot] == WAITING => {
                self.phase[slot] = RUNNING;
                1
            }
            FINISH if slot < SLOTS => self.finish(slot),
            FAIL => self.fail(),
            REJECT => {
                let Some(i) = self.first(REJECT_READY) else {
                    return NONE;
                };
                self.phase[i] = REJECT_RUNNING;
                return i as i32;
            }
            _ => return INVALID,
        };
        self.pending = (self.active != 0 || self.first(WAITING).is_some()) as u8;
        result
    }
}

#[export_name = "Java_app_smallthingz_reverb_CaptureControlMailbox_nativeBytes"]
extern "system" fn bytes(_: Env, _: Object) -> i32 {
    mem::size_of::<Mailbox>() as i32
}

pub(crate) unsafe fn storage_ptr(env: Env, storage: Object) -> Option<*mut Mailbox> {
    let table = &**env;
    if storage.is_null()
        || (table.direct_capacity)(env, storage) != mem::size_of::<Mailbox>() as i64
    {
        return None;
    }
    let ptr = (table.direct_address)(env, storage).cast::<Mailbox>();
    (!ptr.is_null()).then_some(ptr)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureControlMailbox_nativeStep"]
unsafe extern "system" fn step(
    env: Env,
    _: Object,
    storage: Object,
    op: i32,
    a: i32,
    b: i32,
) -> i32 {
    // Private, zero-initialized VM storage accessed only under this mailbox's
    // monitor. No callbacks or JNI calls while the borrow exists.
    let Some(ptr) = storage_ptr(env, storage) else {
        return INVALID;
    };
    (*ptr).apply(op, a, b)
}

// Settings transfers ownership directly to its single mailbox terminal. Unlike
// capture commands there is no extra FIFO tail. A declined keepalive rolls back
// silently; a refused post after retention follows normal terminal settlement.
// Bits 0..1 are one-shot effects, not persisted. Called inside a VM CAS loop.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_settingsLifetime"]
extern "system" fn settings_lifetime(_: Env, _: Object, state: i32, event: i32) -> i32 {
    const BINDER: i32 = 1;
    const STARTED: i32 = 2;
    const CANCEL: i32 = 3;
    const TERMINAL: i32 = 4;
    const CLOSE: i32 = 5;
    const CLOSED: i32 = 4;
    const OWNER: i32 = 8;
    match event {
        // Admission order: REJECT (0), RETAIN (1), POST (2).
        BINDER | STARTED if state & CLOSED == 0 => state.checked_add(OWNER | event).unwrap_or(state),
        BINDER | STARTED => state,
        CANCEL | TERMINAL if state >= OWNER => {
            let next = state - OWNER;
            next | i32::from(event == TERMINAL && next < OWNER)
        }
        CLOSE => state | CLOSED,
        _ => -1,
    }
}

// Started-service command lifetime is independent of the bounded writer
// mailbox: an admitted command can post a completion behind the Stop tail.
// A service stores count and close bit; each VM completion carries just its
// own phase. A worker can claim its ticket without acquiring the service lock.
// No queue pointers or callbacks are retained in native memory.
#[export_name = "Java_app_smallthingz_reverb_CaptureCommandAdmission_nativeLifetime"]
extern "system" fn lifetime(_: Env, _: Object, state: i64, event: i32) -> i64 {
    const RESERVE: i32 = 1;
    const CLAIM_WORK: i32 = 2;
    const SETTLE: i32 = 3;
    const CANCEL: i32 = 4;
    const SEAL: i32 = 5;
    const QUEUED: i64 = 1;
    const EXECUTING: i64 = 2;
    const ACTION: i64 = 4;
    const CLOSED: i64 = 8;
    const TICKET: i64 = 16;

    let phase = state & 3;
    let ledger = state & !7;
    match event {
        RESERVE if ledger & CLOSED == 0 => ledger
            .checked_add(TICKET + QUEUED + ACTION)
            .unwrap_or(ledger),
        CLAIM_WORK if phase == QUEUED => EXECUTING | ACTION,
        SETTLE | CANCEL if matches!(phase, QUEUED | EXECUTING) && ledger >= TICKET => {
            let remaining = ledger - TICKET;
            if event == SETTLE && remaining < TICKET { remaining | ACTION } else { remaining }
        }
        SEAL => ledger | CLOSED,
        _ => ledger | phase,
    }
}

// Retirement suppresses UI callbacks without consuming the eventual fallback.
// Claim terminal delivery before entering either receiver (they may reenter).
#[export_name = "Java_app_smallthingz_reverb_CaptureCommandFeedback_nativeFeedback"]
extern "system" fn feedback(_: Env, _: Object, phase: i32, event: i32) -> i32 {
    const LIVE: i32 = 0;
    const RETIRED: i32 = 1;
    const IGNORE: i32 = 2;
    const SEND: i32 = 3;
    const UNDELIVERED: i32 = 4;
    match (phase, event) {
        (LIVE | RETIRED, 0) => RETIRED,
        (LIVE, 1) => SEND,
        (RETIRED, 1) | (LIVE | RETIRED, 2) => UNDELIVERED,
        _ => IGNORE,
    }
}

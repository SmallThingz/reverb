//! Writer-owned sample windows. No native PCM copies, allocation, or references
//! held across calls: Android applies the returned contiguous spans to its arrays.
use crate::jni::{Env, Object};

const MS: i64 = 1_000_000;
const SEC: i64 = 1000 * MS;
const TIMED: i64 = 4;
const HOLD: i64 = 60;

// The main-thread binding and the audio request have different lifetimes.
// Retire before publishing a terminal failure (a collector can close inline).
// An accepted bind owes exactly one unbind, even if retired during bindService.
const BINDING: [u8; 28] = {
    const IDLE: u8 = 0;
    const PENDING: u8 = 1;
    const BOUND: u8 = 2;
    const RETIRED: u8 = 3;
    const ADMIT: u8 = 4;
    const FAIL_RUNNING: u8 = 8;
    const UNBIND: u8 = 16;
    const DEAD: u8 = RETIRED | FAIL_RUNNING;
    #[rustfmt::skip]
    let plans = [
        // Idle,         Pending,                Bound,                Retired
        PENDING | ADMIT, PENDING,                BOUND,                RETIRED,          // start
        IDLE,            BOUND,                  BOUND,                RETIRED | UNBIND, // accepted
        IDLE,            IDLE,                   BOUND,                RETIRED,          // rejected
        IDLE,            PENDING | ADMIT,        BOUND | ADMIT,        RETIRED,          // connected
        IDLE,            PENDING | FAIL_RUNNING, BOUND | FAIL_RUNNING, RETIRED,          // disconnected
        IDLE,            DEAD,                   DEAD | UNBIND,        RETIRED,          // died / null
        RETIRED,         RETIRED,                RETIRED | UNBIND,     RETIRED,          // release
    ];
    plans
};
const CONTROL_BYTES: usize = 200 + BINDING.len();

// One transport word under the UI/audio admission lock. Only release writes
// the timestamp, before publishing this word. A clocked read supersedes
// unclocked backlog even if the entire read predates pointer down; only actual
// admitted audio extends the deadline. Ownership of recorder cleanup is sticky.
const fn controls() -> [u8; CONTROL_BYTES] {
    const HELD: u8 = 1;
    const RELEASED: u8 = 2;
    const TIMING: u8 = 12; // unseen / unclocked / clocked / admitted
    const DEFER: u8 = 16;
    const APPLY: u8 = 32;
    const SHORT: u8 = 64;
    const DEADLINE: u8 = 128;
    let mut table = [0; CONTROL_BYTES];
    let mut i = 0;
    while i < 192 {
        let word = (i % 32) as u8;
        let mode = word & 3;
        let timing = word & TIMING;
        table[i] = match i / 32 {
            0 if mode == HELD => (word & !3) | RELEASED | APPLY | if timing != TIMING { SHORT } else { 0 },
            1 if mode == HELD => (word & !3) | APPLY | DEADLINE,
            2 if timing == 0 => word | 4 | APPLY,
            3 if timing < 8 => (word & !TIMING) | 8 | APPLY,
            4 => word | TIMING | APPLY | DEADLINE,
            5 if timing != TIMING => word | DEFER | APPLY,
            _ => word,
        };
        i += 1;
    }
    // StateFlow update rights: 1 active UI/PCM, 2 timer, 4 actual failure
    // or analyzer publication, 8 cleanup success. Re-evaluated on CAS retries.
    i = 0;
    while i < 8 {
        let complete = i & 1 != 0;
        let cleanup = i & 2 != 0;
        let blocked = i & 4 != 0; // cancelled or already failed
        if !blocked {
            table[192 + i] = 4 | ((!complete as u8) << 1)
                | ((!complete && !cleanup) as u8) | ((cleanup as u8) << 3);
        }
        i += 1;
    }
    i = 0;
    while i < BINDING.len() {
        table[200 + i] = BINDING[i];
        i += 1;
    }
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_sampleControls"]
pub unsafe extern "system" fn sample_controls(env: Env, _: Object) -> Object {
    static CONTROLS: [u8; CONTROL_BYTES] = controls();
    super::copy_policy(env, &CONTROLS)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_sampleDeadline"]
pub extern "system" fn deadline(_: Env, _: Object, press: i64, admitted: u8, held: u8) -> i64 {
    press.wrapping_add(
        SEC * match (admitted, held) {
            (0, _) => 3,
            (_, 0) => 10,
            _ => HOLD,
        },
    )
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_sampleRemaining"]
pub extern "system" fn remaining(_: Env, _: Object, deadline: i64, now: i64) -> i64 {
    let nanos = deadline.wrapping_sub(now).max(0);
    nanos / MS + (nanos % MS != 0) as i64
}

// A read can contain pre-press microphone backlog or straddle the release.
// Round both cuts outwards, not to the nearest frame. Cap before multiplying.
fn cut(nanos: i64, rate: i64, frames: i64) -> i64 {
    let duration = (frames * SEC + rate - 1) / rate;
    if nanos >= duration {
        frames
    } else {
        (nanos * rate + SEC - 1) / SEC
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_samplePrefix"]
pub extern "system" fn prefix(
    _: Env,
    _: Object,
    press: i64,
    clocked: u8,
    start: i64,
    end: i64,
    rate: i32,
    frames: i32,
) -> i32 {
    if clocked == 0 || start > end || rate <= 0 || frames < 0 {
        return -1;
    }
    cut(
        press.saturating_sub(start).max(0),
        rate.into(),
        frames.into(),
    ) as i32
}

const PCM: i32 = 0;
const TO_TAP: i32 = 1;
const RELEASE: i32 = 2;
const ADMIT: i32 = 1;
const SHOW: i32 = 2;
const FINISH: i32 = 4;
const TIMEOUT: i32 = 8;
const TOO_SHORT: i32 = 16;
const LATE_TAP: i32 = 32;

// Input: frames admitted, last display frame, first tail byte. All remaining
// words are outputs. Byte spans are relative to the packet offset and tail base.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_sampleWindow"]
pub unsafe extern "system" fn window(
    env: Env,
    _: Object,
    state: Object,
    event: i32,
    rate: i32,
    width: i32,
    count: i32,
    held: u8,
    released: u8,
    release: i64,
    end: i64,
) -> i32 {
    let jni = &**env;
    if state.is_null()
        || (jni.get_array_length)(env, state) != 15
        || rate < 0
        || width <= 0
        || count < 0
        || count % width != 0
        || (event == PCM && rate == 0)
        || (event != PCM && (count != 0 || released != 0))
        || !(PCM..=RELEASE).contains(&event)
    {
        return -1;
    }
    let mut out = [0i64; 15];
    (jni.get_long_region)(env, state, 0, 3, out.as_mut_ptr());
    if (jni.exception_check)(env) != 0 {
        return -1;
    }
    let [frames, previous, head, ..] = out;
    let (rate, width) = (i64::from(rate), i64::from(width));
    let edge = (rate + 1) / 2; // each edge and the minimum interior are 500 ms
    let capacity = edge * width;
    let held = held != 0;
    if frames < 0
        || frames > rate * HOLD
        || previous < 0
        || previous > frames
        || head < 0
        || head >= capacity.max(1)
        || ((held || event == TO_TAP) && capacity > i32::MAX as i64)
    {
        return -1;
    }
    let limit = rate * if held { HOLD } else { TIMED };
    let incoming = i64::from(count) / width;
    let late = if released != 0 {
        cut(
            end.saturating_sub(release).clamp(0, HOLD * SEC),
            rate,
            incoming,
        )
    } else {
        0
    };
    let accepted = (incoming - late).min((limit - frames).max(0));
    let skip = (edge - frames).clamp(0, accepted);
    let useful = (accepted - skip) * width;
    let next = frames + accepted;
    let mut flags = match event {
        RELEASE if rate == 0 || frames < 3 * edge => TOO_SHORT,
        RELEASE => FINISH,
        TO_TAP if rate != 0 && frames > rate * TIMED => LATE_TAP,
        TO_TAP if rate != 0 && frames == rate * TIMED => SHOW | FINISH,
        TO_TAP => SHOW,
        _ if next >= limit => {
            if held {
                TIMEOUT
            } else {
                FINISH
            }
        }
        _ if next - previous >= rate / 10 => SHOW,
        _ => 0,
    };
    if accepted > 0 && frames == 0 {
        flags |= ADMIT;
    }
    out[0] = next;
    if flags & SHOW != 0 {
        out[1] = next;
    }
    out[3] = capacity;
    out[4] = skip * width;
    out[5] = useful;
    if capacity > 0 && (held || event == TO_TAP) {
        let buffered = (frames - edge).clamp(0, edge) * width;
        let drain = if event == TO_TAP {
            buffered
        } else {
            (buffered + useful - capacity).clamp(0, buffered)
        };
        // Drain the oldest spans first, then analyze any unbuffered prefix
        // directly. Copy only the final half-second to the retained ring.
        out[6] = head;
        out[7] = drain.min(capacity - head);
        out[8] = drain - out[7];
        out[5] = (useful - capacity).max(0);
        let copy = useful - out[5];
        let dst = if useful >= capacity {
            0
        } else {
            (head + buffered) % capacity
        };
        out[9] = out[4] + out[5];
        out[10] = dst;
        out[11] = copy.min(capacity - dst);
        out[12] = copy - out[11];
        out[2] = if useful >= capacity || event == TO_TAP {
            0
        } else {
            (head + drain) % capacity
        };
    }
    if flags & (SHOW | FINISH) != 0 {
        let elapsed = next * 1000 / rate.max(1);
        out[13] = elapsed;
        let duration = if held { 1500. } else { (TIMED * 1000) as f32 };
        out[14] = ((elapsed as f32 / duration).min(0.99)).to_bits() as i64;
    }
    (jni.set_long_region)(env, state, 0, 15, out.as_ptr());
    flags
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootPacket"]
pub extern "system" fn boot_packet(
    _: Env,
    _: Object,
    command: i64,
    expected: i64,
    continuity: i64,
    current: i64,
    end: i64,
    after: i64,
    bytes: i32,
) -> u8 {
    (command == expected && continuity == current && end >= after && bytes > 0) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootCurrent"]
pub extern "system" fn boot_current(
    _: Env,
    _: Object,
    destroying: u8,
    persistence_block: u8,
    foreground_block: u8,
    listening: u8,
    valid: u8,
    enabled: u8,
    owned: u8,
    same_record: u8,
    mic: u8,
    command: i64,
    current: i64,
    continuity: i64,
    generation: i64,
) -> u8 {
    (destroying == 0
        && persistence_block == 0
        && foreground_block == 0
        && listening != 0
        && valid != 0
        && enabled != 0
        && owned != 0
        && same_record != 0
        && mic != 0
        && command == current
        && continuity == generation) as u8
}

// Writer-only state: input epoch, flags, last attempt, opening proof, openings
// left (-1 unlimited). A proof needs two unsilenced observations bracketing a
// read on the same input, never just an unsilenced observation after the read.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootQuery"]
pub unsafe extern "system" fn boot_query(
    env: Env,
    _: Object,
    state: Object,
    event: i32,
    epoch: i64,
    start: i64,
    now: i64,
) -> u8 {
    const IN_FLIGHT: i64 = 1;
    const TRIED: i64 = 2;
    const OPEN: i64 = 4;
    const RECHECK: i64 = 8;
    let jni = &**env;
    if state.is_null() || (jni.get_array_length)(env, state) != 5 {
        return 0;
    }
    let mut words = [0i64; 5];
    (jni.get_long_region)(env, state, 0, 5, words.as_mut_ptr());
    if (jni.exception_check)(env) != 0 {
        return 0;
    }
    let [input, flags, last, proof, left] = &mut words;
    let result = match event {
        0 => {
            // admit query
            if *flags & IN_FLIGHT != 0 {
                return 0;
            }
            if *input != epoch {
                *input = epoch;
                *flags &= !OPEN;
            }
            let opening = *flags & OPEN == 0;
            if (opening && *left == 0 && *flags & RECHECK == 0)
                || (!opening && start.wrapping_sub(*proof) < 0)
                || (*flags & TRIED != 0 && now.wrapping_sub(*last) < 250 * MS)
            {
                false
            } else {
                if opening {
                    if *left > 0 {
                        *left -= 1;
                    }
                    *flags &= !RECHECK;
                }
                *last = now;
                *flags |= IN_FLIGHT | TRIED;
                true
            }
        }
        1 if *flags & IN_FLIGHT != 0 => {
            // unsilenced
            *flags &= !IN_FLIGHT;
            let confirmed = *flags & OPEN != 0;
            *flags |= OPEN;
            if !confirmed {
                *proof = now;
            }
            confirmed
        }
        2 => {
            // unknown, silenced or rejected
            *flags &= !(IN_FLIGHT | OPEN);
            false
        }
        3 if *left >= 0 => {
            *flags |= RECHECK;
            false
        }
        _ => return 0,
    };
    (jni.set_long_region)(env, state, 0, 5, words.as_ptr());
    result as u8
}

// Every effect is synchronous on the existing serial worker. A stop may
// revoke an owner inside any platform call; never cache admission bits.
#[repr(i32)]
enum Boot {
    Dismissed, Enabled, FailedStop, IntentCleared, CancelResume, CancelNotices,
    Queue, Known, AwaitingProof, Discover, ResetQueue, Report, Offer, Replace,
    Available, Offered, Post, RefreshProof, Started, AutoDismissed, Start,
    OwnsResume, SameTerminal, FailedCleared, AutoAvailable, HasAuto, Retire,
    HasManual, CancelManual, Reserve, PostAuto, Delivered, SaveError, Suppress,
    HasFailure, Unexpected, CancelOwner, ClaimFailure, PublishClaim,
}

#[derive(Clone, Copy)]
enum Failure {
    Caught,  // platform Exception retained by the one worker invocation
    Pending, // JVM still has a pending Throwable: no further calls
}

fn boot_worker(mode: i32, act: impl Fn(Boot) -> Result<bool, Failure>) -> Result<(), Failure> {
    use Boot::*;
    let discover = || {
        if !act(Known)? && !act(Dismissed)? && !act(AwaitingProof)? {
            // Check eligibility once, before both attempts. A repeated
            // failure reopens discovery before reporting the second error.
            for attempt in 0..2 {
                match act(Discover) {
                    Ok(_) => break,
                    Err(Failure::Caught) if attempt == 0 => continue,
                    Err(Failure::Caught) => { act(ResetQueue)?; act(Report)?; }
                    Err(Failure::Pending) => return Err(Failure::Pending),
                }
            }
        }
        Ok(())
    };
    let offer = |replace| {
        if act(if replace { Replace } else { Offer })? && !act(Dismissed)? && act(Available)? {
            act(Offered)?;
            if !act(Dismissed)? { act(Post)?; }
            act(RefreshProof)?;
        }
        Ok(())
    };
    // Re-read the atomics after every boundary at which a stale resume could
    // publish. Never use delivery permission to decide whether to start it.
    let eligible = || -> Result<bool, Failure> {
        Ok(!act(Dismissed)? && !act(AutoDismissed)? && act(OwnsResume)? && act(SameTerminal)?)
    };
    let fallback = || {
        if !act(FailedCleared)? && eligible()? { offer(true)?; }
        Ok(())
    };
    let publish = || {
        if act(AutoAvailable)? {
            if act(HasAuto)? { act(Retire)?; }
            if act(HasManual)? { act(CancelManual)?; }
            if !eligible()? { return Ok(()); }
            // notify() can throw after changing either slot. Reserve first.
            act(Reserve)?;
            if act(PostAuto)? { act(Delivered)?; return Ok(()); }
        }
        if act(HasAuto)? { act(Retire)?; }
        fallback()
    };
    match mode {
        1 => return discover(),
        4 => {
            // No notice has been supplied: eligible requires an unclaimed terminal.
            if !eligible()? { return Ok(()); }
            if !act(HasFailure)? { return act(CancelOwner).map(|_| ()); }
            let enabled = if act(Unexpected)? { true } else {
                match act(Enabled) {
                    Ok(value) => value,
                    Err(Failure::Caught) => {
                        act(Report)?;
                        return act(CancelOwner).map(|_| ());
                    }
                    Err(Failure::Pending) => return Err(Failure::Pending),
                }
            };
            // Reading durable intent may have stopped or replaced us, or granted
            // a recorder failure the exclusive right to publish its own terminal.
            if !eligible()? { return Ok(()); }
            if !enabled { act(CancelOwner)?; }
            else if act(ClaimFailure)? { act(PublishClaim)?; }
            return Ok(());
        }
        2 | 3 => {
            // An accepted terminal stop must not restore the manual reminder.
            if mode == 3 && act(FailedCleared)? && eligible()? {
                match act(CancelManual) {
                    Ok(_) => { act(RefreshProof)?; }
                    Err(Failure::Caught) => { act(Report)?; }
                    Err(Failure::Pending) => return Err(Failure::Pending),
                }
            }
            if !eligible()? { return Ok(()); }
            discover()?;
            if !act(Known)? || !eligible()? { return Ok(()); }
            return match publish() {
                Err(Failure::Caught) => {
                    act(SaveError)?;
                    match act(Retire).and_then(|_| fallback()) {
                        Err(Failure::Caught) => { act(Suppress)?; }
                        other => other?,
                    }
                    act(Report)?;
                    Ok(())
                }
                other => other,
            };
        }
        0 => {}
        _ => return Err(Failure::Caught),
    }
    if act(Dismissed)? || !act(Enabled)? {
        if !act(Dismissed)? && (act(FailedStop)? || act(IntentCleared)?) { return Ok(()); }
        act(CancelResume)?;
        act(CancelNotices)?;
    } else {
        // A service may have requested discovery without submitting its task yet.
        act(Queue)?;
        discover()?;
        match offer(false) {
            Err(Failure::Caught) => { act(Report)?; }
            other => other?,
        }
        // Notification permission does not authorize or veto the visible route.
        if !act(Started)? && !act(Dismissed)? && !act(AutoDismissed)? { act(Start)?; }
    }
    Ok(())
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootWorker"]
pub unsafe extern "system" fn boot_run(env: Env, _: Object, mode: i32, target: Object) -> u8 {
    let j = &**env;
    if target.is_null() { return 0; }
    let class = (j.get_object_class)(env, target);
    if class.is_null() { return 0; }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    if apply.is_null() { return 0; }
    boot_worker(mode, |op| {
        let v = crate::jni::Value { int: op as i32 };
        let reply = (j.call_int_a)(env, target, apply, &v);
        if (j.exception_check)(env) != 0 { return Err(Failure::Pending); }
        match reply { 0 => Ok(false), 1 => Ok(true), _ => Err(Failure::Caught) }
    }).is_ok() as u8
}

// BootResumeNoticeController.Change -> Notice. The registry can be stale:
// local retirement (including before discovery) takes priority over its auto slot.
// Offering and publishing are separate commits; notify() may fail after a partial
// write, in which case the provisional automatic slot must still be cancelled.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootNotice"]
pub extern "system" fn boot_notice(
    _: Env, _: Object, previous: i32, event: i32, value: u8, automatic: u8,
) -> i32 {
    const KNOWN: i32 = 1;
    const MANUAL: i32 = 2;
    const AUTO: i32 = 4;
    const FAILED_STOP: i32 = 8;
    const STARTED: i32 = 16;
    const OFFER: i32 = 32;
    const REPLACE: i32 = 64;
    const PROOF: i32 = 128;
    const OFFERED: i32 = 256;
    const LOCAL: i32 = 512;

    let mut state = previous & !(OFFER | REPLACE | PROOF);
    match event {
        0 => {
            state |= KNOWN;
            if value != 0 { state |= MANUAL | OFFERED; }
            if state & LOCAL == 0 && automatic != 0 { state |= AUTO; }
        }
        1 => state |= STARTED,
        2 => state |= OFFERED,
        3 if value != 0 => state |= MANUAL,
        3 => state &= !MANUAL,
        4 => state |= AUTO | LOCAL,
        5 if value != 0 => state |= FAILED_STOP,
        5 => state &= !FAILED_STOP,
        6 => state = (state | LOCAL) & !(AUTO | FAILED_STOP),
        _ => return previous,
    }
    if state & (MANUAL | AUTO) != 0 {
        state |= PROOF;
    } else if state & KNOWN != 0 {
        state |= REPLACE;
        if state & OFFERED == 0 { state |= OFFER; }
    }
    state
}

// Two bits per state, [active, waiting]. Window edges select a watch action;
// a blocked first attempt waits without arming a timer. Later retries never
// restart the deadline. Only visible attempts may advance the backoff.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootRetryPlan"]
pub extern "system" fn boot_retry_plan(_: Env, _: Object) -> i32 {
    const fn pair(active: i32, waiting: i32) -> i32 { active | (waiting << 2) }
    const WAIT: i32 = 1;
    const START: i32 = 2;
    const LAUNCH: i32 = 1;
    const ADVANCE: i32 = 2;
    (0x425 << 20)
        | pair(0, START)                      // ready edge
        | (pair(WAIT, WAIT) << 4)             // screen off or blocked
        | (pair(0, 0) << 8)                   // retain active clock
        | (pair(START, WAIT) << 12)           // first clock and trying notice
        | (pair(LAUNCH | ADVANCE, 0) << 16)   // after admission and again after timer arm
}

// A single elapsed-time window starts on the first ready screen. Waiting for
// unlock never advances backoff or extends an existing deadline.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootDeadline"]
pub extern "system" fn boot_deadline(_: Env, _: Object, now: i64) -> i64 {
    now.saturating_add(60_000)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootDelay"]
pub extern "system" fn boot_delay(_: Env, _: Object, deadline: i64, now: i64, launches: i32) -> i64 {
    let delay = (1000_i64 << launches.clamp(0, 4)).min(15_000);
    deadline.saturating_sub(now).clamp(0, delay)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootAllowance"]
pub extern "system" fn boot_allowance(_: Env, _: Object, left: i64, pending: u8) -> i64 {
    left.min(if pending != 0 { 2_000 } else { 15_000 })
}

// A pre-creation callback is never deliverable, even though the Handler still
// owes the whole delay. Elapsed realtime, not message delivery, owns expiry.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootRemaining"]
pub extern "system" fn boot_remaining(_: Env, _: Object, created: i64, timeout: i64, now: i64) -> i64 {
    let age = now.wrapping_sub(created);
    if age < 0 { -1 } else { timeout.saturating_sub(age).max(0) }
}

// BootResumeActivityAdmission.Event. Bit zero reports success. A pending
// bind must recheck opt-in; post-bind PCM belongs to that accepted binding.
// Stale bind/confirm callbacks cannot abandon a different, later phase.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bootAdmission"]
pub extern "system" fn boot_admission(
    env: Env, this: Object, mut state: i32, event: i32, created: i64, timeout: i64,
    now: i64, visible: u8, allowed: u8,
) -> i32 {
    const ADMITTED: i32 = 1;
    const BOUND: i32 = 2;
    const CONFIRMED: i32 = 4;
    const OBSERVED: i32 = 8;
    const ABANDONED: i32 = 16;
    if (event == 4 && state & (ADMITTED | BOUND) != ADMITTED)
        || (event == 5 && state & (BOUND | CONFIRMED) != BOUND) {
        return state << 1;
    }
    if event == 6 || allowed == 0 || boot_remaining(env, this, created, timeout, now) <= 0
        || (event == 2 && state & OBSERVED != 0) {
        state |= ABANDONED;
    }
    let accepted = if state & ABANDONED != 0 {
        event == 2
    } else {
        match event {
            0 => true,
            1 | 3 if visible != 0 => {
                state |= OBSERVED;
                let fresh = state & ADMITTED == 0;
                if event == 3 { state |= ADMITTED; }
                event == 1 || fresh
            }
            4 if visible != 0 => { state |= BOUND; true }
            5 => { state |= CONFIRMED; true }
            _ => false,
        }
    };
    (state << 1) | i32::from(accepted)
}

//! Writer-owned sample windows. No native PCM copies, allocation, or references
//! held across calls: Android applies the returned contiguous spans to its arrays.
use crate::jni::{Env, Object};

const MS: i64 = 1_000_000;
const SEC: i64 = 1000 * MS;
const TIMED: i64 = 4;
const HOLD: i64 = 60;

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

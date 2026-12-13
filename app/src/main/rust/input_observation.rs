//! Android microphone callback and snapshot ordering. Each subscription owns
//! a single writer-locked state word. Timestamps and queued object identities
//! stay with Android; the native reducer returns effects, never calls listeners.
use crate::jni::{Env, Object};

const VISIBLE: i32 = 3;
const RESTORED: i32 = 1;
const MUTED: i32 = 2;
const ACTIVE: i32 = 4;
const CLOSED: i32 = 8;
const SEALED: i32 = 16;
const FAILED: i32 = 32;
const REPORTED: i32 = 64;
const EPISODE: i32 = 128;
const POSITIVE: i32 = 256;
const FRESH: i32 = 512;
const PROVISIONAL: i32 = 10;

const ACCEPT: i32 = 1;
const NOTIFY: i32 = 2;
const OPEN: i32 = 4;
const END: i32 = 8;
const UNKNOWN_END: i32 = 16;
const OVERFLOW: i32 = 32;
const PUBLISH: i32 = 64;
const HINT: i32 = 128;

fn transition(state: i32, effects: i32) -> i64 {
    (i64::from(effects) << 32) | i64::from(state as u32)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_inputWitness"]
pub extern "system" fn witness(
    _: Env,
    _: Object,
    mut state: i32,
    event: i32,
    value: i32,
    pending: i32,
    open: u8,
) -> i64 {
    let active = state & ACTIVE != 0;
    let visible = state & VISIBLE;
    let accepts = state & (CLOSED | SEALED | FAILED) == 0;
    let mut effects = 0;
    match event {
        0 if accepts && (0..=MUTED).contains(&value) => {
            effects = ACCEPT;
            if active {
                state = (state & !VISIBLE) | value;
                if visible != value {
                    effects |= NOTIFY;
                }
                if value == RESTORED {
                    effects |= HINT;
                }
            } else {
                state = (state & !(VISIBLE << PROVISIONAL)) | (value << PROVISIONAL);
            }
            // Unknown ends a duration without proving a restoration. It neither
            // rearms an episode nor supersedes the worker's initial snapshot.
            if value != 0 {
                state &= !FRESH;
            }
            if value == MUTED && state & EPISODE == 0 {
                state |= POSITIVE | EPISODE;
                if pending >= 64 {
                    effects |= OVERFLOW;
                    state = (state & !VISIBLE) | FAILED;
                } else {
                    effects |= OPEN;
                }
            } else if value != MUTED {
                if value == RESTORED {
                    state &= !EPISODE;
                }
                if open != 0 {
                    effects |= if value == RESTORED { END } else { UNKNOWN_END };
                }
            }
            if active && effects & (OPEN | OVERFLOW | END | UNKNOWN_END) != 0 {
                effects |= PUBLISH;
            }
        }
        1 if state & (ACTIVE | CLOSED) == 0 => {
            // activate after native start
            if state & FAILED == 0 {
                state |= (state >> PROVISIONAL) & VISIBLE;
            }
            state = (state & !(VISIBLE << PROVISIONAL)) | ACTIVE;
            effects = ACCEPT;
            if visible != state & VISIBLE {
                effects |= NOTIFY;
            }
        }
        2 if state & (CLOSED | SEALED) == 0 => {
            state |= FRESH;
            effects = ACCEPT;
        }
        3 if accepts && value == MUTED => {
            // A raced snapshot may add a missing historical fact but may not
            // replace callback state or reopen an episode on its own.
            if state & FRESH != 0 && state & EPISODE == 0 {
                state |= POSITIVE | EPISODE;
                effects = ACCEPT;
            } else if state & FRESH == 0 && state & POSITIVE == 0 {
                state |= POSITIVE;
                effects = ACCEPT;
            }
        }
        4 => state = (state & !VISIBLE) | SEALED,
        5 => {
            state = (state & !VISIBLE) | FAILED;
            if visible != 0 {
                effects = NOTIFY;
            }
        }
        6 if active && state & (FAILED | REPORTED) == FAILED => {
            state |= REPORTED;
            effects = ACCEPT;
        }
        7 => state = CLOSED,
        _ => {}
    }
    transition(state, effects)
}

// A full queue reports once, then remains quiet until an exact owner releases
// its slot. Negative balance denotes that this saturation was already reported.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_observationSlot"]
pub extern "system" fn slot(_: Env, _: Object, balance: i32, limit: i32, release: u8) -> i64 {
    let used = balance.saturating_abs();
    if release != 0 {
        transition((used - 1).max(0), 0)
    } else if used < limit {
        transition(used + 1, ACCEPT)
    } else {
        transition(-used, if balance > 0 { NOTIFY } else { 0 })
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_observationRetry"]
pub extern "system" fn retry(_: Env, _: Object, failed: i32) -> i64 {
    match failed {
        1 => 100,
        2 => 500,
        _ => 0,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_observationEnd"]
pub extern "system" fn history_end(_: Env, _: Object, wall: i64, start: i64, end: i64) -> i64 {
    if start < 0 || end < start {
        -1
    } else {
        wall.saturating_add(end - start)
    }
}

// A lagging read position must round backward, not toward zero. Keep each
// intermediate checked: an unproven timestamp is not a calibration boundary.
fn read_start(first: i64, frame: i64, nanos: i64, rate: i64) -> Option<i64> {
    if first < 0 || frame < 0 || nanos == 0 || rate <= 0 {
        return None;
    }
    let delta = first - frame;
    let seconds = delta.div_euclid(rate);
    let remainder = delta.rem_euclid(rate);
    let offset = seconds
        .checked_mul(1_000_000_000)?
        .checked_add(remainder * 1_000_000_000 / rate)?;
    nanos.checked_add(offset)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_readStartNanos"]
pub unsafe extern "system" fn clock(
    env: Env,
    _: Object,
    first: i64,
    frame: i64,
    nanos: i64,
    rate: i32,
    end: i64,
    result: Object,
) -> u8 {
    let Some(value) = read_start(first, frame, nanos, rate.into()) else {
        return 0;
    };
    let jni = &**env;
    if value > end || result.is_null() || (jni.get_array_length)(env, result) != 1 {
        return 0;
    }
    (jni.set_long_region)(env, result, 0, 1, &value);
    1
}

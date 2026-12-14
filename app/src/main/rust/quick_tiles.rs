//! v1 Quick Save definitions and installation observations. Offsets are into
//! the original UTF-16 string, so no ID is ever hashed, truncated or re-encoded.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};
use core::ptr::null_mut;

const SLOTS: usize = 8;
const WIDTH: usize = 5;
const UNITS: [&[u8]; 3] = [b"SECONDS", b"MINUTES", b"HOURS"];
const STATES: [&[u8]; 3] = [b"ADDED", b"NOT_ADDED", b"UNKNOWN"];

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileSeconds"]
pub extern "system" fn seconds(_: Env, _: Object, amount: i32, unit: i32) -> i32 {
    duration(amount, unit).unwrap_or(0)
}

fn duration(amount: i32, unit: i32) -> Option<i32> {
    if !(1..=999).contains(&amount) {
        return None;
    }
    let seconds = amount * [1, 60, 3600].get(unit as usize)?;
    valid_seconds(seconds).then_some(seconds)
}

fn valid_seconds(seconds: i32) -> bool {
    (1..=86_400).contains(&seconds)
}

// Admission has no final duration yet. A negative (unknown) duration must
// never claim a shortfall; allow a millisecond of timestamp quantization.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickSaveStatus"]
pub extern "system" fn save_status(_: Env, _: Object, seconds: i32, millis: i64) -> i32 {
    if !valid_seconds(seconds) {
        0
    } else if millis >= 0 && millis < i64::from(seconds) * 1_000 - 1 {
        2
    } else {
        1
    }
}

// Unlock, asynchronous add results, and service observation all require a
// live owner, unchanged generation and the exact still-current definition.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileCurrent"]
pub extern "system" fn current(
    _: Env,
    _: Object,
    expected: i64,
    actual: i64,
    live: u8,
    matches: u8,
    failed: u8,
) -> u8 {
    (live != 0 && expected == actual && matches != 0 && failed == 0) as u8
}

fn id(chars: &[u16]) -> bool {
    chars.len() == 32 && chars.iter().all(|&c| matches!(c, 48..=57 | 97..=102))
}

fn parse(raw: &[u16], history: bool, rows: &mut [[i32; WIDTH]; SLOTS]) -> Option<usize> {
    let mut lines = raw.split(|&c| c == 10);
    if !equal_ascii(lines.next()?, b"1") {
        return None;
    }
    let mut count = 0;
    let mut occupied = 0u8;
    for line in lines {
        let mut fields = line.split(|&c| c == 124);
        let slot = usize::try_from(number(fields.next()?)?).ok()?;
        if slot >= SLOTS || occupied & (1 << slot) != 0 {
            return None;
        }
        occupied |= 1 << slot;
        let revision = fields.next()?;
        let mut row = [slot as i32, 0, 0, 0, 0];
        if history && equal_ascii(revision, b"USED") {
            // A tombstone is a used slot, never a current installation.
        } else {
            if !id(revision) {
                return None;
            }
            let start = (revision.as_ptr() as usize - raw.as_ptr() as usize) / 2;
            row[1] = start as i32;
            let third = fields.next()?;
            if history {
                if !id(third) {
                    return None;
                }
                let state = fields.next()?;
                row[2] = STATES.iter().position(|s| equal_ascii(state, s))? as i32;
            } else {
                let buffer = number(third)?;
                if !(0..=1).contains(&buffer) {
                    return None;
                }
                row[2] = buffer as i32;
                row[3] = i32::try_from(number(fields.next()?)?).ok()?;
                let unit = fields.next()?;
                row[4] = UNITS.iter().position(|u| equal_ascii(unit, u))? as i32;
                duration(row[3], row[4])?;
            }
            for prior in &rows[..count] {
                let offset = prior[1] as usize;
                if offset != 0
                    && (revision == &raw[offset..offset + 32]
                        || history && third == &raw[offset + 33..offset + 65])
                {
                    return None;
                }
            }
        }
        if fields.next().is_some() {
            return None;
        }
        rows[count] = row;
        count += 1;
    }
    if !history {
        rows[..count].sort_unstable_by_key(|r| r[0]);
    }
    Some(count)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_quickTileRows"]
pub unsafe extern "system" fn rows(env: Env, _: Object, raw: Object, history: u8) -> Object {
    let j = &**env;
    if raw.is_null() || (j.get_string_length)(env, raw) > 1024 {
        return null_mut();
    }
    let mut out = [[0; WIDTH]; SLOTS];
    let Some(n) = utf16(env, raw, |s| parse(s, history != 0, &mut out)).flatten() else {
        return null_mut();
    };
    let len = (n * WIDTH) as i32;
    let result = (j.new_int_array)(env, len);
    if len != 0 && !result.is_null() {
        (j.set_int_region)(env, result, 0, len, out.as_ptr().cast());
    }
    result
}

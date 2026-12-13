//! Bounded fields for persisted text journals. Only valid records allocate
//! a JVM offsets array. The original string stays owned by the caller.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};

pub(crate) fn envelope<const N: usize>(
    text: &[u16],
    count: usize,
    allow_tail: bool,
    mut check: impl FnMut(usize, &[u16], &mut [i32; N]) -> Option<()>,
) -> Option<[i32; N]> {
    let mut out = [0; N];
    let mut fields = text.split(|&c| c == 124);
    let mut start = 0;
    for i in 0..count {
        let field = fields.next()?;
        out[i] = (start + field.len()) as i32;
        start += field.len() + 1;
        check(i, field, &mut out)?;
    }
    (allow_tail || start == text.len() + 1).then_some(out)
}

pub(crate) unsafe fn read<const N: usize>(
    env: Env,
    raw: Object,
    scan: impl FnOnce(&[u16]) -> Option<[i32; N]>,
) -> Object {
    let Some(fields) = utf16(env, raw, scan).flatten() else {
        return core::ptr::null_mut();
    };
    let j = &**env;
    let result = (j.new_int_array)(env, N as i32);
    if !result.is_null() {
        (j.set_int_region)(env, result, 0, N as i32, fields.as_ptr());
    }
    result
}

fn lower_hex(c: u16) -> bool {
    matches!(c, 48..=57 | 97..=102)
}

fn uuid(token: &[u16]) -> bool {
    token.len() == 36
        && token.iter().enumerate().all(|(i, &c)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                c == 45
            } else {
                lower_hex(c)
            }
        })
}

// Canonical URL-safe Base64 has no padding, no alternate alphabet and
// zero unused bits in the final sextet. The platform decoder verifies UTF-8.
fn encoded(field: &[u16]) -> bool {
    let mut last = 0;
    for &c in field {
        last = match c {
            65..=90 => c - 65,
            97..=122 => c - 97 + 26,
            48..=57 => c - 48 + 52,
            45 => 62,
            95 => 63,
            _ => return false,
        };
    }
    match field.len() % 4 {
        0 => true,
        2 => last & 15 == 0,
        3 => last & 3 == 0,
        _ => false,
    }
}

fn publication(text: &[u16]) -> Option<[i32; 14]> {
    let mut claim_restore = false;
    let mut phase = 0;
    envelope(text, 12, false, |i, field, out| {
        match i {
            0 if !equal_ascii(field, b"v1") => return None,
            1 if !uuid(field) => return None,
            2 => match field {
                [49 | 50] => (),
                [51] => claim_restore = true,
                _ => return None,
            },
            3..=6 | 10 | 11 => {
                // The source fields are required. Reserved/created rows cannot
                // claim final identity early; verified rows must prove both.
                let required = i <= 6 || (i == 10 && phase >= 2) || (i == 11 && phase >= 3);
                if required == field.is_empty() || !encoded(field) {
                    return None;
                }
            }
            7 => {
                if !matches!(field, [49..=57, ..]) && !(claim_restore && field == [48]) {
                    return None;
                }
                if !field.iter().all(|&c| c < 128) {
                    return None;
                }
                let bytes = number(field)?;
                out[12] = (bytes >> 32) as i32;
                out[13] = bytes as i32;
            }
            8 if field.len() != 64 || !field.iter().copied().all(lower_hex) => return None,
            9 => match field {
                [c @ 49..=52] => phase = c - 48,
                _ => return None,
            },
            _ => (),
        }
        Some(())
    })
}

#[export_name = "Java_app_smallthingz_reverb_FileCopyWire_scan"]
unsafe extern "system" fn inspect(env: Env, _: Object, raw: Object) -> Object {
    read(env, raw, publication)
}

// Immutable plan per receipt. These bits restrict presentation and replay;
// none grant authority to mutate the filesystem without the pinned proof.
#[export_name = "Java_app_smallthingz_reverb_FileCopyWire_plan"]
extern "system" fn plan(_: Env, _: Object, phase: i32, purpose: i32) -> i32 {
    const PENDING: i32 = 1;
    const HIDE_SOURCE: i32 = 2;
    const CATALOG_TARGET: i32 = 4;
    const ACK: i32 = 8;
    const RECOVER: i32 = 16;
    const RESTORE_CLAIM: i32 = 32;
    let mut flags = if phase < 3 { PENDING | RECOVER } else { 0 };
    if phase == 3 {
        flags |= ACK;
    }
    match purpose {
        3 => flags | RECOVER | RESTORE_CLAIM,
        2 if phase >= 3 => flags | HIDE_SOURCE | CATALOG_TARGET,
        1 if phase >= 3 => flags | CATALOG_TARGET,
        _ => flags,
    }
}

// First decide which IO is permitted. A reserved candidate does not own a
// completed name yet. Once opened, preserve the distinction between a
// changed inode and an incomplete copy of the exact created inode.
#[export_name = "Java_app_smallthingz_reverb_FileCopyWire_recovery"]
extern "system" fn recovery(
    _: Env,
    _: Object,
    phase: i32,
    observed: u8,
    matches: u8,
    complete: u8,
) -> i32 {
    match (phase, observed != 0) {
        (1, false) => 1,                    // inspect unverified reservation
        (_, false) if matches == 0 => 0,    // different requested name
        (2, false) => 2,                    // created: read fresh fingerprint
        (3 | 4, false) => 3,                // verified: validate pinned fingerprint
        (1, true) => 4,                     // interruption during create
        (2, true) if matches == 0 => 5,     // replacement
        (2, true) if complete == 0 => 6,    // incomplete bytes
        (2, true) => 7,                     // force file and directory before verification
        (3 | 4, true) if matches != 0 => 8, // unchanged
        _ => 9,                             // no proof
    }
}

// Each request owns one incident until durable retirement, including stale
// snapshots of the same token. The owner monitor linearizes both callbacks.
#[export_name = "Java_app_smallthingz_reverb_FileCopyWire_incident"]
extern "system" fn incident(_: Env, _: Object, state: i32, retire: u8, report: u8) -> i32 {
    let first = state == 0 && report != 0;
    let next = if retire != 0 {
        2
    } else if first {
        1
    } else {
        state
    };
    next | if first { 4 } else { 0 }
}

// Pending cleanup v1..3 and verified staging v1..4 share the payload, not
// their authority. A hint can only hide a target or block job retirement.
// Never split a corrupt tail into an arbitrary number of JVM strings.
pub(crate) fn cleanup_row(text: &[u16], staging: bool, hint: bool) -> Option<[i32; 12]> {
    let [118, version @ 49..=52, 124, ..] = text else {
        return None;
    };
    let (columns, legacy) = match (staging, *version - 48) {
        (false, 1) => (6, true),
        (false, 2) | (true, 1) => (7, true),
        (false, 3) | (true, 2) => (7, false),
        (true, 3) => (8, false),
        (true, 4) => (9, false),
        _ => return None,
    };
    let count = match (hint, staging) {
        (false, _) => columns,
        (true, false) => 3,
        (true, true) if columns == 9 => 9,
        _ => return None,
    };
    // Field end offsets [0,9); absent slots stay zero. Storage, size high/low
    // are populated only for full records. number() operates on UTF-16 units.
    envelope(text, count, hint, |i, field, out| {
        if hint {
            return Some(());
        }
        match i {
            1 if legacy => {
                out[9] = match field {
                    f if equal_ascii(f, b"FILE") => 1,
                    f if equal_ascii(f, b"DOCUMENT") => 2,
                    f if equal_ascii(f, b"MEDIASTORE") => 3,
                    _ => return None,
                }
            }
            1 => out[9] = number(field).filter(|n| (1..=3).contains(n))? as i32,
            3 => {
                let n = number(field).filter(|&n| n >= i64::from(staging))?;
                out[10] = (n >> 32) as i32;
                out[11] = n as i32;
            }
            4 if field.len() != 64
                || !field
                    .iter()
                    .all(|c| matches!(c, 48..=57 | 65..=70 | 97..=102)) =>
            {
                return None
            }
            _ => (),
        }
        Some(())
    })
}

#[export_name = "Java_app_smallthingz_reverb_OutputCleanupReplay_scan"]
unsafe extern "system" fn inspect_cleanup(
    env: Env,
    _: Object,
    raw: Object,
    staging: u8,
    hint: u8,
) -> Object {
    read(env, raw, |text| cleanup_row(text, staging != 0, hint != 0))
}

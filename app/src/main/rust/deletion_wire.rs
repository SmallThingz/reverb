//! Pending deletion v1..v4. Parsing the envelope does NOT authorize a
//! deletion: platform UUID, storage-id, digest and live proof checks remain
//! mandatory. A torn file hint is only for preserving a claim.
use crate::jni::{Env, Object};
use crate::utf16::{equal_ascii, number, utf16};

const FILE: i32 = 1;

#[export_name = "Java_app_smallthingz_reverb_DeletionWire_version"]
extern "system" fn version(
    _: Env,
    _: Object,
    source: i32,
    has_claim_fields: u8,
    token: u8,
    identity: u8,
    moving: u8,
    has_target: u8,
) -> i32 {
    match source {
        0 if moving == 0 && has_claim_fields == 0 => 1,
        1..=3 if moving == 0 => 3, // preserve even a torn source for suppression
        1..=3
            if has_target != 0
                && (token != 0) == (source == FILE)
                && (identity != 0) == (source == FILE) =>
        {
            4
        }
        _ => 0,
    }
}

// Non-ASCII decimal parsing must follow Character.digit on the running
// Android version. Do not infer authority from a newer Unicode table.
fn decimal(field: &[u16]) -> Option<i64> {
    if field.iter().all(|&c| c < 128) {
        number(field).filter(|n| *n > 0)
    } else {
        Some(0)
    }
}

fn storage(field: &[u16]) -> Option<i32> {
    match decimal(field)? {
        code @ 1..=3 => Some(code as i32),
        0 => Some(-1),
        _ => None,
    }
}

// End offsets for up to 11 fields, source/target storage, count high/low.
// Avoid allocating a list and a String per field, including on malformed
// tails with an attacker-controlled number of separators.
fn scan(text: &[u16], torn: bool) -> Option<[i32; 15]> {
    let [118, version @ 49..=52, 124, ..] = text else {
        return None;
    };
    let columns = match version {
        49 => 5,
        52 => 11,
        _ => 8,
    };
    if torn && columns == 5 {
        return None;
    }
    let mut out = [0; 15];
    let mut fields = text.split(|&c| c == 124);
    let mut start = 0;
    for i in 0..if torn { 6 } else { columns } {
        let field = fields.next()?;
        out[i] = (start + field.len()) as i32;
        start += field.len() + 1;
        if torn && i != 5 {
            continue;
        }
        match i {
            2 => {
                let size = decimal(field)?;
                out[13] = (size >> 32) as i32;
                out[14] = size as i32;
            }
            3 if field.len() != 64
                || !field
                    .iter()
                    .all(|c| matches!(c, 48..=57 | 65..=70 | 97..=102)) =>
            {
                return None
            }
            4 if !matches!(field, [48] | [49]) => return None,
            5 => {
                out[11] = if *version == 50 {
                    if !equal_ascii(field, b"FILE") {
                        return None;
                    }
                    FILE
                } else {
                    storage(field)?
                };
                if (torn || columns != 11) && out[11] > FILE {
                    return None;
                }
            }
            8 => out[12] = storage(field)?,
            _ => (),
        }
    }
    (torn || fields.next().is_none()).then_some(out)
}

#[export_name = "Java_app_smallthingz_reverb_DeletionWire_scan"]
unsafe extern "system" fn inspect(env: Env, _: Object, raw: Object, torn: u8) -> Object {
    let Some(fields) = utf16(env, raw, |text| scan(text, torn != 0)).flatten() else {
        return core::ptr::null_mut();
    };
    let j = &**env;
    let count = fields.len() as i32;
    let result = (j.new_int_array)(env, count);
    if !result.is_null() {
        (j.set_int_region)(env, result, 0, count, fields.as_ptr());
    }
    result
}

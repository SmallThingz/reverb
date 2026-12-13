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

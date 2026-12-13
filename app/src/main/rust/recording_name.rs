//! Filename policy works on Android's original UTF-16 units. No lossy conversion,
//! per-entry allocation, platform IO, or JNI references in the portable rules.
use crate::{
    jni::{Env, Object},
    utf16::utf16_bounded,
};
use core::ptr::null_mut;

const DIRECT: i32 = 1;
const SUPPORTED: i32 = 2;
const DIRECT_RECORDING: i32 = 3;
const DISCOVERABLE: i32 = 4;
const STAGING: &[u8] = b"reverb-partial-";
const RELEASE: &[u8] = b".reverb-delete-";
const MAX_BYTES: usize = 255;
const COLLISION_BYTES: usize = 13; // " (2147483647)"

fn ascii_fold(unit: u16) -> u16 {
    if (65..=90).contains(&unit) {
        unit + 32
    } else {
        unit
    }
}

fn byte_eq(input: &[u16], reference: &[u8], fold: fn(u16) -> u16) -> bool {
    input.len() == reference.len()
        && input
            .iter()
            .zip(reference)
            .all(|(&c, &b)| fold(c) == u16::from(b))
}

fn prefix(name: &[u16], reference: &[u8], fold: fn(u16) -> u16) -> bool {
    name.get(..reference.len())
        .is_some_and(|head| byte_eq(head, reference, fold))
}

fn java_ignore_case_ascii(unit: u16) -> u16 {
    match unit {
        0x0130 | 0x0131 => u16::from(b'i'),
        0x017f => u16::from(b's'),
        0x212a => u16::from(b'k'),
        _ => ascii_fold(unit),
    }
}

fn blank(unit: u16) -> bool {
    // Kotlin Char.isWhitespace combines the JVM whitespace and space categories.
    matches!(unit, 0x0009..=0x000d | 0x001c..=0x0020 | 0x00a0 | 0x1680
        | 0x2000..=0x200a | 0x2028 | 0x2029 | 0x202f | 0x205f | 0x3000)
}

fn high(unit: u16) -> bool {
    (0xd800..=0xdbff).contains(&unit)
}
fn low(unit: u16) -> bool {
    (0xdc00..=0xdfff).contains(&unit)
}

fn direct(name: &[u16]) -> bool {
    if name == [46] || name == [46, 46] {
        return false;
    }
    let mut any = false;
    let mut second = false;
    for &unit in name {
        if second {
            if !low(unit) {
                return false;
            }
            second = false;
            continue;
        }
        if matches!(unit, 0 | 47 | 92) || low(unit) {
            return false;
        }
        second = high(unit);
        any |= !blank(unit);
    }
    any && !second
}

fn supported(name: &[u16]) -> bool {
    if prefix(name, STAGING, |c| c) {
        return false;
    }
    let Some(dot) = name.iter().rposition(|&unit| unit == 46) else {
        return false;
    };
    let extension = &name[dot + 1..];
    // Outside ASCII, the only simple lowercase mapping to an ASCII letter is
    // Kelvin sign to 'k'; none of our extensions contain k. Full lowercase
    // mappings (e.g. dotted I) cannot produce any of these ASCII suffixes.
    byte_eq(extension, b"wav", ascii_fold) || byte_eq(extension, b"flac", ascii_fold)
}

fn accepts(name: &[u16], mode: i32) -> bool {
    match mode {
        DIRECT => direct(name),
        SUPPORTED => supported(name),
        DIRECT_RECORDING => supported(name) && direct(name),
        DISCOVERABLE => {
            supported(name)
                && !prefix(name, STAGING, java_ignore_case_ascii)
                && !prefix(name, RELEASE, java_ignore_case_ascii)
                && direct(name)
        }
        _ => false,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recordingNameAccepted"]
pub unsafe extern "system" fn recording_name(env: Env, _: Object, name: Object, mode: i32) -> u8 {
    utf16_bounded(env, name, usize::MAX, |units| accepts(units, mode)).unwrap_or(false) as u8
}

fn width(name: &[u16], index: usize, malformed: usize) -> (usize, usize) {
    match name[index] {
        0..=0x7f => (1, 1),
        0x80..=0x7ff => (1, 2),
        unit if high(unit) && name.get(index + 1).is_some_and(|&next| low(next)) => (2, 4),
        unit if high(unit) || low(unit) => (1, malformed),
        _ => (1, 3),
    }
}

fn prefix_fitting(name: &[u16], budget: usize, malformed: usize) -> usize {
    let mut index = 0;
    let mut used = 0;
    while index < name.len() {
        let (units, bytes) = width(name, index, malformed);
        if used + bytes > budget {
            break;
        }
        used += bytes;
        index += units;
    }
    index
}

fn compose<'a>(
    base: &[u16],
    suffix: &[u16],
    extension: &[u16],
    reserve: bool,
    output: &'a mut [u16; MAX_BYTES],
) -> Option<&'a [u16]> {
    let ending_units = suffix.len().checked_add(extension.len())?;
    if ending_units >= MAX_BYTES {
        return None;
    }
    output[..suffix.len()].copy_from_slice(suffix);
    output[suffix.len()..ending_units].copy_from_slice(extension);
    let ending = &output[..ending_units];
    let mut size = 0;
    let mut index = 0;
    while index < ending_units {
        let (units, bytes) = width(ending, index, 1); // JVM UTF-8 encoder uses '?' on malformed UTF-16.
        index += units;
        size += bytes;
    }
    let budget = MAX_BYTES
        .checked_sub(if reserve { COLLISION_BYTES } else { 0 })?
        .checked_sub(size)?;
    if budget == 0 {
        return None;
    }
    // Preserve Character.codePointAt's old 3-byte budget for an unpaired base surrogate.
    let cut = prefix_fitting(base, budget, 3);
    output.copy_within(..ending_units, cut);
    output[..cut].copy_from_slice(&base[..cut]);
    Some(&output[..cut + ending_units])
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_generatedRecordingName"]
pub unsafe extern "system" fn generated_name(
    env: Env,
    _: Object,
    base: Object,
    suffix: Object,
    extension: Object,
    reserve: u8,
) -> Object {
    utf16_bounded(env, suffix, MAX_BYTES - 1, |suffix| {
        utf16_bounded(env, extension, MAX_BYTES - 1 - suffix.len(), |extension| {
            utf16_bounded(env, base, usize::MAX, |base| {
                let mut output = [0; MAX_BYTES];
                compose(base, suffix, extension, reserve != 0, &mut output)
                    .map_or(null_mut(), |name| {
                        ((**env).new_string)(env, name.as_ptr(), name.len() as i32)
                    })
            })
            .unwrap_or(null_mut())
        })
        .unwrap_or(null_mut())
    })
    .unwrap_or(null_mut())
}

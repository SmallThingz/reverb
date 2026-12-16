//! Version-2 revision proof and payload codec. Android retains record, file,
//! and publication ownership. The Base64 wire represents 512 quantized peaks.
use crate::jni::{Env, Object};
use core::ptr;

const DETAIL: usize = 512;
const COARSE: usize = 96;
const LENGTH: usize = (DETAIL * 8).div_ceil(6);
const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const DECODE: [u8; 128] = {
    let mut map = [255; 128];
    let mut i = 0;
    while i < ALPHABET.len() {
        map[ALPHABET[i] as usize] = i as u8;
        i += 1;
    }
    map
};

fn encode(input: &[f32; DETAIL], out: &mut [u16; LENGTH]) {
    // Keep the saturating quantization loop contiguous and vectorizable.
    // NaN becomes zero like Kotlin toInt(). No intermediate heap arrays.
    let mut bytes = [0u8; DETAIL];
    for (dst, &value) in bytes.iter_mut().zip(input) {
        *dst = (value * 255.0 + 0.5) as u8;
    }
    let letter = |i: u8| u16::from(ALPHABET[(i & 63) as usize]);
    for (source, dest) in bytes.chunks_exact(3).zip(out.chunks_exact_mut(4)) {
        let (a, b, c) = (source[0], source[1], source[2]);
        dest[0] = letter(a >> 2);
        dest[1] = letter((a << 4) | (b >> 4));
        dest[2] = letter((b << 2) | (c >> 6));
        dest[3] = letter(c);
    }
    let (a, b) = (bytes[DETAIL - 2], bytes[DETAIL - 1]);
    out[LENGTH - 3..].copy_from_slice(&[
        letter(a >> 2),
        letter((a << 4) | (b >> 4)),
        letter(b << 2),
    ]);
}

/// Ignore unused tail bits, as java.util.Base64's basic decoder does.
fn decode(input: &[u16; LENGTH], peaks: Option<&mut [f32; DETAIL]>) -> bool {
    let digit = |unit: u16| DECODE.get(unit as usize).copied().unwrap_or(255);
    let Some(out) = peaks else {
        return input.iter().all(|&x| digit(x) < 64);
    };
    let sample = |byte: u8| f32::from(byte) / 255.0;
    for (source, dest) in input.chunks_exact(4).zip(out.chunks_exact_mut(3)) {
        let (a, b, c, d) = (
            digit(source[0]),
            digit(source[1]),
            digit(source[2]),
            digit(source[3]),
        );
        if (a | b | c | d) >= 64 {
            return false;
        }
        dest[0] = sample(a << 2 | b >> 4);
        dest[1] = sample(b << 4 | c >> 2);
        dest[2] = sample(c << 6 | d);
    }
    let a = digit(input[LENGTH - 3]);
    let b = digit(input[LENGTH - 2]);
    let c = digit(input[LENGTH - 1]);
    out[DETAIL - 2] = sample(a << 2 | b >> 4);
    out[DETAIL - 1] = sample(b << 4 | c >> 2);
    (a | b | c) < 64
}

fn coarse(count: usize, mut read: impl FnMut(usize) -> Option<f32>) -> Option<[f32; COARSE]> {
    let mut out = [0.0; COARSE];
    // u64 products also cover a maximum-length Java array on 32-bit Android.
    let edge = |bucket: usize| (count as u64 * bucket as u64 / COARSE as u64) as usize;
    for (i, peak) in out.iter_mut().enumerate() {
        let start = edge(i);
        let end = edge(i + 1).max(start + 1).min(count);
        for index in start..end {
            let value = read(index)?;
            if value > *peak || value.is_nan() {
                *peak = value;
            }
        }
    }
    Some(out)
}

unsafe fn read_wire(env: Env, data: Object, peaks: Option<&mut [f32; DETAIL]>) -> bool {
    let j = &**env;
    if data.is_null() || (j.get_string_length)(env, data) != LENGTH as i32 {
        return false;
    }
    let mut wire = [0u16; LENGTH];
    (j.get_string_region)(env, data, 0, LENGTH as i32, wire.as_mut_ptr());
    (j.exception_check)(env) == 0 && decode(&wire, peaks)
}

// Version two is a durable concatenation, not a split grammar: opaque
// identity may contain delimiters, NULs or unpaired UTF-16 surrogates.
struct Decimal([u16; 20], usize);
impl Decimal {
    fn of(value: i64) -> Self {
        let mut digits = [0; 20];
        let mut cursor = digits.len();
        let mut n = value.unsigned_abs();
        loop {
            cursor -= 1;
            digits[cursor] = u16::from(b'0' + (n % 10) as u8);
            n /= 10;
            if n == 0 { break; }
        }
        if value < 0 {
            cursor -= 1;
            digits[cursor] = u16::from(b'-');
        }
        Self(digits, cursor)
    }
    fn units(&self) -> &[u16] { &self.0[self.1..] }
}

const SEP: u16 = b'|' as u16;
struct Revision<'a> {
    storage: Decimal,
    identity: &'a [u16],
    size: Decimal,
    duration: Decimal,
}
impl<'a> Revision<'a> {
    fn new(storage: i32, identity: &'a [u16], size: i64, duration: i64) -> Option<Self> {
        if identity.iter().copied().all(crate::utf16::blank) { return None; }
        Some(Self { storage: Decimal::of(i64::from(storage)), identity,
            size: Decimal::of(size), duration: Decimal::of(duration) })
    }

    fn sections(&self) -> [&[u16]; 7] {
        [&[b'2' as u16, SEP], self.storage.units(), &[SEP], self.identity, &[SEP], self.size.units(), &[SEP]]
    }

    fn matches(&self, mut actual: &[u16]) -> bool {
        for expected in self.sections().into_iter().chain(core::iter::once(self.duration.units())) {
            let Some(rest) = actual.strip_prefix(expected) else { return false; };
            actual = rest;
        }
        actual.is_empty()
    }

    unsafe fn java_string(&self, env: Env) -> Object {
        let sections = self.sections();
        let length: usize = sections.iter().map(|x| x.len()).sum::<usize>() + self.duration.units().len();
        let j = &**env;
        // Preserve every raw legacy unit. Only atypically long identities
        // need heap scratch, and neither it nor any JNI borrow is retained.
        let copy = |out: *mut u16| {
            let mut at = 0;
            for span in sections.into_iter().chain(core::iter::once(self.duration.units())) {
                ptr::copy_nonoverlapping(span.as_ptr(), out.add(at), span.len());
                at += span.len();
            }
        };
        let mut stack = [0u16; 256];
        if length <= stack.len() {
            copy(stack.as_mut_ptr());
            return (j.new_string)(env, stack.as_ptr(), length as i32);
        }
        extern "C" { fn malloc(bytes: usize) -> Object; fn free(pointer: Object); }
        let scratch = if length <= (isize::MAX as usize / 2).min(i32::MAX as usize) {
            malloc(length * 2)
        } else { ptr::null_mut() };
        if scratch.is_null() {
            let ty = (j.find_class)(env, c"java/lang/OutOfMemoryError".as_ptr());
            if !ty.is_null() {
                (j.throw_new)(env, ty, c"Recording waveform revision".as_ptr());
                (j.delete_local_ref)(env, ty);
            }
            return ptr::null_mut();
        }
        copy(scratch.cast());
        let result = (j.new_string)(env, scratch.cast(), length as i32);
        free(scratch);
        result
    }
}

unsafe fn revision_string(env: Env, storage: i32, identity: Object, size: i64, duration: i64) -> Object {
    crate::utf16::utf16(env, identity, |identity| {
        Revision::new(storage, identity, size, duration).map(|value| value.java_string(env))
    }).flatten().unwrap_or(ptr::null_mut())
}

unsafe fn revision_matches(env: Env, storage: i32, identity: Object, size: i64, duration: i64, revision: Object) -> bool {
    crate::utf16::utf16(env, identity, |identity| {
        Revision::new(storage, identity, size, duration).is_some_and(|expected| {
            crate::utf16::utf16(env, revision, |actual| expected.matches(actual)).unwrap_or(false)
        })
    }).unwrap_or(false)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformRevision(
    env: Env, _: Object, storage: i32, identity: Object, size: i64, duration: i64,
) -> Object {
    revision_string(env, storage, identity, size, duration)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformProof(
    env: Env, _: Object, storage: i32, identity: Object, size: i64, duration: i64, revision: Object, data: Object,
) -> u8 {
    u8::from(revision_matches(env, storage, identity, size, duration, revision)
        && (data.is_null() || read_wire(env, data, None)))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformRebind(
    env: Env, _: Object, storage: i32, identity: Object, size: i64, duration: i64, revision: Object, data: Object,
    target_storage: i32, target_identity: Object, target_size: i64, target_duration: i64,
) -> Object {
    if revision_matches(env, storage, identity, size, duration, revision) && read_wire(env, data, None) {
        revision_string(env, target_storage, target_identity, target_size, target_duration)
    } else { ptr::null_mut() }
}

const OBS_ROWS: usize = 32;
const OBS_UNITS: usize = 8192;
const OBS_STRIDE: usize = 5;

fn observation_proofs(geometry: &[i64], mut text: &[u16]) -> Option<i64> {
    let mut keep = 0_i64;
    for (i, row) in geometry.chunks_exact(OBS_STRIDE).enumerate() {
        let storage = i32::try_from(row[0]).ok()?;
        let id_units = usize::try_from(row[3]).ok()?;
        let rev_units = usize::try_from(row[4]).ok()?;
        let (identity, rest) = text.split_at_checked(id_units)?;
        let (revision, rest) = rest.split_at_checked(rev_units)?;
        text = rest;
        if Revision::new(storage, identity, row[1], row[2]).is_some_and(|r| r.matches(revision)) {
            keep |= 1_i64 << i;
        }
    }
    text.is_empty().then_some(keep)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformProofs(
    env: Env, _: Object, geometry: Object, rows: i32, text: Object,
) -> i64 {
    if !(1..=OBS_ROWS as i32).contains(&rows) || geometry.is_null() { return -1; }
    let j = &**env;
    let used = rows as usize * OBS_STRIDE;
    if (j.get_array_length)(env, geometry) < used as i32 { return -1; }
    let mut fields = [0; OBS_ROWS * OBS_STRIDE];
    (j.get_long_region)(env, geometry, 0, used as i32, fields.as_mut_ptr());
    if (j.exception_check)(env) != 0 { return -1; }
    crate::utf16::utf16_bounded(env, text, OBS_UNITS, |text| observation_proofs(&fields[..used], text))
        .flatten().unwrap_or(-1)
}

#[cfg(test)]
mod cache_tests {
    use super::*;
    use std::vec::Vec;

    #[test]
    fn revision_is_exact_version_two_kotlin_concatenation() {
        let id = &[0x007c, 0, 0xd800, 0xdcff, 0x202f, 0xdfff];
        let old: Vec<_> = "2|-2147483648|".encode_utf16().chain(id.iter().copied())
            .chain("|-9223372036854775808|9223372036854775807".encode_utf16()).collect();
        let proof = Revision::new(i32::MIN, id, i64::MIN, i64::MAX).unwrap();
        assert!(proof.matches(&old));
        assert!(!proof.matches(&old[..old.len()-1]));
        assert!(Revision::new(0, &[0x202f, 0x2007, 0x0020], 0, 0).is_none());
        assert!(Revision::new(0, &[0x0085], 0, 0).is_some()); // Java leaves NEL nonblank
    }

    #[test]
    fn aggregate_mask_is_ordered_and_requires_exact_text_frame() {
        let mut fields = [0_i64; OBS_ROWS * OBS_STRIDE];
        let mut frame = Vec::new();
        for row in 0..OBS_ROWS {
            let revision = if row % 2 == 1 { "2|1|id|17|18" } else { "1|1|id|17|18" };
            fields[row*OBS_STRIDE..(row+1)*OBS_STRIDE].copy_from_slice(&[1, 17, 18, 2, revision.len() as i64]);
            frame.extend("id".encode_utf16().chain(revision.encode_utf16()));
        }
        assert_eq!(observation_proofs(&fields, &frame), Some(0xaaaa_aaaa));
        assert_eq!(observation_proofs(&fields, &frame[..frame.len()-1]), None);
        frame.push(0);
        assert_eq!(observation_proofs(&fields, &frame), None);
    }
}

unsafe fn floats(env: Env, values: &[f32]) -> Object {
    let j = &**env;
    let len = values.len() as i32;
    let out = (j.new_float_array)(env, len);
    if !out.is_null() {
        (j.set_float_region)(env, out, 0, len, values.as_ptr());
    }
    out
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformValid(
    env: Env,
    _: Object,
    data: Object,
) -> u8 {
    u8::from(read_wire(env, data, None))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformEncode(
    env: Env,
    _: Object,
    values: Object,
) -> Object {
    let j = &**env;
    if values.is_null() || (j.get_array_length)(env, values) != DETAIL as i32 {
        return ptr::null_mut();
    }
    let mut samples = [0.0; DETAIL];
    (j.get_float_region)(env, values, 0, DETAIL as i32, samples.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return ptr::null_mut();
    }
    let mut text = [0; LENGTH];
    encode(&samples, &mut text);
    (j.new_string)(env, text.as_ptr(), LENGTH as i32)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformDecode(
    env: Env,
    _: Object,
    data: Object,
    overview: Object,
) -> Object {
    let mut samples = [0.0; DETAIL];
    if !read_wire(env, data, Some(&mut samples)) {
        return ptr::null_mut();
    }
    if !overview.is_null() {
        let j = &**env;
        if (j.get_array_length)(env, overview) != COARSE as i32 {
            return ptr::null_mut();
        }
        let Some(peaks) = coarse(DETAIL, |index| Some(samples[index])) else {
            return ptr::null_mut();
        };
        (j.set_float_region)(env, overview, 0, COARSE as i32, peaks.as_ptr());
        if (j.exception_check)(env) != 0 {
            return ptr::null_mut();
        }
    }
    floats(env, &samples)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_waveformCoarse(
    env: Env,
    _: Object,
    values: Object,
) -> Object {
    if values.is_null() {
        return ptr::null_mut();
    }
    let j = &**env;
    let count = (j.get_array_length)(env, values) as usize;
    // One region for real cache entries. Keep nonstandard inputs bounded too,
    // without pinning a potentially large array across the whole reduction.
    let mut samples = [0.0; DETAIL];
    let mut end = 0;
    let Some(peaks) = coarse(count, |index| {
        let start = index / DETAIL * DETAIL;
        if index >= end {
            end = (start + DETAIL).min(count);
            (j.get_float_region)(
                env,
                values,
                start as i32,
                (end - start) as i32,
                samples.as_mut_ptr(),
            );
            if (j.exception_check)(env) != 0 {
                return None;
            }
        }
        Some(samples[index - start])
    }) else {
        return ptr::null_mut();
    };
    floats(env, &peaks)
}

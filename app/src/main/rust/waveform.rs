//! Version-2 cache payload only. The catalog retains revision and ownership
//! checks. The fixed, unpadded Base64 wire represents 512 quantized peaks.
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

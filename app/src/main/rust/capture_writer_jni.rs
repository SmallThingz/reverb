//! JVM data admission only; index geometry and publication policy stay in Rust.
use crate::{
    capture_writer::*,
    jni::{critical, Env, Object},
};
use core::ptr;

macro_rules! writer {
    ($entry:ident ($($arg:ident: $ty:ty),*) -> $out:ty, $call:expr) => {
        #[no_mangle]
        extern "system" fn $entry(_env: Env, _this: Object, $($arg: $ty),*) -> $out { $call }
    };
}

writer!(Java_app_smallthingz_reverb_CaptureWriter_plan(count: i32, mode: i32, limit: i64, used: i64, seconds: f64, rate: i32, frame: i32, payload: i64) -> i32,
    reverb_writer_plan(count, mode, limit, used, seconds, rate, frame, payload));
writer!(Java_app_smallthingz_reverb_CaptureWriter_available(mode: i32, limit: i64, used: i64, seconds: f64, rate: i32, frame: i32) -> i64,
    reverb_writer_available(mode, limit, used, seconds, rate, frame));
writer!(Java_app_smallthingz_reverb_CaptureWriter_grant(mode: i32, limit: i64, rate: i32, frame: i32) -> i64,
    reverb_writer_grant(mode, limit, rate, frame));
writer!(Java_app_smallthingz_reverb_CaptureWriter_trim(mode: i32, limit: i64, used: i64, seconds: f64, units: i64, rate: i32, frame: i32) -> i64,
    reverb_writer_trim(mode, limit, used, seconds, units, rate, frame));
writer!(Java_app_smallthingz_reverb_CaptureWriter_trimSuffix(payload: i64, offset: i64, keep: i64, frame: i32) -> i64,
    reverb_writer_trim_suffix(payload, offset, keep, frame));
writer!(Java_app_smallthingz_reverb_CaptureWriter_prefix(start: i64, end: i64, requested: i32, frame: i32) -> i32,
    reverb_writer_prefix(start, end, requested, frame));
writer!(Java_app_smallthingz_reverb_CaptureWriter_recover(actual: i64, frame: i32, finalized: u8, payload: i64, frames: i64) -> i64,
    reverb_writer_recover(actual, frame, i32::from(finalized), payload, frames));
writer!(Java_app_smallthingz_reverb_CaptureWriter_loopCut(mode: i32, limit: i64, used: i64, seconds: f64, frames: i64, rate: i32, frame: i32, active: u8, exact: u8) -> i64,
    reverb_writer_loop_cut(mode, limit, used, seconds, frames, rate, frame, active, exact));

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_checkpoint(
    env: Env, _this: Object, bytes: Object,
) -> i32 {
    if bytes.is_null() || ((**env).get_array_length)(env, bytes) != 128 {
        return 0;
    }
    // VM pin failure must not be reported as damaged media.
    critical(env, bytes, false, |p| reverb_writer_checkpoint(&*p.cast())).unwrap_or(-1)
}

pub(crate) unsafe fn write_chunk_bytes<const N: usize>(env: Env, dest: Object, bytes: &[u8; N]) -> bool {
    let table = &**env;
    if dest.is_null() || (table.get_array_length)(env, dest) != N as i32 {
        return false;
    }
    // A single fixed-size copy: no VM pin spans chunk encoding or disk I/O.
    (table.set_byte_region)(env, dest, 0, N as i32, bytes.as_ptr().cast());
    (table.exception_check)(env) == 0
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_encodeChunkHeader(
    env: Env, _this: Object, dest: Object, id: i32, created: i64, rate: i32, channels: i32,
    format: i32, continues: u8, state: i32, checksum: i32, payload: i64, frames: i64,
) -> u8 {
    let slot = encode_chunk_slot(1, state, checksum, payload, frames);
    let bytes = encode_chunk_header(id, created, rate, channels, format, continues != 0, &slot);
    u8::from(write_chunk_bytes(env, dest, &bytes))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_encodeChunkSlot(
    env: Env, _this: Object, dest: Object, generation: i64, state: i32, checksum: i32,
    payload: i64, frames: i64,
) -> i32 {
    let bytes = encode_chunk_slot(generation, state, checksum, payload, frames);
    if !write_chunk_bytes(env, dest, &bytes) {
        return -1;
    }
    if generation & 1 == 0 { 88 } else { 48 }
}

unsafe fn block_size(env: Env, bytes: Object) -> Option<i32> {
    if bytes.is_null() {
        return None;
    }
    let size = ((**env).get_array_length)(env, bytes);
    (1..=65_536).contains(&size).then_some(size)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_indexSpan(
    env: Env, _this: Object, bytes: Object, length: i32, previous: i64, next: i64,
) -> i64 {
    let Some(size) = block_size(env, bytes) else { return -1 };
    critical(env, bytes, false, |p| reverb_writer_index(p, size, length, previous, next)).unwrap_or(-2)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_encodeIndex(
    env: Env, _this: Object, bytes: Object, first: i32, count: i32, generation: i64, next: i32,
) -> i32 {
    let Some(size) = block_size(env, bytes) else { return -1 };
    critical(env, bytes, true, |p| reverb_writer_encode(p, size, first, count, generation, next as u32)).unwrap_or(-1)
}

// Both catalog formats have the same maximum 198 long buffer; their parsers
// independently check the actual row geometry passed by Android.
unsafe fn catalog_size(env: Env, data: Object) -> Option<i32> {
    if data.is_null() {
        return None;
    }
    let size = ((**env).get_array_length)(env, data);
    (size <= 198).then_some(size)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_window(
    env: Env, _this: Object, data: Object, rows: i32, mode: i32,
    clock: i32, start: f64, end: f64, end_cap: i64,
) -> u8 {
    let Some(size) = catalog_size(env, data) else { return 0 };
    let ok = critical(env, data, true, |tile| {
        reverb_writer_window(tile.cast(), size, rows, mode, clock, start, end, end_cap)
    });
    u8::from(ok.is_some_and(|n| n != 0))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_oneShotSuffix(
    env: Env, _this: Object, data: Object, remaining: i32, mode: i32, limit: i64, deferred: u8,
) -> i32 {
    let Some(size) = catalog_size(env, data) else { return -2 };
    critical(env, data, true, |tile| {
        reverb_writer_suffix(tile.cast(), size, remaining, mode, limit, i32::from(deferred))
    }).unwrap_or(-2)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_orderRecovered(
    env: Env, _this: Object, ids: Object, next: i64,
) -> i32 {
    if ids.is_null() {
        return -1;
    }
    let table = &**env;
    let count = (table.get_array_length)(env, ids);
    if count == 0 {
        return 0;
    }
    // Large recovery sorting may not hold a critical pin.
    let data = (table.get_int_elements)(env, ids, ptr::null_mut());
    if data.is_null() {
        return -1;
    }
    let result = reverb_writer_order(data.cast(), count, next);
    (table.release_int_elements)(env, ids, data, 0);
    result
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_chunkFacts(
    env: Env, _: Object, bytes: Object, length: i64, facts: Object,
) -> i32 {
    let j = &**env;
    if bytes.is_null() || facts.is_null() || (j.get_array_length)(env, bytes) != 128
        || (j.get_array_length)(env, facts) != 7
    {
        return -1;
    }
    let Some(projected) = critical(env, bytes, false, |p| project_chunk(&*p.cast(), length)) else {
        return -1;
    };
    let Some(values) = projected else { return 0 };
    (j.set_long_region)(env, facts, 0, values.len() as i32, values.as_ptr());
    if (j.exception_check)(env) != 0 { -1 } else { 1 }
}

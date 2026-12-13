//! JNI array lifetimes are bounded by one tile, probe, grain or phase scan.
//! Keep all lengths, identity checks and publication outside critical regions.
use crate::jni::{critical, Env, Object};
use crate::{pcm, phase};
use core::ptr::null_mut;

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_PcmTile_convert(
    env: Env, _this: Object, scratch: Object, kept: i32, size: i32, table: Object,
    output: Object, offset: i32, width: i32, channels: i32, out_width: i32, out_channels: i32,
    low: i64, first: i64, source_frames: i64, target_frames: i64, before: i32,
    step: f64, grid_start: f64, radius: i32, count: i32,
) -> i32 {
    if output.is_null() || offset < 0 || scratch.is_null() || !(0..=4096).contains(&radius)
        || (!table.is_null() && ((**env).get_array_length)(env, table) != 32769)
        || ((**env).direct_capacity)(env, scratch) < i64::from((radius * 4 + 516) * 8)
    {
        return 0;
    }
    let tile = ((**env).direct_address)(env, scratch);
    if tile.is_null() || (tile as usize & 7) != 0 { return 0; }
    let available = ((**env).get_array_length)(env, output) - offset;
    let mut encoded = [0u8; 256 * 8];
    let mut render = |kernel: *mut u8| pcm::reverb_pcm_tile(
        tile.cast(), kept, size, kernel.cast(), encoded.as_mut_ptr(), width, channels,
        out_width, out_channels, low, first, source_frames, target_frames, before,
        step, grid_start, radius, count,
    );
    let n = if table.is_null() { render(null_mut()) } else {
        critical(env, table, false, render).unwrap_or(0)
    };
    if n <= 0 || n > available || n as usize > encoded.len() { return 0; }
    ((**env).set_byte_region)(env, output, offset, n, encoded.as_ptr().cast());
    n
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_PcmTile_playback(
    env: Env, _this: Object, scratch: Object, samples: i32, width: i32,
) -> u8 {
    if scratch.is_null() || !matches!(width, 1 | 4) || !(1..=8192).contains(&samples)
        || ((**env).direct_capacity)(env, scratch) < i64::from(samples * width.max(2))
    {
        return 0;
    }
    let bytes = ((**env).direct_address)(env, scratch);
    if bytes.is_null() { return 0; }
    pcm::reverb_pcm_playback(bytes.cast(), samples, width);
    1
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_PcmTile_peak(
    env: Env, _this: Object, data: Object, length: i32, width: i32, previous: f32, shaped: u8,
) -> f32 {
    if data.is_null() || length > ((**env).get_array_length)(env, data)
        || !(0.0..=1.0).contains(&previous) { return -1.0; }
    let peak = critical(env, data, false, |p| pcm::reverb_pcm_peak(p, length, width)).unwrap_or(-1.0);
    if peak < 0.0 { return peak; }
    let peak = previous.max(peak);
    if shaped != 0 { pcm::shape(peak) } else { peak }
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_edges(
    env: Env, _this: Object, data: Object, previous: Object, channels: i32, requested: i32, mode: i32,
) -> u8 {
    if data.is_null() { return 0; }
    let bytes = ((**env).get_array_length)(env, data);
    if bytes == 0 { return 1; }
    let prior = if previous.is_null() { 0 } else { ((**env).get_array_length)(env, previous) };
    if prior > 0 && ((**env).is_same_object)(env, data, previous) != 0 { return 0; }
    critical(env, data, true, |out| {
        let edit = |old: *mut u8| pcm::reverb_pcm_edges(out, bytes, old, prior, channels, requested, mode);
        if prior == 0 { edit(null_mut()) } else { critical(env, previous, false, edit).unwrap_or(0) }
    }).unwrap_or(0) as u8
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_candidate(
    env: Env, _this: Object, window: Object, tail: Object, channels: i32, nominal: i32,
    lower: i32, upper: i32, grain: i32, outputs: i32, overlap: i32, reverse: u8, hz: i32, limit: i32,
) -> i32 {
    if window.is_null() || tail.is_null() { return -1; }
    // Clip the four-millisecond search to the edited span, not the backing cache.
    let (radius, stride) = match hz {
        44_100 => (176, 4), 48_000 => (192, 4), 96_000 => (384, 8), _ => return -1,
    };
    let radius = radius.min(limit.max(0));
    let first = lower.max(nominal.saturating_sub(radius));
    let last = upper.saturating_sub(grain).min(nominal.saturating_add(radius));
    let bytes = ((**env).get_array_length)(env, window);
    let prior = ((**env).get_array_length)(env, tail);
    let best = critical(env, window, false, |src| {
        critical(env, tail, false, |prev| phase::reverb_phase_candidate(
            src, bytes, prev, prior, channels, nominal, first, last,
            grain, outputs, overlap, reverse.into(), stride,
        ))
    }).flatten().unwrap_or(-1);
    if (first..=last).contains(&best) { best } else { -1 }
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_publishGrain(
    env: Env, _this: Object, data: Object, previous: Object, channels: i32, rate: i32, isolated: u8,
) -> i32 {
    if data.is_null() || previous.is_null() || ((**env).is_same_object)(env, data, previous) != 0 {
        return 0;
    }
    let bytes = ((**env).get_array_length)(env, data);
    let held = ((**env).get_array_length)(env, previous);
    critical(env, data, true, |pcm| {
        let blend = |tail| pcm::publish_grain(pcm, bytes, tail, held, channels, rate, isolated != 0);
        if held == 0 { blend(null_mut()) } else { critical(env, previous, true, blend).unwrap_or(0) }
    }).unwrap_or(0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_PcmTile_nextRun(
    env: Env, _: Object, state: Object, frames: i64, rate: i32, target: i32, seal_budget: i64,
) -> i64 {
    if state.is_null() || ((**env).get_array_length)(env, state) != 8 { return -1; }
    let mut cursor = [0i64; 8];
    ((**env).get_long_region)(env, state, 0, 8, cursor.as_mut_ptr());
    if ((**env).exception_check)(env) != 0 { return -1; }
    let Some(count) = pcm::next_run(&mut cursor, frames, rate, target, seal_budget) else { return -1; };
    ((**env).set_long_region)(env, state, 0, 8, cursor.as_ptr());
    count
}

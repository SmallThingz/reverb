//! Recorder persistence boundary. All lengths are bytes except explicitly named frame counts.
//! Only scalar decisions cross JNI. The JVM owns the locked descriptor and PCM array.

const MAX_PAYLOAD: i64 = 1024 * 1024;
const MIN_CHUNKS: i64 = 16;
const TIME: i32 = 1;
const LOOPING: i32 = 2;

fn align(bytes: i64, frame: i64) -> i64 {
    bytes - bytes % frame
}

// Java Math.ulp for non-negative binary64 values, including zero and subnormals.
fn ulp(x: f64) -> f64 {
    let exponent = (x.to_bits() >> 52) & 2047;
    match exponent {
        2047 => x,
        0 => f64::from_bits(1),
        1..=52 => f64::from_bits(1 << (exponent - 1)),
        _ => f64::from_bits((exponent - 52) << 52),
    }
}

// Recover only rounding noise near a whole frame when adding different rate durations.
// Positive float-to-integer casts truncate and saturate like JVM floor(...).toLong().
fn available_frames(limit: i64, seconds: f64, rate: i32) -> i64 {
    if seconds.is_nan() {
        return 0;
    }
    let target = limit as f64 * rate as f64;
    let retained = seconds.max(0.0) * rate as f64;
    let tolerance = (8.0 * (ulp(target) + ulp(retained))).min(0.25);
    ((target - retained + tolerance) as i64).max(0)
}

#[no_mangle]
pub extern "C" fn reverb_writer_available(
    mode: i32,
    limit: i64,
    used: i64,
    seconds: f64,
    rate: i32,
    frame: i32,
) -> i64 {
    if frame <= 0 || rate <= 0 || limit <= 0 {
        return 0;
    }
    if mode & LOOPING != 0 {
        return i64::MAX;
    }
    let frame = frame as i64;
    let bytes = if mode & TIME != 0 {
        available_frames(limit, seconds, rate).saturating_mul(frame)
    } else {
        limit.saturating_sub(used).max(0)
    };
    align(bytes, frame)
}

#[no_mangle]
pub extern "C" fn reverb_writer_limit(mode: i32, limit: i64, rate: i32, frame: i32) -> i64 {
    if frame <= 0 || rate <= 0 || limit <= 0 {
        return 0;
    }
    let frame = frame as i64;
    let window = if mode & TIME != 0 {
        limit.saturating_mul(rate as i64 * frame)
    } else {
        limit
    };
    // Retain several immutable chunks even for very small windows.
    align((window / MIN_CHUNKS).max(frame).min(MAX_PAYLOAD), frame)
}

#[no_mangle]
pub extern "C" fn reverb_writer_trim(
    mode: i32,
    limit: i64,
    used: i64,
    seconds: f64,
    units: i64,
    rate: i32,
    frame: i32,
) -> i64 {
    if frame <= 0 || units <= 0 || limit <= 0 {
        return 0;
    }
    let frame = frame as i64;
    match mode {
        // Clamp before rounding up to avoid overflow at Long.MAX_VALUE.
        LOOPING => {
            let bytes = limit.min(align(units, frame));
            if bytes == 0 {
                0
            } else {
                ((bytes - 1) / frame + 1) * frame
            }
        }
        TIME if rate > 0 => {
            let count = available_frames(limit, seconds, rate).min(units);
            count.wrapping_mul(frame)
        }
        0 => align(limit.saturating_sub(used).clamp(0, units), frame),
        _ => 0,
    }
}

#[no_mangle]
pub extern "C" fn reverb_writer_prefix(
    start: i64,
    observed: i64,
    requested: i32,
    frame: i32,
) -> i32 {
    if frame <= 0 || start < 0 || observed < start || observed - start > requested as i64 {
        return -1;
    }
    align(observed - start, frame as i64) as i32
}

/// A signed plan avoids allocating a result object per chunk. Inverting a byte
/// count (including zero) orders sealing before any further writes or evictions.
/// The 1 MiB chunk ceiling keeps every nonnegative count representable as i32.
#[no_mangle]
pub extern "C" fn reverb_writer_plan(
    remaining: i32,
    mode: i32,
    limit: i64,
    used: i64,
    seconds: f64,
    rate: i32,
    frame: i32,
    payload: i64,
) -> i32 {
    let available = reverb_writer_available(mode, limit, used, seconds, rate, frame);
    let cap = reverb_writer_limit(mode, limit, rate, frame);
    if available <= 0 || cap <= 0 || remaining <= 0 || payload < 0 {
        return 0;
    }
    if payload >= cap {
        return !0;
    }
    let count = align(
        (cap - payload).min(available).min(remaining as i64),
        frame as i64,
    ) as i32;
    if count == 0 || payload + count as i64 == cap {
        !count
    } else {
        count
    }
}

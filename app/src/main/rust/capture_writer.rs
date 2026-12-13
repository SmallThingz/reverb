//! Recorder persistence boundary. All lengths are bytes except explicitly named frame counts.
//! Scalar decisions and a bounded checkpoint header cross JNI. The JVM owns the locked descriptor and PCM array.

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

// RVCH v2. Verify only the defined regions; reserved padding is not covered.
fn crc_matches(data: &[u8], len: usize) -> bool {
    const IEEE: [u32; 16] = [
        0, 0x1db71064, 0x3b6e20c8, 0x26d930ac, 0x76dc4190, 0x6b6b51f4, 0x4db26158, 0x5005713c,
        0xedb88320, 0xf00f9344, 0xd6d6a3e8, 0xcb61b38c, 0x9b64c2b0, 0x86d3d2d4, 0xa00ae278,
        0xbdbdf21c,
    ];
    let mut crc = !0u32;
    for &byte in &data[..len] {
        crc ^= byte as u32;
        for _ in 0..2 {
            crc = (crc >> 4) ^ IEEE[(crc & 15) as usize];
        }
    }
    !crc == word(data, len)
}

fn word(bytes: &[u8], pos: usize) -> u32 {
    u32::from_le_bytes(bytes[pos..pos + 4].try_into().unwrap())
}

fn signed_long(bytes: &[u8], pos: usize) -> i64 {
    i64::from_le_bytes(bytes[pos..pos + 8].try_into().unwrap())
}

// Zero ranks below all valid generations. Never fall back for a bad *payload*
// here: a valid newer slot remains authoritative even if PCM was corrupted.
fn generation(slot: &[u8]) -> i64 {
    let id = signed_long(slot, 0);
    if id > 0
        && matches!(word(slot, 8), 1 | 2)
        && signed_long(slot, 16) >= 0
        && signed_long(slot, 24) >= 0
        && crc_matches(slot, 32)
    {
        id
    } else {
        0
    }
}

/// The JNI adapter borrows exactly one complete immutable header for this call.
#[no_mangle]
pub extern "C" fn reverb_writer_checkpoint(bytes: &[u8; 128]) -> i32 {
    if word(bytes, 0) != 0x52564348
        || word(bytes, 4) != 2
        || word(bytes, 12) != 128
        || !crc_matches(bytes, 40)
    {
        return 0;
    }
    let a = generation(&bytes[48..88]);
    let b = generation(&bytes[88..]);
    if b > a {
        88
    } else if a > 0 {
        48
    } else {
        0
    }
}

// Zero rejects before mutation admission. A corrupt ACTIVE prefix must
// still encounter the durable pin guard before being classified as damaged.
#[no_mangle]
pub extern "C" fn reverb_writer_recover(
    actual: i64,
    frame: i32,
    finalized: i32,
    payload: i64,
    frames: i64,
) -> i64 {
    let frame = i64::from(frame);
    if frame <= 0 || actual < frame || actual > MAX_PAYLOAD {
        return 0;
    }
    let aligned = align(actual, frame);
    let coherent = payload >= 0 && payload % frame == 0 && frames == payload / frame;
    if finalized != 0 {
        if coherent && payload == actual {
            actual
        } else {
            0
        }
    } else if coherent && payload <= aligned {
        aligned
    } else {
        -1
    }
}

// RVIX v2 orders IDs on the u32 ring. Gaps are legal but a step of
// half the ring or more is ambiguous, including the final next-ID step.
fn forward(from: u32, to: u32) -> Option<i64> {
    let step = to.wrapping_sub(from);
    (1..0x8000_0000).contains(&step).then_some(i64::from(step))
}

fn index_span(block: &[u8], length: i32, previous: i64, next: i64) -> Option<i64> {
    let mut rows = block;
    let mut prior = u32::try_from(previous).ok();
    if prior.is_none() {
        let header = block.get(..24)?;
        if word(header, 0) != 0x52564958
            || word(header, 4) != 2
            || signed_long(header, 8) <= 0
            || 28 + 48 * i64::from(word(header, 20)) != i64::from(length)
        {
            return None;
        }
        rows = &block[24..];
    }
    if next >= 0 {
        rows = rows.get(..rows.len().checked_sub(4)?)?;
    }
    if rows.len() % 48 != 0 {
        return None;
    }
    let mut span = 0;
    for row in rows.chunks_exact(48) {
        // Deliberately do not demand frames * stride == payload: a checkpoint
        // may lag the active file. RVCH is authoritative for payload recovery.
        if !matches!(word(row, 4), 1 | 2)
            || !(0..=MAX_PAYLOAD).contains(&signed_long(row, 16))
            || signed_long(row, 24) < 0
            || (word(row, 32) as i32) <= 0
            || !matches!(word(row, 36), 1 | 2)
            || !(1..=3).contains(&word(row, 40))
        {
            return None;
        }
        let id = word(row, 0);
        if let Some(from) = prior {
            span += forward(from, id)?;
        }
        prior = Some(id);
    }
    if let (Some(last), Ok(end)) = (prior, u32::try_from(next)) {
        forward(last, end)?;
    }
    Some(span)
}

/// Safety: JNI lends one record-aligned block (at most 64 KiB), immutable
/// until return. Missing previous/next IDs denote the first/interior block.
#[no_mangle]
pub unsafe extern "C" fn reverb_writer_index(
    bytes: *const u8,
    size: i32,
    length: i32,
    previous: i64,
    next: i64,
) -> i64 {
    if !(1..=65536).contains(&size) || bytes.is_null() {
        return -1;
    }
    let block = unsafe { core::slice::from_raw_parts(bytes, size as usize) };
    index_span(block, length, previous, next).unwrap_or(-1)
}

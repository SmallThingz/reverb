//! Recorder persistence boundary. All lengths are bytes except explicitly named frame counts.
//! Scalar decisions and a bounded checkpoint header cross JNI. The JVM owns the locked descriptor and PCM array.

const MAX_PAYLOAD: i64 = 1024 * 1024;
const MIN_CHUNKS: i64 = 16;
const TIME: i32 = 1;
const LOOPING: i32 = 2;
const INTERIOR: i32 = 8;
const PROBE_BOUND: i32 = 4; // grant wire only; older callers expect exactly -1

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

pub(crate) fn reverb_writer_available(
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

fn reverb_writer_limit(mode: i32, limit: i64, rate: i32, frame: i32) -> i64 {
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

/// Configuration-scoped grant for aligned writes strictly inside a chunk.
/// Looping capacity is independent of the amount retained. One-shot must
/// recheck its live byte/time budget on every append, even inside the cap.
pub(crate) fn reverb_writer_grant(mode: i32, limit: i64, rate: i32, frame: i32) -> i64 {
    let cap = reverb_writer_limit(mode, limit, rate, frame);
    if cap == 0 || mode & LOOPING != 0 {
        return cap;
    }
    if mode & INTERIOR != 0 {
        // One-shot only. Prove capacity for an entire chunk, never a live cursor.
        // The monitor checks BOTH strict bounds again at every inner write.
        // Reserve 21 low bits for the aligned ceiling (up to and including 1 MiB).
        let bound = if mode & TIME == 0 {
            limit - cap + 1
        } else {
            let frames = cap / i64::from(frame);
            limit - (frames - 1) / i64::from(rate) - 1
        }
        .clamp(0, i64::MAX >> 21);
        // At the largest admissible totals the full planner must still agree.
        // In particular, a rounded product must never grant a missing frame.
        if bound == 0
            || reverb_writer_available(mode, limit, bound - 1, bound as f64, rate, frame) < cap
        {
            return 0;
        }
        return (bound << 21) | cap;
    }
    if mode & PROBE_BOUND == 0 {
        return -1;
    }
    // A negative grant authorizes only a non-full probe, never an append.
    // Its complement is an exclusive bound on current bytes or whole seconds.
    let bound = if mode & TIME == 0 {
        (limit - i64::from(frame) + 1).max(0)
    } else {
        // Keep the last second on the exact ULP-aware path. At extreme
        // limits the two rounded products can coincide; grant nothing then.
        let before = limit - 1;
        if limit as f64 * rate as f64 - before as f64 * rate as f64 >= 1.0 {
            before
        } else {
            0
        }
    };
    // The aligned inner-write check subtracts a positive i32 request.
    // Even at the largest byte limit its signed result must stay negative.
    !bound.min(i64::MAX - i64::from(i32::MAX))
}

pub(crate) fn reverb_writer_trim(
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

/// Bytes after a retained span, or -1 for invalid partial replacement geometry.
/// A zero suffix proves that the old tail survives and can keep its successor link.
pub(crate) fn reverb_writer_trim_suffix(payload: i64, offset: i64, keep: i64, frame: i32) -> i64 {
    let frame = i64::from(frame);
    if frame <= 0 || keep <= 0 || keep >= payload || offset < 0 || offset > payload - keep
        || offset % frame != 0 || keep % frame != 0 || payload % frame != 0
    {
        return -1;
    }
    payload - keep - offset
}

pub(crate) fn reverb_writer_prefix(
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
pub(crate) fn reverb_writer_plan(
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
pub(crate) fn chunk_crc(data: &[u8]) -> u32 {
    const IEEE: [u32; 16] = [
        0, 0x1db71064, 0x3b6e20c8, 0x26d930ac, 0x76dc4190, 0x6b6b51f4, 0x4db26158, 0x5005713c,
        0xedb88320, 0xf00f9344, 0xd6d6a3e8, 0xcb61b38c, 0x9b64c2b0, 0x86d3d2d4, 0xa00ae278,
        0xbdbdf21c,
    ];
    let mut crc = !0u32;
    for &byte in data {
        crc ^= byte as u32;
        for _ in 0..2 {
            crc = (crc >> 4) ^ IEEE[(crc & 15) as usize];
        }
    }
    !crc
}

fn crc_matches(data: &[u8], len: usize) -> bool {
    chunk_crc(&data[..len]) == word(data, len)
}

pub(crate) fn encode_chunk_slot(
    generation: i64, state: i32, checksum: i32, payload: i64, frames: i64,
) -> [u8; 40] {
    let mut bytes = [0; 40];
    bytes[..8].copy_from_slice(&generation.to_le_bytes());
    bytes[8..12].copy_from_slice(&state.to_le_bytes());
    bytes[12..16].copy_from_slice(&checksum.to_le_bytes());
    bytes[16..24].copy_from_slice(&payload.to_le_bytes());
    bytes[24..32].copy_from_slice(&frames.to_le_bytes());
    let crc = chunk_crc(&bytes[..32]);
    bytes[32..36].copy_from_slice(&crc.to_le_bytes());
    bytes
}

pub(crate) fn encode_chunk_header(
    id: i32, created: i64, rate: i32, channels: i32, format: i32, continues: bool,
    slot: &[u8; 40],
) -> [u8; 128] {
    let mut bytes = [0; 128];
    bytes[..4].copy_from_slice(&0x52564348u32.to_le_bytes());
    bytes[4..8].copy_from_slice(&2u32.to_le_bytes());
    bytes[8..12].copy_from_slice(&id.to_le_bytes());
    bytes[12..16].copy_from_slice(&128u32.to_le_bytes());
    bytes[16..24].copy_from_slice(&created.to_le_bytes());
    bytes[24..28].copy_from_slice(&rate.to_le_bytes());
    bytes[28..32].copy_from_slice(&channels.to_le_bytes());
    bytes[32..36].copy_from_slice(&format.to_le_bytes());
    bytes[36] = u8::from(continues);
    let crc = chunk_crc(&bytes[..40]);
    bytes[40..44].copy_from_slice(&crc.to_le_bytes());
    bytes[48..88].copy_from_slice(slot);
    bytes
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
pub(crate) fn reverb_writer_checkpoint(bytes: &[u8; 128]) -> i32 {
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
pub(crate) fn reverb_writer_recover(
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

const INDEX_MAGIC: u32 = 0x52564958;
const INDEX_VERSION: u32 = 2;
pub(crate) const INDEX_HEADER: usize = 24;
pub(crate) const INDEX_ROW: usize = 48;
pub(crate) const INDEX_CRC: usize = 4;

// RVIX v2 orders IDs on the u32 ring. Gaps are legal but a step of
// half the ring or more is ambiguous, including the final next-ID step.
fn forward(from: u32, to: u32) -> Option<i64> {
    let step = to.wrapping_sub(from);
    (1..0x8000_0000).contains(&step).then_some(i64::from(step))
}

pub(crate) fn index_span(block: &[u8], length: i32, previous: i64, next: i64) -> Option<i64> {
    let mut rows = block;
    let mut prior = u32::try_from(previous).ok();
    if prior.is_none() {
        let header = block.get(..INDEX_HEADER)?;
        if word(header, 0) != INDEX_MAGIC
            || word(header, 4) != INDEX_VERSION
            || signed_long(header, 8) <= 0
            || (INDEX_HEADER + INDEX_CRC) as i64 + INDEX_ROW as i64 * i64::from(word(header, 20))
                != i64::from(length)
        {
            return None;
        }
        rows = &block[INDEX_HEADER..];
    }
    if next >= 0 {
        rows = rows.get(..rows.len().checked_sub(INDEX_CRC)?)?;
    }
    if rows.len() % INDEX_ROW != 0 {
        return None;
    }
    let mut span = 0;
    for row in rows.chunks_exact(INDEX_ROW) {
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
/// until return. Missing previous/next IDs denote the first/non-final block.
pub(crate) unsafe fn reverb_writer_index(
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

// A JNI packet holds the three small codes in one word, leaving 40 bytes
// per row. Expand backwards so output never overwrites the next input.
// The platform CRC covers emitted bytes, not the packed transport.
fn encode_index(
    bytes: &mut [u8],
    first: i32,
    count: i32,
    generation: i64,
    next: u32,
) -> Option<i32> {
    if first < 0 || first > count || generation < 1 {
        return None;
    }
    let header = if first == 0 { INDEX_HEADER } else { 0 };
    let capacity = bytes.len().checked_sub(header + INDEX_CRC)? / INDEX_ROW;
    let rows = capacity.min((count - first) as usize);
    if rows == 0 && first != count {
        return None;
    }
    for i in (0..rows).rev() {
        let src = i * 40;
        let dst = header + i * INDEX_ROW;
        // Snapshot the packed fields before borrowing a possibly overlapping wire row.
        // Emit each field once; the packed codes word is never a wire state.
        let packed = &bytes[src..src + 40];
        let id = word(packed, 0);
        let codes = word(packed, 4);
        let created = signed_long(packed, 8);
        let payload = signed_long(packed, 16);
        let frames = signed_long(packed, 24);
        let rate = word(packed, 32);
        let checksum = word(packed, 36);
        let row = &mut bytes[dst..dst + INDEX_ROW];
        row[..4].copy_from_slice(&id.to_le_bytes());
        row[4..8].copy_from_slice(&(codes & 255).to_le_bytes());
        row[8..16].copy_from_slice(&created.to_le_bytes());
        row[16..24].copy_from_slice(&payload.to_le_bytes());
        row[24..32].copy_from_slice(&frames.to_le_bytes());
        row[32..36].copy_from_slice(&rate.to_le_bytes());
        row[36..40].copy_from_slice(&((codes >> 8) & 255).to_le_bytes());
        row[40..44].copy_from_slice(&(codes >> 16).to_le_bytes());
        row[44..48].copy_from_slice(&checksum.to_le_bytes());
    }
    if first == 0 {
        bytes[0..4].copy_from_slice(&INDEX_MAGIC.to_le_bytes());
        bytes[4..8].copy_from_slice(&INDEX_VERSION.to_le_bytes());
        bytes[8..16].copy_from_slice(&generation.to_le_bytes());
        bytes[16..20].copy_from_slice(&next.to_le_bytes());
        bytes[20..24].copy_from_slice(&count.to_le_bytes());
    }
    Some((header + rows * INDEX_ROW) as i32)
}

/// Safety: the JVM owns the initialized, exclusively borrowed block, up to 64 KiB.
pub(crate) unsafe fn reverb_writer_encode(
    bytes: *mut u8,
    size: i32,
    first: i32,
    count: i32,
    generation: i64,
    next: u32,
) -> i32 {
    if !(1..=65536).contains(&size) || bytes.is_null() {
        return -1;
    }
    let block = unsafe { core::slice::from_raw_parts_mut(bytes, size as usize) };
    encode_index(block, first, count, generation, next).unwrap_or(-1)
}

// One clock for live windows and nested leases. Uniform sample rates use
// exact integer frame prefixes; a mixed catalog retains each local clock.
fn seconds(bits: i64) -> f64 {
    f64::from_bits(bits as u64)
}

fn bits(seconds: f64) -> i64 {
    seconds.to_bits() as i64
}

// All source offsets are nonnegative. Truncation is floor here.
fn round_end(value: f64) -> i64 {
    let whole = value as i64;
    whole.saturating_add(((whole as f64) < value) as i64)
}

fn timestamp(base: i64, frame: i64, rate: i64) -> i64 {
    base.saturating_add(frame.wrapping_mul(1000) / rate)
}

// For a whole canonical timeline the only moving state is the exact frame
// prefix. The two-word packet becomes (starting frame, end seconds).
fn snapshot_timeline(state: &mut [i64], rows: &mut [i64], rate: i64) {
    let mut last = None;
    for pair in rows.chunks_exact_mut(2) {
        let (frames, created) = (pair[0], pair[1]);
        if frames <= 0 {
            pair[0] = -1;
            continue;
        }
        if state[0] == 0 {
            state[4] = created;
        }
        pair[0] = state[0];
        state[0] = state[0].wrapping_add(frames);
        pair[1] = bits(state[0] as f64 / rate as f64);
        last = Some((created, frames));
    }
    if let Some((created, frames)) = last {
        state[5] = timestamp(created, frames, rate);
    }
}

/// The tile carries input and selected prefixes across calls, never a pointer
/// or file reference. Before/after rows remain available as filter context.
/// Safety: JNI lends one exclusively borrowed, aligned LongArray of 'size' elements.
pub(crate) unsafe fn reverb_writer_window(
    data: *mut i64,
    size: i32,
    rows: i32,
    mode: i32,
    clock: i32,
    start: f64,
    end: f64,
    end_cap: i64,
) -> i32 {
    let stride = match mode {
        0 | 1 => 6,
        2 if clock > 0 => 2,
        _ => return 0,
    };
    if !(1..=192 / stride).contains(&rows)
        || size < 6 + rows * stride
        || data.is_null()
        || !data.is_aligned()
        || !start.is_finite()
        || !end.is_finite()
        || start < 0.0
        || end <= start
        || clock < 0
    {
        return 0;
    }
    let tile = unsafe { core::slice::from_raw_parts_mut(data, 6 + (rows * stride) as usize) };
    // Header: source frames/seconds, selected frames/seconds, endpoint timestamps.
    let (state, rows) = tile.split_at_mut(6);
    if mode == 2 {
        snapshot_timeline(state, rows, i64::from(clock));
        return 1;
    }
    let mut last_endpoint = None;
    let requested_start = (start * clock as f64) as i64;
    let requested_end = if end_cap >= 0 {
        end_cap
    } else {
        round_end(end * clock as f64)
    };
    for row in rows.chunks_exact_mut(6) {
        // Input: frame count, rate, absolute first frame, chunk time, optional parent clock.
        let (frames, rate, origin, created) = (row[0], row[1], row[2], row[3]);
        row[1] = 0;
        if frames <= 0 || rate <= 0 {
            continue;
        }
        let (first, last) = if clock > 0 {
            let prefix = if mode == 1 { row[4] } else { state[0] };
            state[0] = prefix.wrapping_add(frames);
            if requested_end <= prefix {
                row[1] = -2;
                continue;
            }
            if requested_start >= state[0] {
                row[1] = -1;
                continue;
            }
            (
                requested_start.saturating_sub(prefix),
                requested_end.saturating_sub(prefix),
            )
        } else {
            let (left, right) = if mode == 1 {
                (seconds(row[4]), seconds(row[5]))
            } else {
                let left = seconds(state[1]);
                (left, left + frames as f64 / rate as f64)
            };
            state[1] = bits(right);
            if end <= left {
                row[1] = -2;
                continue;
            }
            if start >= right {
                row[1] = -1;
                continue;
            }
            (
                ((start.max(left) - left) * rate as f64) as i64,
                round_end((end.min(right) - left) * rate as f64),
            )
        };
        let first = first.clamp(0, frames);
        let count = last.clamp(first, frames) - first;
        if count == 0 {
            continue;
        }
        let absolute = origin.wrapping_add(first);
        if state[3] == 0 {
            state[4] = timestamp(created, absolute, rate);
        }
        last_endpoint = Some((created, absolute.wrapping_add(count), rate));
        // Output: payload bounds and selected timeline.
        row[0] = absolute;
        row[1] = count;
        row[2] = state[3];
        row[4] = if clock > 0 { state[2] } else { -1 };
        state[3] = bits(if clock > 0 {
            state[2] = state[2].wrapping_add(count);
            state[2] as f64 / clock as f64
        } else {
            seconds(state[3]) + count as f64 / rate as f64
        });
        row[3] = state[3];
    }
    if let Some((created, frame, rate)) = last_endpoint {
        state[5] = timestamp(created, frame, rate);
    }
    1
}

// One-shot shrink keeps the oldest prefix. Eager cleanup walks the original
// per-record clock, not the compensated global sum. A deferred step instead
// tests only the newest row against that global sum, excluding the row itself.
pub(crate) fn one_shot_suffix(
    tile: &mut [i64],
    remaining: i32,
    mode: i32,
    limit: i64,
    deferred: bool,
) -> Option<i32> {
    if remaining <= 0 || !matches!(mode, 0 | TIME) || limit <= 0 || (deferred && remaining != 1) {
        return None;
    }
    let (state, rows) = tile.split_at_mut(6);
    let mut bytes = state[0];
    let mut duration = seconds(state[1]);
    state[2] = 0;
    for (i, row) in rows.chunks_exact(4).enumerate() {
        let (payload, frames) = (row[0], row[1]);
        let rate = i32::try_from(row[2]).ok()?;
        let frame = i32::try_from(row[3]).ok()?;
        if rate <= 0
            || frame <= 0
            || !(0..=MAX_PAYLOAD).contains(&payload)
            || frames.checked_mul(i64::from(frame))? != payload
        {
            return None;
        }
        let span = frames as f64 / rate as f64;
        if deferred {
            bytes = bytes.saturating_sub(payload).max(0);
            duration = (duration - span).max(0.0);
        }
        let units = if mode == TIME { frames } else { payload };
        let keep = reverb_writer_trim(mode, limit, bytes, duration, units, rate, frame);
        if keep < payload {
            // Retire whole successors before shortening a partially retained row.
            state[2] = keep;
            return Some(remaining - i as i32 - i32::from(keep > 0));
        }
        bytes = bytes.checked_add(payload)?;
        duration += span;
    }
    state[0] = bytes;
    state[1] = bits(duration);
    Some(-1) // Every row in this tile fits.
}

/// Safety: JNI holds one exclusive, aligned catalog tile for this synchronous call.
pub(crate) unsafe fn reverb_writer_suffix(
    data: *mut i64,
    size: i32,
    remaining: i32,
    mode: i32,
    limit: i64,
    deferred: i32,
) -> i32 {
    let rows = remaining.min(48);
    if rows < 1 || size < 6 + rows * 4 || data.is_null() || !data.is_aligned() {
        return -2;
    }
    let tile = unsafe { core::slice::from_raw_parts_mut(data, 6 + rows as usize * 4) };
    one_shot_suffix(tile, remaining, mode, limit, deferred != 0).unwrap_or(-2)
}

// A live boundary cannot be shortened. Non-exact capture cleanup retires
// whole sealed chunks; maintenance and explicit resize preserve the suffix.
pub(crate) fn reverb_writer_loop_cut(
    mode: i32,
    limit: i64,
    used: i64,
    seconds: f64,
    frames: i64,
    rate: i32,
    frame: i32,
    active: u8,
    exact: u8,
) -> i64 {
    if limit <= 0 || frame <= 0 || rate <= 0 || frames < 0 {
        return 0;
    }
    let Some(payload) = frames.checked_mul(frame as i64) else {
        return 0;
    };
    let drop = match mode {
        0 if used > limit => reverb_writer_trim(LOOPING, used - limit, 0, 0.0, payload, 0, frame),
        TIME => {
            let before = (seconds - frames as f64 / rate as f64).max(0.0);
            payload - reverb_writer_trim(TIME, limit, 0, before, frames, rate, frame)
        }
        _ => return 0,
    };
    if payload == 0 && active != 0 && (mode == 0 || seconds > limit as f64) {
        return -1;
    }
    if drop == 0 {
        0
    } else if active != 0 {
        -1
    } else if exact == 0 || drop == payload {
        -2
    } else {
        drop
    }
}

/// Recovery only. The JVM lends a private array of scanned or indexed IDs.
/// Sort in place, returning the length of its live prefix. With an index only
/// the unambiguous forward half-ring is live. Otherwise the first largest
/// unsigned gap determines the cut, including ties across the zero boundary.
pub(crate) unsafe fn reverb_writer_order(ids: *mut u32, count: i32, next: i64) -> i32 {
    if count <= 0 || ids.is_null() || count as usize > isize::MAX as usize / 4 {
        return -1;
    }
    let ids = unsafe { core::slice::from_raw_parts_mut(ids, count as usize) };
    let origin = next.max(0) as u32;
    sort_ids(ids, origin);
    if next >= 0 {
        return ids.partition_point(|id| id.wrapping_sub(origin) < 0x8000_0000) as i32;
    }
    let mut largest = 0;
    let mut start = 0;
    for i in 1..ids.len() {
        let gap = ids[i] - ids[i - 1];
        if gap == 0 {
            return -2; // Duplicate in the full-ring index, not a JNI access failure.
        }
        if gap > largest {
            largest = gap;
            start = i;
        }
    }
    if ids[0].wrapping_sub(ids[ids.len() - 1]) <= largest {
        ids.rotate_left(start);
    }
    count
}

// Bounded stack and no extra allocation even for a directory full of stale
// files. Avoid instantiating a general-purpose sort for this one cold path.
fn sort_ids(ids: &mut [u32], origin: u32) {
    let key = |id: u32| id.wrapping_sub(origin);
    if ids.windows(2).all(|pair| key(pair[0]) < key(pair[1])) {
        return;
    }
    let sift = |heap: &mut [u32], mut root: usize| {
        while root < heap.len() / 2 {
            let mut child = root * 2 + 1;
            if child + 1 < heap.len() && key(heap[child]) < key(heap[child + 1]) {
                child += 1;
            }
            if key(heap[root]) >= key(heap[child]) {
                break;
            }
            heap.swap(root, child);
            root = child;
        }
    };
    for root in (0..ids.len() / 2).rev() {
        sift(ids, root);
    }
    for end in (1..ids.len()).rev() {
        ids.swap(0, end);
        sift(&mut ids[..end], 0);
    }
}

// Keep the selected physical header intact for exact retirement proofs, but
// attach the length-specific admission to the same read. FINALIZED readers
// need neither a second JNI call nor a retained geometry object per row.
pub(crate) fn project_chunk(bytes: &[u8; 128], length: i64) -> Option<[i64; 7]> {
    let offset = reverb_writer_checkpoint(bytes) as usize;
    if offset == 0 { return None; }
    let slot = &bytes[offset..];
    let format = word(bytes, 32);
    let sample = match format {
        1 => 1,
        2 => 2,
        3 => 4,
        _ => return None,
    };
    let channels = word(bytes, 28);
    let rate = word(bytes, 24);
    let state = word(slot, 8);
    let payload = signed_long(slot, 16);
    let frames = signed_long(slot, 24);
    let actual = length.saturating_sub(128).max(0);
    let aligned = if (rate as i32) > 0 && (1..=2).contains(&channels) {
        reverb_writer_recover(actual, channels as i32 * sample, i32::from(state == 2), payload, frames)
    } else { 0 };
    let disposition = if aligned < 0 { 8 } else { (aligned as u32) << 4 };
    let flags = state | (u32::from(word(bytes, 36) == 1) << 2) | disposition;
    let pair = |low, high| i64::from(low) | (i64::from(high) << 32);
    Some([
        signed_long(slot, 0), signed_long(bytes, 16), payload, frames,
        pair(word(bytes, 8), word(slot, 12)), pair(rate, channels), pair(format, flags),
    ])
}

//! One bounded tile from the verified source window. The caller owns chunk/CRC lifetime.
//! Neither the native kernel nor its JNI adapter retains addresses across admission checks.

#[inline(always)]
fn decode(bytes: &[u8], width: usize) -> f32 {
    match width {
        1 => (bytes[0] as i32 - 128) as f32 / 128.0,
        2 => i16::from_le_bytes([bytes[0], bytes[1]]) as f32 / 32768.0,
        _ => {
            let v = f32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
            if v.is_finite() {
                v.clamp(-1.0, 1.0)
            } else {
                0.0
            }
        }
    }
}

// JVM roundToInt: half ties go toward +infinity. Adding 0.5 first rounds some ULP neighbors twice.
pub(super) fn nearest(x: f32) -> i32 {
    let n = x as i32;
    let f = x - n as f32;
    n + (f >= 0.5) as i32 - (f < -0.5) as i32
}

fn encode(out: &mut [u8], value: f32) {
    let x = value.clamp(-1.0, 1.0);
    match out.len() {
        1 => out[0] = nearest(x * 128.0 + 128.0).min(255) as u8,
        2 => out.copy_from_slice(&(nearest(x * 32768.0).min(32767) as i16).to_le_bytes()),
        _ => out.copy_from_slice(&x.to_le_bytes()),
    }
}

/// Safety: the JNI adapter supplies 32769 table entries when non-null,
/// a private 8-byte-aligned direct buffer of (4*radius + 516)*8 initialized bytes,
/// and a disjoint 2048-byte output. All arithmetic below is bounded before slicing.
pub(super) unsafe fn reverb_pcm_tile(
    scratch: *mut [f32; 2],
    kept: i32,
    size: i32,
    table: *const f32,
    output: *mut u8,
    width: i32,
    channels: i32,
    out_width: i32,
    out_channels: i32,
    low: i64,
    first: i64,
    source_frames: i64,
    target_frames: i64,
    before: i32,
    step: f64,
    grid_start: f64,
    radius: i32,
    count: i32,
) -> i32 {
    if !matches!(width, 1 | 2 | 4)
        || !matches!(out_width, 1 | 2 | 4)
        || !(1..=2).contains(&channels)
        || !(1..=2).contains(&out_channels)
        || !(1..=256).contains(&count)
        || size <= 0
        || !(0..=4096).contains(&radius)
        || !(0..=size).contains(&kept)
        || size > radius * 2 + 515
        || (radius != 0 && table.is_null())
        || low < 0
        || first < 0
        || source_frames <= 0
        || target_frames < count as i64
        || first > target_frames - count as i64
        || !step.is_finite()
        || step <= 0.0
    {
        return 0;
    }
    let length = count * out_width * out_channels;
    let output = core::slice::from_raw_parts_mut(output, length as usize);
    let stride = (width * channels) as usize;
    // Nonnegative values count export halo frames. Saved previews carry a negative
    // phase denominator: WAV divides by one, FLAC divides by the requested rate.
    let preview = before < 0;
    let divisor = if preview { -(before as f64) } else { 1.0 };
    let position = |i: i64| {
        // Keep multiplication before division. Precomputing a reciprocal changes the phase.
        before.max(0) as f64
            + if preview {
                grid_start + i as f64 * step / divisor
            } else if grid_start.is_nan() {
                i as f64 * source_frames as f64 / target_frames as f64
            } else {
                grid_start + i as f64 * step
            }
    };
    let floor = |x: f64| x as i64 - (x < (x as i64) as f64) as i64;
    let first_pos = position(first);
    let last_pos = position(first + count as i64 - 1);
    if !(first_pos.abs() < 4.0e18 && last_pos.abs() < 4.0e18) {
        return 0;
    }
    let center_at = |x: f64| {
        if preview {
            floor(x).clamp(0, source_frames - 1)
        } else {
            floor(x)
        }
    };
    let origin = center_at(first_pos) - radius as i64;
    let needed = center_at(last_pos) - origin + radius.max(1) as i64 + 2;
    let capacity = 2 * radius as usize + 515;
    if !(1..=capacity as i64).contains(&needed) {
        return 0;
    }
    // Prefix: decoded stereo pairs from the previous tile. Tail: packed source bytes.
    // Expand backwards so a store cannot overwrite a sample that has not yet been read.
    let raw = scratch.add(kept as usize).cast::<u8>();
    for i in (kept as usize..size as usize).rev() {
        let bytes = core::slice::from_raw_parts(raw.add((i - kept as usize) * stride), stride);
        let a = decode(bytes, width as usize);
        let b = if channels == 1 {
            a
        } else {
            decode(&bytes[width as usize..], width as usize)
        };
        scratch.add(i).write([a, b]);
    }
    let n = size as usize;
    if n > needed as usize {
        return 0;
    }
    let decoded = core::slice::from_raw_parts_mut(scratch, needed as usize);
    let pad = low.saturating_sub(origin).clamp(0, needed - size as i64) as usize;
    let (left_edge, right_edge) = (decoded[0], decoded[n - 1]);
    if pad > 0 {
        decoded.copy_within(..n, pad);
        decoded[..pad].fill(left_edge);
    }
    decoded[pad + n..].fill(right_edge);
    let weights = core::slice::from_raw_parts_mut(
        scratch.add(capacity).cast::<f64>(),
        2 * radius as usize + 1,
    );
    let cutoff = 0.9 / (step / divisor);
    let mut previous = f64::NAN;
    let mut sum = 1.0;
    let phase = |frame: usize| {
        let pos = position(first + frame as i64);
        let center = center_at(pos);
        // Preview historically interpolates directly in source space. Export instead
        // subtracts the integer center, then adds the radius before taking the fraction.
        let offset = center - origin - radius as i64;
        if preview {
            (offset as usize, (pos - center as f64).clamp(0.0, 1.0))
        } else {
            let local = radius as f64 + (pos - center as f64);
            (
                (offset + local as i64 - radius as i64) as usize,
                local - local as i64 as f64,
            )
        }
    };
    // On integer downsampling runs, two adjacent frames can share one
    // coefficient traversal. Still compare the actual phases: source offsets,
    // rounding and preview clamping can break the nominal equality.
    let step_frames = step / divisor;
    let pairable = step_frames == step_frames as i64 as f64;
    let mut following = None;
    for (frame, dst) in output
        .chunks_exact_mut((out_width * out_channels) as usize)
        .enumerate()
    {
        let (base, part) = phase(frame);
        let (left, right) = if radius == 0 {
            let [a, b] = decoded[base];
            let [c, d] = decoded[base + 1];
            (a + (c - a) * part as f32, b + (d - b) * part as f32)
        } else if let Some(next) = following.take() {
            next
        } else {
            if part != previous {
                let kernel = &*table.cast::<[f32; 32769]>();
                sum = 0.0;
                for (k, w) in weights.iter_mut().enumerate() {
                    let x = (((k as i32 - radius) as f64 - part) * cutoff).abs() * 1024.0;
                    *w = if x >= 32768.0 {
                        0.0
                    } else {
                        let k = x as u32 as usize;
                        kernel[k] as f64 + (kernel[k + 1] - kernel[k]) as f64 * (x - k as f64)
                    };
                    sum += *w;
                }
                previous = part;
            }
            let (mut l, mut r) = (0.0, 0.0);
            let pair = if pairable && frame + 1 < count as usize {
                let (other, fraction) = phase(frame + 1);
                (part == fraction).then_some(other)
            } else {
                None
            };
            if let Some(other) = pair {
                // Independent accumulators, unchanged tap and encoding order.
                let (mut nl, mut nr) = (0.0, 0.0);
                let windows = decoded[base..].iter().zip(&decoded[other..]);
                for ((&[a, b], &[x, y]), &w) in windows.zip(weights.iter()) {
                    l += a as f64 * w;
                    r += b as f64 * w;
                    nl += x as f64 * w;
                    nr += y as f64 * w;
                }
                following = Some(((nl / sum) as f32, (nr / sum) as f32));
            } else {
                for (&[a, b], &w) in decoded[base..].iter().zip(weights.iter()) {
                    l += a as f64 * w;
                    r += b as f64 * w;
                }
            }
            ((l / sum) as f32, (r / sum) as f32)
        };
        if out_channels == 1 {
            encode(
                dst,
                if channels == 2 {
                    (left + right) * 0.5
                } else {
                    left
                },
            );
        } else {
            let (a, b) = dst.split_at_mut(out_width as usize);
            encode(a, left);
            encode(b, right);
        }
    }
    if pad > 0 {
        decoded.copy_within(pad..pad + n, 0);
    }
    length
}

/// Safety: a private direct buffer holds samples * max(2, width) initialized bytes.
/// PCM8 expands backwards; float contracts forwards. No source outside the trim is read.
pub(super) unsafe fn reverb_pcm_playback(buffer: *mut u8, samples: i32, width: i32) {
    let n = samples as usize;
    if width == 1 {
        for i in (0..n).rev() {
            let high = *buffer.add(i) ^ 128;
            *buffer.add(i * 2) = 0;
            *buffer.add(i * 2 + 1) = high;
        }
    } else {
        for i in 0..n {
            let x = decode(core::slice::from_raw_parts(buffer.add(i * 4), 4), 4);
            encode(core::slice::from_raw_parts_mut(buffer.add(i * 2), 2), x);
        }
    }
}

/// The cache and the rolling timeline use the same duration-independent curve.
/// Kotlin Float.pow widens both operands *after* the single-precision gain.
pub(super) fn shape(raw: f32) -> f32 {
    extern "C" {
        fn pow(x: f64, y: f64) -> f64;
    }
    let signal = (raw - 0.00008) * 3.6;
    if signal <= 0.0 {
        0.0
    } else if signal >= 1.0 {
        1.0
    } else {
        unsafe { pow(signal.into(), 0.28f32.into()) as f32 }
    }
}

/// One whole, little-endian PCM16 probe. Reduce complete vectors then
/// visit any unaligned tail exactly once; -32768 is a full-scale sample.
#[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
fn peak16(bytes: &[u8]) -> u16 {
    #[cfg(target_arch = "aarch64")]
    let (peak, bytes) = unsafe {
        use core::arch::aarch64::*;
        let (chunks, tail) = bytes.as_chunks::<16>();
        let mut peaks = vdupq_n_u16(0);
        for chunk in chunks {
            let samples = vreinterpretq_s16_u8(vld1q_u8(chunk.as_ptr()));
            peaks = vmaxq_u16(peaks, vreinterpretq_u16_s16(vabsq_s16(samples)));
        }
        (vmaxvq_u16(peaks), tail)
    };
    #[cfg(target_arch = "x86_64")]
    let (peak, bytes) = unsafe {
        use core::arch::x86_64::*;
        let (chunks, tail) = bytes.as_chunks::<16>();
        // SSE2 has a signed minimum. Compare negative magnitudes so
        // negating the most negative value does not lose its top bit.
        let zero = _mm_setzero_si128();
        let mut m = zero;
        for chunk in chunks {
            let x = _mm_loadu_si128(chunk.as_ptr().cast());
            m = _mm_min_epi16(m, _mm_min_epi16(x, _mm_sub_epi16(zero, x)));
        }
        m = _mm_min_epi16(m, _mm_srli_si128::<8>(m));
        m = _mm_min_epi16(m, _mm_srli_si128::<4>(m));
        m = _mm_min_epi16(m, _mm_srli_si128::<2>(m));
        ((_mm_cvtsi128_si32(m) as i16).unsigned_abs(), tail)
    };
    bytes.chunks_exact(2).fold(peak, |m, b| m.max(i16::from_le_bytes([b[0], b[1]]).unsigned_abs()))
}

/// Safety: the caller lends a verified, whole-sample probe of at most 512 bytes.
pub(super) unsafe fn reverb_pcm_peak(data: *const u8, len: i32, width: i32) -> f32 {
    if data.is_null()
        || !(1..=512).contains(&len)
        || !matches!(width, 1 | 2 | 4)
        || len & (width - 1) != 0
    {
        return -1.0;
    }
    let bytes = core::slice::from_raw_parts(data, len as usize);
    // Normalize only the peak, not every sample. Widen before taking abs so
    // the negative endpoints (-128, -32768) are representable as positives.
    match width {
        1 => bytes.iter().fold(0, |m, &b| m.max((b as i32 - 128).abs())) as f32 / 128.0,
        2 => {
            // Short mono probes keep the scalar loop; amortize the vector
            // reduction only on the full stereo detail block and larger.
            #[cfg(any(target_arch = "aarch64", target_arch = "x86_64"))]
            if len >= 192 {
                return peak16(bytes) as f32 / 32768.0;
            }
            let peak = bytes.chunks_exact(2).fold(0, |m, b| {
                m.max((i16::from_le_bytes([b[0], b[1]]) as i32).abs())
            });
            peak as f32 / 32768.0
        }
        _ => {
            // Absolute IEEE-754 bits are ordered like nonnegative floats.
            let peak = bytes.chunks_exact(4).fold(0, |m, b| {
                let bits = u32::from_le_bytes([b[0], b[1], b[2], b[3]]) & 0x7fff_ffff;
                if bits < f32::INFINITY.to_bits() {
                    m.max(bits)
                } else {
                    m
                }
            });
            f32::from_bits(peak).min(1.0)
        }
    }
}

#[inline]
fn smooth(t: f32) -> f32 {
    t * t * (3.0 - 2.0 * t)
}

#[inline]
fn scale(frame: &mut [[u8; 2]], gain: f32) {
    for sample in frame {
        *sample = (nearest(i16::from_le_bytes(*sample) as f32 * gain) as i16).to_le_bytes();
    }
}

const WINDOW: i32 = 8;
const BLEND: i32 = 10;

/// Safety: JNI lends one exclusive PCM16 packet and an optional disjoint prior tail.
/// Both are little-endian, unaligned; a partial final frame is never processed.
pub(super) unsafe fn reverb_pcm_edges(
    pcm: *mut u8,
    bytes: i32,
    previous: *const u8,
    previous_bytes: i32,
    channels: i32,
    requested: i32,
    mode: i32,
) -> i32 {
    if !(1..=2).contains(&channels)
        || pcm.is_null()
        || bytes < 0
        || previous_bytes < 0
        || previous_bytes > 0 && previous.is_null()
    {
        return 0;
    }
    // Wire values in ShuttlePcmNative. Unity flags compose; other operations do not.
    const ENTER: i32 = 1;
    const EXIT: i32 = 2;
    const REVERSE: i32 = 4;
    const RELEASE: i32 = 9;
    let ch = channels as usize;
    let frames = bytes as usize / (2 * ch);
    let samples = core::slice::from_raw_parts_mut(pcm.cast::<[u8; 2]>(), frames * ch);
    let edge = (requested.max(0) as usize).min(frames);
    match mode {
        0..=7 => {
            if mode & REVERSE != 0 {
                if ch == 1 {
                    samples.reverse();
                } else {
                    samples.as_chunks_mut::<2>().0.reverse();
                }
            }
            // A short block may be tapered twice. Round the entrance before the exit.
            for side in [ENTER, EXIT] {
                if mode & side == 0 {
                    continue;
                }
                for step in 0..edge {
                    let at = if side == ENTER {
                        step
                    } else {
                        frames - 1 - step
                    };
                    scale(
                        &mut samples[at * ch..(at + 1) * ch],
                        smooth(step as f32 / edge as f32),
                    );
                }
            }
        }
        WINDOW => {
            // Window: unity in the interior. Only the two short edges need work.
            let n = edge.min(frames.div_ceil(2));
            for step in 0..n {
                let gain = smooth(step as f32 / (n - 1).max(1) as f32);
                let last = frames - step - 1;
                scale(&mut samples[step * ch..(step + 1) * ch], gain);
                scale(&mut samples[last * ch..(last + 1) * ch], gain);
            }
        }
        RELEASE => {
            for (step, frame) in samples[(frames - edge) * ch..]
                .chunks_exact_mut(ch)
                .enumerate()
            {
                let t = if edge == 1 {
                    1.0
                } else {
                    step as f32 / (edge - 1) as f32
                };
                scale(frame, 1.0 - smooth(t));
            }
        }
        BLEND => {
            let prior = previous_bytes as usize / (2 * ch);
            let n = if prior == 0 { edge } else { edge.min(prior) };
            let span = if prior == 0 { requested } else { n as i32 };
            let denom = span.wrapping_add(1) as f32;
            // Always use the beginning of a pending tail, even for truncated grains.
            let tail = if prior == 0 {
                &[][..]
            } else {
                core::slice::from_raw_parts(previous.cast::<[u8; 2]>(), n * ch)
            };
            for (step, frame) in samples[..n * ch].chunks_exact_mut(ch).enumerate() {
                let gain = smooth((step + 1) as f32 / denom);
                if prior == 0 {
                    scale(frame, gain);
                    continue;
                }
                for (channel, value) in frame.iter_mut().enumerate() {
                    let old = tail[step * ch + channel];
                    let x = i16::from_le_bytes(old) as f32 * (1.0 - gain)
                        + i16::from_le_bytes(*value) as f32 * gain;
                    *value = (nearest(x) as i16).to_le_bytes();
                }
            }
        }
        _ => return 0,
    }
    1
}

/// Safety: current and prior are exclusive, disjoint, whole-frame PCM16
/// packets owned by one worker. Return the exact byte prefix for AudioTrack.
/// Reuse a same-sized tail only after its final contribution to the blend.
pub(super) unsafe fn publish_grain(
    pcm: *mut u8, bytes: i32, prior: *mut u8, held: i32,
    channels: i32, rate: i32, isolated: bool,
) -> i32 {
    if !(1..=2).contains(&channels) || !(1..=192_000).contains(&rate)
        || pcm.is_null() || (held > 0 && (prior.is_null() || pcm == prior))
    { return 0; }
    let stride = 2 * channels;
    if !(stride..=6913 * stride).contains(&bytes) || bytes % stride != 0
        || !(0..=6913 * stride).contains(&held) || held % stride != 0
    { return 0; }
    let frames = bytes / stride;
    let ms = |n: i32| (rate * n + 500) / 1000;
    // An 8 ms tail, capped at one third of a truncated grain. An isolated
    // packet instead gets both tapers and is sent in full, even at 1–2 frames.
    let keep = ms(8).max(1).min(frames / 3);
    let edge = ms(2).min(keep);
    if isolated || frames <= 2 {
        if held != 0 { return 0; }
        let taper = if frames <= 2 { frames / 2 } else { edge };
        return bytes * reverb_pcm_edges(pcm, bytes, prior, held, channels, taper, WINDOW);
    }
    let body = bytes - keep * stride;
    let overlap = if held == 0 { edge } else { keep };
    if reverb_pcm_edges(pcm, body, prior, held, channels, overlap, BLEND) == 0 { return 0; }
    if held == bytes - body {
        pcm.add(body as usize).copy_to_nonoverlapping(prior, held as usize);
    }
    body
}

/// One run on the cumulative output grid. Exact integer phase until the rate
/// changes; preserve the JVM's fractional carry and operation order across
/// changes. Only the final planning run seals a budget, rewinding the clock
/// with an absolute cut. Emission skips whole runs or trims their prefix,
/// never rescaling the surviving frames to a shorter filter grid.
pub(super) fn next_run(
    cursor: &mut [i64; 8], frames: i64, rate: i32, target: i32, seal_budget: i64,
) -> Option<i64> {
    let [_, seconds, prior, mut whole, active, mut rem, fraction, cut] = *cursor;
    let mut carry = f64::from_bits(fraction as u64);
    let target = i64::from(target);
    let mut rate = i64::from(rate);
    if frames < 0 || rate <= 0 || target <= 0 || seal_budget < 0 || prior < 0 || whole < 0
        || !(0..=i32::MAX as i64).contains(&active) || !(0..active.max(1)).contains(&rem)
        || !(0.0..1.0).contains(&carry) || cut < 0
    {
        return None;
    }
    let duration = f64::from_bits(seconds as u64) + frames as f64 / rate as f64;
    if frames == 0 {
        rate = active;
    } else {
        if active != rate && rem != 0 {
            carry += rem as f64 / active as f64;
            let advance = carry as i64;
            whole = whole.checked_add(advance)?;
            carry -= advance as f64;
            rem = 0;
        }
        // Both factors of the remainder product fit positive signed Int.
        let scaled = (frames % rate) * target;
        let delta = (frames / rate).checked_mul(target)?.checked_add(scaled / rate)?;
        rem += scaled % rate;
        whole = whole.checked_add(delta.checked_add(rem / rate)?)?;
        rem %= rate;
    }
    let round = if carry == 0.0 {
        (rate != 0 && 2 * rem >= rate) as i64
    } else {
        // Half ties go upward. Adding 0.5 first double-rounds the lower neighbour.
        let f = carry + rem as f64 / rate as f64;
        (f >= 0.5) as i64 + (f >= 1.5) as i64
    };
    let boundary = whole.checked_add(round)?;
    if seal_budget > 0 {
        // A fresh seal is also a complete emission plan: [cut, boundary)
        // on the original grid. Never issue that receipt from carried phase.
        let fresh = *cursor == [0; 8];
        *cursor = [0; 8];
        cursor[7] = (boundary - seal_budget).max(0);
        if !fresh { return Some(0); }
        // Negative identifies a complete receipt, even for zero output or zero cut.
        cursor[0] = !cursor[7];
        return Some(boundary);
    }
    let first = (cut - prior).max(0);
    *cursor = [first, duration.to_bits() as i64, boundary, whole, rate, rem, carry.to_bits() as i64, cut];
    Some(if boundary > cut { boundary - prior } else { 0 })
}

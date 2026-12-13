//! Two-pass phase search on a verified source window. The same 48 or fewer
//! interpolation positions are reused across every candidate of both channels.
#[link(name = "m")]
unsafe extern "C" {
    fn sqrt(x: f64) -> f64;
}

#[derive(Clone, Copy, Default)]
struct Tap {
    left: u32,
    right: u32,
    fraction: f64,
    tail: [f64; 2],
}

/// Safety: JNI lends two immutable, little-endian arrays for this call only.
/// Search spans at most +/-4 ms at 96 kHz. No callbacks or heap allocations.
pub(super) unsafe fn reverb_phase_candidate(
    window: *const u8,
    bytes: i32,
    tail: *const u8,
    prior_bytes: i32,
    channels: i32,
    nominal: i32,
    first: i32,
    last: i32,
    grain: i32,
    outputs: i32,
    overlap: i32,
    reverse: i32,
    stride: i32,
) -> i32 {
    if window.is_null()
        || tail.is_null()
        || !(1..=2).contains(&channels)
        || first < 0
        || nominal < first
        || last < nominal
        || last - first > 768
        || !matches!(stride, 4 | 8)
        || overlap < 16
        || overlap > outputs / 3
        || outputs > grain
        || last > bytes / (2 * channels) - grain
        || overlap > prior_bytes / (2 * channels)
    {
        return -1;
    }
    let pcm = core::slice::from_raw_parts(window.cast::<[u8; 2]>(), bytes as usize / 2);
    let prior = core::slice::from_raw_parts(tail.cast::<[u8; 2]>(), prior_bytes as usize / 2);
    let ch = channels as usize;
    let count = overlap.min(48) as usize;
    let n = count as f64;
    let mut taps = [Tap::default(); 48];
    let taps = &mut taps[..count];
    let mut sum = [0.0; 2];
    let mut power = [0.0; 2];
    let span = (grain - 1) as f64;
    // Exactly floor(point * (overlap - 1) / (count - 1)), avoiding 48 divides.
    let steps = count as i32 - 1;
    let distance = overlap - 1;
    let (advance, remainder) = (distance / steps, distance % steps);
    let (mut frame, mut error) = (0, 0);
    for tap in taps.iter_mut() {
        // Multiplication before division is observable at the shift tie threshold.
        let (base, fraction) = if grain == outputs && grain <= 6913 {
            (
                if reverse == 0 {
                    frame
                } else {
                    grain - 1 - frame
                },
                0.0,
            )
        } else {
            let source = frame as f64 * span / (outputs - 1) as f64;
            let position = if reverse == 0 { source } else { span - source };
            let base = (position as i32).clamp(0, grain - 1);
            (base, position - base as f64)
        };
        tap.left = (base * channels) as u32;
        tap.right = ((base + 1).min(grain - 1) * channels) as u32;
        tap.fraction = fraction;
        let mut read = |c: usize| {
            let a = i16::from_le_bytes(prior[frame as usize * ch + c]) as f64;
            tap.tail[c] = a;
            sum[c] += a;
            power[c] += a * a;
        };
        read(0);
        if ch == 2 {
            read(1);
        }
        frame += advance;
        error += remainder;
        if error >= steps {
            error -= steps;
            frame += 1;
        }
    }
    for c in 0..ch {
        power[c] = (power[c] - sum[c] * sum[c] / n).max(0.0);
    }
    let floor = n * 32.0 * 32.0;
    let score = |start: i32, c: usize| {
        let origin = start as usize * ch + c;
        let (mut bb, mut ab, mut b_sum) = (0.0, 0.0, 0.0);
        for tap in taps.iter() {
            let x = i16::from_le_bytes(pcm[origin + tap.left as usize]) as f64;
            let y = i16::from_le_bytes(pcm[origin + tap.right as usize]) as f64;
            let b = x + (y - x) * tap.fraction;
            bb += b * b;
            ab += tap.tail[c] * b;
            b_sum += b;
        }
        let variance = (bb - b_sum * b_sum / n).max(0.0);
        // Matched silence is neutral. One-sided silence invalidates the shift.
        if power[c] < floor && variance < floor {
            return 2.0;
        }
        if power[c] < floor || variance < floor {
            return f64::NAN;
        }
        (ab - sum[c] * b_sum / n) / sqrt(power[c] * variance)
    };
    let mut base = [2.0; 2];
    for (c, value) in base[..ch].iter_mut().enumerate() {
        *value = score(nominal, c);
        if !value.is_finite() {
            return nominal;
        }
    }
    let baseline = base[0].min(base[1]);
    if baseline > 0.98 {
        return nominal;
    }
    let mut best = nominal;
    let mut best_score = baseline;
    for pass in 0..2 {
        let (mut pos, end, step) = if pass == 0 {
            (first, last, stride)
        } else {
            (first.max(best - stride + 1), last.min(best + stride - 1), 1)
        };
        loop {
            let mut value: f64 = 2.0;
            for (c, &reference) in base[..ch].iter().enumerate() {
                let candidate = score(pos, c);
                if !candidate.is_finite()
                    || (reference == 2.0) != (candidate == 2.0)
                    || candidate < reference
                {
                    value = -2.0;
                    break;
                }
                value = value.min(candidate);
            }
            if value > best_score + 1e-6
                || (value - best_score).abs() <= 1e-6
                    && pos.abs_diff(nominal) < best.abs_diff(nominal)
            {
                best = pos;
                best_score = value;
            }
            if pos == end {
                break;
            }
            pos = (pos + step).min(end);
        }
    }
    if best_score < 0.85 || best_score - baseline < 0.1 {
        nominal
    } else {
        best
    }
}

#[derive(Clone, Copy)]
struct Correlation {
    sum: [i64; 2],
    power: [i64; 2],
    cross: i64,
    min: [i16; 2],
    max: [i16; 2],
}

impl Correlation {
    const EMPTY: Self = Self {
        sum: [0; 2], power: [0; 2], cross: 0,
        min: [i16::MAX; 2], max: [i16::MIN; 2],
    };

    // An overlap is at most 2304 frames. All PCM16 products and sums remain
    // exactly representable on conversion to f64, including signed minima.
    fn push(&mut self, a: i16, b: i16) {
        for (i, x) in [a, b].into_iter().enumerate() {
            self.min[i] = self.min[i].min(x);
            self.max[i] = self.max[i].max(x);
            self.sum[i] += i64::from(x);
            self.power[i] += i64::from(x) * i64::from(x);
        }
        self.cross += i64::from(a) * i64::from(b);
    }

    fn coherent(&self, n: f64) -> bool {
        let sum = self.sum.map(|v| v as f64);
        let mean = sum.map(|v| v / n);
        let variance = [0, 1].map(|i| (self.power[i] as f64 - sum[i] * mean[i]).max(0.0));
        let floor = n * 32.0 * 32.0;
        if variance[0] < floor || variance[1] < floor {
            return variance[0] < floor && variance[1] < floor;
        }
        for i in 0..2 {
            let peak = (self.min[i] as f64 - mean[i]).abs().max((self.max[i] as f64 - mean[i]).abs());
            if peak * peak * n > 9.0 * variance[i] { return false; }
        }
        let covariance = self.cross as f64 - sum[0] * mean[1];
        covariance / unsafe { sqrt(variance[0] * variance[1]) } >= 0.98
    }
}

/// Final attack and correlation gate on the same rounded PCM as the renderer.
/// Every channel must agree; one quiet channel cannot mask a transient in another.
pub(super) fn coherent_prefix(
    tail: &[[u8; 2]], candidate: &[[u8; 2]], channels: usize, mut admit: impl FnMut() -> bool,
) -> bool {
    if !(1..=2).contains(&channels) || tail.len() != candidate.len()
        || tail.len() % channels != 0 || !(16..=2304).contains(&(tail.len() / channels))
    { return false; }
    let mut lanes = [Correlation::EMPTY; 2];
    for (a, b) in tail.chunks(128 * channels).zip(candidate.chunks(128 * channels)) {
        if !admit() { return false; }
        for (left, right) in a.chunks_exact(channels).zip(b.chunks_exact(channels)) {
            for i in 0..channels {
                lanes[i].push(i16::from_le_bytes(left[i]), i16::from_le_bytes(right[i]));
            }
        }
    }
    lanes[..channels].iter().all(|lane| lane.coherent((tail.len() / channels) as f64))
}

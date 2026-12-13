//! UI-only analyzer. Allocate once per attached owner, not on the capture path.
//! Caller passes the admitted read slice; epoch and frame metadata stay with the owner.
//! No retained PCM, thread, callbacks, or heap allocations. Android links libm.
use core::{
    array,
    f64::consts::{LN_10, PI},
};

const N: usize = 256;
const B: usize = 8;
const FLOOR: f32 = 0.00055;

#[link(name = "m")]
unsafe extern "C" {
    fn sqrt(x: f64) -> f64;
    fn sqrtf(x: f32) -> f32;
    fn sin(x: f64) -> f64;
    fn cos(x: f64) -> f64;
    fn exp(x: f64) -> f64;
    fn log(x: f64) -> f64;
    fn log10(x: f64) -> f64;
    fn pow(x: f64, y: f64) -> f64;
}

#[derive(Default)]
struct Filter {
    low: f32,
    second: f32,
    out: f32,
    started: bool,
}
impl Filter {
    fn sample(&mut self, input: f32, hp: f32, lp: f32) -> f32 {
        if !self.started {
            self.low = input;
            self.started = true;
        }
        self.low += hp * (input - self.low);
        let high = input - self.low;
        self.second += hp * (high - self.second);
        self.out += lp * (high - self.second - self.out);
        self.out
    }
}

fn gain(f: f64) -> f32 {
    let f2 = f * f;
    let k = 12200.0 * 12200.0;
    let ratio = k * f2 * f2
        / ((f2 + 20.6 * 20.6)
            * unsafe { sqrt((f2 + 107.7 * 107.7) * (f2 + 737.9 * 737.9)) }
            * (f2 + k));
    let db = 2.0 + 20.0 * unsafe { log10(ratio) };
    (unsafe { pow(10.0, db / 20.0) } as f32).clamp(0.08, 1.15)
}

fn decode(b: &[u8]) -> f32 {
    match b {
        [v] => (*v as f32 - 128.0) / 128.0,
        [x, y] => i16::from_ne_bytes([*x, *y]) as f32 / 32768.0,
        [x, y, z, w] => {
            let v = f32::from_ne_bytes([*x, *y, *z, *w]);
            if v.is_finite() {
                v.clamp(-1.0, 1.0)
            } else {
                0.0
            }
        }
        _ => 0.0,
    }
}

pub struct Analyzer {
    re: [f32; N],
    im: [f32; N],
    window: [f32; N],
    twiddle: [(f32, f32); N / 2],
    layout: [(usize, usize, f32); B],
    spectral_rate: usize,
    filters: [Filter; 2],
    rate: usize,
    hp: f32,
    lp: f32,
    right_active: bool,
    activity: f32,
    candidate: f32,
    background: f64,
    floor: f32,
}

impl Default for Analyzer {
    fn default() -> Self {
        Self {
            re: [0.; N],
            im: [0.; N],
            window: array::from_fn(|i| {
                (0.5 - 0.5 * unsafe { cos(2.0 * PI * i as f64 / 255.0) }) as f32
            }),
            twiddle: array::from_fn(|i| {
                let arg = -2.0 * PI * i as f64 / N as f64;
                unsafe { (cos(arg) as f32, sin(arg) as f32) }
            }),
            layout: [(0, 0, 0.); B],
            spectral_rate: 0,
            filters: Default::default(),
            rate: 0,
            hp: 0.,
            lp: 0.,
            right_active: false,
            activity: 0.,
            candidate: 0.,
            background: 0.,
            floor: FLOOR,
        }
    }
}

impl Analyzer {
    pub fn reset(&mut self) {
        // Force lazy filter reset on the next nonempty read, retaining immutable tables.
        self.rate = 0;
        self.activity = 0.;
        self.candidate = 0.;
        self.background = 0.;
        self.floor = FLOOR;
        self.re.fill(0.);
        self.im.fill(0.);
    }

    /// Returns activity followed by eight bins. Native PCM width is 1, 2 or 4 bytes.
    /// Matches EMPTY for an incomplete frame without advancing state. Rejects invalid widths.
    pub fn analyze(
        &mut self,
        pcm: &[u8],
        width: usize,
        channels: i32,
        rate: i32,
    ) -> Option<[f32; B + 1]> {
        if !matches!(width, 1 | 2 | 4) {
            return None;
        }
        let channels = channels.max(1) as usize;
        let frame_size = width.checked_mul(channels)?;
        let frames = pcm.len() / frame_size;
        if frames == 0 {
            return Some([0.; B + 1]);
        }
        // The existing admission bound is 768 KiB. Avoid overflow on arbitrary slices.
        frames.checked_mul(B)?;
        let rate = if rate > 0 { rate as usize } else { 48000 };
        if self.rate != rate {
            self.rate = rate;
            self.hp = (1.0 - unsafe { exp(-2.0 * PI * 220.0 / rate as f64) }) as f32;
            self.lp = (1.0 - unsafe { exp(-2.0 * PI * 4000.0 / rate as f64) }) as f32;
            self.filters = Default::default();
            self.right_active = false;
        }
        self.right_active |= channels == 2;
        let group = (rate / 48000).clamp(1, frames);
        let nfft = (frames / group).min(N);
        let first = frames - nfft * group;
        let mut slot = (N - nfft) / 2;
        let mut remaining = group;
        self.re.fill(0.);
        self.im.fill(0.);
        let mut envelope = [0f32; B];
        let mut counts = [0usize; B];
        let mut power = [0f64; 2];
        let mut prefix = [0f64; 2];
        let mut pair = [0f32; 2];
        for (i, frame) in pcm.chunks_exact(frame_size).enumerate() {
            let (l, r) = match channels {
                1 => (decode(frame), 0.),
                2 => (decode(&frame[..width]), decode(&frame[width..])),
                _ => (
                    (frame.chunks_exact(width).map(decode).fold(0., |a, b| a + b)
                        / channels as f32)
                        .clamp(-1., 1.),
                    0.,
                ),
            };
            let l = self.filters[0].sample(l, self.hp, self.lp);
            let r = if self.right_active {
                self.filters[1].sample(r, self.hp, self.lp)
            } else {
                0.
            };
            if i == first {
                prefix = power;
            }
            // JVM multiplies in f32 before accumulating into f64.
            power[0] += (l * l) as f64;
            power[1] += (r * r) as f64;
            let bin = i * B / frames;
            envelope[bin] += l.abs().max(r.abs());
            counts[bin] += 1;
            if i >= first {
                pair[0] += l;
                pair[1] += r;
                remaining -= 1;
                if remaining == 0 {
                    let scale = self.window[slot] / group as f32;
                    self.re[slot] = pair[0] * scale;
                    self.im[slot] = pair[1] * scale;
                    slot += 1;
                    remaining = group;
                    pair = [0.; 2];
                }
            }
        }
        let dominant = usize::from(power[1] > power[0]);
        let rms = unsafe { sqrt(power[dominant] / frames as f64) } as f32;
        let tail =
            unsafe { sqrt((power[dominant] - prefix[dominant]) / (frames - first) as f64) } as f32;
        let seconds = frames as f64 / rate as f64;
        let gate = self.floor * 1.25 + 0.00005;
        let target = if rms > gate {
            self.fft();
            let db = (20.0 * unsafe { log((rms / gate) as f64) } / LN_10) as f32;
            (db / 30.0).clamp(0., 1.)
        } else {
            0.
        };
        let stable =
            self.candidate > 0. && rms >= self.candidate * 0.75 && rms <= self.candidate * 1.33;
        if !stable {
            self.background = 0.;
        }
        self.background = if rms > gate && tail >= rms * 0.75 && self.diffuse(nfft, dominant == 1) {
            (self.background + seconds.min(0.02)).min(0.12)
        } else {
            (self.background - 2.0 * seconds).max(0.)
        };
        let mix = |period| (1.0 - unsafe { exp(-seconds / period) }) as f32;
        self.candidate = if stable {
            self.candidate + (rms - self.candidate) * mix(0.1)
        } else {
            rms
        };
        if rms > 0. && (rms <= gate || self.background >= 0.12) {
            let level = if rms > gate { rms.min(tail) } else { rms };
            self.floor += (level.clamp(FLOOR, 0.02) - self.floor) * mix(0.5);
        }
        self.activity +=
            (target - self.activity) * mix(if target > self.activity { 0.003 } else { 0.045 });
        let mut output = [0.; B + 1];
        output[0] = self.activity;
        if target > 0. {
            self.layout_for(rate / group);
            let mut strongest = 0f32;
            for (i, &(start, end, weight)) in self.layout.iter().enumerate() {
                let mut total = 0.;
                for bin in start..end {
                    let (x, y) = (self.re[bin], self.im[bin]);
                    total += if self.right_active {
                        let (a, b) = (self.re[N - bin], self.im[N - bin]);
                        let (l, m, r, s) =
                            ((x + a) * 0.5, (y - b) * 0.5, (y + b) * 0.5, (a - x) * 0.5);
                        (l * l + m * m).max(r * r + s * s)
                    } else {
                        x * x + y * y
                    };
                }
                let spec = unsafe { sqrtf(total / (end - start) as f32) } / 128.;
                let shape = (spec * weight).max(envelope[i] / counts[i].max(1) as f32 * 0.25);
                output[i + 1] = shape;
                strongest = strongest.max(shape);
            }
            if strongest > 0. {
                for x in &mut output[1..] {
                    *x /= strongest;
                }
            }
        }
        Some(output)
    }

    fn layout_for(&mut self, rate: usize) {
        if self.spectral_rate == rate {
            return;
        }
        self.spectral_rate = rate;
        let upper = (10000 * N / rate).clamp(2, 53);
        self.layout = array::from_fn(|i| {
            let start = 1 + i * (upper - 1) / B;
            let end = (1 + (i + 1) * (upper - 1) / B).clamp(start + 1, upper + 1);
            let center = (start + end - 1) as f32 * 0.5 * rate as f32 / N as f32;
            (start, end, gain(center as f64))
        });
    }

    fn diffuse(&self, frames: usize, right: bool) -> bool {
        let mut total = 0.;
        let mut strongest = 0f32;
        let (mut older, mut previous) = (0., 0.);
        for b in (1..N / 2).step_by(N.div_ceil(frames)) {
            let (x, y) = (self.re[b], self.im[b]);
            let (re, im) = if !self.right_active {
                (x, y)
            } else if right {
                (y + self.im[N - b], self.re[N - b] - x)
            } else {
                (x + self.re[N - b], y - self.im[N - b])
            };
            let p = re * re + im * im;
            total += p;
            strongest = strongest.max(older + previous + p);
            older = previous;
            previous = p;
        }
        total > 0. && strongest < total * 0.55
    }

    fn fft(&mut self) {
        for i in 0..N {
            let j = (i as u8).reverse_bits() as usize;
            if j > i {
                self.re.swap(i, j);
                self.im.swap(i, j);
            }
        }
        let mut len = 2;
        while len <= N {
            for (re, im) in self
                .re
                .chunks_exact_mut(len)
                .zip(self.im.chunks_exact_mut(len))
            {
                for j in 0..len / 2 {
                    let k = j + len / 2;
                    let (c, s) = self.twiddle[j * (N / len)];
                    let x = c * re[k] - s * im[k];
                    let y = c * im[k] + s * re[k];
                    re[k] = re[j] - x;
                    im[k] = im[j] - y;
                    re[j] += x;
                    im[j] += y;
                }
            }
            len *= 2;
        }
    }
}

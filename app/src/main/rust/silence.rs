//! Per-window silence DSP. The caller owns one reusable aligned direct arena.
//! Keep double operation order stable: decisions use strict power comparisons.
use core::{f64::consts::PI, slice};

#[link(name = "m")]
unsafe extern "C" {
    fn cos(x: f64) -> f64;
    fn sin(x: f64) -> f64;
    fn sqrt(x: f64) -> f64;
    fn atan2(y: f64, x: f64) -> f64;
    fn ceil(x: f64) -> f64;
}

#[derive(Clone, Copy, Default)]
struct Fit {
    energy: f64,
    power: f64,
    c: f64,
    s: f64,
}

struct Window<'a> {
    n: usize,
    frames: usize,
    rate: f64,
    pad: usize,
    mean: f64,
    weights: &'a [f64],
    samples: &'a mut [f64],
    gain: f64,
    shift: f64,
    rc: f64,
    rs: f64,
    edges: usize,
}

// Each vector lane is an independent sum, not a horizontal reduction. Keep
// every add in sample order and keep the rotor off fused multiply-add.
#[cfg(any(target_arch = "x86_64", target_arch = "aarch64"))]
fn fit_sums(weights: &[f64], weighted: &[f64], _mean: f64, dc: f64, ds: f64) -> [f64; 7] {
    #[cfg(target_arch = "aarch64")]
    use core::arch::aarch64::{
        vaddq_f64 as add, vdupq_n_f64 as splat, vextq_f64, vgetq_lane_f64, vld1q_f64,
        vmulq_f64 as mul,
    };
    #[cfg(target_arch = "x86_64")]
    use core::arch::x86_64::{
        _mm_add_pd as add, _mm_cvtsd_f64 as low, _mm_mul_pd as mul, _mm_set1_pd as splat,
        _mm_setr_pd as pair, _mm_shuffle_pd,
    };
    unsafe {
        #[cfg(target_arch = "x86_64")]
        let (pair, flip) = (pair, |v| _mm_shuffle_pd::<1>(v, v));
        #[cfg(target_arch = "aarch64")]
        let (pair, flip) = (|a, b| vld1q_f64([a, b].as_ptr()), |v| vextq_f64::<1>(v, v));
        #[cfg(target_arch = "aarch64")]
        let low = |v| vgetq_lane_f64::<0>(v);
        let (dc, ds) = (splat(dc), pair(-ds, ds));
        let mut phase = pair(1., 0.);
        let (mut variance, mut totals, mut products) = (splat(0.), splat(0.), splat(0.));
        let mut cross = 0.;
        for (&w, &weighted) in weights.iter().zip(weighted) {
            let phases = mul(splat(w), phase);
            let reversed = flip(phase);
            variance = add(variance, mul(phases, phase));
            cross += low(mul(phases, reversed));
            totals = add(totals, phases);
            products = add(products, mul(splat(weighted), phase));
            phase = add(mul(phase, dc), mul(reversed, ds));
        }
        [
            low(variance),
            low(flip(variance)),
            cross,
            low(totals),
            low(flip(totals)),
            low(products),
            low(flip(products)),
        ]
    }
}

#[cfg(not(any(target_arch = "x86_64", target_arch = "aarch64")))]
fn fit_sums(weights: &[f64], samples: &[f64], mean: f64, dc: f64, ds: f64) -> [f64; 7] {
    let (mut c, mut s) = (1., 0.);
    let [mut cc, mut ss, mut cs, mut sc, mut sn, mut xc, mut xs] = [0.; 7];
    for (&w, &sample) in weights.iter().zip(samples) {
        let v = sample - mean;
        cc += w * c * c;
        ss += w * s * s;
        cs += w * c * s;
        sc += w * c;
        sn += w * s;
        xc += w * v * c;
        xs += w * v * s;
        (c, s) = (c * dc - s * ds, s * dc + c * ds);
    }
    [cc, ss, cs, sc, sn, xc, xs]
}

impl Window<'_> {
    fn response(&self, x: f64) -> f64 {
        let d = |v: f64| {
            if v.abs() < 1e-8 {
                self.frames as f64
            } else {
                unsafe {
                    sin(PI * self.frames as f64 * v / self.n as f64) / sin(PI * v / self.n as f64)
                }
            }
        };
        let lo = d(x - self.shift);
        let hi = d(x + self.shift);
        let a = 0.5 * d(x) + 0.25 * self.rc * (lo + hi);
        let b = 0.25 * self.rs * (lo - hi);
        unsafe { sqrt(a * a + b * b) }
    }

    // Least squares on the same Hann observation as the interior FFT, including DC.
    #[cfg_attr(any(target_arch = "x86_64", target_arch = "aarch64"), inline(never))]
    fn fit(&self, hz: f64, mean: f64, centered: f64) -> Fit {
        let angle = 2. * PI * hz / self.rate;
        let (dc, ds) = unsafe { (cos(angle), sin(angle)) };
        let [mut cc, mut ss, mut cs, sc, sn, mut xc, mut xs] =
            fit_sums(self.weights, self.samples, mean, dc, ds);
        cc -= sc * sc / self.gain;
        ss -= sn * sn / self.gain;
        cs -= sc * sn / self.gain;
        xc -= centered * sc / self.gain;
        xs -= centered * sn / self.gain;
        let det = cc * ss - cs * cs;
        let condition = det / ((cc + ss) * (cc + ss));
        if !condition.is_finite() || condition <= 1e-12 {
            return Fit::default();
        }
        let c = (xc * ss - xs * cs) / det;
        let s = (xs * cc - xc * cs) / det;
        Fit {
            energy: c * xc + s * xs,
            power: c * c + s * s,
            c,
            s,
        }
    }

    // Half-bin search, followed by bounded golden-section refinement.
    fn edge(&self, low: bool, mean: f64, energy: f64, centered: f64) -> Option<(f64, Fit, bool)> {
        let fit = |hz| self.fit(hz, mean, centered);
        let width = self.rate / self.n as f64;
        let band = (self.edges + 1) as f64 * width;
        let start = if low { 0.1 } else { self.rate / 2. - band };
        let span = if low { band } else { self.rate / 2. - 0.00001 } - start;
        let segments = (unsafe { ceil(span / (width / 2.)) } as usize).max(1);
        let at = |i: usize| start + span * i as f64 / segments as f64;
        let (mut best, mut high) = (0usize, -1.);
        for i in 0..=segments {
            let e = fit(at(i)).energy;
            if e > high {
                best = i;
                high = e
            }
        }
        let (mut left, mut right) = (at(best.saturating_sub(1)), at((best + 1).min(segments)));
        let ratio = 0.6180339887498949;
        let mut a = right - ratio * (right - left);
        let mut b = left + ratio * (right - left);
        let (mut fa, mut fb) = (fit(a), fit(b));
        for _ in 0..32 {
            if fa.energy > fb.energy {
                right = b;
                b = a;
                fb = fa;
                a = right - ratio * (right - left);
                fa = fit(a);
            } else {
                left = a;
                a = b;
                fa = fb;
                b = left + ratio * (right - left);
                fb = fit(b);
            }
        }
        let (mut hz, mut f) = if fa.energy > fb.energy {
            (a, fa)
        } else {
            (b, fb)
        };
        let explained = f.energy;
        if explained <= 0. || !f.power.is_finite() {
            return None;
        }
        if low && hz < 20. {
            let endpoint = fit(20.);
            let uncertainty = 9. * (energy - explained).max(0.) / (self.frames - 3) as f64;
            if explained - endpoint.energy <= uncertainty {
                hz = 20.;
                f = endpoint;
            }
        }
        if !low {
            let span = (PI - 2. * PI * hz / self.rate) * (self.frames - 1) as f64;
            if span < PI {
                let phase = unsafe { atan2(f.s, f.c) };
                if unsafe { ceil(phase / PI) } * PI - phase > span {
                    let end = unsafe { f.c * cos(span) - f.s * sin(span) };
                    f.power = (f.c * f.c).max(end * end);
                }
            }
        }
        Some((hz, f, explained >= energy * (1. - 1e-10)))
    }

    fn residual(
        &self,
        hz: f64,
        f: Fit,
        fitted: &mut [f64],
        bins: core::ops::RangeInclusive<usize>,
        edge: &[(f64, f64)],
        out: &mut Spectrum,
    ) {
        let angle = 2. * PI * hz / self.rate;
        let (dc, ds) = unsafe { (cos(angle), sin(angle)) };
        let sum = unsafe { sin(self.frames as f64 * angle / 2.) / sin(angle / 2.) };
        let phase = (self.frames - 1) as f64 * angle / 2.;
        let mean = unsafe { sum * (f.c * cos(phase) + f.s * sin(phase)) / self.frames as f64 };
        let (mut c, mut s) = (1., 0.);
        let fitted = &mut fitted[..self.frames];
        for (y, &w) in fitted.iter_mut().zip(self.weights) {
            *y = (f.c * c + f.s * s - mean) * w;
            (c, s) = (c * dc - s * ds, s * dc + c * ds);
        }
        let scale = 4. / (self.gain * self.gain);
        let hz_per_bin = self.rate / self.n as f64;
        for (bin, &(re, im)) in bins.zip(edge) {
            let angle = -2. * PI * bin as f64 / self.n as f64;
            let (dc, ds) = unsafe { (cos(angle), sin(angle)) };
            let phase = angle * self.pad as f64;
            (c, s) = unsafe { (cos(phase), sin(phase)) };
            let (mut x, mut y) = (0., 0.);
            for &v in fitted.iter() {
                x += v * c;
                y += v * s;
                (c, s) = (c * dc - s * ds, s * dc + c * ds);
            }
            let (re, im) = (re - x, im - y);
            out.p[bin] = (re * re + im * im)
                * if bin == self.n / 2 {
                    scale * 0.25
                } else {
                    scale
                };
            out.hz[bin] = bin as f64 * hz_per_bin;
        }
    }

    fn calibrate(&mut self, raw: &mut [f64], edges: &Edges, out: &mut Spectrum) {
        // Edge eligibility is the final consumer of the raw FFT powers.
        // Each residual overwrites its entire fitted prefix before reading it.
        let ny = self.n / 2;
        let low = raw[1..=self.edges].iter().any(|&v| v > raw[self.edges + 1]);
        let high = self.rate as usize / 2 <= 20000
            && raw[ny - self.edges + 1..=ny]
                .iter()
                .any(|&v| v > raw[ny - self.edges]);
        if !low && !high {
            return;
        }
        let mut sum = 0.;
        for (&w, &v) in self.weights.iter().zip(self.samples.iter()) {
            sum += w * v
        }
        let mean = sum / self.gain;
        let (mut energy, mut centered) = (0., 0.);
        // FFT and boundary statistics are complete. Reuse the private decoded
        // lane for weighted deviation, preserving the original accumulation order.
        for (&w, sample) in self.weights.iter().zip(self.samples.iter_mut()) {
            let v = *sample - mean;
            let weighted = w * v;
            energy += weighted * v;
            centered += weighted;
            if cfg!(any(target_arch = "x86_64", target_arch = "aarch64")) {
                *sample = weighted;
            }
        }
        if energy <= 1e-24 {
            return;
        }
        for (index, active) in [low, high].into_iter().enumerate() {
            if !active {
                continue;
            }
            let Some((hz, f, isolated)) = self.edge(index == 0, mean, energy, centered) else {
                continue;
            };
            if isolated {
                out.fp.fill(0.);
                out.p[1..].fill(0.);
            } else {
                let bins = if index == 0 {
                    1..=self.edges
                } else {
                    ny - self.edges..=ny
                };
                self.residual(hz, f, raw, bins, &edges[index], out);
            }
            out.fp[index] = f.power;
            out.fh[index] = if (hz - 20.).abs() < 0.0001 { 20. } else { hz };
            if isolated {
                break;
            }
        }
    }

    fn analyze(&mut self, twiddle: &[f64], re: &mut [f64], mut out: Spectrum) {
        let n = self.n;
        let ny = n / 2;
        if self.frames < n {
            re.fill(0.)
        }
        for (i, (&v, &w)) in self.samples.iter().zip(self.weights).enumerate() {
            let index = (i + self.pad).reverse_bits() >> (usize::BITS - n.trailing_zeros());
            re[index] = (v - self.mean) * w;
        }
        // The two uncommitted result lanes are exactly one imaginary FFT
        // lane when their spare final bins are excluded. Only the last
        // butterfly spans the split; its sole upper result is Nyquist.
        fft(re, &mut out.p[..ny], &mut out.hz[..ny], twiddle);
        out.p[ny] = out.hz[0];

        // Interpolation overwrites the complex inputs. Only the residuals
        // need original bins, at most four at DC and five at Nyquist.
        let mut edges: Edges = [[(0., 0.); 5]; 2];
        if self.frames >= ny {
            for (dst, bins) in edges.iter_mut().zip([1..=self.edges, ny - self.edges..=ny]) {
                for (item, bin) in dst.iter_mut().zip(bins) {
                    *item = (re[bin], out.p[bin]);
                }
            }
        }
        let scale = 4. / (self.gain * self.gain);
        let raw = &mut re[..=ny];
        for (i, (x, &y)) in raw.iter_mut().zip(out.p.iter()).enumerate() {
            *x = (*x * *x + y * y)
                * if i == 0 || i == ny {
                    scale * 0.25
                } else {
                    scale
                };
        }
        let response_gain = if self.frames < n {
            self.response(0.)
        } else {
            1.
        };
        // n is a power of two. Scaling the integer rate first is exact and
        // yields the same rounded bin coordinates for these normal, finite values.
        let hz_per_bin = self.rate / n as f64;
        let error = hz_per_bin / (n - 1) as f64;
        for i in 0..=ny {
            let mut power = raw[i];
            let mut hz = i as f64 * hz_per_bin;
            if self.frames >= ny
                && (2..ny - 1).contains(&i)
                && power > 0.
                && power >= raw[i - 1]
                && power >= raw[i + 1]
            {
                let (left, middle, right) =
                    unsafe { (sqrt(raw[i - 1]), sqrt(power), sqrt(raw[i + 1])) };
                let delta = if self.frames == n {
                    (2. * (right - left) / (left + 2. * middle + right)).clamp(-0.5, 0.5)
                } else {
                    let (mut lo, mut hi) = (-0.5, 0.5);
                    for _ in 0..16 {
                        let mid = (lo + hi) / 2.;
                        if right * self.response(1. + mid) > left * self.response(1. - mid) {
                            lo = mid
                        } else {
                            hi = mid
                        }
                    }
                    (lo + hi) / 2.
                };
                let x = delta.abs();
                let gain = if self.frames < n {
                    self.response(delta) / response_gain
                } else if x < 1e-8 {
                    1.
                } else {
                    unsafe { sin(PI * x) / (PI * x * (1. - x * x)) }
                };
                power /= gain * gain;
                hz = (i as f64 + delta) * hz_per_bin;
                if hz > 20000. && hz - 20000. <= error {
                    hz = 20000.
                }
                if hz < 20. && 20. - hz <= error {
                    hz = 20.
                }
            }
            out.p[i] = power;
            out.hz[i] = hz;
        }
        if self.frames >= ny {
            self.calibrate(re, &edges, &mut out)
        }
    }
}

// ceil(2n / frames) <= 4 for every calibrated window (frames >= n/2).
type Edges = [[(f64, f64); 5]; 2];

struct Spectrum<'a> {
    p: &'a mut [f64],
    hz: &'a mut [f64],
    fp: &'a mut [f64],
    fh: &'a mut [f64],
}

#[cfg(any(target_arch = "x86_64", target_arch = "aarch64"))]
fn butterfly_pairs<const BOTH: bool>(
    ra: &mut [f64],
    rb: &mut [f64],
    ia: &mut [f64],
    ib: &mut [f64],
    twiddle: &[f64],
    step: usize,
) {
    #[cfg(target_arch = "aarch64")]
    use core::arch::aarch64::{
        vaddq_f64 as add, vld1q_f64 as load, vmulq_f64 as mul, vst1q_f64 as store, vsubq_f64 as sub,
    };
    #[cfg(target_arch = "x86_64")]
    use core::arch::x86_64::{
        _mm_add_pd as add, _mm_loadu_pd as load, _mm_mul_pd as mul, _mm_setr_pd as pair,
        _mm_storeu_pd as store, _mm_sub_pd as sub,
    };
    let step = 2 * step;
    assert_eq!(ra.len(), rb.len());
    assert_eq!(ra.len(), ia.len());
    assert_eq!(ra.len(), ib.len());
    assert!(ra.len() >= 2 && ra.len() % 2 == 0 && (ra.len() - 1) * step + 1 < twiddle.len());
    // All four slices have paired elements and the asserted extent covers
    // the final two complex twiddles. Buffers come from disjoint FFT halves.
    unsafe {
        #[cfg(target_arch = "aarch64")]
        let pair = |a, b| load([a, b].as_ptr());
        for j in (0..ra.len()).step_by(2) {
            let k = j * step;
            let tw = twiddle.as_ptr().add(k);
            let c = pair(*tw, *tw.add(step));
            let s = pair(*tw.add(1), *tw.add(step + 1));
            let ap = ra.as_mut_ptr().add(j);
            let bp = rb.as_mut_ptr().add(j);
            let ip = ia.as_mut_ptr().add(j);
            let jp = ib.as_mut_ptr().add(j);
            let a = load(ap);
            let b = load(bp);
            let i = load(ip);
            let j = load(jp);
            let x = sub(mul(c, b), mul(s, j));
            let y = add(mul(c, j), mul(s, b));
            if BOTH {
                store(bp, sub(a, x));
                store(jp, sub(i, y));
            }
            store(ap, add(a, x));
            store(ip, add(i, y));
        }
    }
}

fn fft_half(re: &mut [f64], im: &mut [f64], twiddle: &[f64]) {
    // The input is real. Start adjacent butterflies together and initialize
    // imaginary lanes as their first complex values instead of clearing them.
    let k = re.len();
    let c0 = twiddle[0];
    let s0 = twiddle[1];
    let c1 = twiddle[k];
    let s1 = twiddle[k + 1];
    for (r, i) in re
        .as_chunks_mut::<4>()
        .0
        .iter_mut()
        .zip(im.as_chunks_mut::<4>().0)
    {
        let [a, b, c, d] = *r;
        let (b, d) = (b + 0., d + 0.);
        let (ar0, ar1, br0, br1) = (a + b, a - b, c + d, c - d);
        // Keep the original zero products and add/subtract order for signed zeros.
        let (x0, y0) = (c0 * br0 - s0 * 0., c0 * 0. + s0 * br0);
        let (x1, y1) = (c1 * br1 - s1 * 0., c1 * 0. + s1 * br1);
        *r = [ar0 + x0, ar1 + x1, ar0 - x0, ar1 - x1];
        *i = [0. + y0, 0. + y1, 0. - y0, 0. - y1];
    }
    let mut len = 8;
    while len <= re.len() {
        let step = twiddle.len() / len;
        for (r, i) in re.chunks_exact_mut(len).zip(im.chunks_exact_mut(len)) {
            let (ra, rb) = r.split_at_mut(len / 2);
            let (ia, ib) = i.split_at_mut(len / 2);
            #[cfg(any(target_arch = "x86_64", target_arch = "aarch64"))]
            butterfly_pairs::<true>(ra, rb, ia, ib, twiddle, step);
            #[cfg(not(any(target_arch = "x86_64", target_arch = "aarch64")))]
            for j in 0..len / 2 {
                let k = 2 * j * step;
                let (c, s) = (twiddle[k], twiddle[k + 1]);
                let x = c * rb[j] - s * ib[j];
                let y = c * ib[j] + s * rb[j];
                rb[j] = ra[j] - x;
                ib[j] = ia[j] - y;
                ra[j] += x;
                ia[j] += y;
            }
        }
        len *= 2;
    }
}

pub(super) fn fft(re: &mut [f64], ia: &mut [f64], ib: &mut [f64], twiddle: &[f64]) {
    let len = re.len();
    debug_assert_eq!(twiddle.len(), len);
    debug_assert_eq!((ia.len(), ib.len()), (len / 2, len / 2));
    let (ra, rb) = re.split_at_mut(len / 2);
    fft_half(ra, ia, twiddle);
    fft_half(rb, ib, twiddle);
    // The last butterfly's upper outputs are discarded except for Nyquist.
    // Keep the exact twiddle arithmetic even for the DC/Nyquist pair.
    let (dc_re, dc_im) = (ra[0], ia[0]);
    let (c, s) = (twiddle[0], twiddle[1]);
    let x = c * rb[0] - s * ib[0];
    let y = c * ib[0] + s * rb[0];
    rb[0] = dc_re - x;
    ib[0] = dc_im - y;
    ra[0] += x;
    ia[0] += y;
    let scalar_end = if cfg!(any(target_arch = "x86_64", target_arch = "aarch64")) {
        2
    } else {
        len / 2
    };
    for j in 1..scalar_end {
        let (c, s) = (twiddle[2 * j], twiddle[2 * j + 1]);
        ra[j] += c * rb[j] - s * ib[j];
        ia[j] += c * ib[j] + s * rb[j];
    }
    #[cfg(any(target_arch = "x86_64", target_arch = "aarch64"))]
    butterfly_pairs::<false>(
        &mut ra[2..],
        &mut rb[2..],
        &mut ia[2..],
        &mut ib[2..],
        &twiddle[4..],
        1,
    );
}

// Native-order integer PCM has no invalid values. Even 8192 signed extrema
// fit i32, and all partial sums scaled by 2^-15 or 2^-7 are exact in f64.
pub(super) fn decode_lane(
    pcm: &[u8],
    width: usize,
    channels: usize,
    lane: usize,
    samples: &mut [f64],
    invalid: &mut i32,
) -> (f64, bool) {
    if width == 2 {
        let mut total = 0i32;
        let mut bits = 0i16;
        let codes = pcm.as_chunks::<2>().0;
        for (dst, &bytes) in samples
            .iter_mut()
            .zip(codes[lane..].iter().step_by(channels))
        {
            let code = i16::from_ne_bytes(bytes);
            *dst = code as f64 / 32768.;
            total += i32::from(code);
            bits |= code;
        }
        return (total as f64 / 32768., bits == 0);
    }
    if width == 1 {
        let mut total = 0i32;
        let mut bits = 0i32;
        for (dst, &byte) in samples.iter_mut().zip(pcm[lane..].iter().step_by(channels)) {
            let code = i32::from(byte) - 128;
            *dst = code as f64 / 128.;
            total += code;
            bits |= code;
        }
        return (total as f64 / 128., bits == 0);
    }
    let mut zero = true;
    let mut sum = 0.;
    let floats = pcm.as_chunks::<4>().0;
    for (dst, &bytes) in samples
        .iter_mut()
        .zip(floats[lane..].iter().step_by(channels))
    {
        let x = f32::from_ne_bytes(bytes) as f64;
        if x.is_finite() {
            *dst = x;
            sum += x;
            zero &= x == 0.;
        } else {
            *invalid = 1;
            *dst = 0.;
        }
    }
    (sum, zero)
}

// An f64 arena contains packed results followed by shared channel scratch.
// The last two slots cache Hann width and gain across full/partial windows.
fn reverb_silence_words(n: i32, channels: i32) -> i32 {
    if !(512..=8192).contains(&n) || !(n as u32).is_power_of_two() || !(1..=2).contains(&channels) {
        return 0;
    }
    let bins = n / 2 + 1;
    2 * channels * bins + 4 * channels + 7 + 4 * n + bins + 2 + GATE_WORDS as i32
}

/// Safety: JNI adapter establishes the geometry, alignment, capacity and disjointness.
/// One exclusive, zero-initialized arena per analyzer, reused at fixed geometry.
unsafe fn reverb_silence_analyze(
    storage: *mut f64,
    pcm: *mut u8,
    n: i32,
    channels: i32,
    width: i32,
    frames: i32,
    rate: i32,
    observe: i32,
    count: i32,
) -> i32 {
    let words = reverb_silence_words(n, channels);
    if words == 0
        || !(1..=n).contains(&frames)
        || !matches!(width, 1 | 2 | 4)
        || !(7000..=192000).contains(&rate)
    {
        return -1;
    }
    let (n, ch, w, m, rate) = (
        n as usize,
        channels as usize,
        width as usize,
        frames as usize,
        rate as f64,
    );
    let bins = n / 2 + 1;
    let arena = slice::from_raw_parts_mut(storage, words as usize);
    let (arena, tail) = arena.split_at_mut(words as usize - GATE_WORDS - bins);
    let (clock, thresholds) = tail.split_at_mut(GATE_WORDS);
    let gate = &mut *clock.as_mut_ptr().cast::<Gate>();
    if count > frames || count < -2 || (count != 0 && !(2..=16).contains(&gate.points)) {
        return -1;
    }
    // Extend a boundary in-place, copying in the safe direction. No second
    // Java PCM buffer, and no synthetic frames enter the retained output.
    let m = if count < 0 {
        let bits = if count == -1 {
            gate.pending & 3
        } else {
            gate.pending >> 2
        };
        if bits == 0 {
            return -1;
        }
        let shift = if count == -1 { 0 } else { m as i32 } - n as i32 / 2;
        let stride = ch * w;
        let bytes = slice::from_raw_parts_mut(pcm, n * stride);
        for i in 0..n {
            let dst = if shift < 0 { n - 1 - i } else { i };
            let src = (dst as i32 + shift).clamp(0, m as i32 - 1) as usize;
            bytes.copy_within(src * stride..(src + 1) * stride, dst * stride);
        }
        for c in 0..ch {
            if bits & (1 << c) == 0 {
                for frame in bytes.chunks_exact_mut(stride) {
                    frame[c * w..(c + 1) * w].fill(if w == 1 { 128 } else { 0 })
                }
            }
        }
        n
    } else {
        m
    };
    let pcm = slice::from_raw_parts(pcm, m * w * ch);
    let (powers, tail) = arena.split_at_mut(ch * bins);
    let (freq, tail) = tail.split_at_mut(ch * bins);
    let (fp, tail) = tail.split_at_mut(2 * ch);
    let (fh, tail) = tail.split_at_mut(2 * ch);
    let (stats, tail) = tail.split_at_mut(7);
    let (window, tail) = tail.split_at_mut(n);
    let (twiddle, tail) = tail.split_at_mut(n);
    let (samples, tail) = tail.split_at_mut(n);
    let (re, cache) = tail.split_at_mut(n);
    let pad = (n - m) / 2;
    let partial = m >= n / 2 && m < n;
    let span = if partial { m } else { n };
    if cache[0] != span as f64 {
        cache[0] = span as f64;
        cache[1] = window[..span].iter().sum();
    }
    let start = if partial { 0 } else { pad };
    let weights = &window[start..start + m];
    let gain = if m == span {
        cache[1]
    } else {
        weights.iter().sum()
    };
    let offset = pad as f64 + (m - 1) as f64 / 2. - (n - 1) as f64 / 2.;
    let angle = if partial {
        0.
    } else {
        2. * PI * offset / (n - 1) as f64
    };
    // Digital silence is common after native input policy mutes a client.
    // Detect the unsigned PCM8 midpoint and signed PCM/f32 +0 directly;
    // f32 -0 and all nonfinite representations still use normal decoding.
    let quiet_byte = if w == 1 { 128 } else { 0 };
    let (words, tail) = pcm.as_chunks::<8>();
    let digital_zero = words.iter().all(|word| *word == [quiet_byte; 8])
        && tail.iter().all(|&byte| byte == quiet_byte);
    let mut invalid = 0;
    let mut zero_lanes = 0;
    fp.fill(0.);
    stats.fill(0.);
    for c in 0..ch {
        let samples = &mut samples[..m];
        let (sum, zero) = if digital_zero {
            (0., true)
        } else {
            decode_lane(pcm, w, ch, c, samples, &mut invalid)
        };
        if !zero && m < n / 2 {
            for &v in samples.iter() {
                stats[0] = stats[0].max(v * v);
            }
        }
        if !zero && observe != 0 {
            let (mut lo, mut hi) = (f64::INFINITY, f64::NEG_INFINITY);
            let (mut first, mut left, mut right) = (0., 0., 0.);
            let mid = m / 2;
            for (i, &v) in samples.iter().enumerate() {
                lo = lo.min(v);
                hi = hi.max(v);
                if i < mid {
                    first += v;
                    left += v * v
                } else {
                    right += v * v
                }
            }
            let amp = (hi - lo) / 2.;
            stats[1 + c] = amp * amp;
            let dc = sum / m as f64;
            let ac = |sq: f64, s: f64, n: usize| {
                (sq / n as f64 - 2. * dc * s / n as f64 + dc * dc).max(0.)
            };
            stats[3 + c] = if mid == 0 { 0. } else { ac(left, first, mid) };
            stats[5 + c] = ac(right, sum - first, m - mid);
        }
        // Digital silence, not an amplitude threshold. Invalid samples still force
        // retention; never let observations from an earlier channel/window leak.
        if zero {
            zero_lanes |= 1 << c;
            let hz_per_bin = rate / n as f64;
            powers[c * bins..(c + 1) * bins].fill(0.);
            for (bin, hz) in freq[c * bins..(c + 1) * bins].iter_mut().enumerate() {
                *hz = bin as f64 * hz_per_bin;
            }
            continue;
        }
        let mut input = Window {
            mean: sum / m as f64,
            n,
            frames: m,
            rate,
            pad,
            weights,
            samples,
            gain,
            shift: n as f64 / (span - 1) as f64,
            rc: cos(angle),
            rs: sin(angle),
            edges: (2 * n).div_ceil(m.max(n / 2)),
        };
        let out = Spectrum {
            p: &mut powers[c * bins..(c + 1) * bins],
            hz: &mut freq[c * bins..(c + 1) * bins],
            fp: &mut fp[2 * c..2 * c + 2],
            fh: &mut fh[2 * c..2 * c + 2],
        };
        input.analyze(twiddle, re, out);
    }
    if count == 0 {
        return invalid;
    }
    let obs = Observation::read(arena, n, ch, m, rate as i32, invalid != 0);
    invalid | gate.step(&obs, thresholds, count, observe, rate as i32, zero_lanes)
}

// The configuration and frame clock live behind the existing FFT workspace.
// All fields are plain numeric values (no pointers, bools or enum discriminants).
#[repr(C)]
#[derive(Default)]
struct Gate {
    curve: [i32; 32],
    points: u32,
    enabled: u32,
    minimum: f64,
    hold: i32,
    remaining: i32,
    closed: i32,
    pending: i32,
    decision: i32,
    count: i32,
}
const GATE_WORDS: usize = core::mem::size_of::<Gate>().div_ceil(8);
const QUIET: i32 = 0;
const CONTINUE: i32 = 1;
const BASELINE: i32 = 2;
const CONTINUATION_POWER: f64 = 0.251188643150958;

unsafe extern "C" {
    fn log10(x: f64) -> f64;
    fn pow(x: f64, y: f64) -> f64;
}

fn power(db: f64) -> f64 {
    unsafe { pow(10., db / 10.) }
}

fn threshold(points: &[i32], hz: f64) -> f64 {
    for p in points.windows(4).step_by(2) {
        let (a, b) = (p[0] as f64, p[2] as f64);
        if hz <= a || (hz <= b && p[1] == p[3]) {
            return p[1] as f64;
        }
        if hz <= b {
            let t = unsafe { (log10(hz) - log10(a)) / (log10(b) - log10(a)) };
            return p[1] as f64 + t * (p[3] as f64 - p[1] as f64);
        }
    }
    points[points.len() - 1] as f64
}

struct Observation<'a> {
    powers: &'a [f64],
    freq: &'a [f64],
    fitted: &'a [f64],
    tones: &'a [f64],
    stats: &'a [f64],
    n: usize,
    channels: usize,
    frames: usize,
    rate: f64,
    invalid: bool,
}
impl<'a> Observation<'a> {
    fn read(
        data: &'a [f64],
        n: usize,
        channels: usize,
        frames: usize,
        rate: i32,
        invalid: bool,
    ) -> Self {
        let k = channels * (n / 2 + 1);
        let (powers, data) = data.split_at(k);
        let (freq, data) = data.split_at(k);
        let (fitted, data) = data.split_at(channels * 2);
        let (tones, data) = data.split_at(channels * 2);
        Self {
            powers,
            freq,
            fitted,
            tones,
            stats: &data[..7],
            n,
            channels,
            frames,
            rate: rate as f64,
            invalid,
        }
    }

    fn mask(&self, start: bool, minimum: f64) -> i32 {
        if self.frames < 2 {
            return 0;
        }
        let (edge, inner) = if start { (3, 5) } else { (5, 3) };
        let mut bits = 0;
        for c in 0..self.channels {
            if self.stats[1 + c] > minimum && self.stats[edge + c] > self.stats[inner + c] * 16. {
                bits |= 1 << c
            }
        }
        bits
    }

    fn classify(
        &self,
        thresholds: &[f64],
        points: &[i32],
        minimum: f64,
        scale: f64,
        zero_lanes: i32,
    ) -> i32 {
        if self.invalid || (self.frames < self.n / 2 && self.stats[0] > minimum) {
            return BASELINE;
        }
        let flat = points.chunks_exact(2).all(|p| p[1] == points[1]);
        let mut decision = QUIET;
        let mut check = |v: f64, t: f64| {
            if v > t {
                return true;
            }
            if scale < 1. && v > t * scale {
                decision = CONTINUE
            }
            false
        };
        let bins = self.n / 2 + 1;
        let hz_per_bin = self.rate / self.n as f64;
        for c in 0..self.channels {
            if zero_lanes & (1 << c) != 0 {
                continue;
            }
            for (bin, &t) in thresholds.iter().enumerate().skip(1) {
                let i = c * bins + bin;
                let hz = self.freq[i];
                if !(20.0..=20000.0).contains(&hz) {
                    continue;
                }
                let cutoff = if !points.is_empty()
                    && (!flat || !t.is_finite())
                    && hz != bin as f64 * hz_per_bin
                {
                    power(threshold(points, hz))
                } else {
                    t
                };
                if check(self.powers[i], cutoff) {
                    return BASELINE;
                }
            }
        }
        for (&v, &hz) in self.fitted.iter().zip(self.tones) {
            if v <= 0. || !(20.0..=20000.0).contains(&hz) {
                continue;
            }
            let t = if points.is_empty() {
                let pos = hz * self.n as f64 / self.rate;
                let bin = pos as usize + usize::from(pos - (pos as usize) as f64 >= 0.5);
                thresholds[bin.clamp(1, bins - 1)]
            } else {
                power(threshold(points, hz))
            };
            if check(v, t) {
                return BASELINE;
            }
        }
        decision
    }
}

impl Gate {
    fn step(
        &mut self,
        obs: &Observation,
        thresholds: &[f64],
        count: i32,
        edges: i32,
        rate: i32,
        zero_lanes: i32,
    ) -> i32 {
        let hold_count = rate * 200 / 1000;
        // A pending boundary may only promote to baseline. Never advance the
        // clock twice, including a flush with both first and last edges.
        let slope = (1. - CONTINUATION_POWER) / (rate - hold_count) as f64;
        let scale = if count > 0 && self.closed == 0 && self.hold == 0 && self.remaining > 0 {
            (1. - self.remaining as f64 * slope).clamp(CONTINUATION_POWER, 1.)
        } else {
            1.
        };
        let points = &self.curve[..2 * self.points as usize];
        let decision = if self.enabled != 0 {
            obs.classify(thresholds, points, self.minimum, scale, zero_lanes)
        } else {
            QUIET
        };
        if count > 0 {
            self.count = count;
            self.decision = decision;
            self.pending = 0;
            if edges & 1 != 0 {
                self.pending |= obs.mask(true, self.minimum)
            }
            if edges & 2 != 0 {
                self.pending |= obs.mask(false, self.minimum) << 2
            }
        } else {
            if decision == BASELINE {
                self.decision = BASELINE
            }
            self.pending &= if count == -1 { 12 } else { 3 };
        }
        // Bit 0 invalid, 1..4 pending edge channels, 5 gap, 6.. retained frames.
        if self.pending != 0 {
            return self.pending << 1;
        }
        let kept = if self.enabled == 0 || self.decision == BASELINE || self.hold > 0 {
            self.count
        } else if self.decision == CONTINUE {
            self.remaining.min(self.count)
        } else {
            0
        };
        if self.decision == BASELINE {
            self.hold = hold_count;
            self.remaining = rate
        } else {
            self.hold = (self.hold - self.count).max(0);
            self.remaining = (self.remaining - self.count).max(0)
        }
        let gap = kept < self.count && (self.closed == 0 || kept > 0);
        self.closed = i32::from(kept < self.count);
        (kept << 6) | (i32::from(gap) << 5)
    }
}

fn min_power(points: &[i32]) -> f64 {
    points
        .chunks_exact(2)
        .map(|p| p[1])
        .min()
        .map_or(f64::INFINITY, |db| power(db as f64))
}

/// Safety: the JNI adapter checks aligned arena capacity, dimensions and curve length.
unsafe fn reverb_silence_config(
    data: *mut f64,
    n: i32,
    ch: i32,
    rate: i32,
    enabled: i32,
    points: *const i32,
    len: i32,
) -> i32 {
    let words = reverb_silence_words(n, ch);
    if words == 0 || !(4..=32).contains(&len) || len % 2 != 0 || !(7000..=192000).contains(&rate) {
        return -1;
    }
    let bins = n as usize / 2 + 1;
    let tail = data.add(words as usize - GATE_WORDS - bins);
    let gate = &mut *tail.cast::<Gate>();
    *gate = Gate::default();
    let curve = slice::from_raw_parts(points, len as usize);
    gate.curve[..curve.len()].copy_from_slice(curve);
    gate.points = len as u32 / 2;
    gate.enabled = enabled as u32;
    gate.minimum = min_power(curve);
    let hz_per_bin = f64::from(rate) / f64::from(n);
    for (i, t) in slice::from_raw_parts_mut(tail.add(GATE_WORDS), bins)
        .iter_mut()
        .enumerate()
    {
        let hz = i as f64 * hz_per_bin;
        *t = if (20.0..=20000.0).contains(&hz) {
            power(threshold(curve, hz))
        } else {
            f64::INFINITY
        };
    }
    0
}

// Diagnostics can ask about custom thresholds, independently of the live clock.
// A negative len requests a boundary mask instead of classification.
unsafe fn reverb_silence_probe(
    data: *const f64,
    n: i32,
    ch: i32,
    rate: i32,
    m: i32,
    invalid: i32,
    thresholds: *const f64,
    curve: *const i32,
    len: i32,
    scale: f64,
) -> i32 {
    let words = reverb_silence_words(n, ch);
    if words == 0 || len > 32 || (len >= 0 && len % 2 != 0) {
        return -1;
    }
    let obs = Observation::read(
        slice::from_raw_parts(data, words as usize),
        n as usize,
        ch as usize,
        m as usize,
        rate,
        invalid != 0,
    );
    if len < 0 {
        return obs.mask(len == -1, scale);
    }
    let points = slice::from_raw_parts(curve, len as usize);
    obs.classify(
        slice::from_raw_parts(thresholds, n as usize / 2 + 1),
        points,
        min_power(points),
        scale,
        0, // caller-supplied thresholds may not be powers of a dB curve
    )
}

// Fit 11 logarithmic control points from the 96 observed buckets. Adjacent
// knots cover overlapping buckets; an entirely unmeasured interval uses -56 dB.
fn reverb_silence_calibrate(
    peaks: &[f32; 96],
    hz: &[i32; 11],
    limit: i32,
    clearance: f32,
    out: &mut [i32; 11],
) {
    let bucket =
        |f: i32| unsafe { (log10(f.clamp(20, 20000) as f64 / 20.) / 3.).clamp(0., 1.) * 95. };
    for (i, db) in out.iter_mut().enumerate() {
        let low = hz[i.saturating_sub(1)];
        let high = hz[(i + 1).min(10)].min(limit);
        let first = bucket(low) as usize;
        let last = unsafe { ceil(bucket(high)) } as usize;
        let measured = if low > limit || first > last {
            -56.
        } else {
            peaks[first..=last]
                .iter()
                .copied()
                .fold(f32::NEG_INFINITY, f32::max)
        };
        // Preserve the original Float addition, then round ties toward +infinity.
        let v = (measured + clearance).clamp(-96., -6.) as f64;
        *db = unsafe { ceil(-v - 0.5) } as i32 * -1;
    }
}

// JNI uses the caller's fixed direct scratch, never a pinned Java array for FFT work.
use crate::jni::{Env, Object};
#[path = "gate_packet.rs"]
mod gate_packet;
use core::ptr::{null, null_mut};

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_scratchBytes"]
pub extern "system" fn scratch_bytes(_: Env, _: Object, n: i32, ch: i32) -> i32 {
    reverb_silence_words(n, ch) * 8
}

// Sizes come from reverb_silence_words: <= 8192 frames, two channels, four-byte PCM.
unsafe fn workspace(env: Env, scratch: Object, words: i32, extra: i32) -> Option<*mut f64> {
    let j = &**env;
    if words == 0
        || scratch.is_null()
        || (j.direct_capacity)(env, scratch) < i64::from(words * 8 + extra)
    {
        return None;
    }
    let p = (j.direct_address)(env, scratch).cast::<f64>();
    (!p.is_null() && p.is_aligned()).then_some(p)
}

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_analyzeNative"]
pub unsafe extern "system" fn analyze_native(
    env: Env,
    _: Object,
    scratch: Object,
    bytes: Object,
    frames: i32,
    n: i32,
    ch: i32,
    width: i32,
    rate: i32,
    observe: i32,
    hop: i32,
) -> i32 {
    let words = reverb_silence_words(n, ch);
    if words == 0 || !(1..=n).contains(&frames) || !matches!(width, 1 | 2 | 4) || bytes.is_null() {
        return -1;
    }
    let count = frames * ch * width;
    let used = if hop < 0 { n * ch * width } else { count };
    let Some(data) = workspace(env, scratch, words, used) else {
        return -1;
    };
    let j = &**env;
    if (j.get_array_length)(env, bytes) < count {
        return -1;
    }
    let pcm = data.add(words as usize).cast::<u8>();
    (j.get_byte_region)(env, bytes, 0, count, pcm.cast());
    if (j.exception_check)(env) != 0 {
        return -1;
    }
    let status = reverb_silence_analyze(data, pcm, n, ch, width, frames, rate, observe, hop);
    pcm.write_bytes(0, used as usize);
    status
}

unsafe fn read_curve(env: Env, points: Object, curve: &mut [i32; 32]) -> i32 {
    if points.is_null() {
        return 0;
    }
    let j = &**env;
    let len = (j.get_array_length)(env, points);
    if !(4..=32).contains(&len) || len % 2 != 0 {
        return -1;
    }
    (j.get_int_region)(env, points, 0, len, curve.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        -1
    } else {
        len
    }
}

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_configureNative"]
pub unsafe extern "system" fn configure_native(
    env: Env,
    _: Object,
    scratch: Object,
    n: i32,
    ch: i32,
    rate: i32,
    enabled: u8,
    points: Object,
) -> i32 {
    let p = workspace(env, scratch, reverb_silence_words(n, ch), 0);
    let mut curve = [0; 32];
    let len = read_curve(env, points, &mut curve);
    let Some(p) = p else { return -1 };
    if len <= 0 {
        return -1;
    }
    reverb_silence_config(p, n, ch, rate, enabled.into(), curve.as_ptr(), len)
}

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_probeNative"]
pub unsafe extern "system" fn probe_native(
    env: Env,
    _: Object,
    scratch: Object,
    n: i32,
    ch: i32,
    rate: i32,
    frames: i32,
    invalid: u8,
    thresholds: Object,
    points: Object,
    scale: f64,
    start: u8,
) -> i32 {
    let Some(p) = workspace(env, scratch, reverb_silence_words(n, ch), 0) else {
        return -1;
    };
    if thresholds.is_null() {
        return reverb_silence_probe(
            p,
            n,
            ch,
            rate,
            frames,
            invalid.into(),
            null(),
            null(),
            if start != 0 { -1 } else { -2 },
            scale,
        );
    }
    let j = &**env;
    let mut curve = [0; 32];
    let len = read_curve(env, points, &mut curve);
    if len < 0 || (j.get_array_length)(env, thresholds) != n / 2 + 1 {
        return -1;
    }
    // Only the diagnostic classification borrows the read-only threshold array.
    let values = (j.get_double_elements)(env, thresholds, null_mut());
    if values.is_null() {
        return -1;
    }
    let result = reverb_silence_probe(
        p,
        n,
        ch,
        rate,
        frames,
        invalid.into(),
        values,
        curve.as_ptr(),
        len,
        scale,
    );
    const JNI_ABORT: i32 = 2;
    (j.release_double_elements)(env, thresholds, values, JNI_ABORT);
    result
}

#[export_name = "Java_app_smallthingz_reverb_SilenceSpectrum_calibrateNative"]
pub unsafe extern "system" fn calibrate_native(
    env: Env,
    _: Object,
    peaks: Object,
    knots: Object,
    limit: i32,
    clearance: f32,
) -> Object {
    let j = &**env;
    if peaks.is_null()
        || knots.is_null()
        || (j.get_array_length)(env, peaks) != 96
        || (j.get_array_length)(env, knots) != 11
    {
        return null_mut();
    }
    let mut input = [0.0; 96];
    let mut hz = [0; 11];
    let mut db = [0; 11];
    (j.get_float_region)(env, peaks, 0, 96, input.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return null_mut();
    }
    (j.get_int_region)(env, knots, 0, 11, hz.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return null_mut();
    }
    reverb_silence_calibrate(&input, &hz, limit, clearance, &mut db);
    let result = (j.new_int_array)(env, 11);
    if !result.is_null() {
        (j.set_int_region)(env, result, 0, 11, db.as_ptr());
    }
    result
}

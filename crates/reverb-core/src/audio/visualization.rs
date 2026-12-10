use super::{fft::Fft, pcm::raw_sample, PcmFormat};
use std::{f64::consts::{LN_10, TAU}, io};

const FFT_SIZE: usize = 256;
pub const OUTPUT_BINS: usize = 8;
const INITIAL_NOISE: f32 = 0.00055;

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct VisualizationFrame {
    pub activity: f32,
    pub bins: [f32; OUTPUT_BINS],
    pub silence_suppressed: bool,
}

#[derive(Default)]
struct ListeningFilter { initialized: bool, low: f32, second_low: f32, output: f32 }

impl ListeningFilter {
    fn sample(&mut self, input: f32, high_mix: f32, low_mix: f32) -> f32 {
        if !self.initialized {
            *self = Self { initialized: true, low: input, second_low: 0., output: 0. };
        }
        self.low += high_mix * (input - self.low);
        let high = input - self.low;
        self.second_low += high_mix * (high - self.second_low);
        self.output += low_mix * (high - self.second_low - self.output);
        self.output
    }
}

pub struct AudioVisualizationAnalyzer {
    fft: Fft<f32>,
    real: [f32; FFT_SIZE],
    imaginary: [f32; FFT_SIZE],
    window: [f32; FFT_SIZE],
    // Match the capture analyzer's f32 recurrence; WAV geometry limits do not
    // define new capture formats or change the visualization response.
    filters: [ListeningFilter; 2],
    rate: u32,
    high_mix: f32,
    low_mix: f32,
    right_filter_active: bool,
    activity: f32,
    noise_floor: f32,
    candidate_rms: f32,
    background_seconds: f64,
    layout_rate: u32,
    layout: [(usize, usize, f32); OUTPUT_BINS],
}

impl Default for AudioVisualizationAnalyzer {
    fn default() -> Self { Self::new() }
}

impl AudioVisualizationAnalyzer {
    pub fn new() -> Self {
        Self {
            fft: Fft::<f32>::new(FFT_SIZE),
            real: [0.; FFT_SIZE], imaginary: [0.; FFT_SIZE],
            window: std::array::from_fn(|i| (0.5 - 0.5 * (TAU * i as f64 / (FFT_SIZE - 1) as f64).cos()) as f32),
            filters: std::array::from_fn(|_| ListeningFilter::default()),
            rate: 0, high_mix: 0., low_mix: 0., right_filter_active: false,
            activity: 0., noise_floor: INITIAL_NOISE, candidate_rms: 0., background_seconds: 0.,
            layout_rate: 0, layout: [(0, 0, 0.); OUTPUT_BINS],
        }
    }

    pub fn reset(&mut self) {
        self.rate = 0;
        self.activity = 0.;
        self.noise_floor = INITIAL_NOISE;
        self.candidate_rms = 0.;
        self.background_seconds = 0.;
    }

    pub fn analyze(&mut self, format: PcmFormat, bytes: &[u8], silence_suppressed: bool) -> io::Result<VisualizationFrame> {
        let frames = format.frames_in(bytes.len())?;
        if frames == 0 { return Ok(VisualizationFrame::default()); }
        let rate = format.sample_rate;
        // The full read drives loudness and the envelope. Only the spectral tail is
        // bounded; group already filtered samples to preserve useful resolution at high rates.
        let group = frames.min((rate / 48000).max(1) as usize);
        let spectral_rate = rate / group as u32;
        let fft_count = (frames / group).min(FFT_SIZE);
        let first_fft = frames - fft_count * group;
        let mut fft_index = (FFT_SIZE - fft_count) / 2;
        let mut remaining = group;
        let mut grouped = [0.; 2];
        let mut prefix = [0.; 2];
        let mut squares = [0.; 2];
        let mut waveform = [0.; OUTPUT_BINS];
        let mut counts = [0usize; OUTPUT_BINS];
        let stereo = format.channels == 2;
        let width = format.encoding.bytes_per_sample();
        self.real.fill(0.);
        self.imaginary.fill(0.);
        if rate != self.rate {
            self.rate = rate;
            self.high_mix = (1. - (-TAU * 220. / rate as f64).exp()) as f32;
            self.low_mix = (1. - (-TAU * 4000. / rate as f64).exp()) as f32;
            self.filters = std::array::from_fn(|_| ListeningFilter::default());
            self.right_filter_active = false;
        }
        // After a stereo read, continue decaying the right filter with zeros on mono
        // reads at the same rate. An owner reset or rate change starts fresh filters.
        self.right_filter_active |= stereo;
        let read = |pcm: &[u8]| {
            let s = raw_sample(format.encoding, pcm);
            if s.is_finite() { s.clamp(-1., 1.) } else { 0. }
        };
        for (i, pcm) in bytes.chunks_exact(format.frame_bytes()).enumerate() {
            let left = self.filters[0].sample(read(pcm), self.high_mix, self.low_mix);
            let right = if self.right_filter_active {
                self.filters[1].sample(if stereo { read(&pcm[width..]) } else { 0. },
                    self.high_mix, self.low_mix)
            } else { 0. };
            if i == first_fft { prefix = squares; }
            squares[0] += (left * left) as f64;
            squares[1] += (right * right) as f64;
            let bin = (i as u128 * OUTPUT_BINS as u128 / frames as u128) as usize;
            waveform[bin] += left.abs().max(right.abs());
            counts[bin] += 1;
            if i >= first_fft {
                grouped[0] += left;
                grouped[1] += right;
                remaining -= 1;
                if remaining == 0 {
                    let scale = self.window[fft_index] / group as f32;
                    self.real[fft_index] = grouped[0] * scale;
                    self.imaginary[fft_index] = grouped[1] * scale;
                    fft_index += 1;
                    grouped = [0.; 2];
                    remaining = group;
                }
            }
        }
        let dominant = (squares[1] > squares[0]) as usize;
        let rms = (squares[dominant] / frames as f64).sqrt() as f32;
        let tail_rms = ((squares[dominant] - prefix[dominant]) / (frames - first_fft) as f64).sqrt() as f32;
        let seconds = frames as f64 / rate as f64;
        let gate = self.noise_floor * 1.25 + 0.00005;
        let target = perceived_loudness_level(rms, gate, 30.);
        let above = rms > gate;
        let stable = self.candidate_rms > 0. && rms >= self.candidate_rms * 0.75 && rms <= self.candidate_rms * 1.33;
        if !stable { self.background_seconds = 0.; }
        if above { self.fft.run(&mut self.real, &mut self.imaginary, false); }
        if above && tail_rms >= rms * 0.75 && self.diffuse(fft_count, dominant != 0) {
            self.background_seconds = (self.background_seconds + seconds.min(0.02)).min(0.12);
        } else {
            self.background_seconds = (self.background_seconds - 2. * seconds).max(0.);
        }
        if stable {
            self.candidate_rms += (rms - self.candidate_rms) * response(seconds, 0.1);
        } else { self.candidate_rms = rms; }
        if rms > 0. && (!above || self.background_seconds >= 0.12) {
            let background = if above { rms.min(tail_rms) } else { rms };
            self.noise_floor += (background.clamp(INITIAL_NOISE, 0.02) - self.noise_floor) * response(seconds, 0.5);
        }
        self.activity += (target - self.activity) * response(seconds, if target > self.activity { 0.003 } else { 0.045 });
        let mut bins = [0.; OUTPUT_BINS];
        if target > 0. {
            self.configure_bands(spectral_rate);
            let mut strongest = 0f32;
            for (i, &(start, end, weight)) in self.layout.iter().enumerate() {
                let normalized = ((start..end).map(|bin| {
                    let (l, r) = self.channel_power(bin);
                    l.max(r)
                }).sum::<f32>() / (end - start) as f32).sqrt() / (FFT_SIZE as f32 * 0.5);
                let average = if counts[i] != 0 { waveform[i] / counts[i] as f32 } else { 0. };
                // Keep an early transient visible even when its spectral tail is quiet.
                bins[i] = (normalized * weight).max(average * 0.25);
                strongest = strongest.max(bins[i]);
            }
            if strongest > 0. { for value in &mut bins { *value /= strongest; } }
        }
        Ok(VisualizationFrame { activity: self.activity, bins, silence_suppressed })
    }

    // Conjugate pairs recover the two channel spectra from a packed transform,
    // each at twice its unpacked amplitude. Mono needs no unpacking.
    fn channel_components(&self, bin: usize) -> [(f32, f32); 2] {
        let re = self.real[bin];
        let im = self.imaginary[bin];
        if !self.right_filter_active { return [(re, im), (0., 0.)]; }
        let other = FFT_SIZE - bin;
        [(re + self.real[other], im - self.imaginary[other]),
            (im + self.imaginary[other], self.real[other] - re)]
    }

    fn channel_power(&self, bin: usize) -> (f32, f32) {
        let [(lr, li), (rr, ri)] = self.channel_components(bin);
        let scale = if self.right_filter_active { 0.5 } else { 1. };
        let (lr, li, rr, ri) = (lr * scale, li * scale, rr * scale, ri * scale);
        (lr * lr + li * li, rr * rr + ri * ri)
    }

    fn diffuse(&self, frames: usize, right: bool) -> bool {
        let mut total = 0.;
        let mut peak = 0f32;
        let mut prev = 0.;
        let mut older = 0.;
        // Short, center-padded reads broaden each Hann lobe. Compare points one
        // effective resolution apart, on the same channel that drove full-read RMS.
        for bin in (1..FFT_SIZE/2).step_by(FFT_SIZE.div_ceil(frames)) {
            let (re, im) = self.channel_components(bin)[right as usize];
            let power = re * re + im * im;
            total += power;
            peak = peak.max(older + prev + power);
            older = prev;
            prev = power;
        }
        total > 0. && peak < total * 0.55
    }

    fn configure_bands(&mut self, rate: u32) {
        if self.layout_rate == rate { return; }
        self.layout_rate = rate;
        let max = (((FFT_SIZE / 2 - 1) as f32 * 0.42) as usize)
            .min(10_000 * FFT_SIZE / rate as usize).max(2);
        self.layout = std::array::from_fn(|i| {
            let start = 1 + i * (max - 1) / OUTPUT_BINS;
            let end = (1 + (i + 1) * (max - 1) / OUTPUT_BINS).max(start + 1).min(max + 1);
            let frequency = (start + end - 1) as f32 * 0.5 * rate as f32 / FFT_SIZE as f32;
            (start, end, a_weighting_gain(frequency))
        });
    }
}

fn response(seconds: f64, tau: f64) -> f32 { (1. - (-seconds / tau).exp()) as f32 }

pub fn perceived_loudness_level(signal: f32, reference: f32, dynamic_range_db: f32) -> f32 {
    if !signal.is_finite() || !reference.is_finite() || !dynamic_range_db.is_finite() || dynamic_range_db <= 0. { return 0.; }
    let reference = reference.max(1e-7);
    if signal <= reference { return 0.; }
    let db = (20. * ((signal / reference) as f64).ln() / LN_10) as f32;
    (db / dynamic_range_db).clamp(0., 1.)
}

pub fn a_weighting_gain(hz: f32) -> f32 {
    if !hz.is_finite() || hz <= 0. { return 0.; }
    let f = hz as f64;
    let f2 = f * f;
    let c12200 = 12_200. * 12_200.;
    let top = c12200 * f2 * f2;
    let bottom = (f2 + 20.6 * 20.6) * ((f2 + 107.7 * 107.7) * (f2 + 737.9 * 737.9)).sqrt()
        * (f2 + c12200);
    let db = 2. + 20. * (top / bottom).log10();
    (10f64.powf(db / 20.) as f32).clamp(0.08, 1.15)
}

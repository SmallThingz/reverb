use super::{fft::Fft, invalid_data, invalid_input, pcm::raw_sample, PcmFormat, SampleEncoding};
use std::{f64::consts::{PI, TAU}, io};

pub const GRAPH_BINS: usize = 96;
pub const MIN_HZ: u32 = 20;
pub const MAX_HZ: u32 = 20_000;
pub const MIN_DB: i16 = -96;
pub const DEFAULT_CLEARANCE_DB: f32 = 6.;
const CONTINUATION_POWER: f64 = 0.251188643150958;
const FREQUENCIES: [u32; 11] = [20, 40, 80, 160, 315, 630, 1250, 2500, 5000, 10000, 20000];
pub type SilencePeaks = [f32; GRAPH_BINS];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SilencePoint { pub hz: u32, pub db: i16 }

#[derive(Clone, Debug, PartialEq)]
pub struct SilenceGateConfig {
    pub enabled: bool,
    pub points: Vec<SilencePoint>,
    pub clearance_db: f32,
}

impl Default for SilenceGateConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            points: [20,200,2000,20000].map(|hz| SilencePoint { hz, db: -50 }).into(),
            clearance_db: DEFAULT_CLEARANCE_DB,
        }
    }
}

impl SilenceGateConfig {
    pub fn validate(&self) -> io::Result<()> {
        if !(2..=16).contains(&self.points.len()) ||
            self.points.first().unwrap().hz != MIN_HZ || self.points.last().unwrap().hz != MAX_HZ ||
            !self.points.iter().all(|p| (MIN_HZ..=MAX_HZ).contains(&p.hz) && (MIN_DB..=0).contains(&p.db)) ||
            !self.points.windows(2).all(|p| p[0].hz < p[1].hz) ||
            !(-6.0..=18.0).contains(&self.clearance_db) {
            return Err(invalid_input("Invalid silence threshold curve"));
        }
        Ok(())
    }

    /// Legacy settings are accepted as version 1; all newly stored curves use version 2.
    pub fn decode(value: Option<&str>) -> io::Result<Self> {
        let Some(value) = value else { return Ok(Self::default()); };
        let error = || invalid_data("Malformed silence threshold curve");
        if value.len() > 512 { return Err(error()); }
        let mut fields = value.split(';');
        let version = fields.next().ok_or_else(error)?;
        let enabled = match fields.next() { Some("0") => false, Some("1") => true, _ => return Err(error()) };
        let mut points = Vec::new();
        for p in fields.next().ok_or_else(error)?.split(',') {
            let (hz, db) = p.split_once(':').ok_or_else(error)?;
            points.push(SilencePoint { hz: hz.parse().map_err(|_| error())?, db: db.parse().map_err(|_| error())? });
        }
        let clearance_db = match version {
            "1" => DEFAULT_CLEARANCE_DB,
            "2" => fields.next().ok_or_else(error)?.parse().map_err(|_| error())?,
            _ => return Err(error()),
        };
        if fields.next().is_some() { return Err(error()); }
        let config = Self { enabled, points, clearance_db };
        config.validate().map_err(|_| error())?;
        Ok(config)
    }

    pub fn encode(&self) -> io::Result<String> {
        use std::fmt::Write as _;
        self.validate()?;
        let mut s = format!("2;{};", u8::from(self.enabled));
        for (i, p) in self.points.iter().enumerate() {
            if i != 0 { s.push(','); }
            write!(&mut s, "{}:{}", p.hz, p.db).unwrap();
        }
        write!(&mut s, ";{}", self.clearance_db).unwrap();
        Ok(s)
    }

    pub fn threshold_db(&self, hz: f64) -> io::Result<f64> {
        self.validate()?;
        if !hz.is_finite() { return Err(invalid_input("Invalid silence frequency")); }
        Ok(self.threshold(hz))
    }

    fn threshold(&self, hz: f64) -> f64 {
        if hz <= self.points[0].hz as f64 { return self.points[0].db as f64; }
        for points in self.points.windows(2) {
            let [a, b] = [points[0], points[1]];
            if hz <= b.hz as f64 {
                if a.db == b.db { return a.db as f64; }
                let lo = (a.hz as f64).log10();
                let t = (hz.log10() - lo) / ((b.hz as f64).log10() - lo);
                return a.db as f64 + t * (b.db - a.db) as f64;
            }
        }
        self.points.last().unwrap().db as f64
    }
}

pub fn frequency_fraction(hz: f64) -> f64 {
    ((hz.clamp(MIN_HZ as f64, MAX_HZ as f64) / MIN_HZ as f64).log10() / 3.).clamp(0., 1.)
}

pub fn frequency_at(fraction: f64) -> u32 {
    (MIN_HZ as f64 * 10f64.powf(3. * fraction.clamp(0., 1.))).round() as u32
}

fn in_band(hz: f64) -> bool { (MIN_HZ as f64..=MAX_HZ as f64).contains(&hz) }
fn power(db: f64) -> f64 { 10f64.powf(db / 10.) }

pub fn sampled_silence_curve(peaks: &SilencePeaks, max_hz: u32, clearance_db: f32) -> io::Result<Vec<SilencePoint>> {
    if !(MIN_HZ..=MAX_HZ).contains(&max_hz) || !(-6.0..=18.0).contains(&clearance_db) ||
        !peaks.iter().all(|v| v.is_finite()) {
        return Err(invalid_input("Invalid silence calibration spectrum"));
    }
    Ok(FREQUENCIES.iter().enumerate().map(|(i, &hz)| {
        let low = FREQUENCIES[i.saturating_sub(1)];
        let high = FREQUENCIES[(i+1).min(FREQUENCIES.len()-1)];
        let first = (frequency_fraction(low as f64) * (GRAPH_BINS - 1) as f64).floor() as usize;
        let last = (frequency_fraction(high.min(max_hz) as f64) * (GRAPH_BINS - 1) as f64).ceil() as usize;
        let measured = if low > max_hz || first > last { -56. }
            else { peaks[first..=last].iter().copied().fold(f32::NEG_INFINITY, f32::max) };
        let db = ((measured + clearance_db) as f64 + 0.5).floor() as i16;
        SilencePoint { hz, db: db.clamp(MIN_DB, -6) }
    }).collect())
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum GateDecision { Quiet, Continuation, Baseline }

#[derive(Clone, Copy, Default)]
struct Peak { hz: f64, power: f64 }

#[derive(Clone, Copy, Default)]
struct Fit { energy: f64, cosine: f64, sine: f64 }

impl Fit {
    fn power(self) -> f64 { self.cosine * self.cosine + self.sine * self.sine }
}

#[derive(Clone, Copy)]
struct Response { size: f64, frames: f64, shift: f64, cosine: f64, sine: f64 }

impl Response {
    fn gain(self, offset: f64) -> f64 {
        let dirichlet = |x: f64| {
            if x.abs() < 1e-8 { self.frames }
            else { (PI * self.frames * x / self.size).sin() / (PI * x / self.size).sin() }
        };
        let a = dirichlet(offset - self.shift);
        let b = dirichlet(offset + self.shift);
        let re = 0.5 * dirichlet(offset) + 0.25 * self.cosine * (a + b);
        let im = 0.25 * self.sine * (a - b);
        (re * re + im * im).sqrt()
    }
}

pub struct SilenceSpectrum {
    format: PcmFormat,
    fft: Fft<f64>,
    size: usize,
    frames: usize,
    real: Vec<f64>,
    imaginary: Vec<f64>,
    window: Vec<f64>,
    partial: Vec<f64>,
    channel_powers: Vec<f64>,
    detected: Vec<Peak>,
    fitted: [[Peak; 2]; 2],
    samples: Vec<f64>,
    projected: Vec<f64>,
    invalid: bool,
    short_peak: f64,
    amplitudes: [f64; 2],
    halves: [[f64; 2]; 2],
    observed_boundaries: bool,
}

impl SilenceSpectrum {
    pub fn new(format: PcmFormat) -> io::Result<Self> {
        format.validate()?;
        if !(7000..=192000).contains(&format.sample_rate) {
            return Err(invalid_input("Unsupported silence analysis rate"));
        }
        let n = (format.sample_rate as usize).div_ceil(30).saturating_sub(1).max(256);
        let size = 1usize << (usize::BITS - n.leading_zeros());
        let bins = size / 2 + 1;
        Ok(Self {
            format, fft: Fft::<f64>::new(size), size, frames: 0,
            real: vec![0.; size], imaginary: vec![0.; size],
            window: (0..size).map(|i| hann(i, size)).collect(),
            partial: vec![0.; size], channel_powers: vec![0.; bins],
            detected: vec![Peak::default(); format.channels as usize * bins],
            fitted: [[Peak::default(); 2]; 2], samples: vec![0.; size], projected: vec![0.; size],
            invalid: false, short_peak: 0., amplitudes: [0.; 2],
            halves: [[0.; 2]; 2], observed_boundaries: false,
        })
    }

    pub fn window_frames(&self) -> usize { self.size }
    pub fn hop_frames(&self) -> usize { self.size / 2 }
    pub fn invalid_samples(&self) -> bool { self.invalid }
    fn bin_hz(&self, i: usize) -> f64 { i as f64 * self.format.sample_rate as f64 / self.size as f64 }

    pub fn analyze(&mut self, bytes: &[u8], observe_boundaries: bool) -> io::Result<()> {
        let frames = self.format.frames_in(bytes.len())?;
        if frames == 0 || frames > self.size { return Err(invalid_input("Invalid silence spectrum frame count")); }
        self.fitted = [[Peak::default(); 2]; 2];
        self.invalid = false;
        self.frames = frames;
        self.short_peak = 0.;
        self.observed_boundaries = observe_boundaries;
        let size = self.size;
        let hop = self.hop_frames();
        let bins = hop + 1;
        let pad = (size - frames) / 2;
        let partial = frames >= hop && frames < size;
        if partial {
            for i in 0..frames { self.partial[pad+i] = hann(i, frames); }
        }
        let weights = if partial { &self.partial[pad..pad+frames] } else { &self.window[pad..pad+frames] };
        let shift = size as f64 / (if partial { frames - 1 } else { size - 1 }) as f64;
        let angle = if partial { 0. } else { TAU * (pad as f64 + (frames as f64 - size as f64) / 2.) / (size - 1) as f64 };
        let response = Response { frames: frames as f64, size: size as f64, shift, cosine: angle.cos(), sine: angle.sin() };
        let response_gain = response.gain(0.);
        let edge_bins = (2 * size).div_ceil(frames.max(hop));
        let gain = weights.iter().sum::<f64>();
        let scale = 4. / (gain * gain);
        let width = self.format.encoding.bytes_per_sample();
        for channel in 0..self.format.channels as usize {
            let weights = if partial { &self.partial[pad..pad+frames] } else { &self.window[pad..pad+frames] };
            if frames != size { self.real.fill(0.); }
            self.imaginary.fill(0.);
            let mut mean = 0.;
            let mut first_sum = 0.;
            let mut squares = [0.; 2];
            let mut min = f64::INFINITY;
            let mut max = f64::NEG_INFINITY;
            for (i, frame) in bytes.chunks_exact(self.format.frame_bytes()).enumerate() {
                let sample = raw_sample(self.format.encoding, &frame[channel * width..]) as f64;
                self.invalid |= !sample.is_finite();
                let sample = if sample.is_finite() { sample } else { 0. };
                self.samples[i] = sample;
                mean += sample;
                if observe_boundaries {
                    min = min.min(sample);
                    max = max.max(sample);
                    if i < frames / 2 { first_sum += sample; squares[0] += sample * sample; }
                    else { squares[1] += sample * sample; }
                }
                if frames < hop { self.short_peak = self.short_peak.max(sample * sample); }
            }
            let dc = mean / frames as f64;
            if observe_boundaries {
                self.amplitudes[channel] = ((max - min) / 2.).powi(2);
                let first = (frames / 2) as f64;
                let last = frames as f64 - first;
                self.halves[channel] = [
                    if first == 0. { 0. } else { (squares[0] / first - 2. * dc * first_sum / first + dc * dc).max(0.) },
                    (squares[1] / last - 2. * dc * (mean-first_sum) / last + dc * dc).max(0.),
                ];
            }
            for i in 0..frames {
                self.real[self.fft.reverse[pad+i]] = (self.samples[i] - dc) * weights[i];
            }
            self.fft.run(&mut self.real, &mut self.imaginary, true);
            for i in 0..bins {
                let bin_scale = if i == 0 || i == hop { scale * 0.25 } else { scale };
                self.channel_powers[i] = (self.real[i] * self.real[i] + self.imaginary[i] * self.imaginary[i]) * bin_scale;
            }
            for i in 0..bins {
                let mut p = self.channel_powers[i];
                let mut hz = self.bin_hz(i);
                if frames >= hop && i >= 2 && i + 1 < hop && p > 0.
                    && p >= self.channel_powers[i-1] && p >= self.channel_powers[i+1] {
                    let l = self.channel_powers[i-1].sqrt();
                    let r = self.channel_powers[i+1].sqrt();
                    let delta = if frames == size {
                        (2. * (r - l) / (l + 2. * p.sqrt() + r)).clamp(-0.5, 0.5)
                    } else {
                        let (mut low, mut high) = (-0.5, 0.5);
                        for _ in 0..16 {
                            let mid = (low + high) / 2.;
                            if r * response.gain(1. + mid) > l * response.gain(1. - mid) { low = mid; }
                            else { high = mid; }
                        }
                        (low + high) / 2.
                    };
                    let d = delta.abs();
                    let factor = if partial { response.gain(delta) / response_gain }
                        else if d < 1e-8 { 1. } else { (PI*d).sin() / (PI*d * (1.-d*d)) };
                    p /= factor * factor;
                    hz = (i as f64 + delta) * self.format.sample_rate as f64 / size as f64;
                    let error = self.format.sample_rate as f64 / size as f64 / (size-1) as f64;
                    if hz > MAX_HZ as f64 && hz - MAX_HZ as f64 <= error { hz = MAX_HZ as f64; }
                    if hz < MIN_HZ as f64 && MIN_HZ as f64 - hz <= error { hz = MIN_HZ as f64; }
                }
                self.detected[channel*bins+i] = Peak { hz, power: p };
            }
            if frames >= hop { self.calibrate_edges(channel, edge_bins, gain, partial); }
        }
        Ok(())
    }

    fn calibrate_edges(&mut self, channel: usize, edge_bins: usize, weight: f64, partial: bool) {
        let nyquist = self.hop_frames();
        let low = self.channel_powers[1..=edge_bins].iter().copied().fold(0., f64::max)
            > self.channel_powers[edge_bins+1];
        let high = self.format.sample_rate / 2 <= MAX_HZ &&
            self.channel_powers[nyquist-edge_bins+1..=nyquist].iter().copied().fold(0., f64::max)
                > self.channel_powers[nyquist-edge_bins];
        if !low && !high { return; }
        let frames = self.frames;
        let pad = (self.size - frames) / 2;
        let weights = if partial { &self.partial[pad..pad+frames] } else { &self.window[pad..pad+frames] };
        let samples = &self.samples[..frames];
        let mean = weights.iter().zip(samples).map(|(w, s)| w*s).sum::<f64>() / weight;
        let (mut energy, mut centered) = (0., 0.);
        for (&w, &s) in weights.iter().zip(samples) {
            let s = s - mean;
            energy += w*s*s;
            centered += w*s;
        }
        if energy <= 1e-24 { return; }
        if low && self.fit_edge(channel, edge_bins, weight, mean, centered, energy, partial, true) { return; }
        if high { self.fit_edge(channel, edge_bins, weight, mean, centered, energy, partial, false); }
    }

    fn fit_edge(&mut self, channel: usize, edge_bins: usize, weight: f64, mean: f64,
        centered: f64, energy: f64, partial: bool, low: bool,
    ) -> bool {
        let frames = self.frames;
        let rate = self.format.sample_rate as f64;
        let bin_width = rate / self.size as f64;
        let pad = (self.size - frames) / 2;
        let weights = if partial { &self.partial[pad..pad+frames] } else { &self.window[pad..pad+frames] };
        let fit = |hz: f64| tone_fit(hz, rate, &self.samples[..frames], weights, mean, weight, centered);
        let (start, end) = if low { (0.1, (edge_bins+1) as f64 * bin_width) }
            else { (rate / 2. - (edge_bins+1) as f64 * bin_width, rate / 2. - 0.00001) };
        let span = end - start;
        let steps = (span / (bin_width / 2.)).ceil().max(1.) as usize;
        let mut best = 0;
        let mut best_energy = -1.;
        for i in 0..=steps {
            let energy = fit(start + span * i as f64 / steps as f64).energy;
            if energy > best_energy { best = i; best_energy = energy; }
        }
        let mut l = start + span * best.saturating_sub(1) as f64 / steps as f64;
        let mut r = start + span * (best + 1).min(steps) as f64 / steps as f64;
        let ratio = 0.6180339887498949;
        let (mut a, mut b) = (r - ratio * (r-l), l + ratio * (r-l));
        let (mut fa, mut fb) = (fit(a), fit(b));
        for _ in 0..32 {
            if fa.energy > fb.energy {
                r = b; b = a; fb = fa; a = r - ratio * (r-l); fa = fit(a);
            } else {
                l = a; a = b; fa = fb; b = l + ratio * (r-l); fb = fit(b);
            }
        }
        let (mut hz, mut result) = if fa.energy > fb.energy { (a,fa) } else { (b,fb) };
        let explained = result.energy;
        if explained <= 0. || !result.power().is_finite() { return false; }
        if low && hz < MIN_HZ as f64 {
            let edge = fit(MIN_HZ as f64);
            let uncertainty = 9. * (energy - explained).max(0.) / (frames-3) as f64;
            if explained-edge.energy <= uncertainty { hz = MIN_HZ as f64; result = edge; }
        }
        let mut p = result.power();
        if !low {
            let span = (PI - TAU * hz / rate) * (frames - 1) as f64;
            if span < PI {
                let phase = result.sine.atan2(result.cosine);
                let extremum = (phase / PI).ceil() * PI - phase;
                if extremum > span {
                    let end = result.cosine * span.cos() - result.sine * span.sin();
                    p = (result.cosine * result.cosine).max(end * end);
                }
            }
        }
        let isolated = explained >= energy * (1. - 1e-10);
        let nyquist = self.hop_frames();
        if isolated {
            self.fitted[channel] = [Peak::default(); 2];
            let first = channel * (nyquist + 1);
            for peak in &mut self.detected[first+1..first+nyquist+1] { peak.power = 0.; }
        } else {
            let (first, last) = if low { (1, edge_bins) } else { (nyquist-edge_bins, nyquist) };
            self.project_residual(channel, hz, result, first, last, partial);
        }
        self.fitted[channel][(!low) as usize] =
            Peak { hz: if (hz - MIN_HZ as f64).abs() < 0.0001 { MIN_HZ as f64 } else { hz }, power: p };
        isolated
    }

    fn project_residual(&mut self, channel: usize, hz: f64, fit: Fit, first: usize, last: usize, partial: bool) {
        let nyquist = self.hop_frames();
        let frames = self.frames;
        let pad = (self.size - frames) / 2;
        let weights = if partial { &self.partial[pad..pad+frames] } else { &self.window[pad..pad+frames] };
        let angle = TAU * hz / self.format.sample_rate as f64;
        let sum = (frames as f64 * angle / 2.).sin() / (angle / 2.).sin();
        let phase = (frames-1) as f64 * angle / 2.;
        let mean = sum * (fit.cosine * phase.cos() + fit.sine * phase.sin()) / frames as f64;
        let (step_s, step_c) = angle.sin_cos();
        let (mut c, mut s, mut gain) = (1., 0., 0.);
        for (&w, value) in weights.iter().zip(&mut self.projected[..frames]) {
            *value = (fit.cosine * c + fit.sine * s - mean) * w;
            gain += w;
            (c,s) = (c*step_c - s*step_s, s*step_c + c*step_s);
        }
        let scale = 4. / (gain * gain);
        for bin in first..=last {
            let angle = -TAU * bin as f64 / self.size as f64;
            let (step_s, step_c) = angle.sin_cos();
            let (mut s, mut c) = (angle * pad as f64).sin_cos();
            let (mut re, mut im) = (0., 0.);
            for &value in &self.projected[..frames] {
                re += value * c;
                im += value * s;
                (c,s) = (c*step_c - s*step_s, s*step_c + c*step_s);
            }
            self.real[bin] -= re;
            self.imaginary[bin] -= im;
            let bin_scale = if bin == nyquist { scale * 0.25 } else { scale };
            self.detected[channel*(nyquist+1)+bin] = Peak {
                hz: self.bin_hz(bin),
                power: (self.real[bin]*self.real[bin] + self.imaginary[bin]*self.imaginary[bin]) * bin_scale,
            };
        }
    }

    fn boundary_channels(&self, start: bool, minimum: f64) -> u8 {
        if !self.observed_boundaries || self.frames < 2 { return 0; }
        let first = (!start) as usize;
        let mut mask = 0;
        for channel in 0..self.format.channels as usize {
            if self.amplitudes[channel] > minimum && self.halves[channel][first] > self.halves[channel][1-first] * 16. {
                mask |= 1 << channel;
            }
        }
        mask
    }

    fn classify(&self, thresholds: &[f64], config: &SilenceGateConfig, scale: f64, minimum: f64, flat: bool) -> GateDecision {
        if self.invalid || (self.frames < self.hop_frames() && self.short_peak > minimum) { return GateDecision::Baseline; }
        let mut continued = false;
        let bins = self.hop_frames() + 1;
        for channel in 0..self.format.channels as usize {
            for (i, peak) in self.detected[channel*bins..(channel+1)*bins].iter().enumerate().skip(1) {
                if !in_band(peak.hz) { continue; }
                let threshold = if (!flat || !thresholds[i].is_finite()) && peak.hz != self.bin_hz(i) {
                    power(config.threshold(peak.hz))
                } else { thresholds[i] };
                if peak.power > threshold { return GateDecision::Baseline; }
                if scale < 1. && peak.power > threshold * scale { continued = true; }
            }
            for peak in self.fitted[channel] {
                if !in_band(peak.hz) || peak.power <= 0. { continue; }
                let threshold = power(config.threshold(peak.hz));
                if peak.power > threshold { return GateDecision::Baseline; }
                if scale < 1. && peak.power > threshold * scale { continued = true; }
            }
        }
        if continued { GateDecision::Continuation } else { GateDecision::Quiet }
    }

    pub fn accumulate_graph(&self, peaks: &mut SilencePeaks) {
        for value in peaks.iter_mut() { *value = value.max(-120.); }
        let bins = self.hop_frames() + 1;
        for channel in 0..self.format.channels as usize {
            for p in self.detected[channel*bins+1..(channel+1)*bins].iter().chain(&self.fitted[channel]) {
                if !in_band(p.hz) { continue; }
                let bucket = (frequency_fraction(p.hz) * (GRAPH_BINS - 1) as f64).round() as usize;
                peaks[bucket] = peaks[bucket].max((10. * p.power.max(1e-12).log10()) as f32);
            }
        }
    }

    pub fn graph(&self) -> SilencePeaks {
        let mut peaks = [-120.; GRAPH_BINS];
        self.accumulate_graph(&mut peaks);
        peaks
    }
}

fn hann(i: usize, n: usize) -> f64 { 0.5 - 0.5 * (TAU * i as f64 / (n - 1) as f64).cos() }

fn tone_fit(hz: f64, rate: f64, samples: &[f64], weights: &[f64], mean: f64, weight: f64, centered: f64) -> Fit {
    let (step_s, step_c) = (TAU * hz / rate).sin_cos();
    let (mut c, mut s) = (1., 0.);
    let (mut cc, mut ss, mut cs, mut sum_c, mut sum_s, mut xc, mut xs) = (0.,0.,0.,0.,0.,0.,0.);
    for (&sample, &w) in samples.iter().zip(weights) {
        let x = sample - mean;
        cc += w*c*c; ss += w*s*s; cs += w*c*s;
        sum_c += w*c; sum_s += w*s; xc += w*x*c; xs += w*x*s;
        (c,s) = (c*step_c - s*step_s, s*step_c + c*step_s);
    }
    cc -= sum_c*sum_c/weight; ss -= sum_s*sum_s/weight; cs -= sum_c*sum_s/weight;
    xc -= centered*sum_c/weight; xs -= centered*sum_s/weight;
    let det = cc*ss - cs*cs;
    let condition = det / ((cc+ss)*(cc+ss));
    if !condition.is_finite() || condition <= 1e-12 { return Fit::default(); }
    let cosine = (xc*ss - xs*cs) / det;
    let sine = (xs*cc - xc*cs) / det;
    Fit { energy: cosine*xc + sine*xs, cosine, sine }
}

pub enum GateOutput<'a> {
    Audio { bytes: &'a [u8], source_frame: u64, hop_frames: Option<usize> },
    Gap,
}

type Observer<'a> = dyn FnMut(&SilenceSpectrum, usize) -> io::Result<()> + 'a;

pub struct SilenceGateStream {
    config: SilenceGateConfig,
    spectrum: SilenceSpectrum,
    thresholds: Vec<f64>,
    minimum: f64,
    flat: bool,
    buffer: Vec<u8>,
    boundary: Vec<u8>,
    staged: Vec<u8>,
    staged_start: u64,
    filled: usize,
    source_frame: u64,
    retained: u64,
    skipped: u64,
    hold: u64,
    continuation: u64,
    start: bool,
    last_kept: bool,
    finished: bool,
    failed: bool,
}

impl SilenceGateStream {
    pub fn new(format: PcmFormat, config: SilenceGateConfig) -> io::Result<Self> {
        config.validate()?;
        let spectrum = SilenceSpectrum::new(format)?;
        let frames = spectrum.window_frames();
        let thresholds = (0..=spectrum.hop_frames()).map(|i| {
            let hz = spectrum.bin_hz(i);
            if in_band(hz) { power(config.threshold(hz)) } else { f64::INFINITY }
        }).collect();
        let minimum = power(config.points.iter().map(|p| p.db).min().unwrap() as f64);
        let flat = config.points.iter().all(|p| p.db == config.points[0].db);
        Ok(Self {
            config, spectrum, thresholds, minimum, flat, buffer: vec![0; frames * format.frame_bytes()],
            boundary: Vec::new(), staged: Vec::new(), staged_start: 0, filled: 0, source_frame: 0,
            retained: 0, skipped: 0, hold: 0, continuation: 0, start: true,
            last_kept: true, finished: false, failed: false,
        })
    }

    pub fn format(&self) -> PcmFormat { self.spectrum.format }
    pub fn retained_frames(&self) -> u64 { self.retained }
    pub fn skipped_frames(&self) -> u64 { self.skipped }
    pub fn suppressing_silence(&self) -> bool { self.config.enabled && !self.finished && !self.failed && !self.last_kept }

    /// An accept call is one capture packet. Coalescing joins only adjacent
    /// kept hops inside that packet and preserves the original hop timestamps.
    /// Calls must share one input continuity and destination; finish the old
    /// stream before a handoff, or discard it if its persistence is poisoned.
    pub fn accept(
        &mut self, mut pcm: &[u8], coalesce: bool, mut output: impl FnMut(GateOutput<'_>) -> io::Result<()>,
        mut observe: Option<&mut Observer<'_>>,
    ) -> io::Result<()> {
        if self.finished || self.failed { return Err(invalid_input("Silence stream is no longer accepting audio")); }
        let format = self.format();
        let frames = format.frames_in(pcm.len())?;
        if self.source_frame.checked_add(self.filled as u64)
            .and_then(|pending_end| pending_end.checked_add(frames as u64)).is_none() {
            return Err(invalid_input("Silence gate source clock overflow"));
        }
        let window = self.spectrum.window_frames();
        let hop = self.spectrum.hop_frames();
        let width = format.frame_bytes();
        let limit = if coalesce && frames >= window + hop - self.filled {
            let max_read = (format.sample_rate as usize).min((768 * 1024) / width) * width;
            pcm.len().saturating_add(hop * width).min(max_read + hop * width)
        } else { 0 };
        // If a caller catches a callback panic, this stream still cannot be replayed.
        self.failed = true;
        let result = (|| {
            while !pcm.is_empty() {
                let start = self.filled * width;
                let copy = (self.buffer.len() - start).min(pcm.len());
                self.buffer[start..start+copy].copy_from_slice(&pcm[..copy]);
                pcm = &pcm[copy..];
                self.filled += copy / width;
                if self.filled == window { self.emit(hop, limit, false, &mut output, &mut observe)?; }
            }
            self.flush_run(&mut output)
        })();
        if result.is_err() { self.poison(); } else { self.failed = false; }
        result
    }

    fn emit(
        &mut self, count: usize, limit: usize, end: bool,
        output: &mut impl FnMut(GateOutput<'_>) -> io::Result<()>, observe: &mut Option<&mut Observer<'_>>,
    ) -> io::Result<()> {
        let format = self.format();
        let width = format.frame_bytes();
        let use_boundaries = self.config.enabled || observe.is_some();
        if use_boundaries {
            self.spectrum.analyze(&self.buffer[..self.filled * width], self.start || end)?;
            if let Some(callback) = observe.as_mut() { callback(&self.spectrum, count)?; }
        }
        let rate = format.sample_rate as u64;
        let hold_frames = rate / 5;
        let slope = (1. - CONTINUATION_POWER) / (rate - hold_frames).max(1) as f64;
        let scale = if self.last_kept && self.hold == 0 && self.continuation > 0 {
            (1. - self.continuation as f64 * slope).clamp(CONTINUATION_POWER, 1.)
        } else { 1. };
        let decision = if self.config.enabled {
            self.spectrum.classify(&self.thresholds, &self.config, scale, self.minimum, self.flat)
        } else { GateDecision::Quiet };
        let mut baseline = decision == GateDecision::Baseline;
        if use_boundaries {
            let first = if self.start { self.spectrum.boundary_channels(true, self.minimum) } else { 0 };
            let last = if end { self.spectrum.boundary_channels(false, self.minimum) } else { 0 };
            if first != 0 { baseline |= self.boundary_observation(true, first, observe)?; }
            if last != 0 { baseline |= self.boundary_observation(false, last, observe)?; }
        }
        let kept = if !self.config.enabled || baseline || self.hold > 0 { count }
            else if decision == GateDecision::Continuation { (count as u64).min(self.continuation) as usize }
            else { 0 };
        if baseline {
            self.hold = hold_frames;
            self.continuation = rate;
        } else {
            self.hold = self.hold.saturating_sub(count as u64);
            self.continuation = self.continuation.saturating_sub(count as u64);
        }
        if kept > 0 {
            let bytes = kept * width;
            if limit == 0 {
                output(GateOutput::Audio { bytes: &self.buffer[..bytes], source_frame: self.source_frame, hop_frames: None })?;
                self.retained += kept as u64;
            } else {
                if self.staged.len() + bytes > limit { self.flush_run(output)?; }
                let required = self.staged.len() + bytes;
                let capacity = self.staged.capacity();
                if required > capacity {
                    let target = required.max((2 * capacity).min(limit));
                    self.staged.reserve_exact(target - self.staged.len());
                }
                if self.staged.is_empty() { self.staged_start = self.source_frame; }
                self.staged.extend_from_slice(&self.buffer[..bytes]);
            }
        }
        if kept < count {
            self.flush_run(output)?;
            if self.last_kept || kept != 0 { output(GateOutput::Gap)?; }
            self.skipped += (count - kept) as u64;
        }
        self.last_kept = kept == count;
        self.source_frame += count as u64;
        self.start = false;
        self.buffer.copy_within(count * width..self.filled * width, 0);
        self.filled -= count;
        Ok(())
    }

    fn boundary_observation(&mut self, start: bool, channels: u8, observe: &mut Option<&mut Observer<'_>>) -> io::Result<bool> {
        let format = self.format();
        let width = format.frame_bytes();
        let sample_width = format.encoding.bytes_per_sample();
        let size = self.spectrum.window_frames();
        let hop = self.spectrum.hop_frames();
        let count = self.filled.min(hop);
        let mut source = if start { -(hop as isize) } else { self.filled as isize - hop as isize };
        let silence = if format.encoding == SampleEncoding::U8 { 128 } else { 0 };
        self.boundary.resize(size * width, silence);
        self.boundary.fill(silence);
        for dst in self.boundary.chunks_exact_mut(width) {
            let src = source.clamp(0, self.filled as isize - 1) as usize * width;
            for channel in 0..format.channels as usize {
                if channels & (1 << channel) != 0 {
                    let off = channel * sample_width;
                    dst[off..off+sample_width].copy_from_slice(&self.buffer[src+off..src+off+sample_width]);
                }
            }
            source += 1;
        }
        debug_assert!(count > 0);
        self.spectrum.analyze(&self.boundary, false)?;
        if let Some(callback) = observe.as_mut() { callback(&self.spectrum, 0)?; }
        Ok(self.config.enabled && self.spectrum.classify(&self.thresholds, &self.config, 1., self.minimum, self.flat) == GateDecision::Baseline)
    }

    fn flush_run(&mut self, output: &mut impl FnMut(GateOutput<'_>) -> io::Result<()>) -> io::Result<()> {
        if self.staged.is_empty() { return Ok(()); }
        // Retire the staged span before calling a sink that may append only a prefix.
        let mut staged = std::mem::take(&mut self.staged);
        let frames = staged.len() / self.format().frame_bytes();
        let hop = self.spectrum.hop_frames();
        let result = output(GateOutput::Audio {
            bytes: &staged, source_frame: self.staged_start, hop_frames: (frames > hop).then_some(hop),
        });
        staged.clear();
        self.staged = staged;
        result?;
        self.retained += frames as u64;
        Ok(())
    }

    fn poison(&mut self) {
        self.failed = true;
        self.staged.clear();
        self.filled = 0; // Neither the failed emission nor its lookahead can be replayed.
    }

    fn flush_pending(&mut self, mut output: impl FnMut(GateOutput<'_>) -> io::Result<()>,
        mut observe: Option<&mut Observer<'_>>,
    ) -> io::Result<()> {
        if self.filled == 0 || self.failed { return Ok(()); }
        // The owned tail is one emission even when larger than a full hop.
        self.failed = true;
        let result = self.emit(self.filled, 0, true, &mut output, &mut observe);
        if result.is_err() { self.poison(); } else { self.failed = false; }
        self.start = true;
        result
    }

    /// Snapshot without retiring the hold/continuation clock.
    pub fn flush(&mut self, output: impl FnMut(GateOutput<'_>) -> io::Result<()>, observe: Option<&mut Observer<'_>>) -> io::Result<()> {
        if self.finished { return Ok(()); }
        self.flush_pending(output, observe)
    }

    pub fn finish(&mut self, output: impl FnMut(GateOutput<'_>) -> io::Result<()>, observe: Option<&mut Observer<'_>>) -> io::Result<()> {
        if self.finished { return Ok(()); }
        self.finished = true;
        self.flush_pending(output, observe)
    }
}

/// Original rounded per-hop timestamp, not one direct conversion of all
/// offsets. One-shot overflow may split an already-rounded first hop.
#[derive(Clone, Copy, Debug)]
pub struct KeptHopTimestamps {
    pub stream_started_at_millis: u64,
    pub source_frame: u64,
    pub sample_rate: u32,
    pub hop_frames: usize,
}

impl KeptHopTimestamps {
    const MAX_MILLIS: u64 = i64::MAX as u64;

    fn frame_millis(self, frames: u64) -> u64 {
        ((frames as u128 * 1000) / self.sample_rate.max(1) as u128).min(Self::MAX_MILLIS as u128) as u64
    }

    pub fn at_frame(self, frame: usize) -> u64 {
        let within = frame % self.hop_frames.max(1);
        let hop_source = self.source_frame.saturating_add((frame - within) as u64).min(i64::MAX as u64);
        self.stream_started_at_millis.saturating_add(self.frame_millis(hop_source))
            .saturating_add(self.frame_millis(within as u64))
            .min(Self::MAX_MILLIS)
    }

    pub fn at_overflow_frame(self, first: usize, frame: usize) -> u64 {
        let hop = self.hop_frames.max(1);
        if frame < hop - first % hop { self.at_frame(first).saturating_add(self.frame_millis(frame as u64)).min(Self::MAX_MILLIS) }
        else { self.at_frame(first.saturating_add(frame)) }
    }
}

const MILLION: u64 = 1_000_000;
const BILLION: u64 = 1_000_000_000;
pub const SAMPLE_TIMED_MILLIS: u64 = 4000;
pub const SAMPLE_EDGE_MILLIS: u64 = 500;
pub const SAMPLE_STARTUP_TIMEOUT_MILLIS: u64 = 3000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CalibrationFailure { Cancelled, TooLoud, TooShort, TooLong, TimedOut, TimingUnavailable, FormatChanged, InvalidPcm }

#[derive(Clone, Debug, PartialEq)]
pub struct CalibrationResult {
    pub points: Vec<SilencePoint>,
    pub sample_rate: u32,
    pub peaks: SilencePeaks,
}

#[derive(Clone, Copy)]
enum SampleControl { Timed, Held, Released(u64) }

#[derive(Clone, Copy, Debug)]
pub struct CalibrationProgress {
    pub fraction: f32,
    pub sample_rate: Option<u32>,
    pub elapsed_millis: u64,
    pub held: bool,
    pub peaks: SilencePeaks,
}

struct SamplePcm {
    analyzer: SilenceGateStream,
    tail: Vec<u8>,
    tail_start: usize,
    tail_count: usize,
    analyzed: u64,
}

impl SamplePcm {
    fn analyze(analyzer: &mut SilenceGateStream, peaks: &mut SilencePeaks, bytes: &[u8]) -> io::Result<()> {
        if bytes.is_empty() { return Ok(()); }
        analyzer.accept(bytes, false, |_| Ok(()), Some(&mut |s: &SilenceSpectrum, _| observe_sample(peaks, s)))
    }

    fn drain(&mut self, length: usize, peaks: &mut SilencePeaks) -> io::Result<()> {
        if length == 0 { return Ok(()); }
        let head = length.min(self.tail.len() - self.tail_start);
        Self::analyze(&mut self.analyzer, peaks, &self.tail[self.tail_start..self.tail_start+head])?;
        Self::analyze(&mut self.analyzer, peaks, &self.tail[..length-head])?;
        self.tail_start = (self.tail_start + length) % self.tail.len();
        self.tail_count -= length;
        self.analyzed += (length / self.analyzer.format().frame_bytes()) as u64;
        Ok(())
    }

    fn useful(&mut self, held: bool, bytes: &[u8], peaks: &mut SilencePeaks) -> io::Result<()> {
        if !held {
            Self::analyze(&mut self.analyzer, peaks, bytes)?;
            self.analyzed += (bytes.len() / self.analyzer.format().frame_bytes()) as u64;
        } else if bytes.len() >= self.tail.len() {
            self.drain(self.tail_count, peaks)?;
            let n = bytes.len() - self.tail.len();
            Self::analyze(&mut self.analyzer, peaks, &bytes[..n])?;
            self.analyzed += (n / self.analyzer.format().frame_bytes()) as u64;
            self.tail.copy_from_slice(&bytes[n..]);
            self.tail_start = 0;
            self.tail_count = self.tail.len();
        } else {
            self.drain((self.tail_count + bytes.len()).saturating_sub(self.tail.len()), peaks)?;
            let end = (self.tail_start + self.tail_count) % self.tail.len();
            let head = bytes.len().min(self.tail.len() - end);
            self.tail[end..end+head].copy_from_slice(&bytes[..head]);
            self.tail[..bytes.len()-head].copy_from_slice(&bytes[head..]);
            self.tail_count += bytes.len();
        }
        Ok(())
    }
}

fn observe_sample(peaks: &mut SilencePeaks, spectrum: &SilenceSpectrum) -> io::Result<()> {
    if spectrum.invalid_samples() { return Err(invalid_data("Invalid calibration PCM")); }
    spectrum.accumulate_graph(peaks);
    Ok(())
}

fn ceil_sample_frames(nanos: u64, rate: u32) -> u64 {
    (nanos as u128 * rate as u128).div_ceil(BILLION as u128).min(u64::MAX as u128) as u64
}

/// Sample only in memory. The caller owns recorder binding, monotonic clock,
/// admission scheduling and the post-recorder-cleanup UI publication barrier.
pub struct SilenceCalibration {
    start_nanos: u64,
    deadline_nanos: u64,
    control: SampleControl,
    held_audio: bool,
    frames: u64,
    format: Option<PcmFormat>,
    pcm: Option<SamplePcm>,
    peaks: SilencePeaks,
    clocked: bool,
    unclocked: bool,
    completed: Option<Result<CalibrationResult, CalibrationFailure>>,
}

impl SilenceCalibration {
    pub fn new(start_nanos: u64, held: bool) -> Self {
        Self {
            start_nanos,
            deadline_nanos: start_nanos.saturating_add(SAMPLE_STARTUP_TIMEOUT_MILLIS * MILLION),
            control: if held { SampleControl::Held } else { SampleControl::Timed },
            held_audio: held, frames: 0, format: None, pcm: None, peaks: [-120.; GRAPH_BINS],
            clocked: false, unclocked: false, completed: None,
        }
    }

    pub fn running(&self) -> bool { self.completed.is_none() }
    pub fn deadline_nanos(&self) -> u64 { self.deadline_nanos }
    pub fn result(&self) -> Option<&Result<CalibrationResult, CalibrationFailure>> { self.completed.as_ref() }

    fn fail(&mut self, failure: CalibrationFailure) {
        if self.running() { self.completed = Some(Err(failure)); self.pcm = None; }
    }

    pub fn cancel(&mut self) { self.fail(CalibrationFailure::Cancelled); }

    pub fn timing_unavailable(&self) -> bool { self.unclocked && !self.clocked }

    pub fn expire(&mut self, now: u64) -> bool {
        if !self.running() || now < self.deadline_nanos { return false; }
        self.fail(if self.timing_unavailable() { CalibrationFailure::TimingUnavailable } else { CalibrationFailure::TimedOut });
        true
    }

    pub fn release(&mut self, at_nanos: u64) {
        if self.running() && matches!(self.control, SampleControl::Held) {
            self.control = SampleControl::Released(at_nanos);
            if self.pcm.is_none() {
                self.fail(if self.timing_unavailable() { CalibrationFailure::TimingUnavailable } else { CalibrationFailure::TooShort });
            }
        }
    }

    pub fn use_timed_sample(&mut self) {
        if self.running() && matches!(self.control, SampleControl::Held) {
            self.control = SampleControl::Timed;
            let millis = if self.pcm.is_none() { SAMPLE_STARTUP_TIMEOUT_MILLIS } else { 10_000 };
            self.deadline_nanos = self.start_nanos.saturating_add(millis * MILLION);
        }
    }

    fn convert_to_timed(&mut self) -> io::Result<()> {
        if !self.held_audio || !matches!(self.control, SampleControl::Timed) { return Ok(()); }
        self.held_audio = false;
        let Some(format) = self.format else { return Ok(()); };
        let target = format.sample_rate as u64 * SAMPLE_TIMED_MILLIS / 1000;
        if self.frames > target { self.fail(CalibrationFailure::TooLong); return Ok(()); }
        if let Some(pcm) = &mut self.pcm {
            if let Err(e) = pcm.drain(pcm.tail_count, &mut self.peaks) {
                self.fail(CalibrationFailure::InvalidPcm);
                return Err(e);
            }
            pcm.tail = Vec::new();
            if self.frames == target { return self.finish_sample(); }
        }
        Ok(())
    }

    /// Called by the audio owner when controls arrive without a new packet.
    pub fn process_pending_control(&mut self) -> io::Result<()> {
        if !self.running() { return Ok(()); }
        self.convert_to_timed()?;
        if self.running() && matches!(self.control, SampleControl::Released(_)) { self.finish_held()?; }
        Ok(())
    }

    pub fn accept_captured(&mut self, format: PcmFormat, bytes: &[u8], captured_at: Option<u64>, ended_at: u64) -> io::Result<()> {
        if !self.running() || self.expire(ended_at) { return Ok(()); }
        let frames = match format.frames_in(bytes.len()) {
            Ok(frames) => frames as u64,
            Err(error) => { self.fail(CalibrationFailure::InvalidPcm); return Err(error); }
        };
        let capture = captured_at.filter(|&at| at <= ended_at);
        if frames != 0 {
            if capture.is_some() { self.clocked = true; } else { self.unclocked = true; }
        }
        let Some(capture) = capture else { return self.process_pending_control(); };
        let before_press = ceil_sample_frames(self.start_nanos.saturating_sub(capture), format.sample_rate).min(frames);
        self.accept(format, &bytes[before_press as usize * format.frame_bytes()..], ended_at)
    }

    fn accept(&mut self, format: PcmFormat, bytes: &[u8], ended_at: u64) -> io::Result<()> {
        if self.format.is_some_and(|existing| existing != format) {
            self.fail(CalibrationFailure::FormatChanged);
            return Ok(());
        }
        self.convert_to_timed()?;
        if !self.running() { return Ok(()); }
        let width = format.frame_bytes();
        let rate = format.sample_rate;
        let available = (bytes.len()/width) as u64;
        let late = if let SampleControl::Released(released) = self.control {
            ceil_sample_frames(ended_at.saturating_sub(released), rate)
        } else { 0 };
        let limit = if self.held_audio { rate as u64 * 60 } else { rate as u64 * SAMPLE_TIMED_MILLIS / 1000 };
        let accepted = available.saturating_sub(late).min(limit.saturating_sub(self.frames));
        if accepted > 0 && self.pcm.is_none() {
            let analyzer = match SilenceGateStream::new(format, SilenceGateConfig::default()) {
                Ok(analyzer) => analyzer,
                Err(error) => { self.fail(CalibrationFailure::InvalidPcm); return Err(error); }
            };
            let tail_len = if self.held_audio { edge_frames(rate) as usize * width } else { 0 };
            self.pcm = Some(SamplePcm { analyzer, tail: vec![0; tail_len], tail_start: 0, tail_count: 0, analyzed: 0 });
            self.format = Some(format);
            self.deadline_nanos = self.start_nanos.saturating_add(
                if matches!(self.control, SampleControl::Held) { 60 * BILLION } else { 10 * BILLION });
        }
        let discard = accepted.min(edge_frames(rate).saturating_sub(self.frames));
        if discard < accepted {
            let useful = &bytes[discard as usize * width..accepted as usize * width];
            if let Err(e) = self.pcm.as_mut().unwrap().useful(self.held_audio, useful, &mut self.peaks) {
                self.fail(CalibrationFailure::InvalidPcm);
                return Err(e);
            }
        }
        self.frames += accepted;
        if matches!(self.control, SampleControl::Released(_)) {
            self.finish_held()?;
        } else if self.frames >= limit {
            if self.held_audio { self.fail(CalibrationFailure::TimedOut); }
            else { self.finish_sample()?; }
        }
        Ok(())
    }

    fn finish_held(&mut self) -> io::Result<()> {
        match &self.pcm {
            Some(pcm) if pcm.analyzed >= edge_frames(pcm.analyzer.format().sample_rate) => self.finish_sample(),
            _ => {
                self.fail(if self.timing_unavailable() { CalibrationFailure::TimingUnavailable } else { CalibrationFailure::TooShort });
                Ok(())
            }
        }
    }

    fn finish_sample(&mut self) -> io::Result<()> {
        let Some(mut pcm) = self.pcm.take() else {
            self.fail(CalibrationFailure::TooShort);
            return Ok(());
        };
        if let Err(e) = pcm.analyzer.finish(|_| Ok(()), Some(&mut |s: &SilenceSpectrum, _| observe_sample(&mut self.peaks, s))) {
            self.fail(CalibrationFailure::InvalidPcm);
            return Err(e);
        }
        if self.peaks.iter().any(|&peak| peak > -18.) {
            self.fail(CalibrationFailure::TooLoud);
        } else {
            let rate = pcm.analyzer.format().sample_rate;
            let points = match sampled_silence_curve(&self.peaks, (rate / 2).min(MAX_HZ), DEFAULT_CLEARANCE_DB) {
                Ok(points) => points,
                Err(error) => { self.fail(CalibrationFailure::InvalidPcm); return Err(error); }
            };
            self.completed = Some(Ok(CalibrationResult { points, sample_rate: rate, peaks: self.peaks }));
        }
        Ok(())
    }

    pub fn progress(&self) -> CalibrationProgress {
        let rate = self.format.map(|f| f.sample_rate);
        let elapsed = rate.map_or(0, |r| self.frames * 1000 / r as u64);
        let duration = if self.held_audio { 3 * SAMPLE_EDGE_MILLIS } else { SAMPLE_TIMED_MILLIS };
        CalibrationProgress {
            fraction: if matches!(self.completed, Some(Ok(_))) { 1. } else { (elapsed as f32 / duration as f32).min(0.99) },
            sample_rate: rate, elapsed_millis: elapsed, held: self.held_audio, peaks: self.peaks,
        }
    }
}

fn edge_frames(rate: u32) -> u64 { (rate as u64 * SAMPLE_EDGE_MILLIS).div_ceil(1000) }

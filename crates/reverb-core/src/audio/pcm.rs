use super::invalid_input;
use std::{f64::consts::PI, io, sync::OnceLock};

pub const BATCH_BYTES: usize = 64 * 1024;
pub const MAX_FILTER_RADIUS: usize = 4096;

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub enum SampleEncoding {
    U8,
    I16,
    F32,
}

impl SampleEncoding {
    pub const fn bytes_per_sample(self) -> usize {
        match self {
            Self::U8 => 1,
            Self::I16 => 2,
            Self::F32 => 4,
        }
    }

    pub const fn storage_code(self) -> u8 {
        match self {
            Self::U8 => 1,
            Self::I16 => 2,
            Self::F32 => 3,
        }
    }

    pub const fn from_storage_code(code: u8) -> Option<Self> {
        match code {
            1 => Some(Self::U8),
            2 => Some(Self::I16),
            3 => Some(Self::F32),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
pub struct PcmFormat {
    pub sample_rate: u32,
    pub channels: u16,
    pub encoding: SampleEncoding,
}

impl PcmFormat {
    pub fn validate(self) -> io::Result<()> {
        if !(1..=i32::MAX as u32).contains(&self.sample_rate) || !(1..=2).contains(&self.channels) {
            return Err(invalid_input("Invalid PCM rate or channel count"));
        }
        Ok(())
    }

    pub const fn frame_bytes(self) -> usize {
        self.channels as usize * self.encoding.bytes_per_sample()
    }

    pub fn frames_in(self, byte_count: usize) -> io::Result<usize> {
        self.validate()?;
        if byte_count % self.frame_bytes() != 0 {
            return Err(invalid_input("PCM does not contain whole frames"));
        }
        Ok(byte_count / self.frame_bytes())
    }
}

pub(super) fn raw_sample(encoding: SampleEncoding, bytes: &[u8]) -> f32 {
    match encoding {
        SampleEncoding::U8 => (bytes[0] as f32 - 128.) / 128.,
        SampleEncoding::I16 => i16::from_le_bytes(bytes[..2].try_into().unwrap()) as f32 / 32768.,
        SampleEncoding::F32 => f32::from_le_bytes(bytes[..4].try_into().unwrap()),
    }
}

fn sanitize(sample: f32) -> f32 {
    if sample.is_finite() { sample.clamp(-1., 1.) } else { 0. }
}

pub fn decode_sample(encoding: SampleEncoding, bytes: &[u8]) -> io::Result<f32> {
    if bytes.len() < encoding.bytes_per_sample() {
        return Err(invalid_input("Truncated PCM sample"));
    }
    Ok(sanitize(raw_sample(encoding, bytes)))
}

fn store_sample(encoding: SampleEncoding, sample: f32, bytes: &mut [u8]) {
    let sample = sanitize(sample);
    match encoding {
        SampleEncoding::U8 => bytes[0] = ((sample * 128. + 128.) as f64 + 0.5).floor() as u8,
        SampleEncoding::I16 => {
            // Kotlin roundToInt ties towards positive infinity, including negative samples.
            let value = ((sample * 32768.) as f64 + 0.5).floor() as i16;
            bytes[..2].copy_from_slice(&value.to_le_bytes());
        }
        SampleEncoding::F32 => bytes[..4].copy_from_slice(&sample.to_le_bytes()),
    }
}

pub fn encode_sample(encoding: SampleEncoding, sample: f32, bytes: &mut [u8]) -> io::Result<()> {
    if bytes.len() < encoding.bytes_per_sample() {
        return Err(invalid_input("Insufficient PCM sample space"));
    }
    store_sample(encoding, sample, bytes);
    Ok(())
}

pub fn decode(format: PcmFormat, bytes: &[u8], samples: &mut [f32]) -> io::Result<()> {
    format.frames_in(bytes.len())?;
    let width = format.encoding.bytes_per_sample();
    if bytes.len() / width != samples.len() {
        return Err(invalid_input("PCM decode buffer length mismatch"));
    }
    for (input, output) in bytes.chunks_exact(width).zip(samples) {
        *output = sanitize(raw_sample(format.encoding, input));
    }
    Ok(())
}

pub fn encode(format: PcmFormat, samples: &[f32], bytes: &mut [u8]) -> io::Result<()> {
    format.frames_in(bytes.len())?;
    let width = format.encoding.bytes_per_sample();
    if bytes.len() / width != samples.len() {
        return Err(invalid_input("PCM encode buffer length mismatch"));
    }
    for (&input, output) in samples.iter().zip(bytes.chunks_exact_mut(width)) {
        store_sample(format.encoding, input, output);
    }
    Ok(())
}

const LOBES: f64 = 32.;
const TABLE_STEPS: f64 = 1024.;
const TABLE_LEN: usize = (LOBES * TABLE_STEPS) as usize;
static KERNEL: OnceLock<Vec<f32>> = OnceLock::new();

#[derive(Clone, Copy)]
struct Phase {
    center: i128,
    fraction: f64,
}

impl Phase {
    fn new(position: f64) -> io::Result<Self> {
        if !position.is_finite() { return Err(invalid_input("Invalid PCM sample position")); }
        let integer = position.floor();
        let center = integer as i128;
        // Index zero is an integer in the reference, even for position -0.0.
        let fraction = if center == 0 { position } else { position - integer };
        Ok(Self { center, fraction })
    }

    fn clip(index: i128, frames: u64) -> u64 {
        index.clamp(0, i128::from(frames - 1)) as u64
    }
}

pub struct PcmRateConverter {
    radius: usize,
    cutoff: f64,
    fraction: f64,
    weights: Vec<f64>,
    weight_sum: f64,
}

impl PcmRateConverter {
    pub fn new(source_step: f64) -> io::Result<Self> {
        let radius = if source_step > 1. { (LOBES * source_step / 0.9).ceil() } else { 0. };
        if !source_step.is_finite() || source_step <= 0. || radius > MAX_FILTER_RADIUS as f64 {
            return Err(invalid_input("Invalid PCM conversion ratio"));
        }
        let radius = radius as usize;
        Ok(Self {
            radius,
            cutoff: if radius == 0 { 1. } else { 0.9 / source_step },
            fraction: f64::NAN,
            weights: if radius == 0 { Vec::new() } else { vec![0.; radius * 2 + 1] },
            weight_sum: 0.,
        })
    }

    pub fn radius(&self) -> usize { self.radius }

    fn window(&self, phase: Phase, frames: u64) -> (u64, u64) {
        let radius = self.radius as i128;
        (Phase::clip(phase.center.saturating_sub(radius), frames),
            Phase::clip(phase.center.saturating_add(radius.max(1)), frames))
    }

    /// Interleaved-compatible stereo convolution; duplicate mono in the accessor.
    pub fn sample(
        &mut self,
        position: f64,
        frames: u64,
        at: impl FnMut(u64) -> [f32; 2],
    ) -> io::Result<[f32; 2]> {
        if frames == 0 { return Err(invalid_input("Empty PCM conversion source")); }
        let mut phase = Phase::new(position)?;
        let last = i128::from(frames - 1);
        if phase.center < 0 {
            phase = Phase { center: 0, fraction: 0. };
        } else if phase.center > last {
            phase = Phase { center: last, fraction: 1. };
        }
        Ok(self.sample_phase(phase, frames, at))
    }

    // Verified stream normalization keeps its grid center, even when it is
    // outside the admitted window. Only individual tap indices are clipped.
    fn sample_phase(&mut self, phase: Phase, frames: u64, mut at: impl FnMut(u64) -> [f32; 2]) -> [f32; 2] {
        let Phase { center, fraction } = phase;
        if self.radius == 0 {
            let a = at(Phase::clip(center, frames));
            let b = at(Phase::clip(center.saturating_add(1), frames));
            return std::array::from_fn(|ch| a[ch] + (b[ch] - a[ch]) * fraction as f32);
        }
        if self.fraction != fraction {
            let table = KERNEL.get_or_init(|| (0..=TABLE_LEN).map(|i| {
                if i == 0 { return 1.; }
                let x = i as f64 / TABLE_STEPS;
                let window = 0.42 + 0.5 * (PI * x / LOBES).cos() + 0.08 * (2. * PI * x / LOBES).cos();
                ((PI * x).sin() / (PI * x) * window) as f32
            }).collect());
            self.weight_sum = 0.;
            for (tap, weight) in self.weights.iter_mut().enumerate() {
                let index = ((tap as f64 - self.radius as f64 - fraction) * self.cutoff).abs() * TABLE_STEPS;
                *weight = if index >= TABLE_LEN as f64 { 0. } else {
                    let i = index as usize;
                    table[i] as f64 + (table[i + 1] - table[i]) as f64 * (index - i as f64)
                };
                self.weight_sum += *weight;
            }
            self.fraction = fraction;
        }
        let start = center.saturating_sub(self.radius as i128);
        let mut sum = [0.; 2];
        for (tap, &weight) in self.weights.iter().enumerate() {
            let pair = at(Phase::clip(start.saturating_add(tap as i128), frames));
            sum[0] += pair[0] as f64 * weight;
            sum[1] += pair[1] as f64 * weight;
        }
        sum.map(|x| (x / self.weight_sum) as f32)
    }
}

/// FIR from the original shuttle. `output` can request only a grain prefix
/// for phase matching, but the position of every sample is still defined by
/// the complete grain. Output amplitudes use the signed i16 scale.
pub fn filter_shuttle_pcm16(
    source: &[u8], channels: u16, reverse: bool, complete_grain_frames: usize, source_step: f64,
    output: &mut [f32], mut check: impl FnMut() -> io::Result<()>,
) -> io::Result<()> {
    if !(1..=2).contains(&channels) { return Err(invalid_input("Invalid shuttle channel count")); }
    let channels = channels as usize;
    let width = channels * 2;
    let frames = source.len() / width;
    let prefix = output.len() / channels;
    if source.len() % width != 0 || output.len() % channels != 0 ||
        !(1..=frames).contains(&complete_grain_frames) || !(1..=complete_grain_frames).contains(&prefix)
        || source_step < 1. || (complete_grain_frames > 1
            && source_step != (frames - 1) as f64 / (complete_grain_frames - 1) as f64) {
        return Err(invalid_input("Invalid shuttle grain geometry"));
    }
    check()?;
    let mut fir = PcmRateConverter::new(source_step)?;
    let at = |frame: u64| {
        let frame = frame as usize;
        let byte = if reverse { (frames - 1 - frame) * width } else { frame * width };
        let read = |i: usize| i16::from_le_bytes([source[i], source[i+1]]) as f32;
        let first = read(byte);
        [first, if channels == 2 { read(byte + 2) } else { first }]
    };
    for (i, frame) in output.chunks_exact_mut(channels).enumerate() {
        if i & 127 == 0 { check()?; }
        let pos = if complete_grain_frames == 1 { (frames / 2) as f64 }
            else { i as f64 * (frames - 1) as f64 / (complete_grain_frames - 1) as f64 };
        let samples = fir.sample(pos, frames as u64, at)?;
        frame.copy_from_slice(&samples[..channels]);
    }
    check()
}

/// One proven continuous PCM run, including only explicitly admitted context.
/// The format and frame count describe a fixed logical span for this reader.
/// The implementation must validate durable payloads before returning any bytes.
pub trait FrameSource {
    fn format(&self) -> PcmFormat;
    fn frame_count(&self) -> u64;
    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()>;

    fn read_frames_checked(
        &mut self, first: u64, bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        check()?;
        self.read_frames_exact(first, bytes)?;
        check()
    }
}

/// Explicit clipping boundary, e.g. for audition/trim where filter support
/// must not read samples beyond the user's selection.
pub struct FrameWindow<'a, S: ?Sized> {
    source: &'a mut S,
    start: u64,
    frames: u64,
}

impl<'a, S: FrameSource + ?Sized> FrameWindow<'a, S> {
    pub fn new(source: &'a mut S, range: std::ops::Range<u64>) -> io::Result<Self> {
        source.format().validate()?;
        if range.start > range.end || range.end > source.frame_count() {
            return Err(invalid_input("Invalid PCM source window"));
        }
        Ok(Self { source, start: range.start, frames: range.end - range.start })
    }

    fn offset(&self, first: u64, bytes: usize) -> io::Result<u64> {
        let count = self.source.format().frames_in(bytes)? as u64;
        if first > self.frames || count > self.frames - first {
            return Err(invalid_input("PCM read outside admitted source window"));
        }
        Ok(self.start + first)
    }
}

impl<S: FrameSource + ?Sized> FrameSource for FrameWindow<'_, S> {
    fn format(&self) -> PcmFormat { self.source.format() }
    fn frame_count(&self) -> u64 { self.frames }

    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        let first = self.offset(first, bytes.len())?;
        self.source.read_frames_exact(first, bytes)
    }

    fn read_frames_checked(
        &mut self, first: u64, bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        let first = self.offset(first, bytes.len())?;
        self.source.read_frames_checked(first, bytes, check)
    }
}

#[derive(Clone, Copy, Debug)]
pub struct OutputGrid {
    source_step: f64,
    first_source_position: f64,
    selection: Option<(u64, u64)>,
    target_frames: Option<u64>,
}

impl OutputGrid {
    /// Explicit sampling positions in a source with no separate selection halo.
    pub fn new(source_step: f64, first_source_position: f64) -> Self {
        Self { source_step, first_source_position, selection: None, target_frames: None }
    }

    /// Explicit positions relative to the selection, with separately admitted context.
    pub fn with_context(source_step: f64, first_source_position: f64, start: u64, source_frames: u64) -> Self {
        Self { selection: Some((start, source_frames)), ..Self::new(source_step, first_source_position) }
    }

    /// Count-based phase for the entire run, before dropping any output prefix.
    /// `start` is the number of admitted source frames before the selection.
    pub fn for_counts(start: u64, source_frames: u64, target_frames: u64) -> Self {
        Self {
            source_step: source_frames as f64 / target_frames as f64,
            first_source_position: 0.,
            selection: Some((start, source_frames)),
            target_frames: Some(target_frames),
        }
    }
}

/// Deliver borrowed, aligned batches; run once per continuous source format and
/// never expose context from a different capture continuity or outside a preview's selection.
/// `target_range` uses whole-run indices; explicit grids use its end as the full count.
pub fn normalize(
    source: &mut (impl FrameSource + ?Sized),
    target: PcmFormat,
    target_range: std::ops::Range<u64>,
    grid: OutputGrid,
    max_batch_bytes: usize,
    mut check: impl FnMut() -> io::Result<()>,
    mut consume: impl FnMut(&[u8]) -> io::Result<()>,
) -> io::Result<u64> {
    check()?;
    let format = source.format();
    format.validate()?;
    target.validate()?;
    let width = format.frame_bytes();
    let out_width = target.frame_bytes();
    if !(out_width..=BATCH_BYTES).contains(&max_batch_bytes) || target_range.start > target_range.end
        || !grid.first_source_position.is_finite() {
        return Err(invalid_input("Invalid PCM output window or batch"));
    }
    let frames = source.frame_count();
    let (start, selected) = grid.selection.unwrap_or((0, frames));
    let target_frames = grid.target_frames.unwrap_or(target_range.end);
    if start.checked_add(selected).is_none_or(|end| end > frames) || target_range.end > target_frames {
        return Err(invalid_input("PCM grid lies outside the admitted window"));
    }
    let total = target_range.end - target_range.start;
    if total == 0 { return Ok(0); }
    let produced = total.checked_mul(out_width as u64).ok_or_else(|| invalid_input("PCM output too large"))?;
    if selected == 0 { return Err(invalid_input("Empty PCM conversion source")); }
    let mut converter = PcmRateConverter::new(grid.source_step)?;
    let batch = max_batch_bytes / out_width;
    let mut output = vec![0; batch * out_width];
    let origin = grid.first_source_position;
    let identical = grid.source_step == 1. && origin == 0. && target_frames == selected
        && format.channels == target.channels && format.encoding == target.encoding;
    let radius = converter.radius();
    let phase_at = |index: u64| -> io::Result<Phase> {
        let source_position = if grid.target_frames.is_some() {
            index as f64 * selected as f64 / target_frames as f64
        } else {
            origin + index as f64 * grid.source_step
        };
        // The reference adds leading context after computing the grid position.
        Phase::new(start as f64 + source_position)
    };
    let capacity = if identical { 0 } else {
        let (low, _) = converter.window(phase_at(target_range.start)?, frames);
        let (_, high) = converter.window(phase_at(target_range.end - 1)?, frames);
        (high - low + 1).min((BATCH_BYTES / width).max(radius * 2 + 2) as u64) as usize
    };
    let mut input = vec![0; capacity * width];
    let mut decoded = vec![[0.; 2]; capacity];
    let mut cached = 0..0;
    let mut index = target_range.start;
    while index < target_range.end {
        check()?;
        let count = (target_range.end - index).min(batch as u64) as usize;
        let bytes = &mut output[..count * out_width];
        if identical {
            source.read_frames_checked(start + index, bytes, &mut check)?;
        } else {
            // Do not prefetch another payload solely because scratch has room.
            let (_, batch_end) = converter.window(phase_at(index + count as u64 - 1)?, frames);
            for (i, frame) in bytes.chunks_exact_mut(out_width).enumerate() {
                if i & 255 == 0 { check()?; }
                let phase = phase_at(index + i as u64)?;
                let (low, high) = converter.window(phase, frames);
                if low < cached.start || high >= cached.end {
                    // Retain the verified overlap when a forward read crosses a batch boundary.
                    let keep = if cached.contains(&low) { (cached.end - low) as usize } else { 0 };
                    if keep > 0 {
                        let start = (low - cached.start) as usize;
                        decoded.copy_within(start..start + keep, 0);
                    }
                    let read = (batch_end - low + 1).min(capacity as u64) as usize;
                    let bytes = &mut input[..(read - keep) * width];
                    source.read_frames_checked(low + keep as u64, bytes, &mut check)?;
                    let sample_width = format.encoding.bytes_per_sample();
                    for (pcm, pair) in bytes.chunks_exact(width).zip(&mut decoded[keep..read]) {
                        pair[0] = sanitize(raw_sample(format.encoding, pcm));
                        pair[1] = if format.channels == 1 { pair[0] }
                            else { sanitize(raw_sample(format.encoding, &pcm[sample_width..])) };
                    }
                    cached = low..low + read as u64;
                }
                // The reference samples in local ring coordinates. If adding
                // radius rounds up to the next integer, the extra rightmost
                // tap has zero weight; do not read beyond the original support.
                let local = radius as f64 + phase.fraction;
                let local_center = local.floor();
                let phase = Phase { center: phase.center.saturating_add(local_center as i128 - radius as i128),
                    fraction: local - local_center };
                let [left, right] = converter.sample_phase(phase, frames,
                    |f| decoded[(f.min(high) - cached.start) as usize]);
                if target.channels == 1 {
                    let mono = if format.channels == 2 { (left + right) * 0.5 } else { left };
                    store_sample(target.encoding, mono, frame);
                } else {
                    store_sample(target.encoding, left, frame);
                    store_sample(target.encoding, right, &mut frame[target.encoding.bytes_per_sample()..]);
                }
            }
        }
        check()?;
        consume(bytes)?;
        index += count as u64;
    }
    Ok(produced)
}

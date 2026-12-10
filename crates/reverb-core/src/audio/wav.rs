use super::{
    checked_read_exact, digest::Sha256, invalid_data, invalid_input,
    pcm::{self, FrameSource, PcmFormat, SampleEncoding},
    verify_container, AudioFingerprint,
};
use std::{fs::File, io::{self, Read, Seek, SeekFrom, Write}, ops::Range};

/// Single seekable output owner. Provider adapters must implement real truncation
/// and durability, not merely stream flush.
pub trait AudioOutput: Write + Seek {
    fn truncate(&mut self, length: u64) -> io::Result<()>;
    fn sync_all(&mut self) -> io::Result<()>;
}

impl AudioOutput for File {
    fn truncate(&mut self, length: u64) -> io::Result<()> { self.set_len(length) }
    fn sync_all(&mut self) -> io::Result<()> { File::sync_all(self) }
}

impl AudioOutput for &File {
    fn truncate(&mut self, length: u64) -> io::Result<()> { self.set_len(length) }
    fn sync_all(&mut self) -> io::Result<()> { File::sync_all(self) }
}

impl<W: AudioOutput + ?Sized> AudioOutput for &mut W {
    fn truncate(&mut self, length: u64) -> io::Result<()> { (**self).truncate(length) }
    fn sync_all(&mut self) -> io::Result<()> { (**self).sync_all() }
}

fn layout_fields(format: PcmFormat) -> io::Result<(u16, u32, usize)> {
    format.validate()?;
    if format.sample_rate > i32::MAX as u32 { return Err(invalid_input("Invalid WAV sample rate")); }
    let align = format.frame_bytes() as u16;
    let rate = format.sample_rate.checked_mul(align as u32)
        .ok_or_else(|| invalid_input("WAV byte rate overflow"))?;
    let size = if format.encoding == SampleEncoding::F32 { 58 } else { 44 };
    Ok((align, rate, size))
}

pub fn max_frames(format: PcmFormat) -> io::Result<u64> {
    let (align, _, header_size) = layout_fields(format)?;
    let max = u32::MAX as u64 - (header_size as u64 - 8);
    Ok((max & !1) / align as u64)
}

pub fn header(format: PcmFormat, data_bytes: u64) -> io::Result<Vec<u8>> {
    let (align, byte_rate, size) = layout_fields(format)?;
    if data_bytes % align as u64 != 0 || data_bytes / align as u64 > max_frames(format)? {
        return Err(invalid_input("WAV payload exceeds RIFF limits or is not frame aligned"));
    }
    let float = format.encoding == SampleEncoding::F32;
    let chunk_size = (data_bytes + (data_bytes & 1) + size as u64 - 8) as u32;
    let mut result = Vec::with_capacity(size);
    result.extend_from_slice(b"RIFF");
    result.extend_from_slice(&chunk_size.to_le_bytes());
    result.extend_from_slice(b"WAVEfmt ");
    result.extend_from_slice(&(if float { 18u32 } else { 16 }).to_le_bytes());
    result.extend_from_slice(&(if float { 3u16 } else { 1 }).to_le_bytes());
    result.extend_from_slice(&format.channels.to_le_bytes());
    result.extend_from_slice(&format.sample_rate.to_le_bytes());
    result.extend_from_slice(&byte_rate.to_le_bytes());
    result.extend_from_slice(&align.to_le_bytes());
    result.extend_from_slice(&(format.encoding.bytes_per_sample() as u16 * 8).to_le_bytes());
    if float {
        result.extend_from_slice(b"\0\0fact\x04\0\0\0");
        result.extend_from_slice(&((data_bytes / align as u64) as u32).to_le_bytes());
    }
    result.extend_from_slice(b"data");
    result.extend_from_slice(&(data_bytes as u32).to_le_bytes());
    Ok(result)
}

pub struct WavWriter<W> {
    output: W,
    format: PcmFormat,
    limit: u64,
    header_size: usize,
    written: u64,
    payload: Sha256,
    poisoned: bool,
}

/// Expected bytes from a finalized writer, not a verified or closed output.
/// Callers must still verify the bytes, bind the output identity, and check
/// terminal close before using the fingerprint for publication or cleanup.
#[derive(Clone, Debug)]
pub struct WavProof {
    pub layout: WavLayout,
    header: Vec<u8>,
    payload_sha256: [u8; 32],
}

impl WavProof {
    pub fn layout(&self) -> WavLayout { self.layout }

    pub fn verify(
        &self, input: &mut (impl Read + Seek), check: impl FnMut() -> io::Result<()>,
    ) -> io::Result<AudioFingerprint> {
        let WavLayout { format, data_offset, data_bytes } = self.layout;
        if data_offset != self.header.len() as u64 ||
            header(format, data_bytes)?.as_slice() != self.header.as_slice()
        {
            return Err(invalid_input("WAV layout does not match writer proof"));
        }
        verify_container(input, &self.header, data_bytes, self.payload_sha256, data_bytes & 1 != 0, check)
    }
}

impl<W: AudioOutput> WavWriter<W> {
    /// Configuration is validated before acquiring the output.
    pub fn open(format: PcmFormat, frame_limit: u64, open: impl FnOnce() -> io::Result<W>) -> io::Result<Self> {
        let head = header(format, 0)?;
        let limit = frame_limit.min(max_frames(format)?);
        let mut output = open()?;
        output.seek(SeekFrom::Start(0))?;
        output.write_all(&head)?;
        Ok(Self { output, format, limit, header_size: head.len(), written: 0, payload: Sha256::new(), poisoned: false })
    }

    pub fn new(output: W, format: PcmFormat) -> io::Result<Self> {
        Self::open(format, u64::MAX, || Ok(output))
    }

    pub fn format(&self) -> PcmFormat { self.format }
    pub fn sample_bytes_written(&self) -> u64 { self.written }
    pub fn file_bytes_written(&self) -> u64 { self.header_size as u64 + self.written + (self.written & 1) }

    pub fn write_frames(&mut self, bytes: &[u8]) -> io::Result<()> {
        if self.poisoned { return Err(invalid_data("WAV output failed earlier")); }
        self.format.frames_in(bytes.len())?;
        let next = self.written.checked_add(bytes.len() as u64)
            .filter(|n| n / self.format.frame_bytes() as u64 <= self.limit)
            .ok_or_else(|| invalid_input("WAV file exceeds frame limit"))?;
        if let Err(e) = self.output.write_all(bytes) {
            self.poisoned = true;
            return Err(e);
        }
        self.payload.update(bytes);
        self.written = next;
        Ok(())
    }

    /// On error, drop to release the descriptor. No drop path modifies staging.
    pub fn finish(mut self) -> io::Result<(W, WavProof)> {
        if self.poisoned { return Err(invalid_data("Cannot finalize failed WAV output")); }
        let head = header(self.format, self.written)?;
        let pad = self.written & 1;
        if pad != 0 {
            self.output.seek(SeekFrom::Start(self.header_size as u64 + self.written))?;
            self.output.write_all(&[0])?;
        }
        self.output.seek(SeekFrom::Start(0))?;
        self.output.write_all(&head)?;
        self.output.flush()?;
        self.output.truncate(self.header_size as u64 + self.written + pad)?;
        self.output.sync_all()?;
        let layout = WavLayout { format: self.format, data_offset: self.header_size as u64, data_bytes: self.written };
        Ok((self.output, WavProof { layout, header: head, payload_sha256: self.payload.finish() }))
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WavLayout {
    pub format: PcmFormat,
    pub data_offset: u64,
    pub data_bytes: u64,
}

impl WavLayout {
    pub fn frame_count(self) -> u64 { self.data_bytes / self.format.frame_bytes() as u64 }

    pub fn duration_millis(self) -> u64 { self.frame_count() * 1000 / self.format.sample_rate as u64 }
}

fn read_at_checked(
    input: &mut (impl Read + Seek), offset: u64, bytes: &mut [u8],
    check: &mut (impl FnMut() -> io::Result<()> + ?Sized),
) -> io::Result<()> {
    check()?;
    input.seek(SeekFrom::Start(offset))?;
    // Callers have already bounded these reads. A short read is uncertainty,
    // not structural evidence.
    checked_read_exact(input, bytes, check)
}

/// Seek only over payloads during discovery. Validate the full RIFF container even
/// when the data chunk precedes fmt or there are ancillary chunks after data.
pub fn read_layout(input: &mut (impl Read + Seek)) -> io::Result<WavLayout> {
    read_layout_checked(input, || Ok(()))
}

/// Like `read_layout`, with cancellation checks throughout the chunk walk.
pub fn read_layout_checked(
    input: &mut (impl Read + Seek), mut check: impl FnMut() -> io::Result<()>,
) -> io::Result<WavLayout> {
    check()?;
    let physical = input.seek(SeekFrom::End(0))?;
    if physical < 44 { return Err(invalid_data("WAV header is incomplete")); }
    let mut riff = [0; 12];
    read_at_checked(input, 0, &mut riff, &mut check)?;
    let declared = u32::from_le_bytes(riff[4..8].try_into().unwrap()) as u64 + 8;
    if &riff[..4] != b"RIFF" || &riff[8..] != b"WAVE" || declared != physical {
        return Err(invalid_data("Invalid WAV RIFF boundary"));
    }
    let mut cursor = 12;
    let mut format = None;
    let mut data = None;
    while cursor < declared {
        check()?;
        if declared - cursor < 8 { return Err(invalid_data("Truncated WAV chunk header")); }
        let mut chunk = [0; 8];
        read_at_checked(input, cursor, &mut chunk, &mut check)?;
        let size = u32::from_le_bytes(chunk[4..].try_into().unwrap()) as u64;
        let offset = cursor + 8;
        let padded = size + (size & 1);
        if padded > declared - offset { return Err(invalid_data("Truncated WAV chunk payload")); }
        match &chunk[..4] {
            b"fmt " => {
                if format.is_some() || size < 16 { return Err(invalid_data("Invalid WAV fmt chunk")); }
                let mut fmt = [0; 16];
                read_at_checked(input, offset, &mut fmt, &mut check)?;
                let short = |i: usize| u16::from_le_bytes(fmt[i..i+2].try_into().unwrap());
                let long = |i: usize| u32::from_le_bytes(fmt[i..i+4].try_into().unwrap());
                let encoding = match (short(0), short(14)) {
                    (1, 8) => SampleEncoding::U8,
                    (1, 16) => SampleEncoding::I16,
                    (3, 32) => SampleEncoding::F32,
                    _ => return Err(invalid_data("Unsupported WAV sample format")),
                };
                let parsed = PcmFormat { sample_rate: long(4), channels: short(2), encoding };
                let (align, byte_rate, _) = layout_fields(parsed).map_err(|_| invalid_data("Invalid WAV format geometry"))?;
                if short(12) != align || long(8) != byte_rate {
                    return Err(invalid_data("Inconsistent WAV frame or byte rate"));
                }
                format = Some(parsed);
            }
            b"data" => {
                if data.replace((offset, size)).is_some() { return Err(invalid_data("Duplicate WAV data")); }
            }
            _ => {}
        }
        cursor = offset + padded;
    }
    let format = format.ok_or_else(|| invalid_data("Missing WAV fmt chunk"))?;
    let (data_offset, data_bytes) = data.ok_or_else(|| invalid_data("Missing WAV data chunk"))?;
    if data_bytes == 0 || data_bytes % format.frame_bytes() as u64 != 0 {
        return Err(invalid_data("Empty or misaligned WAV PCM"));
    }
    // Payloads are skipped, so a file truncated after its last chunk header
    // was read would otherwise appear valid against the initial length.
    check()?;
    if input.seek(SeekFrom::End(0))? != physical {
        return Err(io::Error::other("WAV length changed during structural inspection"));
    }
    check()?;
    Ok(WavLayout { format, data_offset, data_bytes })
}

pub struct WavReader<R> {
    input: R,
    layout: WavLayout,
}

impl<R: Read + Seek> WavReader<R> {
    pub fn new(input: R) -> io::Result<Self> {
        Self::new_checked(input, || Ok(()))
    }

    pub fn new_checked(mut input: R, check: impl FnMut() -> io::Result<()>) -> io::Result<Self> {
        let layout = read_layout_checked(&mut input, check)?;
        Ok(Self { input, layout })
    }

    pub fn layout(&self) -> WavLayout { self.layout }
    pub fn into_inner(self) -> R { self.input }

    pub fn trim_into<W: AudioOutput>(
        &mut self, frames: Range<u64>, writer: &mut WavWriter<W>, check: impl FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        if writer.format() != self.layout.format { return Err(invalid_input("WAV trim requires matching format")); }
        copy_frames(self, frames, check, |bytes| writer.write_frames(bytes))
    }
}

impl<R: Read + Seek> FrameSource for WavReader<R> {
    fn format(&self) -> PcmFormat { self.layout.format }
    fn frame_count(&self) -> u64 { self.layout.frame_count() }

    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        self.read_frames_checked(first, bytes, &mut || Ok(()))
    }

    fn read_frames_checked(
        &mut self, first: u64, bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        let count = self.layout.format.frames_in(bytes.len())? as u64;
        if first > self.frame_count() || count > self.frame_count() - first {
            return Err(invalid_input("WAV read exceeds frame count"));
        }
        let offset = self.layout.data_offset + first * self.layout.format.frame_bytes() as u64;
        read_at_checked(&mut self.input, offset, bytes, check)?;
        check()
    }
}

/// Byte-exact trim/copy. Publication and rechecking the selected source identity
/// remain the responsibility of the caller holding the storage lease.
pub fn copy_frames(
    source: &mut (impl FrameSource + ?Sized),
    frames: Range<u64>,
    mut check: impl FnMut() -> io::Result<()>,
    mut consume: impl FnMut(&[u8]) -> io::Result<()>,
) -> io::Result<()> {
    if frames.start >= frames.end || frames.end > source.frame_count() {
        return Err(invalid_input("Invalid audio trim frame range"));
    }
    let format = source.format();
    format.validate()?;
    let width = format.frame_bytes();
    let batch = pcm::BATCH_BYTES / width;
    let mut scratch = vec![0; batch * width];
    let mut first = frames.start;
    while first < frames.end {
        check()?;
        let count = (frames.end - first).min(batch as u64) as usize;
        let bytes = &mut scratch[..count * width];
        source.read_frames_checked(first, bytes, &mut check)?;
        check()?;
        consume(bytes)?;
        first += count as u64;
    }
    check()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum PeakPass { Coarse, Detail }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FrameRounding { Floor, Nearest }

/// Match original inline trim quantization. Direct WAV trim uses Nearest;
/// a conversion (including FLAC trim) uses Floor. An end at the displayed
/// duration means EOF despite millisecond quantization.
pub fn trim_frame_range(
    format: PcmFormat, frames: u64, millis: Range<u64>, rounding: FrameRounding,
) -> io::Result<Range<u64>> {
    format.validate()?;
    if frames == 0 || millis.start >= millis.end { return Err(invalid_input("Invalid audio trim time range")); }
    let rate = format.sample_rate as u128;
    let shown = (frames as u128 * 1000 / rate).max(1);
    let at = |ms: u64| {
        let half = if rounding == FrameRounding::Nearest { 500 } else { 0 };
        ((ms as u128 * rate + half) / 1000).min(u64::MAX as u128) as u64
    };
    let first = at(millis.start).min(frames - 1);
    let last = if millis.end as u128 == shown { frames } else { at(millis.end).clamp(first + 1, frames) };
    Ok(first..last)
}

pub fn shape_peak(raw: f32) -> f32 {
    ((raw.clamp(0., 1.) - 0.00008).max(0.) * 3.6).clamp(0., 1.).powf(0.28)
}

/// Fixed probe budget per pass, independent of source duration. The callback
/// owns progressive publication; false cancels the pass with `Interrupted`.
pub fn read_peaks(source: &mut (impl FrameSource + ?Sized), pass: PeakPass,
    on_bucket: impl FnMut(usize, f32) -> bool,
) -> io::Result<Vec<f32>> {
    read_peaks_checked(source, pass, || Ok(()), on_bucket)
}

pub fn read_peaks_checked(
    source: &mut (impl FrameSource + ?Sized), pass: PeakPass,
    mut check: impl FnMut() -> io::Result<()>, mut on_bucket: impl FnMut(usize, f32) -> bool,
) -> io::Result<Vec<f32>> {
    let (buckets, probes, per_probe) = match pass {
        PeakPass::Coarse => (96, 2u64, 20u64),
        PeakPass::Detail => (512, 3, 16),
    };
    let format = source.format();
    format.validate()?;
    let frames = source.frame_count();
    let mut envelope = vec![0.; buckets];
    if frames == 0 {
        check()?;
        return Ok(envelope);
    }
    let read_frames = per_probe.min(frames);
    let mut scratch = vec![0; read_frames as usize * format.frame_bytes()];
    let width = format.encoding.bytes_per_sample();
    for (bucket, value) in envelope.iter_mut().enumerate() {
        let at = |i: usize| (frames as u128 * i as u128 / buckets as u128) as u64;
        let start = at(bucket);
        let bucket_frames = (at(bucket + 1) - start).max(1);
        let mut peak = 0f32;
        for probe in 0..probes {
            let center = start.saturating_add((bucket_frames as u128 * (probe * 2 + 1) as u128 / (probes * 2) as u128) as u64);
            let first = center.saturating_sub(read_frames / 2).min(frames - read_frames);
            source.read_frames_checked(first, &mut scratch, &mut check)?;
            for sample in scratch.chunks_exact(width) {
                let sample = pcm::raw_sample(format.encoding, sample);
                if sample.is_finite() { peak = peak.max(sample.abs()); }
            }
        }
        *value = shape_peak(peak);
        if !on_bucket(bucket, *value) {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "Waveform sampling cancelled"));
        }
    }
    check()?;
    Ok(envelope)
}

//! Frozen, pin-owned PCM materialization; never reacquire a live store timeline.
use super::*;
use crate::audio::{OutputGrid, PcmRateConverter};

#[derive(Clone, Debug, Eq, PartialEq)]
pub(super) struct PcmRun {
    first: usize,
    end: usize,
    source_frames: u64,
    start_frame: u64,
    pub(super) end_frame: u64,
}

fn add(a: u64, b: u64) -> io::Result<u64> {
    a.checked_add(b).filter(|n| *n <= MAX_SIGNED).ok_or_else(|| invalid("PCM frame count overflow"))
}

fn validate_segment(s: &Segment) -> io::Result<()> {
    let p = &s.pcm;
    let g = &p.geometry;
    g.format.validate()?;
    let frame_bytes = width(&g.format);
    if g.bytes == 0 || g.bytes > super::super::chunks::CHUNK_PAYLOAD_BYTES ||
        g.frames.checked_mul(frame_bytes) != Some(g.bytes) ||
        g.offset.checked_add(g.bytes).is_none_or(|n| n > MAX_SIGNED) ||
        p.prefix_bytes == 0 || p.prefix_bytes > g.bytes || p.prefix_bytes % frame_bytes != 0 ||
        p.frame_count == 0 || p.first_frame.checked_add(p.frame_count)
            .is_none_or(|n| n > p.prefix_bytes / frame_bytes)
    { return Err(invalid("invalid frozen PCM segment")); }
    Ok(())
}

fn continuous(previous: &PcmSegment, next: &PcmSegment) -> bool {
    next.continues_previous && next.chunk_id() == previous.chunk_id().wrapping_add(1) &&
        next.format() == previous.format()
}

/// Same-rate fractions stay integer-exact; changing rates carries only the
/// bounded fractional remainder, matching TargetFrameAccumulator.
struct FrameAccumulator { target: u64, whole: u64, rate: u64, remainder: u64, earlier: f64 }
impl FrameAccumulator {
    fn feed(&mut self, frames: u64, rate: u32) -> io::Result<u64> {
        let rate = u64::from(rate);
        if self.rate != rate {
            if self.rate != 0 && self.remainder != 0 {
                let fraction = self.earlier + self.remainder as f64 / self.rate as f64;
                let carry = fraction.floor() as u64;
                self.whole = add(self.whole, carry)?;
                self.earlier = fraction - carry as f64;
            }
            self.rate = rate;
            self.remainder = 0;
        }
        let scaled = (frames % rate).checked_mul(self.target).ok_or_else(|| invalid("PCM remainder overflow"))?;
        let whole = (frames / rate).checked_mul(self.target).ok_or_else(|| invalid("PCM duration overflow"))?;
        let sum = self.remainder + scaled % rate;
        self.whole = add(self.whole, add(whole, add(scaled / rate, sum / rate)?)?)?;
        self.remainder = sum % rate;
        let rounding = if self.earlier == 0. {
            u64::from(self.remainder * 2 >= self.rate)
        } else { (self.earlier + self.remainder as f64 / self.rate as f64).round() as u64 };
        add(self.whole, rounding)
    }
}

pub(super) fn plan_runs(selected: &[Segment], target_rate: u32) -> io::Result<Vec<PcmRun>> {
    if target_rate == 0 || target_rate > i32::MAX as u32 || selected.len() > MAX_OBJECTS {
        return Err(invalid("invalid PCM plan geometry"));
    }
    for segment in selected { validate_segment(segment)?; }
    let mut accumulator = FrameAccumulator { target: u64::from(target_rate), whole: 0, rate: 0, remainder: 0, earlier: 0. };
    let mut runs = Vec::new();
    let (mut first, mut boundary) = (0, 0);
    while first < selected.len() {
        let mut end = first + 1;
        let mut frames = selected[first].pcm.frame_count;
        while end < selected.len() {
            let previous = &selected[end - 1].pcm;
            let next = &selected[end].pcm;
            if !continuous(previous, next) || next.first_frame != 0 ||
                previous.first_frame + previous.frame_count != previous.prefix_bytes / width(&previous.format())
            { break; }
            frames = add(frames, next.frame_count)?;
            end += 1;
        }
        let end_frame = accumulator.feed(frames, selected[first].pcm.format().sample_rate)?;
        if end_frame < boundary { return Err(invalid("PCM frame boundary moved backwards")); }
        runs.push(PcmRun { first, end, source_frames: frames, start_frame: boundary, end_frame });
        boundary = end_frame;
        first = end;
    }
    Ok(runs)
}

struct Span<'a> { segment: &'a Segment, first: u64, frames: u64, start: u64 }

fn append<'a>(spans: &mut Vec<Span<'a>>, segment: &'a Segment, first: u64, frames: u64) -> io::Result<()> {
    if frames == 0 { return Ok(()); }
    validate_segment(segment)?;
    if first.checked_add(frames).is_none_or(|n| n > segment.pcm.prefix_bytes / width(&segment.pcm.format())) {
        return Err(invalid("PCM context exceeds its frozen prefix"));
    }
    let start = if let Some(previous) = spans.last() {
        if !continuous(&previous.segment.pcm, &segment.pcm) || first != 0 ||
            previous.first + previous.frames != previous.segment.pcm.prefix_bytes / width(&previous.segment.pcm.format())
        { return Err(invalid("PCM context crosses a capture discontinuity")); }
        add(previous.start, previous.frames)?
    } else { 0 };
    add(start, frames)?;
    spans.push(Span { segment, first, frames, start });
    Ok(())
}

fn context_frames(context: &[Segment]) -> io::Result<u64> {
    if context.len() > MAX_OBJECTS { return Err(invalid("too many PCM context segments")); }
    context.iter().try_fold(0, |count, segment| {
        validate_segment(segment)?;
        add(count, segment.pcm.frame_count)
    })
}

fn append_context<'a>(spans: &mut Vec<Span<'a>>, context: &'a [Segment], mut skip: u64, mut count: u64) -> io::Result<()> {
    for segment in context {
        if count == 0 { break; }
        if skip >= segment.pcm.frame_count { skip -= segment.pcm.frame_count; continue; }
        let take = count.min(segment.pcm.frame_count - skip);
        append(spans, segment, segment.pcm.first_frame + skip, take)?;
        count -= take;
        skip = 0;
    }
    if count != 0 { return Err(invalid("PCM context slice is incomplete")); }
    Ok(())
}

fn run_spans<'a>(record: &'a Manifest, run: &PcmRun) -> io::Result<(Vec<Span<'a>>, u64)> {
    let selected = &record.groups[0][run.first..run.end];
    let target_frames = run.end_frame - run.start_frame;
    let step = run.source_frames as f64 / target_frames as f64;
    let radius = PcmRateConverter::new(step)?.radius() as u64;
    let first = &selected[0].pcm;
    let last = &selected[selected.len() - 1].pcm;
    let own_before = radius.min(first.first_frame);
    let required_after = if step < 1. { 1 } else { radius };
    let own_after = required_after.min(last.prefix_bytes / width(&last.format()) - last.first_frame - last.frame_count);
    let leading = if run.first == 0 { record.groups[1].as_slice() } else { &[] };
    let trailing = if run.end == record.groups[0].len() { record.groups[2].as_slice() } else { &[] };
    let available_before = context_frames(leading)?;
    let extra_before = (radius - own_before).min(available_before);
    let extra_after = (required_after - own_after).min(context_frames(trailing)?);
    let mut spans = Vec::with_capacity(selected.len() + leading.len() + trailing.len());
    append_context(&mut spans, leading, available_before - extra_before, extra_before)?;
    for (index, segment) in selected.iter().enumerate() {
        let before = if index == 0 { own_before } else { 0 };
        let after = if index + 1 == selected.len() { own_after } else { 0 };
        append(&mut spans, segment, segment.pcm.first_frame - before,
            add(segment.pcm.frame_count, before + after)?)?;
    }
    append_context(&mut spans, trailing, 0, extra_after)?;
    Ok((spans, own_before + extra_before))
}

struct FrozenSource<'a> {
    journal_parent: &'a Dir,
    job_dir: &'a Dir,
    proofs: &'a HashMap<&'a str, &'a PinProof>,
    spans: Vec<Span<'a>>,
    format: PcmFormat,
    frames: u64,
    cached: Option<usize>,
    bytes: Vec<u8>,
}
#[derive(Debug)]
struct PcmReadCloseError { primary: io::Error, close: io::Error }
impl std::fmt::Display for PcmReadCloseError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}; pinned PCM close: {}", self.primary, self.close)
    }
}
impl std::error::Error for PcmReadCloseError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.primary) }
}
impl FrozenSource<'_> {
    fn load(&mut self, index: usize, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        self.cached = None;
        let span = &self.spans[index];
        let segment = &span.segment.pcm;
        let geometry = &segment.geometry;
        let proof = self.proofs.get(span.segment.pin.as_str()).copied().ok_or_else(|| invalid("PCM segment has no pin"))?;
        if proof.offset != geometry.offset || proof.bytes != geometry.bytes || proof.checksum != geometry.checksum {
            return Err(invalid("PCM pin and frozen geometry disagree"));
        }
        let frame_bytes = width(&self.format);
        let first_byte = span.first * frame_bytes;
        let keep_bytes = span.frames * frame_bytes;
        let size = usize::try_from(keep_bytes).map_err(|_| invalid("PCM slice allocation overflow"))?;
        if self.bytes.len() < size {
            self.bytes.try_reserve(size - self.bytes.len()).map_err(io::Error::other)?;
        }
        self.bytes.resize(size, 0);
        check()?;
        let pin = pins::open_verified(self.journal_parent, self.job_dir, proof)?;
        let result = (|| -> io::Result<()> {
            let header = super::super::chunks::read_header(&pin)?.ok_or_else(|| changed("saved PCM header is unavailable"))?;
            if !header.finalized || header.id != geometry.id || header.format != geometry.format ||
                header.offset != geometry.offset || header.bytes != geometry.bytes || header.frames != geometry.frames ||
                header.checksum != geometry.checksum || header.generation != geometry.generation || header.created != geometry.created
            { return Err(changed("saved PCM header disagrees with frozen geometry")); }
            // Capture the requested bytes during the very pass that CRC-verifies
            // the acquired prefix. A prior hash followed by a second read is not proof.
            let mut crc = Crc::new();
            let mut scratch = [0; audio::pcm::BATCH_BYTES];
            let mut at = 0;
            while at < segment.prefix_bytes {
                check()?;
                let count = (segment.prefix_bytes - at).min(scratch.len() as u64) as usize;
                pin.read_exact_at(&mut scratch[..count], geometry.offset + at)?;
                crc.update(&scratch[..count]);
                let low = at.max(first_byte);
                let high = (at + count as u64).min(first_byte + keep_bytes);
                if low < high {
                    self.bytes[(low - first_byte) as usize..(high - first_byte) as usize]
                        .copy_from_slice(&scratch[(low - at) as usize..(high - at) as usize]);
                }
                at += count as u64;
            }
            if crc.value() != segment.prefix_crc { return Err(changed("saved PCM acquired-prefix checksum mismatch")); }
            check()
        })();
        // Explicit terminal close retains both identity and cleanup failures.
        let terminal = pin.finish();
        match (result, terminal) {
            (Err(primary), Err(close)) => return Err(io::Error::new(primary.kind(), PcmReadCloseError { primary, close })),
            (Err(error), _) | (_, Err(error)) => return Err(error),
            (Ok(()), Ok(())) => {},
        }
        self.cached = Some(index);
        Ok(())
    }
}
impl FrameSource for FrozenSource<'_> {
    fn format(&self) -> PcmFormat { self.format }
    fn frame_count(&self) -> u64 { self.frames }
    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        self.read_frames_checked(first, bytes, &mut || Ok(()))
    }
    fn read_frames_checked(&mut self, mut first: u64, mut bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let count = self.format.frames_in(bytes.len())? as u64;
        if first.checked_add(count).is_none_or(|n| n > self.frames) { return Err(invalid("read outside frozen PCM run")); }
        let frame_bytes = width(&self.format);
        while !bytes.is_empty() {
            check()?;
            let index = self.spans.partition_point(|span| span.start + span.frames <= first);
            if index == self.spans.len() { return Err(invalid("incomplete frozen PCM run")); }
            if self.cached != Some(index) { self.load(index, check)?; }
            let span = &self.spans[index];
            let offset = first - span.start;
            let count = (span.frames - offset).min(bytes.len() as u64 / frame_bytes);
            let size = (count * frame_bytes) as usize;
            let start = (offset * frame_bytes) as usize;
            let (output, rest) = bytes.split_at_mut(size);
            output.copy_from_slice(&self.bytes[start..start + size]);
            bytes = rest;
            first += count;
        }
        check()
    }
}

pub(super) fn materialize_pcm(journal_parent: &Dir, job_dir: &Dir, record: &Manifest, runs: &[PcmRun],
    maximum_output_frames: u64, check: &mut dyn FnMut() -> io::Result<()>,
    consume: &mut dyn FnMut(&[u8], &mut dyn FnMut() -> io::Result<()>) -> io::Result<()>) -> io::Result<u64>
{
    check()?;
    record.request.format.validate()?;
    if record.request.container == ExportFormat::Flac && (record.request.format.encoding != SampleEncoding::I16 ||
        record.groups[0].iter().any(|s| s.pcm.format() != record.request.format))
    { return Err(invalid("FLAC save requires matching retained PCM16")); }
    if runs != plan_runs(&record.groups[0], record.request.format.sample_rate)?.as_slice() {
        return Err(invalid("PCM materialization plan changed"));
    }
    let planned = runs.last().map_or(0, |run| run.end_frame);
    let expected_frames = planned.min(maximum_output_frames);
    let expected_bytes = expected_frames.checked_mul(width(&record.request.format)).filter(|n| *n <= MAX_SIGNED)
        .ok_or_else(|| invalid("PCM output byte count overflow"))?;
    if expected_frames == 0 { return Ok(0); }
    let mut drop_frames = planned - expected_frames;
    let mut proofs = HashMap::with_capacity(record.pins.len());
    for proof in &record.pins {
        if !proof.valid() || proofs.insert(proof.name.as_str(), proof).is_some() { return Err(invalid("ambiguous PCM pin proof")); }
    }
    let mut produced = 0;
    let mut scratch = Vec::new();
    for run in runs {
        check()?;
        let target_frames = run.end_frame - run.start_frame;
        if target_frames == 0 || drop_frames >= target_frames {
            drop_frames -= target_frames;
            continue;
        }
        let (spans, before) = run_spans(record, run)?;
        let last = spans.last().ok_or_else(|| invalid("empty frozen PCM run"))?;
        let frames = add(last.start, last.frames)?;
        let mut source = FrozenSource { journal_parent, job_dir, proofs: &proofs, spans,
            format: record.groups[0][run.first].pcm.format(), frames, cached: None, bytes: scratch };
        // normalize's admission and consumer callbacks run sequentially. Reborrow
        // the single live checker only for each callback; the writer gets that
        // original checker for every FLAC encode/short-write boundary too.
        let bytes = {
            let admission = std::cell::RefCell::new(&mut *check);
            audio::normalize(&mut source, record.request.format, drop_frames..target_frames,
                OutputGrid::for_counts(before, run.source_frames, target_frames), audio::pcm::BATCH_BYTES,
                || {
                    let mut current = admission.borrow_mut();
                    (*current)()
                }, |bytes| {
                    let mut current = admission.borrow_mut();
                    consume(bytes, &mut **current)
                })?
        };
        produced = add(produced, bytes)?;
        scratch = source.bytes;
        drop_frames = 0;
    }
    if produced != expected_bytes { return Err(changed("normalized PCM output length changed")); }
    Ok(produced)
}

#[derive(Debug)]
struct WavPrefixComplete;
impl std::fmt::Display for WavPrefixComplete {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { f.write_str("verified WAV prefix complete") }
}
impl std::error::Error for WavPrefixComplete {}

/// The parent supplies a header and whole-output fingerprint from the same
/// admitted staging object. This proves only a prefix of this job's PCM, not a
/// complete recording or native/provider ownership of the output.
pub(super) fn matches_wav_prefix(parent: &Dir, job: &Dir, record: &Manifest, header: &[u8],
    observed: &AudioFingerprint, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<bool>
{
    if record.request.container != ExportFormat::Wav { return Ok(false); }
    check()?;
    let format = record.request.format;
    let empty = audio::wav::header(format, 0)?;
    if header.len() != empty.len() { return Ok(false); }
    let Some(body) = observed.byte_count.checked_sub(header.len() as u64)
        .filter(|n| *n > 0 && *n <= u64::from(u32::MAX)) else { return Ok(false); };
    let declared = u64::from(le32(header, header.len() - 4));
    let data = if declared == 0 { body } else { declared };
    if data % width(&format) != 0 || (declared != 0 && body != declared + (declared & 1)) {
        return Ok(false);
    }
    let canonical = if declared == 0 { empty } else {
        match audio::wav::header(format, declared) { Ok(value) => value, Err(_) => return Ok(false) }
    };
    if canonical.as_slice() != header { return Ok(false); }

    let runs = plan_runs(&record.groups[0], format.sample_rate)?;
    let limit = frame_limit(record.request.container, format, record.request.flac_compression)?;
    if data / width(&format) > runs.last().map_or(0, |run| run.end_frame).min(limit) { return Ok(false); }
    let mut digest = audio::Sha256::new();
    digest.update(header);
    let mut remaining = data;
    // The output limit selects the original newest suffix. Limiting to the
    // observed prefix instead would select different audio and change its phase.
    let result = materialize_pcm(parent, job, record, &runs, limit, check, &mut |bytes, check| {
        check()?;
        let used = remaining.min(bytes.len() as u64) as usize;
        digest.update(&bytes[..used]);
        remaining -= used as u64;
        if remaining == 0 { return Err(io::Error::other(WavPrefixComplete)); }
        Ok(())
    });
    match result {
        Err(error) if remaining == 0 && error.get_ref().is_some_and(|cause| cause.is::<WavPrefixComplete>()) => {},
        Err(error) => return Err(error),
        Ok(_) => {},
    }
    if remaining != 0 { return Ok(false); }
    if body > data { digest.update(&[0]); }
    check()?;
    Ok(digest.finish() == observed.sha256)
}

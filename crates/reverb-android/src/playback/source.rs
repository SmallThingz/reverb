//! Descriptor-bound PCM and bounded interpolation windows. IO and decode never run on
//! the main looper or on the thread that can revoke audible output.
use super::{Cancel, PreviewSource};
use reverb_core::{audio::{flac::FlacReader, pcm::{self, FrameSource, PcmFormat, PcmRateConverter},
    wav::{self, PeakPass, WavLayout}}, storage::{ExportFormat, MediaLayout, RangeLease, RecordingRead}};
use reverb_ui::{Selection, Waveform};
use std::{cell::Cell, fs::File, io::{self, Read, Seek, SeekFrom},
    ops::Range, os::unix::fs::MetadataExt, path::Path,
    sync::{Arc, Mutex}};

fn corrupt(what: &'static str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, what) }
type Stamp = (u64, u64, u64, i64, i64);
fn stamp(file: &File) -> io::Result<Option<Stamp>> {
    let m = file.metadata()?;
    Ok(m.is_file().then(|| (m.dev(), m.ino(), m.len(), m.ctime(), m.ctime_nsec())))
}

struct AudioFile {
    source: Option<RecordingRead>, original: Option<Stamp>,
    opening: Cell<bool>, header_cancel: Cancel, invalidated: Cell<bool>,
}
impl AudioFile {
    fn file(&self) -> &File {
        self.source.as_ref().expect("live audio descriptor").file()
    }

    fn new(source: RecordingRead, cancel: &Cancel) -> io::Result<Self> {
        let mut owned = Self { source: Some(source), original: None, opening: Cell::new(true),
            header_cancel: cancel.clone(), invalidated: Cell::new(false) };
        owned.original = stamp(owned.file())?;
        owned.check()?;
        let seek = owned.seek(SeekFrom::Start(0));
        cancel.check()?;
        seek?;
        Ok(owned)
    }

    fn header_check(&self) -> io::Result<()> {
        // BufReader/read_exact retries Interrupted internally. A header adapter
        // must stop that loop; Saved::open restores the cancellation classification.
        if self.opening.get() && !self.header_cancel.alive() {
            Err(io::Error::other("Retired playback header read"))
        } else { Ok(()) }
    }

    fn check(&self) -> io::Result<()> {
        self.check_descriptor()?;
        let result = self.source.as_ref().expect("live audio descriptor").check_current();
        if result.is_err() { self.invalidated.set(true); }
        result
    }

    fn check_descriptor(&self) -> io::Result<()> {
        if self.invalidated.get() { return Err(corrupt("Playback source proof was revoked")); }
        let result = stamp(self.file()).and_then(|current| {
            if self.original.is_none() || current != self.original {
                Err(corrupt("Opened audio changed during playback"))
            } else { Ok(()) }
        });
        if result.is_err() { self.invalidated.set(true); }
        result
    }
}
impl Read for AudioFile {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        self.header_check()?;
        let read = self.file().read(bytes)?;
        self.header_check()?;
        Ok(read)
    }
}
impl Seek for AudioFile {
    fn seek(&mut self, to: SeekFrom) -> io::Result<u64> {
        self.header_check()?;
        let offset = self.file().seek(to)?;
        self.header_check()?;
        Ok(offset)
    }
}
impl Drop for AudioFile {
    fn drop(&mut self) {
        if let Some(source) = self.source.take() {
            if source.close().is_err() {
                // The adapter owns native-close incidents; source replacement is
                // not a cleanup failure. Never expose provider exception contents.
                let text = crate::platform::Platform::get().and_then(|platform|
                    platform.with_env(|env| platform.text(env, "recording_read_cleanup_failed")))
                    .unwrap_or_else(|_| "Couldn't finish reading recording.".into());
                // Process FIFO retains feedback if immediate UI dispatch fails.
                let _ = crate::application::feedback(None, text, true);
            }
        }
    }
}

enum Saved { Wav(AudioFile, WavLayout), Flac(Box<FlacReader<AudioFile>>) }
impl Saved {
    fn file(&self) -> &AudioFile {
        match self { Self::Wav(file, _) => file, Self::Flac(flac) => flac.get_ref() }
    }
    fn check(&self) -> io::Result<()> { self.file().check() }
    fn layout(&self) -> MediaLayout {
        MediaLayout { container: match self { Self::Wav(..) => ExportFormat::Wav, Self::Flac(..) => ExportFormat::Flac },
            format: self.format(), frames: self.frame_count() }
    }
    fn open(mut file: AudioFile, cancel: &Cancel) -> io::Result<Self> {
        let result = (|| {
            cancel.check()?;
            file.check()?;
            let mut magic = [0; 4];
            file.read_exact(&mut magic)?;
            file.seek(SeekFrom::Start(0))?;
            let saved = if &magic == b"fLaC" { Self::Flac(Box::new(FlacReader::new(file)?)) }
            else {
                let layout = wav::read_layout_checked(&mut file, || cancel.check())?;
                Self::Wav(file, layout)
            };
            saved.check()?;
            cancel.check()?;
            saved.file().opening.set(false);
            Ok(saved)
        })();
        match result {
            Ok(saved) => Ok(saved),
            Err(error) => { cancel.check()?; Err(error) }
        }
    }
}
impl FrameSource for Saved {
    fn format(&self) -> PcmFormat { match self { Self::Wav(_, w) => w.format, Self::Flac(f) => f.info().format } }
    fn frame_count(&self) -> u64 { match self { Self::Wav(_, w) => w.frame_count(), Self::Flac(f) => f.info().frame_count } }
    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        self.read_frames_checked(first, bytes, &mut || Ok(()))
    }
    fn read_frames_checked(&mut self, first: u64, bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let width = self.format().frame_bytes() as u64;
        let count = self.format().frames_in(bytes.len())? as u64;
        if first.checked_add(count).is_none_or(|last| last > self.frame_count()) {
            return Err(corrupt("Playback read outside audio frame range"));
        }
        check()?;
        self.file().check_descriptor()?;
        match self {
            Self::Wav(file, w) => {
                file.seek(SeekFrom::Start(w.data_offset + first * width))?;
                file.read_exact(bytes)?;
            }
            Self::Flac(flac) => {
                let mut written = 0usize;
                flac.read_frames(first, count, &mut *check, |batch| {
                    let end = written.checked_add(batch.len()).ok_or_else(|| corrupt("Excess FLAC frames"))?;
                    bytes.get_mut(written..end).ok_or_else(|| corrupt("Excess FLAC frames"))?.copy_from_slice(batch);
                    written = end;
                    Ok(())
                })?;
                if written != bytes.len() { return Err(corrupt("Incomplete FLAC frames")); }
            }
        }
        self.file().check_descriptor()?;
        check()
    }
}

#[derive(Clone, Copy)]
pub(super) struct Layout { pub duration: f64, pub format: PcmFormat, pub saved: Option<MediaLayout> }
#[derive(Clone)]
pub(super) struct Asset { pub layout: Layout, reader: Arc<ReaderOwner> }
struct ReaderOwner { inner: Option<Mutex<Reader>> }
impl Drop for ReaderOwner {
    fn drop(&mut self) {
        // Only the final Arc retires the decoder. Moving its mutex needs no lock;
        // descriptor/lease cleanup stays on IO without queuing transient clones.
        if let Some(reader) = self.inner.take() { super::output::dispose(reader); }
    }
}
impl Asset {
    /// Decoder alias identity only; independent opens of equal selections are not aliases.
    pub fn same_reader(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.reader, &other.reader)
    }

    pub fn open(input: PreviewSource, _cache: &Path, cancel: &Cancel) -> io::Result<Self> {
        cancel.check()?;
        let (backend, runs, duration, saved_layout) = match input {
            PreviewSource::Recording { library, selected } => {
                // Storage retains the same selected binding through cancellable
                // spooling; never substitute a later descriptor as payload proof.
                let source = library.open_recording_read_checked(&selected, &mut || cancel.check())?;
                let file = AudioFile::new(source, cancel)?;
                let saved = Saved::open(file, cancel)?;
                let format = saved.format();
                let frames = saved.frame_count();
                let end = frames as f64 / f64::from(format.sample_rate);
                let layout = saved.layout();
                (Backend::Saved(saved), vec![Run { segments: 0..0, format, frames, start: 0., end }], end, Some(layout))
            }
            PreviewSource::Buffer(lease) => {
                let mut runs: Vec<Run> = Vec::new();
                for (i, segment) in lease.segments().iter().enumerate() {
                    let format = segment.format();
                    format.validate()?;
                    if segment.frame_count == 0 { continue; }
                    cancel.check()?;
                    let rate = f64::from(format.sample_rate);
                    let start = segment.timeline_start_seconds;
                    let end = segment.timeline_end_seconds;
                    let span = segment.frame_count as f64 / rate;
                    if !start.is_finite() || !end.is_finite() || start < 0. || end <= start ||
                        !same_time(end, start + span, rate) ||
                        runs.last().is_some_and(|r| start < r.end && !same_time(start, r.end, rate)) {
                        return Err(corrupt("Invalid leased PCM timeline geometry"));
                    }
                    let adjacent = i.checked_sub(1).and_then(|p| lease.segments().get(p));
                    let continuous = adjacent.is_some_and(|previous|
                        (previous.chunk_id() == segment.chunk_id() &&
                            previous.first_frame.checked_add(previous.frame_count) == Some(segment.first_frame)) ||
                        (segment.continues_previous && segment.first_frame == 0 &&
                            previous.chunk_id().wrapping_add(1) == segment.chunk_id()));
                    if let Some(last) = runs.last_mut().filter(|r| continuous && r.format == format &&
                        r.segments.end == i && same_time(r.end, start, rate))
                    {
                        last.segments.end += 1;
                        last.frames = last.frames.checked_add(segment.frame_count).ok_or_else(|| corrupt("PCM timeline size"))?;
                        last.end = last.start + last.frames as f64 / rate;
                    } else {
                        runs.push(Run { segments: i..i+1, format, frames: segment.frame_count,
                            start, end });
                    }
                }
                let duration = lease.duration_seconds;
                (Backend::Buffer(lease), runs, duration, None)
            }
        };
        let format = runs.first().ok_or_else(|| corrupt("Empty audio source"))?.format;
        if !duration.is_finite() || duration <= 0. || runs.iter().any(|r| r.frames == 0 ||
            !r.start.is_finite() || !r.end.is_finite() || r.start < 0. || r.start >= r.end ||
            (r.end > duration && !same_time(r.end, duration, f64::from(r.format.sample_rate)))) {
            return Err(corrupt("Invalid playback duration or sample rate"));
        }
        let format = PcmFormat { channels: runs.iter().map(|r| r.format.channels).max().unwrap_or(1), ..format };
        cancel.check()?;
        Ok(Self { layout: Layout { duration, format, saved: saved_layout }, reader: Arc::new(ReaderOwner { inner: Some(Mutex::new(Reader {
            backend, runs, window: Window::default(), scratch: Vec::new(), converter: None,
        })) }) })
    }

    /// Saved preview uses trim's millisecond/native-frame rounding, but unlike
    /// save it never widens an empty quantized interval to one audible frame.
    /// Buffer leases keep their own heterogeneous source-time geometry.
    pub fn bounds(&self, selection: Selection, output: ExportFormat, name: Option<&str>) -> Bounds {
        let bounds = Bounds::new(selection.start, selection.end, self.layout.duration);
        let Some(saved) = self.layout.saved else { return bounds; };
        let floor = saved.container == ExportFormat::Flac || output == ExportFormat::Flac ||
            name.is_some_and(|s| s.rsplit_once('.').is_some_and(|(_, ext)| ext.eq_ignore_ascii_case("flac")));
        let rate = u128::from(saved.format.sample_rate);
        let millis = |seconds: f64| (seconds * 1000.).round() as u64;
        let at = |ms: u64| ((u128::from(ms) * rate + if floor { 0 } else { 500 }) / 1000)
            .min(u128::from(saved.frames)) as u64;
        let first = if bounds.lo >= self.layout.duration { saved.frames } else { at(millis(bounds.lo)) };
        if bounds.hi <= bounds.lo {
            let edge = first as f64 / f64::from(saved.format.sample_rate);
            return Bounds { lo: edge, hi: edge };
        }
        let shown = (u128::from(saved.frames) * 1000 / rate).max(1);
        let end_ms = millis(bounds.hi);
        let last = if bounds.hi >= self.layout.duration ||
            (bounds.hi > bounds.lo && u128::from(end_ms) == shown) { saved.frames } else { at(end_ms) };
        let rate = f64::from(saved.format.sample_rate);
        Bounds { lo: first as f64 / rate, hi: last.max(first) as f64 / rate }
    }

    pub fn render(&self, spec: Job, cancel: &Cancel) -> io::Result<Vec<[f32; 2]>> {
        self.reader.inner.as_ref().expect("live asset").lock().map_err(|_| corrupt("audio decoder owner lost"))?.render(spec, cancel)
    }

    pub fn waveform(&self, pass: PeakPass, cancel: &Cancel) -> io::Result<Waveform> {
        let mut reader = self.reader.inner.as_ref().expect("live asset").lock().map_err(|_| corrupt("waveform decoder owner lost"))?;
        cancel.check()?;
        reader.check_source()?;
        let values = match &mut reader.backend {
            Backend::Saved(saved) => wav::read_peaks_checked(saved, pass, || cancel.check(), |_, _| true)?,
            Backend::Buffer(lease) => {
                let (buckets, probes, frames) = match pass {
                    PeakPass::Coarse => (96, 2, 20), PeakPass::Detail => (512, 3, 16),
                };
                let delta = self.layout.duration / buckets as f64;
                let mut output = Vec::with_capacity(buckets);
                let mut current: Option<(usize, reverb_core::storage::LeasedSegment<'_>)> = None;
                for i in 0..buckets {
                    cancel.check()?;
                    let mut peak = 0f32;
                    for probe in 0..probes {
                        let p = (probe as f64 + 0.5) / probes as f64;
                        let at = (i as f64 + p) * delta;
                        let index = lease.segments().partition_point(|segment| segment.timeline_end_seconds <= at);
                        let Some(segment) = lease.segments().get(index).filter(|segment|
                            segment.frame_count > 0 && segment.timeline_start_seconds <= at) else { continue; };
                        // Preserve released waveform sampling at the acquired segment
                        // edges; only audible interpolation joins continuous segments.
                        let n = segment.frame_count.min(frames);
                        let format = segment.format();
                        let first = ((at - segment.timeline_start_seconds) * f64::from(format.sample_rate)).floor() as u64;
                        let first = first.saturating_sub(n / 2).min(segment.frame_count - n);
                        let mut bytes = [0; 160];
                        let data = &mut bytes[..n as usize * format.frame_bytes()];
                        if current.as_ref().is_none_or(|(selected, _)| *selected != index) {
                            // A pass owns at most one chunk descriptor, terminal-once.
                            drop(current.take());
                            current = Some((index, lease.segment_source(index)?));
                        }
                        if let Some((_, source)) = current.as_mut() {
                            source.read_frames_checked(first, data, &mut || cancel.check())?;
                        }
                        for raw in data.chunks_exact(format.encoding.bytes_per_sample()) {
                            peak = peak.max(pcm::decode_sample(format.encoding, raw)?.abs());
                        }
                    }
                    output.push(wav::shape_peak(peak));
                }
                output
            }
        };
        reader.check_source()?;
        cancel.check()?;
        Ok(Waveform { samples: values.into(), visible_fraction: 1. })
    }
}

enum Backend { Saved(Saved), Buffer(Arc<RangeLease>) }
struct Run { segments: Range<usize>, format: PcmFormat, frames: u64, start: f64, end: f64 }
#[derive(Default)]
struct Window { run: Option<usize>, start: u64, samples: Vec<[f32; 2]> }
struct Reader {
    backend: Backend, runs: Vec<Run>, window: Window, scratch: Vec<u8>,
    converter: Option<(f64, PcmRateConverter)>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct Bounds { pub lo: f64, pub hi: f64 }
impl Bounds {
    pub fn new(lo: f64, hi: f64, duration: f64) -> Self {
        let duration = if duration.is_finite() { duration.max(0.) } else { 0. };
        let finite = |v: f64, fallback| if v.is_finite() { v.clamp(0., duration) } else { fallback };
        let lo = finite(lo, 0.);
        Self { lo, hi: finite(hi, duration).max(lo) }
    }
    pub fn clamp(self, at: f64) -> f64 { if at.is_finite() { at.clamp(self.lo, self.hi) } else { self.lo } }
    pub fn contains(self, other: Self) -> bool { self.lo <= other.lo && self.hi >= other.hi }
}
fn same_time(a: f64, b: f64, rate: f64) -> bool {
    (a - b).abs() <= (8. * f64::EPSILON * a.abs().max(b.abs()).max(1.)).max(0.000_001 / rate)
}
#[derive(Clone, Copy)]
pub(super) struct Job { pub at: f64, pub step: f64, pub frames: usize, pub bounds: Bounds }
impl Job {
    pub fn edge(self, frames: usize) -> f64 { self.bounds.clamp(self.at + self.step * frames as f64) }
}
fn ceil_frame(seconds: f64, rate: u32) -> u64 {
    let v = seconds * f64::from(rate);
    let nearest = v.round();
    if (v - nearest).abs() <= 8. * f64::EPSILON * v.abs().max(1.) { nearest as u64 } else { v.ceil() as u64 }
}
impl Reader {
    fn check_source(&mut self) -> io::Result<()> {
        if let Backend::Saved(saved) = &self.backend {
            if let Err(error) = saved.check() {
                self.window.run = None;
                self.window.samples.clear();
                return Err(error);
            }
        }
        Ok(())
    }
    fn run_at(&self, at: f64, reverse: bool) -> Option<usize> {
        let index = self.runs.partition_point(|r| if reverse { r.start < at } else { r.start <= at }).checked_sub(1)?;
        let r = &self.runs[index];
        (if reverse { at <= r.end } else { at < r.end }).then_some(index)
    }

    fn read(&mut self, index: usize, first: u64, bytes: &mut [u8], cancel: &Cancel) -> io::Result<()> {
        let run = &self.runs[index];
        let count = run.format.frames_in(bytes.len())? as u64;
        if first.checked_add(count).is_none_or(|end| end > run.frames) {
            return Err(corrupt("Read outside contiguous source run"));
        }
        cancel.check()?;
        if bytes.is_empty() { return Ok(()); }
        match &mut self.backend {
            Backend::Saved(saved) => saved.read_frames_checked(first, bytes, &mut || cancel.check()),
            Backend::Buffer(lease) => {
                let width = run.format.frame_bytes();
                let mut first = first;
                let mut remaining = bytes;
                for segment in run.segments.clone() {
                    let length = lease.segments()[segment].frame_count;
                    if first >= length { first -= length; continue; }
                    cancel.check()?;
                    let n = remaining.len().min((length - first).min(remaining.len() as u64 / width as u64) as usize * width);
                    let (part, rest) = remaining.split_at_mut(n);
                    lease.read(segment, first, part)?;
                    remaining = rest;
                    if remaining.is_empty() { return cancel.check(); }
                    first = 0;
                }
                Err(corrupt("Incomplete leased audio frames"))
            }
        }
    }

    fn fill(&mut self, run: usize, need: Range<u64>, allowed: Range<u64>, reverse: bool, cancel: &Cancel) -> io::Result<()> {
        let have = self.window.start..self.window.start + self.window.samples.len() as u64;
        if self.window.run == Some(run) && have.start <= need.start && have.end >= need.end { return Ok(()); }
        let format = self.runs[run].format;
        let look = (format.sample_rate as u64 / 8).min(16_384).max(1);
        let back = if reverse { look } else { 256 };
        let ahead = if reverse { 256 } else { look };
        let start = need.start.saturating_sub(back).max(allowed.start);
        let end = need.end.saturating_add(ahead).min(allowed.end);
        let n = (end - start) as usize;
        let mut scratch = std::mem::take(&mut self.scratch);
        scratch.resize(n * format.frame_bytes(), 0);
        self.window.run = None;
        self.window.samples.clear();
        let result = (|| {
            self.read(run, start, &mut scratch, cancel)?;
            let width = format.encoding.bytes_per_sample();
            for (i, raw) in scratch.chunks_exact(format.frame_bytes()).enumerate() {
                if i % 128 == 0 { cancel.check()?; }
                let left = pcm::decode_sample(format.encoding, &raw[..width])?;
                let right = if format.channels == 1 { left } else { pcm::decode_sample(format.encoding, &raw[width..])? };
                self.window.samples.push([left, right]);
            }
            self.window.start = start;
            self.window.run = Some(run);
            Ok(())
        })();
        if result.is_err() { self.window.run = None; self.window.samples.clear(); }
        self.scratch = scratch;
        result
    }

    fn render(&mut self, spec: Job, cancel: &Cancel) -> io::Result<Vec<[f32; 2]>> {
        cancel.check()?;
        self.check_source()?;
        if !spec.at.is_finite() || !spec.step.is_finite() || spec.step == 0. ||
            !spec.bounds.lo.is_finite() || !spec.bounds.hi.is_finite() ||
            spec.bounds.lo < 0. || spec.bounds.hi < spec.bounds.lo ||
            spec.at < spec.bounds.lo || spec.at > spec.bounds.hi {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid preview render interval"));
        }
        let reverse = spec.step < 0.;
        let signed = if reverse { -1. } else { 1. };
        let mut output = Vec::new();
        output.try_reserve_exact(spec.frames).map_err(|_| io::Error::other("Preview batch allocation failed"))?;
        for i in 0..spec.frames {
            if i % 128 == 0 { cancel.check()?; }
            let at = spec.at + i as f64 * spec.step;
            let remaining = if reverse { at - spec.bounds.lo } else { spec.bounds.hi - at };
            if remaining <= 1e-12 { break; }
            let Some(index) = self.run_at(at, reverse) else { output.push([0.; 2]); continue; };
            let r = &self.runs[index];
            let rate = r.format.sample_rate;
            let limit = |v| ceil_frame(v - r.start, rate).min(r.frames);
            let allowed = limit(spec.bounds.lo)..limit(spec.bounds.hi);
            if allowed.is_empty() { output.push([0.; 2]); continue; }
            let grid = (at - r.start) * f64::from(rate) - if reverse { 1. } else { 0. };
            let ratio = (spec.step * f64::from(rate)).abs();
            let position = grid.clamp(allowed.start as f64, (allowed.end - 1) as f64);
            let nearest = position.round();
            let position = if (position - nearest).abs() <= 8. * f64::EPSILON * position.abs().max(1.) { nearest } else { position };
            if self.converter.as_ref().is_none_or(|(prior, _)| *prior != ratio) {
                self.converter = Some((ratio, PcmRateConverter::new(ratio)?));
            }
            let radius = self.converter.as_ref().unwrap().1.radius() as u64;
            let center = position.floor() as u64;
            let need = center.saturating_sub(radius).max(allowed.start)..
                center.saturating_add(radius.max(1) + 1).min(allowed.end);
            self.fill(index, need, allowed.clone(), signed < 0., cancel)?;
            let window = &self.window;
            let converter = &mut self.converter.as_mut().unwrap().1;
            let pair = converter.sample(position - allowed.start as f64, allowed.end - allowed.start,
                |i| window.samples[(allowed.start + i - window.start) as usize])?;
            output.push(pair);
        }
        self.check_source()?;
        cancel.check()?;
        Ok(output)
    }
}

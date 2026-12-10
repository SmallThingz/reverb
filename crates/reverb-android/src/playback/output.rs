//! The actor is the sole AudioTrack writer and quiet owner. Final native release
//! and descriptor disposal are separately owned, never a precondition for quiet.
use super::{Cancel, Job};
use crate::{audio_device::{DeviceFormat, OpenProof, OpenState, Speaker}, bridge::{Error, Result}, platform::Platform};
use reverb_core::audio::pcm::{PcmFormat, SampleEncoding};
use std::{collections::VecDeque, io, sync::{Arc, Mutex, OnceLock, atomic::{AtomicUsize, Ordering}, mpsc::{self, Sender}},
    thread, time::{Duration, Instant}};

type Disposal = Box<dyn FnOnce() + Send>;
static DISPOSAL: OnceLock<Sender<Disposal>> = OnceLock::new();
static DISPOSAL_INIT: Mutex<()> = Mutex::new(());
static DISPOSAL_FALLBACK: OnceLock<Option<Sender<Disposal>>> = OnceLock::new();
static RELEASE_FALLBACK: OnceLock<Option<Sender<Retired>>> = OnceLock::new();
#[derive(Clone, Copy)]
enum Cleanup { Native, Reader }

// Spawn with an empty receiver, before any resource is admitted. A failed spawn
// cannot drop a captured Speaker/decoder on its caller. Each fallback is once-only.
fn lane<T: Send + 'static>(name: &str, consume: fn(T)) -> io::Result<Sender<T>> {
    let (tx, rx) = mpsc::channel();
    thread::Builder::new().name(name.into()).spawn(move || {
        while let Ok(value) = rx.recv() { consume(value); }
    })?;
    Ok(tx)
}
fn dispose_job(job: Disposal) { job(); }
fn feedback(kind: Cleanup) {
    let (resource, fallback) = match kind {
        Cleanup::Native => ("audio_preview_release_failed", "Couldn't release audio preview."),
        Cleanup::Reader => ("recording_read_cleanup_failed", "Couldn't finish reading recording."),
    };
    // Pure process enqueue: no JNI, resource close or window-generation dependency
    // on this caller, including a native Drop with a restored Java throwable.
    if let Err(error) = crate::application::cleanup_feedback(resource, fallback) {
        crate::report_unexpected(&format!("playback cleanup feedback admission: {error}"));
    }
}
fn report_cleanup(kind: Cleanup, message: &str) {
    crate::report_unexpected(message);
    feedback(kind);
}

pub(super) fn dispose<T: Send + 'static>(value: T) {
    let job: Disposal = Box::new(move || drop(value));
    let job = match DISPOSAL.get() {
        Some(tx) => match tx.send(job) { Ok(()) => return, Err(error) => error.0 },
        _ => job,
    };
    let fallback = DISPOSAL_FALLBACK.get_or_init(|| lane("reverb-playback-dispose-fallback", dispose_job).ok());
    let lost = match fallback {
        Some(tx) => match tx.send(job) { Ok(()) => return, Err(error) => error.0 },
        None => job,
    };
    // Both admissions failed. Keep the uncertain owner rather than performing
    // provider/native cleanup on the UI or transport caller.
    std::mem::forget(lost);
    report_cleanup(Cleanup::Reader, "playback descriptor disposal lost its terminal owner after fallback rejection");
}

struct Retired {
    speaker: Speaker, proof: OpenProof, unquiet: bool,
    held: Arc<AtomicUsize>, unsafe_tracks: Arc<AtomicUsize>,
}
fn finish_retired(mut retired: Retired) {
    let result = retired.speaker.close();
    // A diagnostic/throwable-restore error may follow a successful native release.
    // Only the independent proof can reclaim this exact owner's slot/quiet fence.
    let released = retired.proof.state() == OpenState::Released;
    if released {
        if retired.unquiet { retired.unsafe_tracks.fetch_sub(1, Ordering::AcqRel); }
        retired.held.fetch_sub(1, Ordering::AcqRel);
    }
    if let Err(error) = result {
        report_cleanup(Cleanup::Native, &format!("playback native release: {error}"));
    } else if !released {
        report_cleanup(Cleanup::Native, "playback native release returned without terminal ownership proof");
    }
}

#[derive(Clone)]
pub(super) struct Release {
    tx: Sender<Retired>, held: Arc<AtomicUsize>, unsafe_tracks: Arc<AtomicUsize>,
}
impl Release {
    pub fn new() -> Result<Self> {
        if DISPOSAL.get().is_none() {
            let _initializing = DISPOSAL_INIT.lock().unwrap_or_else(|error| error.into_inner());
            if DISPOSAL.get().is_none() {
                // Serialize only creation. Failed empty-receiver spawn leaves no
                // published sender or admitted work, so initialization may retry.
                let tx = lane("reverb-playback-dispose", dispose_job)?;
                let _ = DISPOSAL.set(tx);
            }
        }
        let held = Arc::new(AtomicUsize::new(0));
        let unsafe_tracks = Arc::new(AtomicUsize::new(0));
        let tx = lane("reverb-playback-release", finish_retired)?;
        Ok(Self { tx, held, unsafe_tracks })
    }

    pub fn quiet(&self) -> bool { self.unsafe_tracks.load(Ordering::Acquire) == 0 }
    pub fn available(&self) -> bool { self.quiet() && self.held.load(Ordering::Acquire) < 3 }
    fn retire(&self, speaker: Speaker, proof: OpenProof, unquiet: bool) {
        if unquiet { self.unsafe_tracks.fetch_add(1, Ordering::AcqRel); }
        let retired = Retired { speaker, proof, unquiet, held: self.held.clone(), unsafe_tracks: self.unsafe_tracks.clone() };
        let retired = match self.tx.send(retired) { Ok(()) => return, Err(error) => error.0 };
        let fallback = RELEASE_FALLBACK.get_or_init(|| lane("reverb-playback-release-fallback", finish_retired).ok());
        let lost = match fallback {
            Some(tx) => match tx.send(retired) { Ok(()) => return, Err(error) => error.0 },
            None => retired,
        };
        // Accounting remains quarantined; neither a lost send nor a failed thread
        // start is a release. No accepted payload is replayed or native close retried.
        std::mem::forget(lost);
        report_cleanup(Cleanup::Native, "playback native release lost its terminal owner after fallback rejection");
    }
}
struct Pending { bytes: Vec<u8>, frames: usize, accepted: usize, clock: Job }
struct Span { end: u64, start: u64, clock: Job }
pub(super) struct Output {
    platform: Arc<Platform>, release: Release, speaker: Option<Speaker>, proof: OpenProof,
    pub hz: u32, channels: usize, float: bool, cap: u64,
    pending: Option<Pending>, spans: VecDeque<Span>,
    written: u64, consumed: u64, pub position: f64, pub started: bool, progress: Instant,
}
impl Output {
    pub fn open(platform: &Arc<Platform>, release: &Release, source: PcmFormat,
        shuttle: bool, library_shuttle: bool, position: f64) -> Result<Self> {
        if !release.available() { return Err(Error::Unavailable("Previous audio output is still retiring".into())); }
        let mut rates = Vec::with_capacity(4);
        if !shuttle || (library_shuttle && matches!(source.sample_rate, 44_100 | 48_000)) {
            let float = !shuttle && source.encoding == SampleEncoding::F32;
            rates.push((source.sample_rate, false, float));
            if float { rates.push((source.sample_rate, false, false)); }
        }
        if shuttle { rates.extend([(96_000, true, false), (48_000, true, false)]); }
        else if source.sample_rate != 48_000 { rates.push((48_000, false, false)); }
        let mut last = Error::Unavailable("No valid audio output".into());
        for (hz, low_latency, float) in rates {
            let format = DeviceFormat { sample_rate: hz as i32, channels: i32::from(source.channels), encoding: if float { 4 } else { 2 } };
            let proof = OpenProof::new();
            release.held.fetch_add(1, Ordering::AcqRel);
            let setup = platform.with_env(|env| Speaker::open_configured_with_proof(platform.clone(), env, format,
                low_latency, (hz as usize * if shuttle { 24 } else { 48 }) / 1000, proof.clone()));
            match setup {
                Ok(speaker) => return Ok(Self { platform: platform.clone(), release: release.clone(), speaker: Some(speaker), proof,
                    hz, channels: usize::from(source.channels), float, cap: u64::from(hz) * if shuttle { 33 } else { 72 } / 1000,
                    pending: None, spans: VecDeque::new(), written: 0, consumed: 0, position,
                    started: false, progress: Instant::now() }),
                Err(error) => match proof.state() {
                    OpenState::NoOwner | OpenState::Released => {
                        release.held.fetch_sub(1, Ordering::AcqRel);
                        last = error;
                    }
                    OpenState::Acquired | OpenState::ReleaseUncertain => {
                        release.unsafe_tracks.fetch_add(1, Ordering::AcqRel);
                        // The adapter reports its actual setup/Drop cleanup failure.
                        // Error wrappers neither prove release nor own a second report.
                        return Err(error);
                    }
                },
            }
        }
        Err(last)
    }
    fn width(&self) -> usize { self.channels * if self.float { 4 } else { 2 } }
    pub fn pending(&self) -> bool { self.pending.is_some() }
    pub fn queued(&self) -> u64 { self.written.saturating_sub(self.consumed) }
    pub fn can_read(&self) -> bool { !self.pending() && self.queued() < self.cap.saturating_sub(u64::from(self.hz) / 100) }
    pub fn drained(&self) -> bool { !self.pending() && self.queued() == 0 }
    pub fn admitted(&self) -> bool { self.written != 0 }

    pub fn packet(&mut self, clock: Job, samples: Vec<[f32; 2]>) {
        if samples.is_empty() { return; }
        debug_assert!(self.pending.is_none());
        let frames = samples.len();
        let mut bytes = Vec::with_capacity(frames * self.width());
        for pair in samples {
            for &sample in &pair[..self.channels] {
                let sample = if sample.is_finite() { sample.clamp(-1., 1.) } else { 0. };
                if self.float { bytes.extend_from_slice(&sample.to_le_bytes()); }
                else { bytes.extend_from_slice(&((sample * 32768.).round().clamp(-32768., 32767.) as i16).to_le_bytes()); }
            }
        }
        if self.drained() { self.progress = Instant::now(); }
        self.pending = Some(Pending { bytes, frames, accepted: 0, clock });
    }

    pub fn sample(&mut self) -> Result<()> {
        if !self.started || self.written == self.consumed { return Ok(()); }
        let track = self.speaker.as_mut().expect("live track");
        let n = self.platform.with_env(|env| track.played_frames(env))?.min(self.written);
        if n > self.consumed {
            self.consumed = n;
            self.progress = Instant::now();
            while let Some(span) = self.spans.front() {
                if n <= span.start { break; }
                self.position = span.clock.edge((n.min(span.end) - span.start) as usize);
                if n < span.end { break; }
                self.spans.pop_front();
            }
        }
        Ok(())
    }

    /// Nonblocking, at most one frame-aligned submission per actor turn.
    /// A permit revoked during this native call cannot admit another write/play.
    pub fn pump(&mut self, permit: &Cancel) -> Result<()> {
        if !permit.alive() { return Ok(()); }
        self.sample()?;
        let room = self.cap.saturating_sub(self.queued()) as usize;
        let width = self.width();
        if let Some(packet) = self.pending.as_mut().filter(|_| room > 0) {
            let n = room.min(packet.frames - packet.accepted);
            let first = packet.accepted;
            // Do not hold the transport admission lock across JNI. This is the
            // last native operation that may already be admitted during revoke.
            if !permit.alive() { return Ok(()); }
            let speaker = self.speaker.as_ref().expect("live track");
            let wrote = self.platform.with_env(|env| speaker.write_nonblocking(env, &packet.bytes[first * width..(first + n) * width]))?;
            if wrote > 0 {
                let frames = wrote / width;
                let start = self.written;
                packet.accepted += frames;
                self.written += frames as u64;
                let clock = Job { at: packet.clock.edge(first), ..packet.clock };
                self.spans.push_back(Span { start, end: self.written, clock });
                self.progress = Instant::now();
                if packet.accepted == packet.frames { self.pending = None; }
            }
        }
        if (self.pending() || self.queued() > 0) && self.progress.elapsed() >= Duration::from_secs(2) {
            return Err(Error::Unavailable("Audio output did not make progress".into()));
        }
        Ok(())
    }

    pub fn play(&mut self, permit: &Cancel) -> Result<bool> {
        if self.started || !permit.alive() || !self.admitted() || !self.release.quiet() { return Ok(false); }
        let speaker = self.speaker.as_ref().expect("live track");
        self.platform.with_env(|env| {
            speaker.prime(env, self.written as usize)?;
            if !permit.alive() { return Ok(false); }
            speaker.play(env)?;
            Ok(true)
        }).map(|started| {
            if started { self.started = true; self.progress = Instant::now(); }
            started
        })
    }

    pub fn quiet(mut self) -> f64 {
        let _ = self.sample();
        self.retire();
        self.position
    }
    fn retire(&mut self) {
        if let Some(mut speaker) = self.speaker.take() {
            let pause = self.platform.with_env(|env| speaker.pause(env));
            let flush = self.platform.with_env(|env| speaker.flush(env));
            let unquiet = pause.is_err() || flush.is_err();
            self.release.retire(speaker, self.proof.clone(), unquiet);
            for e in [pause.err(), flush.err()].into_iter().flatten() {
                report_cleanup(Cleanup::Native, &format!("playback native quiet: {e}"));
            }
        }
    }
}
impl Drop for Output { fn drop(&mut self) { self.retire(); } }

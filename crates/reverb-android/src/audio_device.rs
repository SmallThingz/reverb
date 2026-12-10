//! Android owns the microphone and output device; PCM processing and lifetime decisions are Rust.
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{AutoLocal, GlobalRef, JObject, JObjectArray, JThrowable}};
use std::sync::{Arc, Condvar, Mutex, atomic::{AtomicBool, AtomicU8, Ordering}};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum OpenState { NoOwner, Acquired, Released, ReleaseUncertain }

/// One physical AudioTrack attempt, independent of its Rust/Java error wrappers.
/// Keep a clone outside the entire JNI boundary: normalization may drop an Ok owner.
/// Only NoOwner or Released after that boundary permits reclaiming a failed-open slot.
#[derive(Clone)]
pub struct OpenProof(Arc<AtomicU8>);
impl OpenProof {
    // Claimed, but no native object yet. Clones observe; they cannot start a second attempt.
    const OPENING: u8 = 4;
    pub fn new() -> Self { Self(Arc::new(AtomicU8::new(OpenState::NoOwner as u8))) }
    pub fn state(&self) -> OpenState {
        match self.0.load(Ordering::Acquire) {
            0 | Self::OPENING => OpenState::NoOwner,
            1 => OpenState::Acquired,
            2 => OpenState::Released,
            _ => OpenState::ReleaseUncertain,
        }
    }
    fn claim(&self) -> Result<()> {
        self.0.compare_exchange(OpenState::NoOwner as u8, Self::OPENING, Ordering::AcqRel, Ordering::Acquire)
            .map(|_| ()).map_err(|_| Error::Invalid("audio open proof already used".into()))
    }
    fn publish(&self, state: OpenState) { self.0.store(state as u8, Ordering::Release); }
}

/// Each call may run on an already-attached worker for its entire lifetime. No local
/// reference (including a direct buffer borrowing Rust memory) may escape this frame.
fn audio_frame<T>(env: &mut JNIEnv<'_>, operation: impl FnOnce(&mut JNIEnv<'_>) -> Result<T>) -> Result<T> {
    if env.exception_check()? {
        return bridge::normalize_pending(env, Err(jni::errors::Error::JavaException.into()));
    }
    let result = bridge::rust_frame(env, 32, operation);
    // Preserve native status errors and normalize any Java failure before an
    // owner returned from the frame can be dropped.
    bridge::normalize_pending(env, result)
}

type SavedThrowable<'j> = Result<Option<AutoLocal<'j, JThrowable<'j>>>>;
type VoidAttempt<'j> = (Result<()>, SavedThrowable<'j>);

fn attempt_void<'j>(env: &mut JNIEnv<'j>, object: &JObject<'_>, method: &str) -> VoidAttempt<'j> {
    let result = env.call_method(object, method, "()V", &[]).map(|_| ()).map_err(Error::from);
    (result, bridge::take_exception(env))
}

/// Capturing a throwable can fail even after clearing succeeded. Retain that
/// error, but do not strand cleanup when a fresh probe positively proves clear.
fn cleanup_ready(env: &JNIEnv<'_>, saved: &SavedThrowable<'_>) -> Result<()> {
    if saved.is_ok() || !env.exception_check()? { Ok(()) }
    else { Err(Error::Unavailable("native audio cleanup skipped: pending exception not cleared".into())) }
}

fn attempt_release<'j>(env: &mut JNIEnv<'j>, object: &JObject<'_>, proof: Option<&OpenProof>) -> VoidAttempt<'j> {
    if let Some(proof) = proof { proof.publish(OpenState::ReleaseUncertain); }
    let attempt = attempt_void(env, object, "release");
    // Publish native success BEFORE any diagnostic/restore work can fail or unwind.
    if matches!(&attempt, (Ok(()), Ok(None))) {
        if let Some(proof) = proof { proof.publish(OpenState::Released); }
    }
    attempt
}

fn secondary(primary: Error, secondary: Error) -> Error {
    Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }
}

fn context(error: Error, operation: &str) -> Error {
    secondary(error, Error::Unavailable(format!("{operation} failed")))
}

fn with_saved_throwable(env: &mut JNIEnv<'_>, error: Error, saved: SavedThrowable<'_>) -> Error {
    match saved {
        Ok(Some(throwable)) => Error::PendingJava {
            primary: Box::new(error), exception: bridge::inspect_throwable(env, &throwable),
        },
        Err(capture) => secondary(error, context(capture, "capture audio throwable")),
        Ok(None) => error,
    }
}

fn finish_void(env: &mut JNIEnv<'_>, operation: &str, attempt: VoidAttempt<'_>) -> Result<()> {
    let error = match attempt {
        (Ok(()), Ok(None)) => return Ok(()),
        (Ok(()), Err(capture)) => context(capture, "capture audio throwable"),
        (result, saved) => with_saved_throwable(env,
            result.err().unwrap_or(Error::Java(jni::errors::Error::JavaException)), saved),
    };
    Err(context(error, operation))
}

fn combine(primary: Result<()>, cleanup: Result<()>) -> Result<()> {
    match (primary, cleanup) {
        (Err(primary), Err(cleanup)) => Err(secondary(primary, cleanup)),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}

fn report_cleanup(message: &str, input: bool) {
    crate::report_unexpected(message);
    let (resource, fallback) = if input {
        ("audio_input_release_failed", "Couldn't release microphone.")
    } else { ("audio_preview_release_failed", "Couldn't release audio preview.") };
    // Pure process enqueue: even Drop with a restored Java throwable must not use JNI.
    if let Err(error) = crate::application::cleanup_feedback(resource, fallback) {
        crate::report_unexpected(&format!("audio cleanup feedback admission: {error}"));
    }
}

/// Do not run ordinary frame admission or allocate a diagnostic frame before release.
/// Drop can run on the Java exception path and must restore that exact throwable.
/// The caller has already retired the owner: attachment/snapshot failure is a
/// terminal cleanup error, not proof of a release or authority for a retry.
/// A failed snapshot permits cleanup only after a fresh positive clear-state probe.
fn terminal_release(platform: &Platform, object: &GlobalRef, stop: bool, proof: Option<&OpenProof>) -> Result<()> {
    if let Some(proof) = proof { proof.publish(OpenState::ReleaseUncertain); }
    let mut env = platform.vm.attach_current_thread()?;
    let original = bridge::take_exception(&mut env);
    let ready = cleanup_ready(&env, &original);
    let stopped = (ready.is_ok() && stop).then(|| attempt_void(&mut env, object.as_obj(), "stop"));
    let ready = match &stopped { Some((_, saved)) => cleanup_ready(&env, saved), None => ready };
    let released = match ready {
        Ok(()) => attempt_release(&mut env, object.as_obj(), proof),
        Err(error) => (Err(error), Ok(None)),
    };
    let stopped = stopped.map_or(Ok(()), |attempt| finish_void(&mut env, "microphone stop", attempt));
    let released = finish_void(&mut env, "native audio release", released);
    let restored = match original {
        Ok(Some(throwable)) => {
            // A failed secondary snapshot may have left its exception pending.
            // All diagnostics are finished; never inspect after restoring the original.
            let cleared = env.exception_clear()
                .map_err(|error| context(error.into(), "clear secondary audio exception before restoration"));
            let restored = match env.exception_check() {
                Ok(false) => env.throw(&*throwable)
                    .map_err(|error| context(error.into(), "restore pending audio exception")),
                Ok(true) => Err(Error::Unavailable("audio exception restoration skipped: secondary exception still pending".into())),
                Err(error) => Err(context(error.into(), "probe audio exception state before restoration")),
            };
            combine(cleared, restored)
        }
        Ok(None) => Ok(()),
        Err(error) => Err(context(error, "capture pending audio exception")),
    };
    combine(combine(stopped, released), restored)
}

/// The local object still owns the native resource until setup and promotion succeed.
fn release_after_failure<T>(env: &mut JNIEnv<'_>, object: &JObject<'_>, error: Error,
    proof: Option<&OpenProof>) -> Result<T> {
    let saved = bridge::take_exception(env);
    let cleanup = (!object.is_null()).then(|| {
        if let Some(proof) = proof { proof.publish(OpenState::ReleaseUncertain); }
        match cleanup_ready(env, &saved) {
            Ok(()) => attempt_release(env, object, proof),
            Err(error) => (Err(error), Ok(None)),
        }
    });
    let primary = with_saved_throwable(env, error, saved);
    match cleanup.map_or(Ok(()), |attempt| finish_void(env, "native audio release", attempt)) {
        Ok(()) => Err(primary),
        Err(cleanup) => {
            // A modeled setup rejection must not hide unexpected native cleanup failure.
            // Only the output adapter carries OpenProof; input has its sole microphone owner.
            report_cleanup(&format!("audio setup cleanup: {cleanup}"), proof.is_none());
            Err(secondary(primary, cleanup))
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct DeviceFormat { pub sample_rate: i32, pub channels: i32, pub encoding: i32 }
impl DeviceFormat {
    pub fn frame_bytes(self) -> Result<usize> {
        let sample_bytes = match self.encoding { 3 => 1, 2 => 2, 4 => 4, _ => return Err(Error::Invalid("unsupported PCM encoding".into())) };
        if self.sample_rate <= 0 || !matches!(self.channels, 1 | 2) { return Err(Error::Invalid("invalid audio format".into())); }
        Ok(sample_bytes * self.channels as usize)
    }
    fn mask(self, input: bool) -> i32 { match (input, self.channels) { (true, 1) => 16, (true, _) => 12, (false, 1) => 4, (false, _) => 12 } }
    fn object<'a>(self, env: &mut JNIEnv<'a>, input: bool) -> Result<JObject<'a>> {
        self.frame_bytes()?;
        let builder = env.new_object("android/media/AudioFormat$Builder", "()V", &[])?;
        for (method, value) in [("setSampleRate", self.sample_rate), ("setChannelMask", self.mask(input)), ("setEncoding", self.encoding)] {
            env.call_method(&builder, method, "(I)Landroid/media/AudioFormat$Builder;", &[value.into()])?;
        }
        Ok(env.call_method(builder, "build", "()Landroid/media/AudioFormat;", &[])?.l()?)
    }
}

#[derive(Default)]
struct InputLifecycle { stop_needed: bool, claimed: bool, starting: bool, stopping: bool, nonread: usize }
struct InputState {
    platform: Arc<Platform>, record: GlobalRef, stopped: AtomicBool, proof: OpenProof,
    // Admission only: no JNI under this mutex. A terminal worker waits for
    // admitted non-read uses; the capture owner separately acknowledges its read.
    lifecycle: Mutex<InputLifecycle>, idle: Condvar,
}
enum InputUse { Query, Start, Stop }
struct InputGuard { state: Arc<InputState>, usage: InputUse }
impl InputGuard {
    fn admit(state: &Arc<InputState>, lifecycle: &mut InputLifecycle, usage: InputUse) -> Result<Self> {
        lifecycle.nonread = lifecycle.nonread.checked_add(1)
            .ok_or_else(|| Error::Invalid("microphone admission count exhausted".into()))?;
        match &usage { InputUse::Start => lifecycle.starting = true, InputUse::Stop => lifecycle.stopping = true, _ => {} }
        Ok(Self { state: state.clone(), usage })
    }
}
impl Drop for InputGuard {
    fn drop(&mut self) {
        {
            let mut lifecycle = self.state.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
            lifecycle.nonread -= 1;
            match self.usage { InputUse::Start => lifecycle.starting = false, InputUse::Stop => lifecycle.stopping = false, _ => {} }
        }
        self.state.idle.notify_all();
    }
}
impl InputState {
    fn query(self: &Arc<Self>) -> Result<Option<InputGuard>> {
        let mut lifecycle = self.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
        if lifecycle.claimed { return Ok(None); }
        InputGuard::admit(self, &mut lifecycle, InputUse::Query).map(Some)
    }
    fn claim(self: &Arc<Self>) -> Option<InputRelease> {
        let mut lifecycle = self.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
        self.stopped.store(true, Ordering::Release);
        if lifecycle.claimed { return None; }
        lifecycle.claimed = true;
        self.proof.publish(OpenState::ReleaseUncertain);
        Some(InputRelease { state: self.clone() })
    }
    fn release_owned(&self, stop: bool) -> Result<()> {
        let needed = {
            let mut lifecycle = self.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
            while lifecycle.nonread != 0 {
                lifecycle = self.idle.wait(lifecycle).unwrap_or_else(|e| e.into_inner());
            }
            std::mem::take(&mut lifecycle.stop_needed)
        };
        terminal_release(&self.platform, &self.record, stop && needed, Some(&self.proof))
    }
}

/// Transferable policy lifetime, held from session/register through one unregister
/// or rollback. Drop only ends admission; it never invokes native cleanup.
pub struct InputPolicyAccess { guard: InputGuard }
impl InputPolicyAccess {
    /// Do not retain a raw clone for native calls beyond this permit's lifetime.
    pub fn recording_object(&self) -> &GlobalRef { &self.guard.state.record }
}

/// Unique terminal authority. Capture retains this ticket on failed handoff and
/// retains InputControl through receipt/read settlement. Dropping it never retries.
pub struct InputRelease { state: Arc<InputState> }
impl InputRelease {
    /// Worker-only. An admitted policy/start/query/stop may delay this call. An
    /// in-flight read does not: its separate owner retains its direct-buffer memory.
    pub fn release(self) -> Result<()> { self.state.release_owned(false) }
}
#[derive(Clone)]
pub struct InputControl(Arc<InputState>);
impl InputControl {
    /// None means another terminal owner won, never that cleanup has completed.
    pub fn claim_force_release(&self) -> Result<Option<InputRelease>> { Ok(self.0.claim()) }
    /// Native proof only; capture must also settle the winning typed receipt/read.
    pub fn release_state(&self) -> OpenState { self.0.proof.state() }

    /// stop() interrupts a blocking read, but never releases memory under that read.
    pub fn stop(&self) -> Result<()> {
        let _guard = {
            let mut lifecycle = self.0.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
            self.0.stopped.store(true, Ordering::Release);
            if lifecycle.claimed || !lifecycle.stop_needed { return Ok(()); }
            if lifecycle.stopping { return Err(Error::Unavailable("microphone stop already admitted".into())); }
            InputGuard::admit(&self.0, &mut lifecycle, InputUse::Stop)?
        };
        {
            let mut lifecycle = self.0.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
            while lifecycle.starting {
                lifecycle = self.0.idle.wait(lifecycle).unwrap_or_else(|e| e.into_inner());
            }
        }
        let result = self.0.platform.with_env(|env| {
            env.call_method(self.0.record.as_obj(), "stop", "()V", &[])?;
            Ok(())
        });
        if result.is_ok() { self.0.lifecycle.lock().unwrap_or_else(|e| e.into_inner()).stop_needed = false; }
        result
    }
}

pub struct Microphone {
    state: Arc<InputState>,
    format: DeviceFormat,
    frame_bytes: usize,
    read_frames: u64,
    first_frame: u64,
    clock_valid: bool,
}
impl Microphone {
    pub fn open(platform: Arc<Platform>, env: &mut JNIEnv<'_>, format: DeviceFormat,
        source: i32, preferred_device: Option<i32>) -> Result<Self> {
        audio_frame(env, |env| {
            if !platform.permission(env, "android.permission.RECORD_AUDIO")? {
                return Err(Error::Unavailable("microphone permission denied".into()));
            }
            let frame_bytes = format.frame_bytes()?;
            let minimum = env.call_static_method("android/media/AudioRecord", "getMinBufferSize", "(III)I",
                &[format.sample_rate.into(), format.mask(true).into(), format.encoding.into()])?.i()?;
            if minimum <= 0 { return Err(Error::Unavailable("input format unsupported by device".into())); }
            let batch_bytes = (format.sample_rate as usize).checked_mul(frame_bytes)
                .ok_or_else(|| Error::Invalid("input buffer too large".into()))? / 5;
            let bytes = (minimum as usize).max(batch_bytes);
            let bytes = bytes.checked_add(frame_bytes - 1).map(|n| n / frame_bytes * frame_bytes)
                .and_then(|n| i32::try_from(n).ok()).ok_or_else(|| Error::Invalid("input buffer too large".into()))?;
            let builder = env.new_object("android/media/AudioRecord$Builder", "()V", &[])?;
            let audio_format = format.object(env, true)?;
            env.call_method(&builder, "setAudioSource", "(I)Landroid/media/AudioRecord$Builder;", &[source.into()])?;
            env.call_method(&builder, "setAudioFormat", "(Landroid/media/AudioFormat;)Landroid/media/AudioRecord$Builder;", &[(&audio_format).into()])?;
            env.call_method(&builder, "setBufferSizeInBytes", "(I)Landroid/media/AudioRecord$Builder;", &[bytes.into()])?;
            let record = env.call_method(builder, "build", "()Landroid/media/AudioRecord;", &[])?.l()?;
            let setup = (|| -> Result<GlobalRef> {
                if env.call_method(&record, "getState", "()I", &[])?.i()? != 1 {
                    return Err(Error::Unavailable("AudioRecord not initialized".into()));
                }
                if let Some(id) = preferred_device { Self::select_device(&platform, env, &record, id)?; }
                bridge::global(env, &record)
            })();
            let global = match setup {
                Ok(global) => global,
                Err(error) => return release_after_failure(env, &record, error, None),
            };
            let proof = OpenProof::new();
            proof.publish(OpenState::Acquired);
            Ok(Self { state: Arc::new(InputState { platform, record: global, proof,
                stopped: AtomicBool::new(true), lifecycle: Mutex::new(InputLifecycle::default()), idle: Condvar::new() }),
                format, frame_bytes, read_frames: 0, first_frame: 0, clock_valid: true })
        })
    }

    pub fn control(&self) -> InputControl { InputControl(self.state.clone()) }

    pub fn policy_access(&self) -> Result<InputPolicyAccess> {
        self.state.query()?.map(|guard| InputPolicyAccess { guard })
            .ok_or_else(|| Error::Unavailable("microphone policy admission closed".into()))
    }

    fn select_device(platform: &Platform, env: &mut JNIEnv<'_>, record: &JObject<'_>, id: i32) -> Result<()> {
        let manager = platform.service(env, "audio")?;
        let devices = env.call_method(manager, "getDevices", "(I)[Landroid/media/AudioDeviceInfo;", &[1.into()])?.l()?;
        let devices = JObjectArray::from(devices);
        for index in 0..env.get_array_length(&devices)? {
            let device = env.get_object_array_element(&devices, index)?;
            let device = env.auto_local(device);
            if env.call_method(&*device, "getId", "()I", &[])?.i()? != id { continue; }
            if env.call_method(record, "setPreferredDevice", "(Landroid/media/AudioDeviceInfo;)Z", &[(&*device).into()])?.z()? { return Ok(()); }
            return Err(Error::Unavailable("preferred microphone rejected".into()));
        }
        Err(Error::Unavailable("preferred microphone disconnected".into()))
    }

    pub fn start(&mut self, env: &mut JNIEnv<'_>) -> Result<()> {
        audio_frame(env, |env| {
            let _guard = {
                let mut lifecycle = self.state.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
                if lifecycle.claimed { return Err(Error::Unavailable("microphone released".into())); }
                if lifecycle.starting || lifecycle.stopping {
                    return Err(Error::Unavailable("microphone lifecycle operation already admitted".into()));
                }
                if lifecycle.stop_needed {
                    return if self.state.stopped.load(Ordering::Acquire) {
                        Err(Error::Unavailable("microphone transition incomplete; close before restarting".into()))
                    } else { Ok(()) };
                }
                let guard = InputGuard::admit(&self.state, &mut lifecycle, InputUse::Start)?;
                lifecycle.stop_needed = true;
                guard
            };
            // A failed start may still have started native input. Leave reads closed
            // and the exact owner intact so the caller can unregister policy before close.
            env.call_method(self.state.record.as_obj(), "startRecording", "()V", &[])?;
            if env.call_method(self.state.record.as_obj(), "getRecordingState", "()I", &[])?.i()? != 3 {
                return Err(Error::Unavailable("microphone did not start".into()));
            }
            {
                let lifecycle = self.state.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
                if lifecycle.claimed || lifecycle.stopping {
                    return Err(Error::Unavailable("microphone start superseded by retirement".into()));
                }
                self.state.stopped.store(false, Ordering::Release);
            }
            self.read_frames = 0;
            self.first_frame = 0;
            self.clock_valid = true;
            Ok(())
        })
    }

    pub fn read(&mut self, env: &mut JNIEnv<'_>, buffer: &mut [u8]) -> Result<usize> {
        audio_frame(env, |env| {
            {
                let lifecycle = self.state.lifecycle.lock().unwrap_or_else(|e| e.into_inner());
                if lifecycle.claimed || self.state.stopped.load(Ordering::Acquire) { return Ok(0); }
            }
            // This already-admitted read may race terminal release. Its Microphone
            // and caller's buffer remain alive until return; ring owns PCM revocation.
            let requested = buffer.len() / self.frame_bytes * self.frame_bytes;
            if requested == 0 || requested > i32::MAX as usize { return Err(Error::Invalid("invalid microphone buffer".into())); }
            // AudioRecord.read consumes the direct buffer synchronously and does not retain it.
            let direct = unsafe { env.new_direct_byte_buffer(buffer.as_mut_ptr(), requested)? };
            let count = env.call_method(self.state.record.as_obj(), "read", "(Ljava/nio/ByteBuffer;II)I",
                &[(&direct).into(), (requested as i32).into(), 0.into()])?.i()?;
            if count < 0 {
                if self.state.stopped.load(Ordering::Acquire) { return Ok(0); }
                return Err(Error::Unavailable(format!("AudioRecord read failed ({count})")));
            }
            if count as usize > requested { return Err(Error::Invalid("AudioRecord exceeded input buffer".into())); }
            // Preserve a returned prefix for generic teardown. The capture owner must
            // separately reject in-flight PCM invalidated by explicit Stop/timeout/failure.
            self.first_frame = self.read_frames;
            if count as usize % self.frame_bytes != 0 { self.clock_valid = false; }
            self.read_frames = self.read_frames.checked_add(count as u64 / self.frame_bytes as u64)
                .ok_or_else(|| Error::Invalid("capture frame counter overflow".into()))?;
            Ok(count as usize)
        })
    }

    pub fn capture_start_ns(&self, env: &mut JNIEnv<'_>, read_end_ns: i64) -> Result<Option<i64>> {
        let Some(_guard) = self.state.query()? else { return Ok(None); };
        audio_frame(env, |env| {
            if !self.clock_valid { return Ok(None); }
            let timestamp = env.new_object("android/media/AudioTimestamp", "()V", &[])?;
            let status = env.call_method(self.state.record.as_obj(), "getTimestamp", "(Landroid/media/AudioTimestamp;I)I", &[(&timestamp).into(), 0.into()])?.i()?;
            if status != 0 { return Ok(None); }
            let frame = env.get_field(&timestamp, "framePosition", "J")?.j()?;
            let ns = env.get_field(&timestamp, "nanoTime", "J")?.j()?;
            if frame < 0 || ns <= 0 { return Ok(None); }
            let delta = self.first_frame as i128 - frame as i128;
            let estimate = ns as i128 + delta.div_euclid(self.format.sample_rate as i128) * 1_000_000_000
                + delta.rem_euclid(self.format.sample_rate as i128) * 1_000_000_000 / self.format.sample_rate as i128;
            Ok(i64::try_from(estimate).ok().filter(|&v| v <= read_end_ns && v > 0))
        })
    }

    pub fn silenced(&self, env: &mut JNIEnv<'_>) -> Result<Option<bool>> {
        let Some(_guard) = self.state.query()? else { return Ok(None); };
        audio_frame(env, |env| {
            if self.state.platform.sdk < 29 { return Ok(None); }
            let config = env.call_method(self.state.record.as_obj(), "getActiveRecordingConfiguration", "()Landroid/media/AudioRecordingConfiguration;", &[])?.l()?;
            if config.is_null() { return Ok(None); }
            Ok(Some(env.call_method(config, "isClientSilenced", "()Z", &[])?.z()?))
        })
    }

    pub fn close(&mut self) -> Result<()> {
        // The losing close cannot assert completion of another worker's receipt.
        let Some(ticket) = self.state.claim() else { return Ok(()); };
        ticket.state.release_owned(true)
    }
}
impl Drop for Microphone {
    fn drop(&mut self) {
        if let Err(error) = self.close() { report_cleanup(&format!("microphone cleanup: {error}"), true); }
    }
}

pub struct Speaker { platform: Arc<Platform>, track: GlobalRef, proof: OpenProof, released: bool, frame_bytes: usize, head: u64, last_head: u32 }
impl Speaker {
    pub fn open(platform: Arc<Platform>, env: &mut JNIEnv<'_>, format: DeviceFormat) -> Result<Self> {
        Self::open_configured(platform, env, format, false, 0)
    }

    /// Request a frame-sized output queue, never below Android's admitted minimum.
    /// Device/performance fallback policy remains with the playback owner.
    pub fn open_configured(platform: Arc<Platform>, env: &mut JNIEnv<'_>, format: DeviceFormat,
        low_latency: bool, buffer_frames: usize) -> Result<Self> {
        Self::open_configured_with_proof(platform, env, format, low_latency, buffer_frames, OpenProof::new())
    }

    pub fn open_configured_with_proof(platform: Arc<Platform>, env: &mut JNIEnv<'_>, format: DeviceFormat,
        low_latency: bool, buffer_frames: usize, proof: OpenProof) -> Result<Self> {
        proof.claim()?;
        audio_frame(env, |env| {
            let frame_bytes = format.frame_bytes()?;
            let minimum = env.call_static_method("android/media/AudioTrack", "getMinBufferSize", "(III)I",
                &[format.sample_rate.into(), format.mask(false).into(), format.encoding.into()])?.i()?;
            if minimum <= 0 { return Err(Error::Unavailable("output format unsupported".into())); }
            let buffer_bytes = buffer_frames.max((minimum as usize).div_ceil(frame_bytes))
                .checked_mul(frame_bytes).and_then(|bytes| i32::try_from(bytes).ok())
                .ok_or_else(|| Error::Invalid("output buffer too large".into()))?;
            let attributes = env.new_object("android/media/AudioAttributes$Builder", "()V", &[])?;
            env.call_method(&attributes, "setUsage", "(I)Landroid/media/AudioAttributes$Builder;", &[1.into()])?;
            env.call_method(&attributes, "setContentType", "(I)Landroid/media/AudioAttributes$Builder;", &[2.into()])?; // CONTENT_TYPE_MUSIC
            let attributes = env.call_method(attributes, "build", "()Landroid/media/AudioAttributes;", &[])?.l()?;
            let audio_format = format.object(env, false)?;
            let builder = env.new_object("android/media/AudioTrack$Builder", "()V", &[])?;
            env.call_method(&builder, "setAudioAttributes", "(Landroid/media/AudioAttributes;)Landroid/media/AudioTrack$Builder;", &[(&attributes).into()])?;
            env.call_method(&builder, "setAudioFormat", "(Landroid/media/AudioFormat;)Landroid/media/AudioTrack$Builder;", &[(&audio_format).into()])?;
            env.call_method(&builder, "setTransferMode", "(I)Landroid/media/AudioTrack$Builder;", &[1.into()])?;
            env.call_method(&builder, "setBufferSizeInBytes", "(I)Landroid/media/AudioTrack$Builder;", &[buffer_bytes.into()])?;
            if low_latency && platform.sdk >= 26 {
                env.call_method(&builder, "setPerformanceMode", "(I)Landroid/media/AudioTrack$Builder;", &[1.into()])?;
            }
            let track = env.call_method(builder, "build", "()Landroid/media/AudioTrack;", &[])?.l()?;
            if !track.is_null() { proof.publish(OpenState::Acquired); }
            let setup = (|| -> Result<GlobalRef> {
                if env.call_method(&track, "getState", "()I", &[])?.i()? != 1 {
                    return Err(Error::Unavailable("AudioTrack not initialized".into()));
                }
                if platform.sdk >= 31 {
                    let threshold = env.call_method(&track, "setStartThresholdInFrames", "(I)I", &[1.into()])?.i()?;
                    if threshold != 1 {
                        return Err(Error::Unavailable(format!("AudioTrack rejected start threshold ({threshold})")));
                    }
                }
                bridge::global(env, &track)
            })();
            let global = match setup {
                Ok(global) => global,
                Err(error) => return release_after_failure(env, &track, error, Some(&proof)),
            };
            Ok(Self { platform, track: global, proof, released: false, frame_bytes, head: 0, last_head: 0 })
        })
    }
    fn ensure_open(&self) -> Result<()> {
        if self.released { Err(Error::Unavailable("speaker released".into())) } else { Ok(()) }
    }
    pub fn play(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            env.call_method(self.track.as_obj(), "play", "()V", &[])?;
            Ok(())
        })
    }
    pub fn pause(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            env.call_method(self.track.as_obj(), "pause", "()V", &[])?;
            Ok(())
        })
    }
    /// The transport worker pauses first; a failed pause does not skip this attempt.
    pub fn flush(&mut self, env: &mut JNIEnv<'_>) -> Result<()> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            env.call_method(self.track.as_obj(), "flush", "()V", &[])?;
            self.head = 0; self.last_head = 0; Ok(())
        })
    }
    /// `frames` is the actual queued prefix, not the requested write size.
    pub fn prime(&self, env: &mut JNIEnv<'_>, frames: usize) -> Result<()> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            let frames = i32::try_from(frames).ok().filter(|&n| n > 0)
                .ok_or_else(|| Error::Invalid("invalid AudioTrack priming frame count".into()))?;
            if self.platform.sdk < 31 {
                let effective = env.call_method(self.track.as_obj(), "setBufferSizeInFrames", "(I)I",
                    &[frames.max(16).into()])?.i()?;
                if effective <= 0 || effective > frames {
                    return Err(Error::Unavailable(format!("AudioTrack queue cannot start with {frames} primed frames ({effective})")));
                }
            }
            Ok(())
        })
    }
    pub fn write(&self, env: &mut JNIEnv<'_>, data: &[u8]) -> Result<usize> {
        self.write_mode(env, data, 0)
    }
    pub fn write_nonblocking(&self, env: &mut JNIEnv<'_>, data: &[u8]) -> Result<usize> {
        self.write_mode(env, data, 1)
    }
    fn write_mode(&self, env: &mut JNIEnv<'_>, data: &[u8], mode: i32) -> Result<usize> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            if data.len() > i32::MAX as usize || data.len() % self.frame_bytes != 0 { return Err(Error::Invalid("unaligned playback data".into())); }
            if data.is_empty() { return Ok(0); }
            // The platform reads, but does not modify or retain, this buffer during write().
            let buffer = unsafe { env.new_direct_byte_buffer(data.as_ptr().cast_mut(), data.len())? };
            let count = env.call_method(self.track.as_obj(), "write", "(Ljava/nio/ByteBuffer;II)I", &[(&buffer).into(), (data.len() as i32).into(), mode.into()])?.i()?;
            if count < 0 { Err(Error::Unavailable(format!("AudioTrack write failed ({count})"))) }
            else if count as usize > data.len() { Err(Error::Invalid("AudioTrack returned excess byte count".into())) }
            else if count as usize % self.frame_bytes != 0 { Err(Error::Invalid("AudioTrack returned a partial frame".into())) }
            else { Ok(count as usize) }
        })
    }
    pub fn played_frames(&mut self, env: &mut JNIEnv<'_>) -> Result<u64> {
        audio_frame(env, |env| {
            self.ensure_open()?;
            let head = env.call_method(self.track.as_obj(), "getPlaybackHeadPosition", "()I", &[])?.i()? as u32;
            self.head = self.head.saturating_add(head.wrapping_sub(self.last_head) as u64);
            self.last_head = head;
            Ok(self.head)
        })
    }
    pub fn close(&mut self) -> Result<()> {
        if std::mem::replace(&mut self.released, true) { return Ok(()); }
        terminal_release(&self.platform, &self.track, false, Some(&self.proof))
    }
}
impl Drop for Speaker {
    fn drop(&mut self) { if let Err(error) = self.close() { report_cleanup(&format!("playback cleanup: {error}"), false); } }
}

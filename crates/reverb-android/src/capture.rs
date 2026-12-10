//! Service-owned capture. Only the input thread touches a blocking microphone
//! read; the capture actor is the sole writer of control state and retained PCM.
use crate::{
    audio_device::{DeviceFormat, InputControl, InputPolicyAccess, Microphone, OpenState},
    bridge::{Error, Result},
    incident_platform::{elapsed_ms, wall_ms, AndroidIncidents},
    platform::Platform,
    preferences::AndroidPreferences,
};
use reverb_core::{
    audio::{
        ring::{CapturePcmBudget, CapturePcmRing, CaptureReadIdentity, Fence, Lease, Packet, Terminal},
        silence::{CalibrationFailure, CalibrationProgress, CalibrationResult, GateOutput,
            KeptHopTimestamps, SilenceCalibration, SilenceGateConfig, SilenceGateStream},
        visualization::{AudioVisualizationAnalyzer, VisualizationFrame},
        PcmFormat, SampleEncoding,
    },
    incidents::{CaptureInputObservationReason, CaptureObservationProgress, CaptureObservationToken,
        CaptureSessionToken, KnownCaptureStopResult, KnownCaptureStopToken, RecordingIncidentStore},
    preferences::{AudioInput, BufferSlot, CaptureIntent, CaptureIntentChange, ExportCodec, ExportFormat, InputRouteMode,
        PcmSampleFormat, RecorderConfiguration, RecorderPreferences,
        RetentionConfiguration, RetentionMode},
    storage::{BufferSnapshot, Maintenance, PersistentAudioChunkStore, RangeLease, RetentionLimit,
        RetentionMode as StoreRetentionMode},
};
use jni::{JNIEnv, objects::{GlobalRef, JObject, JObjectArray}};
use std::{
    cell::Cell,
    collections::{BTreeMap, VecDeque},
    io,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver, SyncSender},
        Arc, Condvar, Mutex, MutexGuard, OnceLock, Weak,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

const COMMAND_CAPACITY: usize = 64;
const NATIVE_STOP_TIMEOUT: Duration = Duration::from_secs(3);
const DURABILITY_INTERVAL: Duration = Duration::from_secs(1);
const MAINTENANCE_RETRY: Duration = Duration::from_millis(50);
const EMPTY_RETRY: Duration = Duration::from_millis(20);
const MAX_NATIVE_RESTARTS: u8 = 3;
const SLOTS: [BufferSlot; 2] = [BufferSlot::OneShot, BufferSlot::Looping];

type Prefs = RecorderPreferences<Arc<AndroidPreferences>>;
type Incidents = RecordingIncidentStore<AndroidIncidents>;
type Reply = mpsc::Sender<Result<CaptureReply>>;
type Emit = Arc<dyn Fn(CaptureEvent) + Send + Sync>;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum StopReason {
    /// Accepted explicit Stop. Queued PCM drains; a read still in flight is rejected.
    Known,
    /// Ends this Service instance, not durable capture intent. Admitted input drains.
    ServiceTeardown,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum CalibrationAction { Release { at_nanos: u64 }, UseTimed, UseTimedAt { at_nanos: u64 }, Cancel }

pub enum CaptureCommand {
    AttachService(u64),
    Toggle(BufferSlot),
    ToggleIf { slot: BufferSlot, expected_generation: u64 },
    ResumeIfIntent { expected_revision: u64 },
    Timeout { message: String },
    /// Resolve durable listening intent after foreground/sticky admission.
    Reconcile,
    /// Apply the latest committed Settings snapshot on the existing Service lifetime.
    SettingsApply,
    MaintainRetention { expected_generation: u64 },
    RetentionDeclined { expected_generation: u64 },
    ReadSnapshot,
    Checkpoint,
    RequestPcmProof { request: u64, after_nanos: u64 },
    PinRange { slot: BufferSlot, start_seconds: f64, end_seconds: f64 },
    PinRecent { slot: Option<BufferSlot>, seconds: f64 },
    Clear { id: u64, slot: BufferSlot, expected_generation: u64 },
    CancelClear { id: u64 },
    Stop(StopReason),
    /// The owner must unregister by submitting both flags false. Old owner
    /// removal cannot revoke a newer window's capture cadence or visualizer.
    UiPresence { owner: u64, foreground: bool, visualize: bool },
    StartCalibration { id: u64, pressed_at_nanos: u64, held: bool, expected: Option<AudioInput>, initial_control: Option<CalibrationAction> },
    CalibrationControl { id: u64, action: CalibrationAction },
}

/// Export settings from the same applied cohort as the negotiated PCM. Never
/// combine a later preference snapshot with an older recorder's operational rate.
#[derive(Clone, Copy, Debug)]
pub struct AppliedCaptureConfiguration {
    pub input: AudioInput,
    pub output_format: ExportFormat,
    pub output_codec: ExportCodec,
    pub flac_compression: i32,
    pub quick_save_enabled: bool,
    pub quick_save_seconds: i32,
}

pub struct CaptureRange {
    pub lease: RangeLease,
    pub applied: AppliedCaptureConfiguration,
}

#[derive(Clone, Copy, Debug)]
pub struct CaptureSnapshot {
    pub service_instance: Option<u64>,
    pub generation: u64,
    pub intent_revision: u64,
    pub continuity: u64,
    pub input_epoch: u64,
    pub microphone_owned: bool,
    pub applied: AppliedCaptureConfiguration,
    pub ready: bool,
    pub active: Option<BufferSlot>,
    pub intent: CaptureIntent,
    pub format: PcmFormat,
    pub retention: RetentionMode,
    pub enabled: [bool; 2],
    pub one_shot: BufferSnapshot,
    pub looping: BufferSnapshot,
    /// Unknown platform policy is not proof that the input is audible.
    pub policy_silenced: Option<bool>,
}

impl CaptureSnapshot {
    pub fn buffer(&self, slot: BufferSlot) -> BufferSnapshot {
        match slot { BufferSlot::OneShot => self.one_shot, BufferSlot::Looping => self.looping }
    }

    pub fn usable(&self, slot: BufferSlot) -> bool {
        self.ready && self.enabled[index(slot)] && !self.buffer(slot).full
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum ClearOutcome { Completed, Cancelled, Superseded }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CaptureFailure { MicrophonePermission, AudioInput, NoWritableBuffer, Persistence }

pub enum ResumeOutcome {
    AwaitingPcm(CaptureSnapshot),
    Superseded,
    Failed { reason: CaptureFailure, intent_cleared: bool, error: Option<Error> },
}

enum StartOutcome { Admitted, Superseded, NoWritableBuffer }
enum StopOutcome { Applied, Superseded }
struct StartFailure { reason: CaptureFailure, error: Error }
impl StartFailure {
    fn audio(error: Error) -> Self { Self { reason: CaptureFailure::AudioInput, error } }
}
impl From<Error> for StartFailure {
    fn from(error: Error) -> Self { Self { reason: CaptureFailure::Persistence, error } }
}
impl From<io::Error> for StartFailure { fn from(error: io::Error) -> Self { Error::from(error).into() } }

#[derive(Clone, Copy)]
struct FailureStamp { service: u64, generation: u64, continuity: u64, input_epoch: u64, revision: u64, request: u64, requested_revision: u64 }

pub enum CaptureReply {
    /// The capture owner completed native/read/prefix retirement and detached
    /// this exact Service. An inner error is a post-proof cleanup/durability
    /// diagnostic. Outer errors and channel loss NEVER carry this evidence.
    Retired { service_instance: Option<u64>, outcome: Result<CaptureSnapshot> },
    Resume(ResumeOutcome),
    Snapshot(CaptureSnapshot),
    Range(Option<CaptureRange>),
    Clear(ClearOutcome),
    Accepted,
}

pub enum CaptureEvent {
    State(CaptureSnapshot),
    IntentAccepted { service_instance: u64, enabled: bool },
    IntentHydrated { enabled: bool },
    CaptureFailed { service_instance: u64, generation: u64, continuity: u64, input_epoch: u64,
        intent_revision: u64, request: u64, requested_revision: u64, reason: CaptureFailure, intent_cleared: bool },
    PcmAdmitted { service_instance: u64, generation: u64, continuity: u64, input_epoch: u64,
        intent_revision: u64, request: u64, read_started_at_nanos: u64, read_ended_at_nanos: u64 },
    Visualization { service_instance: u64, owner: u64, registration_epoch: u64, generation: u64, continuity: u64, slot: BufferSlot, frame: VisualizationFrame },
    ClearProgress { slot: BufferSlot, original: BufferSnapshot, remaining: BufferSnapshot },
    CalibrationProgress { id: u64, state: CalibrationProgress },
    CalibrationFinished { id: u64, result: std::result::Result<CalibrationResult, CalibrationFailure> },
    IncidentRevision(u64),
    MaintenanceNeeded { generation: u64 },
    Fault { operation: &'static str, message: String },
    Terminated,
}

type PrefixFence = (Arc<SharedInput>, Fence);
struct Envelope { command: CaptureCommand, reply: Reply, service: Option<u64>, prefix: Option<PrefixFence> }

#[derive(Default)]
struct Presence {
    windows: BTreeMap<u64, (bool, bool, u64)>,
    sequence: u64,
    epoch: u64,
    selected: Option<u64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum ClearState { Pending, UserCancelled, Failed }
struct ClearAdmission { id: u64, state: ClearState }
struct CalibrationAdmission { id: u64, control: Option<CalibrationAction>, prefix: Option<PrefixFence>, failed: bool }
impl Presence {
    fn update(&mut self, owner: u64, foreground: bool, visualize: bool) -> Result<()> {
        if self.windows.get(&owner).is_some_and(|v| (v.0, v.1) == (foreground, visualize)) { return Ok(()); }
        if foreground || visualize {
            self.sequence = self.sequence.checked_add(1).ok_or_else(|| invalid("UI registration sequence exhausted"))?;
            self.windows.insert(owner, (foreground, visualize, self.sequence));
        } else { self.windows.remove(&owner); }
        let next = self.windows.iter().filter(|(_, v)| v.1).max_by_key(|(_, v)| v.2).map(|(&id, _)| id);
        if next != self.selected {
            self.epoch = self.epoch.checked_add(1).ok_or_else(|| invalid("Visualizer epoch exhausted"))?;
            self.selected = next;
        }
        Ok(())
    }
    fn clear(&mut self) { self.windows.clear(); self.selected = None; }
}

#[derive(Default)]
struct Mailbox {
    commands: VecDeque<Envelope>,
    closed: bool,
    tearing_down: bool,
    service: Option<u64>,
    retired_service: Option<u64>,
    input: Option<Weak<SharedInput>>,
    presence: Presence,
    clear: Option<ClearAdmission>,
    calibration: Option<CalibrationAdmission>,
    proof_suspended: bool,
    proof_request: Option<(u64, u64)>,
}

struct CommandOwner {
    mailbox: Mutex<Mailbox>,
    wake: SyncSender<()>,
    closing: Arc<AtomicBool>,
}

pub struct CaptureRuntime { owner: Arc<CommandOwner> }

impl CaptureRuntime {
    /// The caller establishes the Service foreground and counted lifetime before
    /// submitting capture work. `emit` runs on the actor and must not block on UI.
    pub fn start(platform: Arc<Platform>, prefs: Arc<Prefs>, incidents: Arc<Incidents>, emit: Emit) -> Result<Self> {
        let (wake, queue) = mpsc::sync_channel(1);
        let owner = Arc::new(CommandOwner {
            mailbox: Mutex::new(Mailbox::default()), wake, closing: Arc::new(AtomicBool::new(true)),
        });
        let worker = owner.clone();
        thread::Builder::new().name("reverb-capture-writer".into()).spawn(move || {
            match crate::process_errors::guard("Initialize capture worker", || Actor::open(platform, prefs, incidents, emit.clone(), worker.clone(), queue)) {
                Some(Ok(mut actor)) => {
                    if crate::process_errors::guard("Capture writer", || actor.run()).is_none() {
                        if crate::process_errors::guard("Retire failed capture writer", || actor.panic_retire()).is_none() {
                            actor.quarantine_pending("Capture cleanup panicked; native owner remains quarantined");
                            // No terminal proof exists after a second unwind.
                            // Keep exact native/store ownership for process life;
                            // never publish Terminated or authorize a second open.
                            std::mem::forget(actor);
                            return;
                        }
                    }
                }
                Some(Err(error)) => {
                    (emit)(CaptureEvent::Fault { operation: "Initialize recorder storage", message: error.to_string() });
                    fail_remaining(&worker, &error.to_string());
                }
                None => fail_remaining(&worker, "Recorder initialization panicked"),
            }
            crate::process_errors::guard("Publish recorder terminal", || (emit)(CaptureEvent::Terminated));
        })?;
        Ok(Self { owner })
    }

    pub fn submit(&self, command: CaptureCommand) -> Result<Receiver<Result<CaptureReply>>> {
        self.offer(None, command)
    }

    pub fn submit_for(&self, instance: u64, command: CaptureCommand) -> Result<Receiver<Result<CaptureReply>>> {
        self.offer(Some(instance), command)
    }

    /// Called synchronously from the exact Service's onTimeout, before any main
    /// queue hop. No JNI, disk work, native stop or join occurs under admission.
    pub fn service_timeout(&self, instance: u64, message: String) -> Result<Receiver<Result<CaptureReply>>> {
        self.offer(Some(instance), CaptureCommand::Timeout { message })
    }

    pub fn service_teardown(&self, instance: u64) -> Result<Receiver<Result<CaptureReply>>> {
        self.offer(Some(instance), CaptureCommand::Stop(StopReason::ServiceTeardown))
    }

    /// Delivery-time proof check; terminal admission invalidates it synchronously.
    pub fn is_current(&self, instance: u64, generation: u64, continuity: u64, input_epoch: u64) -> bool {
        let mailbox = guard(&self.owner.mailbox);
        if mailbox.service != Some(instance) || mailbox.tearing_down || mailbox.closed || mailbox.proof_suspended { return false; }
        mailbox.input.as_ref().and_then(Weak::upgrade).is_some_and(|input| {
            let state = guard(&input.state);
            state.ring.status().terminal.is_none() && state.ingress.generation == generation
                && input.epoch == input_epoch && input.continuity == continuity
        })
    }

    pub fn is_proof_current(&self, instance: u64, generation: u64, continuity: u64, input_epoch: u64,
        intent_revision: u64, request: u64) -> bool {
        let mailbox = guard(&self.owner.mailbox);
        if mailbox.service != Some(instance) || mailbox.tearing_down || mailbox.closed || mailbox.proof_suspended
            || mailbox.proof_request.map_or(0, |(id, _)| id) != request { return false; }
        mailbox.input.as_ref().and_then(Weak::upgrade).is_some_and(|input| {
            let state = guard(&input.state);
            state.ring.status().terminal.is_none() && state.ingress.generation == generation
                && state.ingress.intent_revision == intent_revision && input.epoch == input_epoch && input.continuity == continuity
        })
    }

    pub fn visualization_current(&self, instance: u64, owner: u64, registration_epoch: u64) -> bool {
        let mailbox = guard(&self.owner.mailbox);
        !mailbox.closed && !mailbox.tearing_down && mailbox.service == Some(instance)
            && mailbox.presence.selected == Some(owner) && mailbox.presence.epoch == registration_epoch
    }

    fn offer(&self, expected: Option<u64>, command: CaptureCommand) -> Result<Receiver<Result<CaptureReply>>> {
        let terminal = matches!(command, CaptureCommand::Stop(StopReason::ServiceTeardown) | CaptureCommand::Timeout { .. });
        let (reply, receive) = mpsc::channel();
        {
            let mut mailbox = guard(&self.owner.mailbox);
            if mailbox.closed { return Err(unavailable("Recorder Service admission is closed")); }
            if expected.is_some() && expected != mailbox.service { return Err(unavailable("Recorder Service instance was superseded")); }
            if let CaptureCommand::CancelClear { id } = &command {
                if !mailbox.tearing_down {
                    if let Some(clear) = &mut mailbox.clear {
                        if clear.id == *id && clear.state == ClearState::Pending { clear.state = ClearState::UserCancelled; }
                    }
                }
                let _ = reply.send(Ok(CaptureReply::Accepted));
                drop(mailbox);
                kick(&self.owner.wake);
                return Ok(receive);
            }
            if let CaptureCommand::CalibrationControl { id, action } = &command {
                // Cleanup/control cannot be dropped behind a full work FIFO.
                // Only the admitted request may observe this coalesced latch.
                if !mailbox.tearing_down && mailbox.calibration.as_ref().is_some_and(|sample| sample.id == *id) {
                    let prefix = if matches!(action, CalibrationAction::Release { .. }) {
                        mailbox.input.as_ref().and_then(Weak::upgrade).map(|shared| {
                            let fence = guard(&shared.state).ring.reserve_fence(true, true, false)?;
                            Ok::<_, Error>((shared, fence))
                        }).transpose()
                    } else { Ok(None) };
                    let sample = mailbox.calibration.as_mut().unwrap();
                    let prefix = match prefix { Ok(prefix) => prefix, Err(_) => { sample.failed = true; None } };
                    if sample.control != Some(CalibrationAction::Cancel) {
                        sample.control = Some(*action);
                        if sample.prefix.is_none() { sample.prefix = prefix; }
                        else if let Some((shared, fence)) = prefix { guard(&shared.state).ring.complete_fence(fence)?; }
                    } else if let Some((shared, fence)) = prefix { guard(&shared.state).ring.complete_fence(fence)?; }
                }
                let _ = reply.send(Ok(CaptureReply::Accepted));
                drop(mailbox);
                kick(&self.owner.wake);
                return Ok(receive);
            }
            if let CaptureCommand::UiPresence { owner, foreground, visualize } = &command {
                if (*foreground || *visualize) && (mailbox.tearing_down || mailbox.service.is_none()) {
                    return Err(unavailable("Recorder UI registration is closed"));
                }
                mailbox.presence.update(*owner, *foreground, *visualize)?;
                let _ = reply.send(Ok(CaptureReply::Accepted));
                drop(mailbox);
                kick(&self.owner.wake);
                return Ok(receive);
            }
            let attach = matches!(command, CaptureCommand::AttachService(_));
            if mailbox.tearing_down { return Err(unavailable("Recorder Service terminal fence is pending")); }
            if !terminal && !attach && mailbox.commands.len() >= COMMAND_CAPACITY {
                return Err(unavailable("Recorder command backlog is full"));
            }
            if let CaptureCommand::AttachService(instance) = &command {
                if mailbox.service.is_some_and(|current| current != *instance) || mailbox.retired_service == Some(*instance) {
                    return Err(unavailable("Recorder Service attachment is stale or overlaps another instance"));
                }
                mailbox.service = Some(*instance);
            } else if mailbox.service.is_none() && !matches!(command, CaptureCommand::ReadSnapshot | CaptureCommand::RetentionDeclined { .. }) {
                return Err(unavailable("Recorder work requires foreground Service admission"));
            }
            let service = mailbox.service;
            if let CaptureCommand::RequestPcmProof { request, after_nanos } = &command {
                mailbox.proof_request = Some((*request, *after_nanos));
            }
            if let CaptureCommand::Clear { id, .. } = &command {
                if mailbox.clear.is_some() { return Err(unavailable("Another Clear owns its retirement")); }
            }
            if let CaptureCommand::StartCalibration { id, initial_control, .. } = &command {
                if mailbox.calibration.is_some() { return Err(unavailable("Another silence sample is admitted")); }
                mailbox.calibration = Some(CalibrationAdmission { id: *id, control: *initial_control, prefix: None, failed: false });
            }
            let shared = mailbox.input.as_ref().and_then(Weak::upgrade);
            let mut prefix = None;
            if terminal {
                self.owner.closing.store(true, Ordering::Release);
                mailbox.tearing_down = true;
                mailbox.presence.clear();
                mailbox.proof_suspended = true;
                mailbox.proof_request = None;
                if let Some(clear) = &mut mailbox.clear { if clear.state == ClearState::Pending { clear.state = ClearState::Failed; } }
                if let Some(sample) = &mut mailbox.calibration { sample.control = Some(CalibrationAction::Cancel); }
                if let Some(shared) = &shared {
                    let mut state = guard(&shared.state);
                    state.ring.stop(!matches!(command, CaptureCommand::Timeout { .. }));
                    state.policy_sealed = true;
                    drop(state);
                    shared.read_ready.notify_one();
                }
            } else if matches!(command, CaptureCommand::PinRange { .. } | CaptureCommand::PinRecent { .. }
                | CaptureCommand::SettingsApply | CaptureCommand::Clear { .. }
                | CaptureCommand::CalibrationControl { action: CalibrationAction::Release { .. }, .. }) {
                if let Some(shared) = shared {
                    let fence = guard(&shared.state).ring.reserve_fence(true, true, false)?;
                    prefix = Some((shared, fence));
                }
            }
            if let CaptureCommand::Clear { id, .. } = &command {
                mailbox.clear = Some(ClearAdmission { id: *id, state: ClearState::Pending });
            }
            mailbox.commands.push_back(Envelope { command, reply, service, prefix });
        }
        kick(&self.owner.wake);
        Ok(receive)
    }
}

impl Drop for CaptureRuntime {
    fn drop(&mut self) {
        // The actor retains the accepted terminal work. The UI/Service destructor never joins.
        let mut mailbox = guard(&self.owner.mailbox);
        mailbox.closed = true;
        self.owner.closing.store(true, Ordering::Release);
        mailbox.presence.clear();
        if let Some(shared) = mailbox.input.as_ref().and_then(Weak::upgrade) {
            guard(&shared.state).ring.stop(true);
            shared.read_ready.notify_one();
        }
        if !mailbox.tearing_down {
            mailbox.tearing_down = true;
            let (reply, _) = mpsc::channel();
            let service = mailbox.service;
            mailbox.commands.push_back(Envelope { command: CaptureCommand::Stop(StopReason::ServiceTeardown), reply, service, prefix: None });
        }
        drop(mailbox);
        kick(&self.owner.wake);
    }
}

fn fail_remaining(owner: &CommandOwner, message: &str) {
    let commands = {
        let mut mailbox = guard(&owner.mailbox);
        mailbox.closed = true;
        owner.closing.store(true, Ordering::Release);
        std::mem::take(&mut mailbox.commands)
    };
    for item in commands {
        if let Some((shared, fence)) = item.prefix {
            let _ = guard(&shared.state).ring.complete_fence(fence);
            shared.read_ready.notify_one();
        }
        let _ = item.reply.send(Err(unavailable(message)));
    }
}

fn guard<T>(lock: &Mutex<T>) -> MutexGuard<'_, T> { lock.lock().unwrap_or_else(|e| e.into_inner()) }
fn kick(wake: &SyncSender<()>) { let _ = wake.try_send(()); }
fn index(slot: BufferSlot) -> usize { slot.code() as usize }
fn unavailable(message: impl Into<String>) -> Error { Error::Unavailable(message.into()) }
fn invalid(message: impl Into<String>) -> Error { Error::Invalid(message.into()) }
fn ns_now() -> u64 {
    // AudioTimestamp timebase MONOTONIC excludes suspension; incident elapsed
    // timestamps use BOOTTIME instead and are not interchangeable.
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    if unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) } != 0 { return 0; }
    (ts.tv_sec as u128 * 1_000_000_000 + ts.tv_nsec as u128).min(u64::MAX as u128) as u64
}
fn wall() -> u64 { wall_ms().max(0) as u64 }
fn pref(error: reverb_core::preferences::PreferenceError) -> Error { Error::Io(io::Error::other(error)) }
fn pcm_format(input: AudioInput) -> PcmFormat {
    PcmFormat {
        sample_rate: input.rate as u32, channels: input.channel.channels() as u16,
        encoding: match input.sample_format { PcmSampleFormat::Pcm8 => SampleEncoding::U8,
            PcmSampleFormat::Pcm16 => SampleEncoding::I16, PcmSampleFormat::Float => SampleEncoding::F32 },
    }
}
fn device_format(input: AudioInput) -> DeviceFormat {
    DeviceFormat {
        sample_rate: input.rate, channels: input.channel.channels(),
        encoding: match input.sample_format { PcmSampleFormat::Pcm8 => 3,
            PcmSampleFormat::Pcm16 => 2, PcmSampleFormat::Float => 4 },
    }
}

#[derive(Clone, Copy)]
struct Ingress {
    slot: BufferSlot,
    generation: u64,
    intent_revision: u64,
    interactive: bool,
    visualizer: Option<u64>,
    capture_clock: bool,
}

struct ReadFailure { error: Error, dead_object: bool, observed_at: i64 }

#[derive(Clone, Copy)]
struct PolicyChange { state: Option<bool>, wall: i64, elapsed: i64 }

struct ReaderState {
    ring: CapturePcmRing,
    ingress: Ingress,
    done: bool,
    fault: Option<ReadFailure>,
    close_error: Option<Error>,
    policy: Option<bool>,
    changes: VecDeque<PolicyChange>,
    policy_version: u64,
    policy_sealed: bool,
    policy_error: Option<Error>,
    policy_error_reported: bool,
    positive_seen: bool,
    initial_positive: Option<i64>,
    metadata_pending: Option<u64>,
    metadata: BTreeMap<u64, ReadMetadata>,
    native_lease: Option<Lease>,
}

#[derive(Clone, Copy, Default)]
struct ReadMetadata { capture_start: Option<u64>, unsilenced: bool }

struct SharedInput {
    state: Mutex<ReaderState>,
    read_ready: Condvar,
    wake: SyncSender<()>,
    closing: Arc<AtomicBool>,
    owner: Weak<CommandOwner>,
    epoch: u64,
    continuity: u64,
    policy_owner: PolicyOwner,
    cleanup: Mutex<NativeCleanup>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum CleanupOwner { Reader, Forced }
#[derive(Default)]
struct NativeCleanup {
    owner: Option<CleanupOwner>,
    finished: bool,
    error: Option<Error>,
    reported: bool,
    recorded: bool,
}

/// Completion belongs to the actual terminal winner, not whichever thread exits
/// first. Unwinding completes the diagnostic receipt, never the native proof.
struct CleanupReceipt { shared: Arc<SharedInput>, finished: bool }
impl CleanupReceipt {
    fn finish(mut self, result: Result<()>) {
        let mut cleanup = guard(&self.shared.cleanup);
        cleanup.error = result.err();
        cleanup.finished = true;
        self.finished = true;
        drop(cleanup);
        kick(&self.shared.wake);
    }
}
impl Drop for CleanupReceipt {
    fn drop(&mut self) {
        if !self.finished {
            let mut cleanup = guard(&self.shared.cleanup);
            cleanup.error = Some(unavailable("Native microphone cleanup worker panicked"));
            cleanup.finished = true;
            drop(cleanup);
            kick(&self.shared.wake);
        }
    }
}

struct Input {
    shared: Arc<SharedInput>,
    control: InputControl,
    thread: JoinHandle<()>,
    writer_scratch: Vec<u8>,
    survey: bool,
    release_worker: Option<JoinHandle<()>>,
    release_attempted: bool,
    forced_fence: bool,
}

impl Input {
    fn shared(budget: CapturePcmBudget, ingress: Ingress, owner: &Arc<CommandOwner>, epoch: u64, continuity: u64) -> Arc<SharedInput> {
        Arc::new(SharedInput {
            state: Mutex::new(ReaderState {
                ring: CapturePcmRing::new(budget), ingress, done: false, fault: None, close_error: None,
                policy: None, changes: VecDeque::new(), policy_version: 0, policy_sealed: false,
                policy_error: None, policy_error_reported: false,
                positive_seen: false, initial_positive: None,
                metadata_pending: None, metadata: BTreeMap::new(), native_lease: None,
            }),
            read_ready: Condvar::new(), wake: owner.wake.clone(), closing: owner.closing.clone(),
            owner: Arc::downgrade(owner), epoch, continuity,
            policy_owner: PolicyOwner::default(), cleanup: Mutex::new(NativeCleanup::default()),
        })
    }

    fn spawn(
        platform: Arc<Platform>, microphone: Microphone, budget: CapturePcmBudget,
        epoch: u64, continuity: u64, shared: Arc<SharedInput>, policy: Option<PolicyBinding>, survey: bool,
    ) -> Result<Self> {
        let control = microphone.control();
        let input = shared.clone();
        let subscribed = policy.is_some();
        if let Some(policy) = policy { shared.policy_owner.install(policy)?; }
        let resources = ReaderResources { microphone, shared: shared.clone(), subscribed, closed: false };
        let thread = thread::Builder::new().name("reverb-microphone-input".into())
            .spawn(move || {
                if crate::process_errors::guard("Microphone input worker", || read_input(platform, resources, budget, epoch, continuity, input.clone())).is_none() {
                    // ReaderResources has already retired the callback/device on
                    // unwind. Only this reader may acknowledge its native lease.
                    let mut state = guard(&input.state);
                    if let Some(lease) = state.native_lease.take() { let _ = state.ring.abandon(&lease); }
                    state.ring.input_failed();
                    state.metadata_pending = None;
                    state.fault = Some(ReadFailure { error: unavailable("Microphone input worker panicked"), dead_object: false, observed_at: wall_ms() });
                    state.done = true;
                    drop(state);
                    kick(&input.wake);
                }
            })?;
        Ok(Self { shared, control, thread, writer_scratch: vec![0; budget.max_read_bytes()], survey,
            release_worker: None, release_attempted: false, forced_fence: false })
    }

    fn force_release(&mut self) -> Result<()> {
        if self.release_attempted { return Ok(()); }
        // This cutoff precedes worker admission, claim, and any native cleanup.
        {
            let mut state = guard(&self.shared.state);
            state.ring.stop(false);
            state.policy_sealed = true;
            self.forced_fence |= state.ring.begin_forced_stop_release();
        }
        let shared = self.shared.clone();
        let control = self.control.clone();
        // No ticket exists until this worker actually runs. Spawn rejection
        // cannot drop sole terminal authority or execute fallback JNI here.
        let worker = thread::Builder::new().name("reverb-input-release".into()).spawn(move || {
            let _ = crate::process_errors::guard("Forced microphone release", || {
                let receipt = {
                    let mut cleanup = guard(&shared.cleanup);
                    if cleanup.owner.is_some() { return; }
                    match control.claim_force_release() {
                        Ok(Some(ticket)) => {
                            cleanup.owner = Some(CleanupOwner::Forced);
                            drop(cleanup);
                            let receipt = CleanupReceipt { shared: shared.clone(), finished: false };
                            // The policy permit authorizes its one unregister
                            // after claim. Drop it BEFORE waiting in release().
                            let mut error = shared.policy_owner.close().err();
                            retain_error(&mut error, ticket.release());
                            (receipt, error.map_or(Ok(()), Err))
                        }
                        Ok(None) => {
                            // No receipt can be fabricated from a lost claim.
                            // Normal close registers its winner under this lock.
                            cleanup.error = Some(unavailable("Native cleanup claim has no capture receipt owner"));
                            drop(cleanup);
                            kick(&shared.wake);
                            return;
                        }
                        Err(error) => {
                            cleanup.error = Some(error);
                            drop(cleanup);
                            kick(&shared.wake);
                            return;
                        }
                    }
                };
                receipt.0.finish(receipt.1);
            });
        })?;
        self.release_attempted = true;
        self.release_worker = Some(worker);
        Ok(())
    }
}

/// Aggregate capture prevents closure-drop order on spawn failure or unwinding
/// from releasing AudioRecord before its policy subscription retires.
struct ReaderResources { microphone: Microphone, shared: Arc<SharedInput>, subscribed: bool, closed: bool }
impl ReaderResources {
    fn close(&mut self) -> Result<()> {
        if self.closed { return Ok(()); }
        self.closed = true;
        let error = crate::process_errors::guard("Retire reader policy subscription", || self.shared.policy_owner.close())
            .unwrap_or_else(|| Err(unavailable("Microphone policy cleanup panicked"))).err();
        let winner = {
            let mut cleanup = guard(&self.shared.cleanup);
            if cleanup.owner.is_none() { cleanup.owner = Some(CleanupOwner::Reader); true } else { false }
        };
        if winner {
            let receipt = CleanupReceipt { shared: self.shared.clone(), finished: false };
            receipt.finish(self.microphone.close());
        }
        // A losing close is only a reader acknowledgement; the forced winner's
        // receipt and physical release proof still own native retirement.
        error.map_or(Ok(()), Err)
    }
}
impl Drop for ReaderResources {
    fn drop(&mut self) {
        let _ = crate::process_errors::guard("Drop microphone worker resources", || {
            if let Err(error) = self.close() { crate::report_unexpected(&format!("Release microphone worker resources: {error}")); }
        });
    }
}

fn read_input(
    platform: Arc<Platform>, mut resources: ReaderResources, budget: CapturePcmBudget,
    epoch: u64, continuity: u64, shared: Arc<SharedInput>,
) {
    // Scheduling preference failure does not revoke native input admission.
    let _ = platform.with_env(|env| {
        env.call_static_method("android/os/Process", "setThreadPriority", "(I)V", &[(-16i32).into()])?;
        Ok(())
    });
    let mut bytes = vec![0; budget.max_read_bytes()];
    let format = budget.format();
    if resources.subscribed {
        let sample = platform.with_env(|env| resources.microphone.silenced(env));
        let mut state = guard(&shared.state);
        if !state.policy_sealed {
            match sample {
                Ok(Some(true)) if !state.positive_seen => {
                    state.positive_seen = true;
                    state.initial_positive = Some(wall_ms());
                }
                Err(error) => state.policy_error = Some(error),
                _ => {}
            }
        }
        drop(state);
        kick(&shared.wake);
    }
    loop {
        // Queries do not notify policy episodes. These witnesses are used only
        // for calibration / first-positive-PCM proof for this exact input.
        let before = if platform.sdk < 29 { Some(false) }
            else { platform.with_env(|env| resources.microphone.silenced(env)).ok().flatten() };
        let (lease, timed) = loop {
            let Some(owner) = shared.owner.upgrade() else { break (None, false); };
            // Same lock order as terminal submission: lifetime, then native
            // reservation. No JNI or filesystem operation inside either lock.
            let mailbox = guard(&owner.mailbox);
            let mut state = guard(&shared.state);
            if shared.closing.load(Ordering::Acquire) { state.ring.stop(true); }
            if state.ring.status().terminal.is_some() { break (None, false); }
            if state.ring.can_schedule_read() {
                let mut ingress = state.ingress;
                ingress.interactive = mailbox.presence.windows.values().any(|v| v.0);
                ingress.visualizer = mailbox.presence.selected.map(|_| mailbox.presence.epoch);
                let ms = if ingress.visualizer.is_some() { 8 } else if ingress.interactive { 40 } else { 1000 };
                let count = ((format.sample_rate as usize * ms / 1000).max(1) * format.frame_bytes())
                    .min(budget.max_read_bytes());
                let id = CaptureReadIdentity {
                    input_epoch: epoch, continuity_generation: continuity,
                    command_generation: ingress.generation, destination_code: ingress.slot.code() as u8,
                    format, started_at_nanos: ns_now(), visualization_epoch: ingress.visualizer,
                };
                let lease = match state.ring.reserve(id, count) {
                    Ok(lease) => {
                        if lease.is_none() && state.ring.status().terminal.is_some() {
                            let message = state.ring.exhaustion_failure().unwrap_or("Capture admission failed").to_owned();
                            state.fault = Some(ReadFailure { error: unavailable(message), dead_object: false, observed_at: wall_ms() });
                        }
                        lease
                    }
                    Err(error) => {
                        state.ring.input_failed();
                        state.fault = Some(ReadFailure { error: error.into(), dead_object: false, observed_at: wall_ms() });
                        None
                    }
                };
                state.native_lease = lease.clone();
                break (lease, ingress.capture_clock);
            }
            drop(mailbox);
            let _waiting = shared.read_ready.wait_timeout(state, EMPTY_RETRY).unwrap_or_else(|e| e.into_inner());
        };
        let Some(lease) = lease else { break; };
        let read = platform.with_env(|env| resources.microphone.read(env, &mut bytes[..lease.requested_bytes()]));
        let ended_ns = ns_now();
        let ended_ms = wall();
        let empty = matches!(&read, Ok(0));
        let kept = {
            let mut state = guard(&shared.state);
            let terminal = state.ring.status().terminal;
            let result = match read {
                Ok(count) if count <= lease.requested_bytes() => state.ring.complete(&lease, &bytes[..count], ended_ns, None, ended_ms).map_err(Error::from),
                Ok(_) => Err(invalid("AudioRecord returned beyond its PCM lease")),
                Err(error) => Err(error),
            };
            let kept = match result {
                Ok(kept) => {
                    if kept { state.metadata_pending = Some(lease.sequence()); }
                    kept
                }
                Err(error) => {
                    let _ = state.ring.abandon(&lease);
                    let dead_object = matches!(&error, Error::Unavailable(msg) if msg == "AudioRecord read failed (-6)");
                    if terminal.is_none() || dead_object && terminal == Some(Terminal::Teardown) {
                        // Preserving restart/destroy has not stopped/released the
                        // device yet. Its real disconnect still belongs to this
                        // input; forced/known Stop rejects only unreturned work.
                        if terminal.is_none() { state.ring.input_failed(); }
                        state.fault = Some(ReadFailure { error, dead_object, observed_at: ended_ms as i64 });
                    }
                    false
                }
            };
            state.native_lease = None;
            kept
        };
        // The returned PCM already owns its FIFO prefix, even if Stop races a
        // timestamp/policy query. Writer waits only for this packet's metadata.
        if kept {
            let capture_start = if timed {
                platform.with_env(|env| resources.microphone.capture_start_ns(env, ended_ns.min(i64::MAX as u64) as i64))
                    .ok().flatten().and_then(|at| u64::try_from(at).ok())
            } else { None };
            let after = if platform.sdk < 29 { Some(false) }
                else { platform.with_env(|env| resources.microphone.silenced(env)).ok().flatten() };
            let mut state = guard(&shared.state);
            state.metadata.insert(lease.sequence(), ReadMetadata { capture_start, unsilenced: before == Some(false) && after == Some(false) });
            state.metadata_pending = None;
        }
        kick(&shared.wake);
        if empty {
            let state = guard(&shared.state);
            if state.ring.status().terminal.is_none() {
                let _wait = shared.read_ready.wait_timeout(state, EMPTY_RETRY).unwrap_or_else(|e| e.into_inner());
            }
        }
    }
    let close = resources.close().err();
    let mut state = guard(&shared.state);
    state.close_error = close;
    state.done = true;
    drop(state);
    kick(&shared.wake);
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Drain { Known, Teardown, Timeout, Restart, NativeFailure, Failed }
struct RetirementOutcome { diagnostic: Option<Error> }

struct GateRun {
    analyzer: SilenceGateStream,
    slot: BufferSlot,
    generation: u64,
    began: u64,
}

struct ClearJob {
    id: u64,
    slot: BufferSlot,
    generation: u64,
    original: BufferSnapshot,
    reply: Reply,
}

struct Survey {
    id: u64,
    sample: SilenceCalibration,
    next_progress: Instant,
}

#[derive(Clone)]
struct ObservationOwner { id: u64, token: CaptureObservationToken }
struct ObservationWork { token: CaptureObservationToken, due: Instant }
#[derive(Default)]
struct EvidenceState {
    next: u64,
    observations: BTreeMap<u64, ObservationWork>,
    resume: Option<(u64, Instant, Duration)>,
    tile: Option<(u64, Instant)>,
}
struct EvidenceWorker { state: Mutex<EvidenceState>, wake: Condvar }
struct EvidenceBatch<'a> {
    owner: &'a EvidenceWorker,
    observation: Option<(u64, ObservationWork)>,
    tile: Option<(u64, Instant)>,
}
impl Drop for EvidenceBatch<'_> {
    fn drop(&mut self) {
        // Unwind/retry keeps the SAME admitted token. A newer end/update already
        // queued under this id wins; never re-admit or change its observation time.
        let mut state = guard(&self.owner.state);
        if let Some((id, mut job)) = self.observation.take() {
            if job.due <= Instant::now() { job.due = Instant::now() + Duration::from_millis(500); }
            state.observations.entry(id).or_insert(job);
        }
        if let Some((generation, _)) = self.tile.take() {
            state.tile.get_or_insert((generation, Instant::now() + Duration::from_millis(500)));
        }
        drop(state);
        self.owner.wake.notify_one();
    }
}
impl EvidenceWorker {
    fn process(prefs: Arc<Prefs>, incidents: Arc<Incidents>, emit: Emit) -> Result<Arc<Self>> {
        static WORKER: OnceLock<Mutex<Option<Arc<EvidenceWorker>>>> = OnceLock::new();
        let mut slot = guard(WORKER.get_or_init(|| Mutex::new(None)));
        if let Some(worker) = &*slot { return Ok(worker.clone()); }
        let worker = Arc::new(Self { state: Mutex::new(EvidenceState::default()), wake: Condvar::new() });
        let owner = worker.clone();
        thread::Builder::new().name("reverb-capture-evidence".into()).spawn(move || owner.run(prefs, incidents, emit))?;
        *slot = Some(worker.clone());
        Ok(worker)
    }
    fn observation(&self, token: CaptureObservationToken) -> Result<ObservationOwner> {
        let mut state = guard(&self.state);
        state.next = state.next.checked_add(1).ok_or_else(|| invalid("Observation work identity exhausted"))?;
        let owner = ObservationOwner { id: state.next, token };
        state.observations.insert(owner.id, ObservationWork { token: owner.token.clone(), due: Instant::now() });
        drop(state);
        self.wake.notify_one();
        Ok(owner)
    }
    fn end(&self, owner: &ObservationOwner) {
        guard(&self.state).observations.insert(owner.id, ObservationWork { token: owner.token.clone(), due: Instant::now() });
        self.wake.notify_one();
    }
    fn resume(&self) {
        let mut state = guard(&self.state);
        state.next = state.next.saturating_add(1);
        state.resume = Some((state.next, Instant::now(), Duration::from_millis(100)));
        drop(state);
        self.wake.notify_one();
    }
    fn tile(&self, generation: u64) {
        guard(&self.state).tile = Some((generation, Instant::now()));
        self.wake.notify_one();
    }
    fn run(&self, prefs: Arc<Prefs>, incidents: Arc<Incidents>, emit: Emit) {
        // Exact admitted tokens and their retry clocks outlive every Service and
        // capture actor. No durable observation/history IO on the PCM writer.
        loop {
            let now = Instant::now();
            let (observation, resume, tile) = {
                let mut state = guard(&self.state);
                let id = state.observations.iter().find(|(_, job)| job.due <= now).map(|(&id, _)| id);
                let observation = id.and_then(|id| state.observations.remove(&id).map(|job| (id, job)));
                let resume = state.resume.filter(|(_, due, _)| *due <= now);
                let tile = if state.tile.is_some_and(|(_, due)| due <= now) { state.tile.take() } else { None };
                if observation.is_none() && resume.is_none() && tile.is_none() {
                    let mut due = now + Duration::from_secs(3600);
                    for job in state.observations.values() { due = due.min(job.due); }
                    if let Some((_, time, _)) = state.resume { due = due.min(time); }
                    if let Some((_, time)) = state.tile { due = due.min(time); }
                    let _wait = self.wake.wait_timeout(state, due.saturating_duration_since(now)).unwrap_or_else(|e| e.into_inner());
                    continue;
                }
                (observation, resume, tile)
            };
            let mut batch = EvidenceBatch { owner: self, observation, tile };
            let completed = crate::process_errors::guard("Capture evidence worker", || {
            if let Some((_, job)) = &mut batch.observation {
                match incidents.persist_capture_observation(&job.token) {
                    Ok(CaptureObservationProgress::Finished | CaptureObservationProgress::AwaitingEnd) => batch.observation = None,
                    Err(error) => {
                        if let Some(delay) = error.retry_after_ms {
                            job.due = Instant::now() + Duration::from_millis(delay);
                        } else {
                            (emit)(CaptureEvent::Fault { operation: "Persist capture input observation", message: error.error.to_string() });
                            batch.observation = None;
                        }
                    }
                }
            }
            if let Some((id, _, delay)) = resume {
                let result = incidents.flush_capture_resume();
                let mut state = guard(&self.state);
                if state.resume.is_some_and(|(current, _, _)| current == id) {
                    state.resume = if result.is_ok() { None } else {
                        Some((id, Instant::now() + delay, delay.saturating_mul(2).min(Duration::from_secs(30))))
                    };
                }
                drop(state);
                if let Err(error) = result { (emit)(CaptureEvent::Fault { operation: "Persist capture recovery evidence", message: error.to_string() }); }
            }
            if let Some((generation, _)) = batch.tile {
                if let Err(error) = prefs.persist_tile_full_observation(generation) {
                    (emit)(CaptureEvent::Fault { operation: "Persist one-shot Full observation", message: error.to_string() });
                } else { batch.tile = None; }
            }
            (emit)(CaptureEvent::IncidentRevision(incidents.revision()));
            });
            if completed.is_none() {
                if let Some((id, _, delay)) = resume {
                    let mut state = guard(&self.state);
                    if state.resume.is_some_and(|(current, _, _)| current == id) {
                        state.resume = Some((id, Instant::now() + delay, delay.saturating_mul(2).min(Duration::from_secs(30))));
                    }
                }
            }
        }
    }
}

struct Actor {
    platform: Arc<Platform>,
    prefs: Arc<Prefs>,
    incidents: Arc<Incidents>,
    emit: Emit,
    owner: Arc<CommandOwner>,
    queue: Receiver<()>,
    service_instance: Option<u64>,
    command_prefix: Option<PrefixFence>,
    inflight_reply: Option<Reply>,
    inflight_terminal: bool,
    inflight_service: Option<u64>,
    panic_terminal_replies: Vec<(Option<u64>, Reply)>,
    owned_packet: Option<Packet>,
    pending_stop: Option<KnownCaptureStopToken>,
    stores: [PersistentAudioChunkStore; 2],
    config: RecorderConfiguration,
    configured_input: AudioInput,
    retention: RetentionConfiguration,
    gate_config: SilenceGateConfig,
    enabled: [bool; 2],
    ready: bool,
    active: Option<BufferSlot>,
    intent_revision: u64,
    intent: CaptureIntent,
    generation: u64,
    continuity: u64,
    input_epoch: u64,
    input: Option<Input>,
    drain: Option<Drain>,
    session: Option<CaptureSessionToken>,
    gate: Option<GateRun>,
    sink: Option<BufferSlot>,
    visualizer: AudioVisualizationAnalyzer,
    visualizer_owner: Option<u64>,
    visualization_epoch: u64,
    visualization_failed: bool,
    proof: Option<(u64, u64)>,
    proof_request: Option<(u64, u64)>,
    clear: Option<ClearJob>,
    survey: Option<Survey>,
    survey_terminal: Option<(u64, std::result::Result<CalibrationResult, CalibrationFailure>)>,
    automation: Option<(u64, u64)>,
    persistence_blocked: bool,
    writer_poisoned: bool,
    restart: Option<(u8, i64, Option<u64>, u64)>,
    policy_silenced: Option<bool>,
    policy_episode: bool,
    policy_observation: Option<ObservationOwner>,
    evidence: Arc<EvidenceWorker>,
    next_sync: Instant,
    next_maintenance: Instant,
    maintenance_turn: usize,
    maintenance: Option<(u64, Reply)>,
    maintenance_requested: Option<u64>,
    maintenance_declined: Option<u64>,
    maintenance_blocked: [bool; 2],
    tile_full_epoch: u64,
    tile_full_observed: Cell<Option<(u64, bool)>>,
    resume_failure: Option<(CaptureFailure, FailureStamp)>,
    proof_origin: Option<(u64, u64)>,
    stop_commit: Option<(u64, u64)>,
    deferred_failure: Option<Error>,
    last_incident_revision: u64,
}

impl Actor {
    fn open(
        platform: Arc<Platform>, prefs: Arc<Prefs>, incidents: Arc<Incidents>, emit: Emit,
        owner: Arc<CommandOwner>, queue: Receiver<()>,
    ) -> Result<Self> {
        let (one, looping) = PersistentAudioChunkStore::open_pair(&platform.no_backup)?;
        let config = prefs.configuration()?;
        let configured_input = config.input;
        let evidence = EvidenceWorker::process(prefs.clone(), incidents.clone(), emit.clone())?;
        let now = Instant::now();
        Ok(Self {
            platform, prefs, incidents, emit, owner, queue, stores: [one, looping],
            service_instance: None, command_prefix: None, inflight_reply: None, inflight_terminal: false, inflight_service: None,
            panic_terminal_replies: Vec::new(), owned_packet: None, pending_stop: None,
            config, configured_input, retention: RetentionConfiguration::default(),
            gate_config: SilenceGateConfig::default(), enabled: [false; 2], ready: false,
            active: None, intent_revision: 0, intent: CaptureIntent::default(), generation: 0,
            continuity: 0, input_epoch: 0, input: None, drain: None, session: None, gate: None,
            sink: None, visualizer: AudioVisualizationAnalyzer::new(), visualizer_owner: None,
            visualization_epoch: 0, visualization_failed: false, proof: None, proof_request: None,
            clear: None, survey: None, survey_terminal: None, automation: None,
            persistence_blocked: false, writer_poisoned: false, restart: None, policy_silenced: None, policy_episode: false, policy_observation: None,
            evidence,
            next_sync: now + DURABILITY_INTERVAL, next_maintenance: now, maintenance_turn: 0,
            maintenance: None, maintenance_requested: None, maintenance_declined: None, maintenance_blocked: [false; 2], tile_full_epoch: 0,
            tile_full_observed: Cell::new(None),
            resume_failure: None, proof_origin: None, stop_commit: None, deferred_failure: None,
            last_incident_revision: 0,
        })
    }

    fn run(&mut self) {
        for store in &mut self.stores {
            for message in store.take_recovery_incidents() {
                if let Err(error) = self.incidents.record_unexpected_error(&message) {
                    (self.emit)(CaptureEvent::Fault { operation: "Persist capture recovery incident", message: error.to_string() });
                }
            }
        }
        if let Err(error) = self.load_initial() { self.fault("Initialize capture configuration", &error); }
        self.publish();
        loop {
            self.sync_presence();
            self.apply_pending_survey_control();
            // A drained reader fault precedes ordinary queued settings/control.
            // A terminal lifetime boundary has already claimed its own drain.
            if !self.owner.closing.load(Ordering::Acquire) {
                if let Some(shared) = self.input.as_ref().map(|input| input.shared.clone()) {
                    let done = { guard(&shared.state).done };
                    if done { self.check_reader_terminal(&shared); }
                }
            }
            let (command, waiting_fault) = {
                let mut mailbox = guard(&self.owner.mailbox);
                // A preexisting native fault owns its completed prefix before
                // ordinary Settings can replace that recorder. Accepted terminal
                // commands still retain their original FIFO/lifetime boundary.
                let waiting = !mailbox.tearing_down
                    && mailbox.commands.front().is_some_and(|item| matches!(&item.command, CaptureCommand::SettingsApply))
                    && self.input.as_ref().is_some_and(|input| guard(&input.shared.state).fault.is_some());
                (if waiting { None } else { mailbox.commands.pop_front() }, waiting)
            };
            if let Some(item) = command {
                self.inflight_reply = Some(item.reply.clone());
                self.inflight_terminal = matches!(&item.command, CaptureCommand::Stop(StopReason::ServiceTeardown) | CaptureCommand::Timeout { .. });
                self.inflight_service = item.service;
                let terminal = self.command(item);
                self.inflight_reply = None;
                self.inflight_terminal = false;
                self.inflight_service = None;
                if terminal { break; }
            }
            let mut did_work = false;
            if let Some(input) = self.input.as_ref().map(|i| i.shared.clone()) {
                if let Err(error) = self.observe_policy(&input) { self.report("Observe microphone policy", &error); }
                // A queued prefix fence is a writer boundary, not merely a
                // pause on native reservations. Never consume past the head.
                let through = {
                    let mailbox = guard(&self.owner.mailbox);
                    mailbox.commands.front().and_then(|item| item.prefix.as_ref()).and_then(|(shared, fence)| {
                        Arc::ptr_eq(shared, &input).then(|| guard(&shared.state).ring.through_sequence(fence).ok()).flatten()
                    }).unwrap_or(u64::MAX)
                };
                match self.consume_one(&input, through) {
                    Ok(consumed) => did_work = consumed,
                    Err(error) => { self.interrupt("Write accepted capture PCM", error, true); did_work = true; }
                }
                if self.input.is_some() && self.drain.is_none() && !self.owner.closing.load(Ordering::Acquire)
                    && self.check_reader_terminal(&input) {
                    did_work = true;
                }
            }
            if !self.owner.closing.load(Ordering::Acquire) {
                if let Some((generation, revision)) = self.automation.take() {
                    if self.active.is_some() && self.generation == generation {
                        if let Err(error) = self.stop_exact(Some((generation, revision))) { self.fault("Stop a full capture buffer", &error); }
                    }
                }
            }
            if self.clear.is_some() { self.step_clear(); did_work = true; }
            did_work |= self.tick();
            if !did_work && (waiting_fault || guard(&self.owner.mailbox).commands.is_empty()) {
                let wait = if waiting_fault { self.next_wait().min(MAINTENANCE_RETRY) } else { self.next_wait() };
                let _ = self.queue.recv_timeout(wait);
            }
        }
        fail_remaining(&self.owner, "Recorder Service ended");
    }

    fn quarantine_pending(&mut self, message: &str) {
        {
            let mut mailbox = guard(&self.owner.mailbox);
            mailbox.closed = true;
            mailbox.tearing_down = true;
            mailbox.proof_suspended = true;
            mailbox.presence.clear();
            self.owner.closing.store(true, Ordering::Release);
        }
        // Ordinary failed work settles promptly. Lifetime terminal receipts must
        // still wait for actual native retirement; Err is not an early drain ACK.
        if let Some(reply) = self.inflight_reply.take() {
            if self.inflight_terminal { self.panic_terminal_replies.push((self.inflight_service, reply)); }
            else { let _ = reply.send(Err(unavailable(message))); }
        }
        let commands = { std::mem::take(&mut guard(&self.owner.mailbox).commands) };
        for item in commands {
            if let Some((shared, fence)) = item.prefix {
                let _ = guard(&shared.state).ring.complete_fence(fence);
                shared.read_ready.notify_one();
            }
            if matches!(&item.command, CaptureCommand::Stop(StopReason::ServiceTeardown) | CaptureCommand::Timeout { .. }) {
                self.panic_terminal_replies.push((item.service, item.reply));
            } else { let _ = item.reply.send(Err(unavailable(message))); }
        }
    }

    fn panic_retire(&mut self) {
        const MESSAGE: &str = "Capture writer panicked; accepted PCM durability is uncertain";
        self.quarantine_pending(MESSAGE);
        if let Some(job) = self.clear.take() {
            self.release_clear(job.id);
            let _ = job.reply.send(Err(unavailable(MESSAGE)));
        }
        if let Some((_, reply)) = self.maintenance.take() { let _ = reply.send(Err(unavailable(MESSAGE))); }
        self.poison_writer();
        if let (Some(input), Some(packet)) = (&self.input, self.owned_packet.take()) {
            let _ = guard(&input.shared.state).ring.complete_packet(packet);
        }
        let mut failure = Some(unavailable(MESSAGE));
        let prefix = self.command_prefix.take();
        retain_error(&mut failure, self.release_prefix_fence(prefix));
        retain_error(&mut failure, self.retire_input(Drain::Failed).map(|_| ()));
        retain_error(&mut failure, self.seal_stores());
        retain_error(&mut failure, self.checkpoint_stores());
        let message = failure.unwrap().to_string();
        if let Some(token) = self.pending_stop.take() {
            self.record_stop_failure(&token, &unavailable(&message));
            self.session = None;
        } else if let Some(token) = self.session.take() {
            if let Err(error) = self.incidents.record_automatic_stop_failure(&token, &message) {
                self.fault("Persist failed capture worker", &error.into());
            }
        }
        self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
        self.publish_survey_terminal();
        self.active = None;
        self.service_instance = None;
        // This actor is permanently closed, not a reusable detached Service.
        // Panic replies remain unproven; exact Terminated after Actor drop is
        // the application's retirement authority for all their stored instances.
        for (_, reply) in self.panic_terminal_replies.drain(..) { let _ = reply.send(Err(unavailable(&message))); }
        fail_remaining(&self.owner, &message);
    }

    fn load_initial(&mut self) -> Result<()> {
        // Retained duration hydration must not require starting a microphone or
        // a valid listening command. Explicit Start/Stop can repair authority.
        match self.refresh_intent() {
            Ok(()) => (self.emit)(CaptureEvent::IntentHydrated { enabled: self.intent.enabled }),
            Err(error) => { self.persistence_blocked = true; self.fault("Read capture authority", &error); }
        }
        let prepared = self.prefs.prepare_capture_preferences(self.history_exists()).map_err(pref)?;
        if let Some(error) = prepared.warning { self.fault("Restore retention preferences", &pref(error)); }
        if let Some(error) = prepared.silence_warning { self.fault("Invalid silence gate; retaining unfiltered audio", &error.into()); }
        self.configure_stores(prepared.configuration.input, prepared.retention.configuration)?;
        self.config = prepared.configuration;
        self.gate_config = prepared.silence;
        self.tile_full_epoch = prepared.tile_full_configuration_epoch;
        Ok(())
    }

    fn next_wait(&self) -> Duration {
        let now = Instant::now();
        let mut next = now + Duration::from_secs(2);
        if self.survey.is_some() { next = next.min(now + Duration::from_millis(40)); }
        if self.ready && !self.persistence_blocked && self.maintenance_admitted()
            && self.stores.iter().enumerate().any(|(i, store)| !self.maintenance_blocked[i] && store.maintenance_needed()) {
            next = next.min(self.next_maintenance);
        }
        next.saturating_duration_since(now)
    }

    fn fault(&self, operation: &'static str, error: &Error) {
        (self.emit)(CaptureEvent::Fault { operation, message: error.to_string() });
    }

    fn report(&self, operation: &'static str, error: &Error) {
        let _ = self.report_once(operation, error);
    }

    fn report_once(&self, operation: &'static str, error: &Error) -> bool {
        let recorded = match unreported_diagnostic(error) {
            None => true,
            Some(detail) => match self.incidents.record_unexpected_error(&format!("{operation}: {detail}")) {
                Ok(_) => true,
                Err(report) => { self.fault("Persist recorder incident", &report.into()); false }
            },
        };
        self.fault(operation, error);
        recorded
    }

    fn publish_revision(&mut self) {
        let next = self.incidents.revision();
        if next != self.last_incident_revision {
            self.last_incident_revision = next;
            (self.emit)(CaptureEvent::IncidentRevision(next));
        }
    }

    fn history_exists(&self) -> bool { self.stores.iter().any(|store| store.snapshot().chunk_count != 0) }
    fn snapshot(&self) -> CaptureSnapshot {
        CaptureSnapshot {
            service_instance: if self.owner.closing.load(Ordering::Acquire) { None } else { self.service_instance },
            generation: self.generation, continuity: self.continuity,
            intent_revision: self.intent_revision,
            input_epoch: self.input_epoch, microphone_owned: self.input.is_some(), applied: self.applied(),
            ready: self.ready && !self.persistence_blocked, active: self.active,
            intent: self.intent, format: pcm_format(self.configured_input),
            retention: self.retention.mode, enabled: self.enabled,
            one_shot: self.stores[0].snapshot(), looping: self.stores[1].snapshot(),
            policy_silenced: self.policy_silenced,
        }
    }
    fn applied(&self) -> AppliedCaptureConfiguration {
        AppliedCaptureConfiguration { input: self.configured_input, output_format: self.config.output_format,
            output_codec: self.config.output_codec, flac_compression: self.config.flac_compression,
            quick_save_enabled: self.config.quick_save_enabled, quick_save_seconds: self.config.quick_save_seconds }
    }
    fn publish(&self) {
        if self.ready {
            let observation = (self.tile_full_epoch, self.stores[0].snapshot().full);
            if self.tile_full_observed.get() != Some(observation) {
                if let Some(generation) = self.prefs.tile_full.observe(observation.0, observation.1) {
                    self.tile_full_observed.set(Some(observation));
                    self.evidence.tile(generation);
                }
            }
        }
        (self.emit)(CaptureEvent::State(self.snapshot()));
    }
    fn fetch_slot(&self, slot: BufferSlot) -> &PersistentAudioChunkStore { &self.stores[index(slot)] }
    fn fetch_slot_mut(&mut self, slot: BufferSlot) -> &mut PersistentAudioChunkStore { &mut self.stores[index(slot)] }
    fn usable(&self, slot: BufferSlot) -> bool { self.enabled[index(slot)] && !self.fetch_slot(slot).snapshot().full }
    fn bump_generation(&mut self) -> Result<()> {
        self.generation = self.generation.checked_add(1).ok_or_else(|| invalid("Capture generation exhausted"))?;
        Ok(())
    }
    fn bump_continuity(&mut self) -> Result<()> {
        self.continuity = self.continuity.checked_add(1).ok_or_else(|| invalid("Capture continuity exhausted"))?;
        self.visualizer.reset();
        Ok(())
    }

    fn refresh_intent(&mut self) -> Result<()> {
        let (revision, value) = self.prefs.capture_intent()?;
        if self.intent_revision != revision || self.intent != value {
            self.bump_generation()?;
            self.intent_revision = revision;
            self.intent = value;
        }
        Ok(())
    }

    fn commit_intent(&mut self, cmd: CaptureIntentChange, explicit: bool) -> Result<()> {
        let expected = self.intent_revision;
        let Some((revision, value)) = self.prefs.change_capture_intent(Some(expected), cmd).map_err(pref)? else {
            return Err(unavailable("Capture intent changed before commitment"));
        };
        let changed = revision != expected || self.intent != value;
        self.intent_revision = revision;
        self.intent = value;
        if explicit { self.emit_intent_accepted(value.enabled); }
        if changed { self.bump_generation()?; }
        Ok(())
    }

    fn emit_intent_accepted(&self, enabled: bool) {
        if let Some(service_instance) = self.service_instance {
            (self.emit)(CaptureEvent::IntentAccepted { service_instance, enabled });
        }
    }

    fn configure_stores(&mut self, input: AudioInput, retention: RetentionConfiguration) -> Result<()> {
        let mode = match retention.mode { RetentionMode::Size => StoreRetentionMode::Size, RetentionMode::Time => StoreRetentionMode::Time };
        let format = pcm_format(input);
        let mut enabled = [false; 2];
        self.ready = false;
        for slot in SLOTS {
            let value = retention.normalized(slot, input) as u64;
            self.fetch_slot_mut(slot).configure(RetentionLimit { mode, value }, format, true)?;
            enabled[index(slot)] = value != 0;
        }
        self.enabled = enabled;
        self.configured_input = input;
        self.retention = retention;
        self.ready = true;
        self.maintenance_blocked = [false; 2];
        self.next_maintenance = Instant::now();
        Ok(())
    }

    fn command(&mut self, item: Envelope) -> bool {
        let Envelope { command, reply, service, prefix } = item;
        self.command_prefix = prefix;
        let terminal = matches!(command, CaptureCommand::Stop(StopReason::ServiceTeardown) | CaptureCommand::Timeout { .. });
        let attaching = matches!(command, CaptureCommand::AttachService(_));
        if !attaching && !terminal && service != self.service_instance {
            let mut error = Some(unavailable("Recorder command belongs to a retired Service"));
            let prefix = self.command_prefix.take();
            retain_error(&mut error, self.release_prefix_fence(prefix));
            let _ = reply.send(Err(error.unwrap()));
            return false;
        }
        let result = match command {
            CaptureCommand::AttachService(instance) => {
                let mut mailbox = guard(&self.owner.mailbox);
                if mailbox.tearing_down || mailbox.service != Some(instance) {
                    Err(unavailable("Recorder attachment retired before activation"))
                } else {
                    self.service_instance = Some(instance);
                    self.tile_full_observed.set(None);
                    self.owner.closing.store(false, Ordering::Release);
                    mailbox.proof_suspended = false;
                    drop(mailbox);
                    self.publish();
                    Ok(CaptureReply::Snapshot(self.snapshot()))
                }
            }
            CaptureCommand::Stop(StopReason::ServiceTeardown) | CaptureCommand::Timeout { .. } => {
                self.service_instance = None;
                let outcome = match command {
                    CaptureCommand::Timeout { message } => self.timeout(message),
                    _ => self.teardown(),
                }.map(|()| self.snapshot());
                let mut mailbox = guard(&self.owner.mailbox);
                mailbox.retired_service = service;
                mailbox.service = None;
                mailbox.input = None;
                mailbox.tearing_down = false;
                let closed = mailbox.closed;
                // Detached actor keeps exclusive stores, but never automatically
                // reopens the old Service's admission or UI registrations.
                drop(mailbox);
                let _ = reply.send(Ok(CaptureReply::Retired { service_instance: service, outcome }));
                return closed;
            }
            CaptureCommand::ReadSnapshot => {
                if guard(&self.owner.mailbox).tearing_down { Err(unavailable("Recorder snapshot retired")) }
                else { Ok(CaptureReply::Snapshot(self.snapshot())) }
            }
            CaptureCommand::Checkpoint => {
                if self.owner.closing.load(Ordering::Acquire) { Err(unavailable("Recorder checkpoint retired")) }
                else { self.checkpoint_stores().map(|()| CaptureReply::Accepted) }
            }
            CaptureCommand::RequestPcmProof { request, after_nanos } => {
                if self.proof_origin.is_some_and(|(owner, _)| owner != request) { self.proof_origin = None; }
                self.proof_request = Some((request, after_nanos));
                self.proof = None;
                Ok(CaptureReply::Accepted)
            }
            CaptureCommand::Toggle(slot) => self.toggle(slot, None).map(|()| CaptureReply::Snapshot(self.snapshot())),
            CaptureCommand::ToggleIf { slot, expected_generation } => self.toggle(slot, Some(expected_generation)).map(|()| CaptureReply::Snapshot(self.snapshot())),
            CaptureCommand::Stop(StopReason::Known) => self.known_stop(false).map(|()| CaptureReply::Snapshot(self.snapshot())),
            CaptureCommand::Reconcile => self.reconcile(None).map(|()| CaptureReply::Snapshot(self.snapshot())),
            CaptureCommand::ResumeIfIntent { expected_revision } => {
                Ok(CaptureReply::Resume(self.resume_if_intent(expected_revision)))
            }
            CaptureCommand::SettingsApply => self.apply_settings().map(|()| CaptureReply::Snapshot(self.snapshot())),
            CaptureCommand::PinRange { slot, start_seconds, end_seconds } => self.pin_range(slot, start_seconds, end_seconds, None).map(CaptureReply::Range),
            CaptureCommand::PinRecent { slot, seconds } => {
                let slot = slot.or(self.intent.slot).or(self.active).unwrap_or(BufferSlot::Looping);
                self.pin_range(slot, 0., f64::MAX, Some(seconds)).map(CaptureReply::Range)
            }
            CaptureCommand::Clear { id, slot, expected_generation } => {
                self.admit_clear(id, slot, expected_generation, reply);
                let prefix = self.command_prefix.take();
                if let Err(error) = self.release_prefix_fence(prefix) { self.report("Release Clear fence", &error); }
                return false;
            }
            CaptureCommand::MaintainRetention { expected_generation } => {
                if !self.ready || self.persistence_blocked || self.owner.closing.load(Ordering::Acquire)
                    || self.generation != expected_generation || self.maintenance.is_some() {
                    Err(unavailable("Retention maintenance admission was superseded"))
                } else {
                    self.maintenance = Some((expected_generation, reply));
                    self.next_maintenance = Instant::now();
                    return false;
                }
            }
            CaptureCommand::RetentionDeclined { expected_generation } => {
                if self.generation == expected_generation { self.maintenance_declined = Some(expected_generation); self.maintenance_requested = None; }
                Ok(CaptureReply::Accepted)
            }
            CaptureCommand::CancelClear { .. } | CaptureCommand::UiPresence { .. } => Ok(CaptureReply::Accepted), // coalesced at offer
            CaptureCommand::StartCalibration { id, pressed_at_nanos, held, expected, .. } => {
                let result = self.start_survey(id, pressed_at_nanos, held, expected).map(|()| CaptureReply::Accepted);
                if result.is_err() { self.release_calibration(id); }
                result
            }
            CaptureCommand::CalibrationControl { id, action } =>
                self.control_survey(id, action).map(|()| CaptureReply::Accepted),
        };
        let prefix = self.command_prefix.take();
        let (value, mut failure) = match result { Ok(value) => (Some(value), None), Err(error) => (None, Some(error)) };
        retain_error(&mut failure, self.release_prefix_fence(prefix));
        let result = match failure { Some(error) => Err(error), None => Ok(value.unwrap()) };
        // Synchronous delivery admission. App must additionally check the actor
        // stamp on its main-thread delivery, not stamp with a successor instance.
        let mailbox = guard(&self.owner.mailbox);
        let result = if matches!(&result, Ok(CaptureReply::Range(_) | CaptureReply::Snapshot(_))) && mailbox.tearing_down {
            Err(unavailable("Recorder range retired before delivery"))
        } else if matches!(&result, Ok(CaptureReply::Resume(ResumeOutcome::AwaitingPcm(_)))) && mailbox.tearing_down {
            Ok(CaptureReply::Resume(ResumeOutcome::Superseded))
        } else { result };
        let _ = reply.send(result);
        false
    }

    fn sync_presence(&mut self) {
        let (owner, epoch) = {
            let mailbox = guard(&self.owner.mailbox);
            (mailbox.presence.selected, mailbox.presence.epoch)
        };
        if self.visualizer_owner != owner || self.visualization_epoch != epoch {
            self.visualizer_owner = owner;
            self.visualization_epoch = epoch;
            self.visualization_failed = false;
            self.visualizer.reset();
        }
    }

    fn ingress(&self, slot: BufferSlot) -> Ingress {
        Ingress { slot, generation: self.generation, intent_revision: self.intent_revision, interactive: false,
            visualizer: self.active.and(self.visualizer_owner).map(|_| self.visualization_epoch),
            capture_clock: self.survey.as_ref().is_some_and(|survey| survey.sample.running()) }
    }
    fn update_input_ingress(&self) {
        if let Some(input) = &self.input {
            let mut state = guard(&input.shared.state);
            state.ingress = self.ingress(self.active.unwrap_or(state.ingress.slot));
            drop(state);
            input.shared.read_ready.notify_one();
        }
    }

    fn selected_or_fallback(&self) -> Option<BufferSlot> {
        self.intent.slot.filter(|&slot| self.usable(slot)).or_else(|| {
            [BufferSlot::Looping, BufferSlot::OneShot].into_iter().find(|&slot| self.usable(slot))
        })
    }

    fn switch(&mut self, slot: BufferSlot, explicit: bool) -> Result<()> {
        if !self.usable(slot) { return Err(unavailable("Selected capture buffer is disabled or full")); }
        if self.intent.slot != Some(slot) { self.commit_intent(CaptureIntentChange::Select(slot), explicit)?; }
        if self.active.is_some() { self.active = Some(slot); }
        self.update_input_ingress();
        self.publish();
        Ok(())
    }

    fn toggle(&mut self, slot: BufferSlot, expected_generation: Option<u64>) -> Result<()> {
        let (revision, authority) = self.prefs.capture_fence()?;
        if authority.is_some() { self.refresh_intent()?; }
        else if expected_generation.is_none() || self.input.is_some() && self.active != Some(slot) {
            return Err(unavailable("Invalid capture authority requires an explicit Start or Stop"));
        } else { self.intent_revision = revision; }
        if expected_generation.is_some_and(|expected| expected != self.generation) {
            return Err(unavailable("Capture tap was superseded"));
        }
        if self.active == Some(slot) { return self.known_stop(false); }
        if self.owner.closing.load(Ordering::Acquire) { return Err(unavailable("Recorder Service is shutting down")); }
        if !self.ready || self.persistence_blocked { self.apply_preferences(false)?; }
        if !self.usable(slot) { return Err(unavailable("Selected capture buffer is disabled or full")); }
        if self.active.is_some() {
            if let Err(error) = self.switch(slot, true) {
                if self.prefs.cached_capture_intent().ok().flatten().is_none() {
                    self.interrupt("Resolve failed capture destination transaction", unavailable(error.to_string()), true);
                }
                return Err(error);
            }
            return Ok(());
        }
        self.stop_idle_survey()?;
        self.checkpoint_stores()?;
        self.commit_intent(CaptureIntentChange::Start(slot), true)?;
        self.writer_poisoned = false;
        self.persistence_blocked = false;
        self.start_or_interrupt(slot, false)
    }

    fn reconcile(&mut self, expected_revision: Option<u64>) -> Result<()> {
        self.refresh_intent()?;
        if expected_revision.is_some_and(|expected| expected != self.intent_revision || !self.intent.enabled) {
            return Err(unavailable("Capture resume was superseded"));
        }
        if !self.intent.enabled {
            // A preference value alone is never proof of a known-stop boundary.
            if self.active.is_some() {
                self.interrupt("Reconcile revoked capture authority", unavailable("Capture intent no longer admits this running session"), false);
            }
            return Ok(());
        }
        if self.owner.closing.load(Ordering::Acquire) { return Err(unavailable("Recorder Service is shutting down")); }
        if self.persistence_blocked { return Err(unavailable("Capture is blocked after a persistence failure; retry explicitly")); }
        if !self.ready { self.apply_preferences(false)?; }
        let Some(slot) = self.selected_or_fallback() else { return self.known_stop(true); };
        if self.active.is_some() { return self.switch(slot, false); }
        self.stop_idle_survey()?;
        if self.intent.slot != Some(slot) { self.commit_intent(CaptureIntentChange::Select(slot), false)?; }
        self.start_or_interrupt(slot, false)
    }

    fn failure_stamp(&self) -> Option<FailureStamp> {
        let mailbox = guard(&self.owner.mailbox);
        let service = self.service_instance?;
        if mailbox.service != Some(service) || mailbox.tearing_down { return None; }
        let request = mailbox.proof_request.map_or(0, |request| request.0);
        let requested_revision = if request == 0 { self.intent_revision }
            else { self.proof_origin.filter(|(owner, _)| *owner == request)?.1 };
        Some(FailureStamp { service, generation: self.generation, continuity: self.continuity,
            input_epoch: self.input_epoch, revision: self.intent_revision,
            request, requested_revision })
    }

    fn emit_capture_failed(&self, stamp: FailureStamp, reason: CaptureFailure, intent_cleared: bool) {
        (self.emit)(CaptureEvent::CaptureFailed { service_instance: stamp.service,
            generation: stamp.generation, continuity: stamp.continuity, input_epoch: stamp.input_epoch,
            intent_revision: stamp.revision, request: stamp.request, requested_revision: stamp.requested_revision, reason, intent_cleared });
    }

    fn resume_failed(&self, stamp: Option<FailureStamp>, reason: CaptureFailure, error: Error) -> ResumeOutcome {
        if let Some(stamp) = stamp { self.emit_capture_failed(stamp, reason, false); }
        if unexpected_capture_error(&error) { self.report("Prepare capture resume", &error); }
        else { self.fault("Prepare capture resume", &error); }
        ResumeOutcome::Failed { reason, intent_cleared: false, error: Some(error) }
    }

    fn resume_no_buffer(&mut self, stamp: Option<FailureStamp>) -> ResumeOutcome {
        let revision = self.intent_revision;
        self.stop_commit = None;
        self.resume_failure = stamp.map(|mut stamp| {
            stamp.generation = self.generation; stamp.continuity = self.continuity;
            stamp.input_epoch = self.input_epoch; stamp.revision = revision;
            (CaptureFailure::NoWritableBuffer, stamp)
        });
        let result = self.stop_exact(Some((self.generation, revision)));
        let cleared = self.stop_commit.is_some_and(|(expected, _)| expected == revision);
        match result {
            Ok(StopOutcome::Superseded) => { self.resume_failure = None; ResumeOutcome::Superseded }
            result => {
                if let Some((reason, stamp)) = self.resume_failure.take() { self.emit_capture_failed(stamp, reason, cleared); }
                ResumeOutcome::Failed { reason: CaptureFailure::NoWritableBuffer, intent_cleared: cleared, error: result.err() }
            }
        }
    }

    fn resume_if_intent(&mut self, expected_revision: u64) -> ResumeOutcome {
        let request = guard(&self.owner.mailbox).proof_request.map(|request| request.0);
        if let Some(request) = request { self.proof_origin = Some((request, expected_revision)); }
        let mut stamp = self.failure_stamp().map(|mut stamp| { stamp.revision = expected_revision; stamp });
        if stamp.is_none() || self.owner.closing.load(Ordering::Acquire) { return ResumeOutcome::Superseded; }
        let (revision, authority) = match self.prefs.capture_fence() {
            Ok(value) => value,
            Err(error) => return self.resume_failed(stamp, CaptureFailure::Persistence, error.into()),
        };
        if revision != expected_revision || authority.is_some_and(|intent| !intent.enabled) { return ResumeOutcome::Superseded; }
        let Some(intent) = authority else {
            return self.resume_failed(stamp, CaptureFailure::Persistence, unavailable("Capture authority is unavailable"));
        };
        if self.intent_revision != revision || self.intent != intent {
            if let Err(error) = self.bump_generation() { return self.resume_failed(stamp, CaptureFailure::Persistence, error); }
        }
        self.intent_revision = revision;
        self.intent = intent;
        if self.persistence_blocked { return self.resume_failed(stamp, CaptureFailure::Persistence, unavailable("Capture requires explicit persistence recovery")); }
        if !self.ready {
            if let Err(error) = self.apply_preferences(false) { return self.resume_failed(stamp, CaptureFailure::Persistence, error); }
        }
        let Some(slot) = self.selected_or_fallback() else { return self.resume_no_buffer(stamp); };
        if self.intent.slot != Some(slot) {
            match self.prefs.change_capture_intent(Some(revision), CaptureIntentChange::Select(slot)) {
                Ok(None) => return ResumeOutcome::Superseded,
                Err(error) => return self.resume_failed(stamp, CaptureFailure::Persistence, pref(error)),
                Ok(Some((revision, intent))) => {
                    self.intent_revision = revision;
                    self.intent = intent;
                    if let Err(error) = self.bump_generation() { return self.resume_failed(stamp, CaptureFailure::Persistence, error); }
                }
            }
        }
        // Do not refresh/rebind this accepted resume to a newer command.
        match self.prefs.capture_fence() {
            Ok((revision, Some(intent))) if revision == self.intent_revision && intent == self.intent => {}
            Ok(_) => return ResumeOutcome::Superseded,
            Err(error) => return self.resume_failed(stamp, CaptureFailure::Persistence, error.into()),
        }
        if self.owner.closing.load(Ordering::Acquire) { return ResumeOutcome::Superseded; }
        if self.active.is_some() {
            self.active = Some(slot);
            self.update_input_ingress();
            self.publish();
            return ResumeOutcome::AwaitingPcm(self.snapshot());
        }
        if let Err(error) = self.stop_idle_survey() { return self.resume_failed(stamp, CaptureFailure::AudioInput, error); }
        match self.admit_input(slot, false, false) {
            Ok(StartOutcome::Admitted) => ResumeOutcome::AwaitingPcm(self.snapshot()),
            Ok(StartOutcome::Superseded) => ResumeOutcome::Superseded,
            Ok(StartOutcome::NoWritableBuffer) => self.resume_no_buffer(stamp),
            Err(failure) => {
                if self.owner.closing.load(Ordering::Acquire) {
                    retain_error(&mut self.deferred_failure, Err(failure.error));
                    return ResumeOutcome::Superseded;
                }
                // Keep this request's original admission revision in the failed
                // event, even when its own legitimate fallback selected a slot.
                if let Some(value) = &mut stamp {
                    value.generation = self.generation; value.continuity = self.continuity; value.input_epoch = self.input_epoch;
                    value.revision = self.intent_revision;
                }
                self.resume_failure = stamp.map(|stamp| (failure.reason, stamp));
                let (intent_cleared, error) = self.interrupt_cause("Resume microphone capture", failure.error, false, failure.reason);
                ResumeOutcome::Failed { reason: failure.reason, intent_cleared, error: Some(error) }
            }
        }
    }

    fn apply_settings(&mut self) -> Result<()> {
        let was_recording = self.active.is_some();
        let diagnostic = match self.apply_preferences(was_recording) {
            Ok(diagnostic) => diagnostic,
            Err(error) => {
            let error = if was_recording {
                let reason = if matches!(unwrap_reported(&error), Error::Io(_)) { CaptureFailure::Persistence } else { CaptureFailure::AudioInput };
                self.interrupt_cause("Apply committed capture settings", error, true, reason).1
            } else {
                self.fault("Apply committed capture settings", &error);
                error
            };
            self.publish();
            return Err(error);
            }
        };
        self.publish();
        // A completed-release diagnostic is not a replacement veto. Report the
        // exact Settings result only after the requested configuration is live.
        diagnostic.map_or(Ok(()), Err)
    }

    fn apply_preferences(&mut self, restart_if_was_live: bool) -> Result<Option<Error>> {
        let mut diagnostic = None;
        let result = (|| -> Result<()> {
        let prepared = self.prefs.prepare_capture_preferences(self.history_exists()).map_err(pref)?;
        let next = prepared.configuration;
        let gate = prepared.silence;
        if let Some(warning) = prepared.warning { self.fault("Restore retention preferences", &pref(warning)); }
        if let Some(warning) = prepared.silence_warning { self.fault("Invalid silence gate; retaining unfiltered audio", &warning.into()); }
        let retention = prepared.retention.configuration;
        let input_changed = next.input != self.config.input;
        let retention_changed = !self.ready || retention != self.retention;
        let gate_changed = gate != self.gate_config;
        let live = self.active.is_some();
        if input_changed || gate_changed { self.stop_idle_survey()?; }
        if input_changed && self.input.is_some() {
            self.finish_survey_for(Err(CalibrationFailure::FormatChanged));
            diagnostic = self.retire_input(Drain::Restart)?.diagnostic;
            self.seal_stores()?;
            self.active = None;
        }
        if retention_changed || gate_changed {
            let fence = self.take_prefix_fence(true)?;
            let apply = (|| {
                if gate_changed || retention_changed { self.finish_gate()?; }
                if retention_changed {
                    self.seal_stores()?;
                    let input = if input_changed { next.input } else { self.configured_input };
                    self.configure_stores(input, retention)?;
                    self.bump_generation()?;
                }
                if gate_changed { self.gate_config = gate; }
                Ok(())
            })();
            let mut failure = apply.err();
            retain_error(&mut failure, self.release_prefix_fence(fence));
            if let Some(error) = failure { return Err(error); }
        }
        if input_changed && !retention_changed { self.configure_stores(next.input, retention)?; }
        self.config = next;
        self.tile_full_epoch = prepared.tile_full_configuration_epoch;
        if restart_if_was_live && live {
            self.refresh_intent()?;
            if !self.intent.enabled {
                self.interrupt("Capture intent revoked during settings", unavailable("Capture no longer has durable authority"), false);
            } else if self.owner.closing.load(Ordering::Acquire) {
                // Generic Service teardown owns this exact arm, even if an
                // earlier Settings operation already closed its native input.
            } else if let Some(slot) = self.selected_or_fallback() {
                if self.intent.slot != Some(slot) { self.switch(slot, false)?; }
                if self.input.is_none() { self.start_input(slot, true, false)?; }
            } else {
                self.known_stop(true)?;
            }
        }
        self.update_input_ingress();
        Ok(())
        })();
        match result {
            Ok(()) => Ok(diagnostic),
            Err(error) => {
                let mut failure = Some(error);
                if let Some(diagnostic) = diagnostic { retain_error(&mut failure, Err(diagnostic)); }
                Err(failure.unwrap())
            }
        }
    }

    fn start_or_interrupt(&mut self, slot: BufferSlot, continuous: bool) -> Result<()> {
        match self.admit_input(slot, continuous, false) {
            Ok(StartOutcome::Admitted | StartOutcome::Superseded) => Ok(()),
            Ok(StartOutcome::NoWritableBuffer) => self.known_stop(true),
            Err(failure) if self.owner.closing.load(Ordering::Acquire) => {
                retain_error(&mut self.deferred_failure, Err(failure.error));
                Ok(()) // the accepted terminal owner settles this exact arm
            }
            Err(failure) => {
                let (_, error) = self.interrupt_cause("Start microphone capture", failure.error, false, failure.reason);
                Err(error)
            }
        }
    }

    fn preferred_mic(&self, input: AudioInput) -> Result<Option<i32>> {
        if input.route != InputRouteMode::BuiltinMic { return Ok(None); }
        self.platform.with_env(|env| {
            let manager = self.platform.service(env, "audio")?;
            let devices = env.call_method(manager, "getDevices", "(I)[Landroid/media/AudioDeviceInfo;", &[1i32.into()])?.l()?;
            if devices.is_null() { return Err(unavailable("Built-in microphone unavailable")); }
            let devices = JObjectArray::from(devices);
            for index in 0..env.get_array_length(&devices)? {
                let device = env.get_object_array_element(&devices, index)?;
                let device = env.auto_local(device);
                if env.call_method(&*device, "getType", "()I", &[])?.i()? == 15 {
                    return Ok(Some(env.call_method(&*device, "getId", "()I", &[])?.i()?));
                }
            }
            Err(unavailable("Built-in microphone unavailable"))
        })
    }

    fn open_microphone(&self) -> std::result::Result<(AudioInput, Microphone), StartFailure> {
        if !self.platform.with_env(|env| self.platform.permission(env, "android.permission.RECORD_AUDIO"))? {
            return Err(StartFailure { reason: CaptureFailure::MicrophonePermission, error: unavailable("Microphone permission denied") });
        }
        let wanted = self.config.input;
        let route = self.preferred_mic(wanted).map_err(StartFailure::audio)?;
        let mut selected = None;
        let mut primary = None;
        wanted.resolve_rate(self.config.output_format, |candidate| {
            if self.owner.closing.load(Ordering::Acquire) { return false; }
            let opened = self.platform.with_env(|env| {
                Microphone::open(self.platform.clone(), env, device_format(candidate), candidate.source.code(), route)
            });
            match opened {
                Ok(mic) => { selected = Some((candidate, mic)); true }
                Err(error) => { if primary.is_none() { primary = Some(error); } false }
            }
        });
        selected.ok_or_else(|| StartFailure::audio(primary.unwrap_or_else(|| unavailable("Microphone input is not available"))))
    }

    fn start_input(&mut self, slot: BufferSlot, continuous: bool, survey: bool) -> Result<()> {
        match self.admit_input(slot, continuous, survey) {
            Ok(StartOutcome::Admitted | StartOutcome::Superseded) => Ok(()),
            Ok(StartOutcome::NoWritableBuffer) => self.known_stop(true),
            Err(failure) if self.owner.closing.load(Ordering::Acquire) => {
                retain_error(&mut self.deferred_failure, Err(failure.error));
                Ok(())
            }
            Err(failure) => Err(failure.error),
        }
    }

    fn admit_input(&mut self, slot: BufferSlot, continuous: bool, survey: bool) -> std::result::Result<StartOutcome, StartFailure> {
        if self.owner.closing.load(Ordering::Acquire) { return Ok(StartOutcome::Superseded); }
        if self.input.is_some() {
            return Err(unavailable("Microphone owner is not available").into());
        }
        let continuing = if continuous {
            Some(self.session.as_ref().ok_or_else(|| unavailable("Microphone replacement lost its exact capture arm"))?)
        } else { None };
        if !survey {
            if !self.ready { return Err(unavailable("Capture stores are not configured").into()); }
            if !self.intent.enabled { return Ok(StartOutcome::Superseded); }
            if !self.usable(slot) { return Ok(StartOutcome::NoWritableBuffer); }
            self.incidents.preflight_capture_start(continuing)?;
        }
        let (actual, mut microphone) = self.open_microphone()?;
        if !survey && self.configured_input != actual {
            self.configure_stores(actual, self.retention)?;
            if !self.usable(slot) {
                let Some(fallback) = self.selected_or_fallback() else {
                    drop(microphone);
                    return Ok(StartOutcome::NoWritableBuffer);
                };
                if fallback != slot {
                    let expected = self.intent_revision;
                    let Some((revision, intent)) = self.prefs.change_capture_intent(Some(expected), CaptureIntentChange::Select(fallback)).map_err(pref)? else {
                        return Ok(StartOutcome::Superseded);
                    };
                    self.intent_revision = revision;
                    self.intent = intent;
                    self.bump_generation()?;
                }
            }
        }
        let slot = if survey { slot } else { self.intent.slot.unwrap_or(slot) };
        if !survey && !self.prefs.capture_intent_is_current(self.intent_revision)? {
            return Ok(StartOutcome::Superseded);
        }
        self.input_epoch = self.input_epoch.checked_add(1).ok_or_else(|| invalid("Microphone epoch exhausted"))?;
        if !survey && !continuous { self.bump_continuity()?; }
        let budget = CapturePcmBudget::for_format(pcm_format(actual))?;
        let mut ingress = self.ingress(slot);
        if survey { ingress.capture_clock = true; ingress.visualizer = None; }
        else { ingress.visualizer = self.visualizer_owner.map(|_| self.visualization_epoch); }
        let shared = Input::shared(budget, ingress, &self.owner, self.input_epoch, self.continuity);
        let mut policy = if self.platform.sdk >= 29 {
            match PolicyBinding::register(self.platform.clone(), &microphone, &shared) {
                Ok(binding) => Some(binding),
                Err(error) => {
                    self.fault("Register microphone policy callback", &error);
                    let mut state = guard(&shared.state);
                    state.policy_sealed = true;
                    state.policy = None;
                    state.changes.clear();
                    state.initial_positive = None;
                    None
                }
            }
        } else { None };
        let admission: std::result::Result<StartOutcome, StartFailure> = (|| {
            if self.owner.closing.load(Ordering::Acquire)
                || !survey && !self.prefs.capture_intent_is_current(self.intent_revision)? { return Ok(StartOutcome::Superseded); }
            self.platform.with_env(|env| microphone.start(env)).map_err(StartFailure::audio)?;
            if self.owner.closing.load(Ordering::Acquire)
                || !survey && !self.prefs.capture_intent_is_current(self.intent_revision)? {
                return Ok(StartOutcome::Superseded);
            }
            if !survey && !continuous {
                self.session = Some(self.incidents.record_capture_started(false)?);
            }
            if survey {
                self.apply_pending_survey_control();
                if self.survey.is_none() || self.survey.as_ref().is_some_and(|sample| !sample.sample.running()) {
                    return Ok(StartOutcome::Superseded);
                }
            }
            let mut mailbox = guard(&self.owner.mailbox);
            if mailbox.tearing_down || mailbox.closed || mailbox.service != self.service_instance
                || self.owner.closing.load(Ordering::Acquire) {
                return Ok(StartOutcome::Superseded);
            }
            mailbox.input = Some(Arc::downgrade(&shared));
            mailbox.proof_suspended = false;
            Ok(StartOutcome::Admitted)
        })();
        if !matches!(&admission, Ok(StartOutcome::Admitted)) {
            let mut cleanup = policy.as_mut().and_then(|binding| binding.close().err());
            retain_error(&mut cleanup, microphone.close());
            if survey && cleanup.is_some() {
                self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
                if let Some((_, result)) = &mut self.survey_terminal { *result = Err(CalibrationFailure::InvalidPcm); }
            }
            return match admission {
                Err(mut failure) => {
                    let mut error = Some(failure.error);
                    if let Some(cleanup) = cleanup { retain_error(&mut error, Err(cleanup)); }
                    failure.error = error.unwrap();
                    Err(failure)
                }
                Ok(outcome) => match cleanup { Some(error) => Err(StartFailure::audio(error)), None => Ok(outcome) },
            };
        }
        let input = match Input::spawn(self.platform.clone(), microphone, budget, self.input_epoch,
            self.continuity, shared.clone(), policy, survey) {
            Ok(input) => input,
            Err(error) => {
                let mut mailbox = guard(&self.owner.mailbox);
                if mailbox.input.as_ref().and_then(Weak::upgrade).is_some_and(|current| Arc::ptr_eq(&current, &shared)) { mailbox.input = None; }
                return Err(StartFailure::audio(error));
            }
        };
        self.input = Some(input);
        if let Some(chain) = &mut self.restart { chain.2 = Some(self.input_epoch); }
        self.proof = None;
        // A terminal offer can race thread creation. Its ring cutoff already
        // owns this exact input; retain it only for terminal cleanup, not UI.
        self.active = (!survey && !self.owner.closing.load(Ordering::Acquire)).then_some(slot);
        self.next_sync = Instant::now() + DURABILITY_INTERVAL;
        self.policy_silenced = None;
        self.policy_episode = false;
        self.publish();
        Ok(StartOutcome::Admitted)
    }

    fn consume_one(&mut self, shared: &Arc<SharedInput>, through: u64) -> Result<bool> {
        let mut scratch = std::mem::take(&mut self.input.as_mut()
            .ok_or_else(|| invalid("Capture reader disappeared before writer transfer"))?.writer_scratch);
        let result = (|| {
            let packet = {
                let mut state = guard(&shared.state);
                let through = state.metadata_pending.map_or(through, |sequence| through.min(sequence.saturating_sub(1)));
                state.ring.poll(through)?
            };
            let Some(packet) = packet else { return Ok(false); };
            self.owned_packet = Some(packet.clone());
            let metadata = guard(&shared.state).metadata.remove(&packet.lease().sequence()).unwrap_or_default();
            let transfer = guard(&shared.state).ring.transfer_to_writer(&packet, &mut scratch);
            let mut failure = transfer.err().map(Error::from);
            if failure.is_none() {
                let count = packet.byte_count();
                retain_error(&mut failure, self.consume_packet(&packet, &scratch[..count], metadata));
            }
            if failure.is_some() {
                self.poison_writer();
            }
            retain_error(&mut failure, guard(&shared.state).ring.complete_packet(packet).map_err(Error::from));
            self.owned_packet = None;
            shared.read_ready.notify_one();
            match failure { Some(error) => Err(error), None => Ok(true) }
        })();
        if let Some(input) = &mut self.input { input.writer_scratch = std::mem::take(&mut scratch); }
        result
    }

    fn consume_packet(&mut self, packet: &Packet, bytes: &[u8], metadata: ReadMetadata) -> Result<()> {
        let id = packet.lease().identity();
        let slot = BufferSlot::from_code(id.destination_code.into()).ok_or_else(|| invalid("Invalid queued capture destination"))?;
        if id.input_epoch != self.input_epoch || id.continuity_generation != self.continuity {
            return Err(invalid("Queued PCM crossed a capture epoch"));
        }
        let survey = self.input.as_ref().is_some_and(|input| input.survey);
        if !survey && id.format != pcm_format(self.configured_input) {
            return Err(invalid("Queued PCM crossed a format boundary"));
        }
        let frames = (bytes.len() / id.format.frame_bytes()) as u64;
        let start_ms = packet.ended_at_millis().saturating_sub(frames * 1000 / id.format.sample_rate as u64);
        if !survey {
            if let Some(token) = &mut self.session {
                let admitted_at = (start_ms.min(i64::MAX as u64) as i64).max(token.marker.armed_wall);
                if self.incidents.record_capture_admitted(token, admitted_at)? { self.evidence.resume(); }
            }
        }
        let sampling_allowed = self.survey.is_none() || (self.check_calibration_permission().is_ok() && metadata.unsilenced);
        if let Some(survey) = &mut self.survey {
            if !sampling_allowed {
                if survey.sample.running() {
                    self.finish_survey_for(Err(CalibrationFailure::TimingUnavailable));
                }
            } else if !survey.sample.expire(ns_now()) {
                if let Err(error) = survey.sample.accept_captured(
                    id.format, bytes, metadata.capture_start, packet.ended_at_nanos(),
                ) {
                    self.fault("Sample room silence", &error.into());
                    self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
                }
            }
        }
        if survey { return Ok(()); }
        if !self.gate_config.enabled {
            self.finish_gate()?;
            self.append(slot, id.command_generation, bytes, start_ms, None)?;
        } else {
            if self.gate.as_ref().is_some_and(|run| run.slot != slot) { self.finish_gate()?; }
            let mut run = match self.gate.take() {
                Some(run) => run,
                None => GateRun {
                    analyzer: SilenceGateStream::new(id.format, self.gate_config.clone())?,
                    slot, generation: id.command_generation, began: start_ms,
                },
            };
            // Command ownership can change without breaking this PCM stream.
            // Preserve hold/clock/continuation and refresh only its drain owner.
            run.generation = id.command_generation;
            let began = run.began;
            let generation = run.generation;
            run.analyzer.accept(bytes, true, |event| self.gate_event(slot, generation, began, id.format, event).map_err(io::Error::other), None)?;
            self.gate = Some(run);
        }
        if self.restart.is_some_and(|(_, _, epoch, continuity)| epoch == Some(id.input_epoch) && continuity == id.continuity_generation) {
            let (_, observed_at, _, _) = self.restart.take().unwrap();
            if let Err(error) = self.add_observation(CaptureInputObservationReason::InputRestarted, observed_at, None) {
                self.fault("Record microphone restart observation", &error);
            }
        }
        if self.drain.is_none() {
            if !self.owner.closing.load(Ordering::Acquire) && self.active == Some(slot)
                && id.command_generation == self.generation && id.visualization_epoch == Some(self.visualization_epoch)
                && !self.visualization_failed {
                if let (Some(owner), Some(service_instance)) = (self.visualizer_owner, self.service_instance) {
                    let suppressed = self.gate.as_ref().is_some_and(|r| r.analyzer.suppressing_silence());
                    match self.visualizer.analyze(id.format, bytes, suppressed) {
                        Ok(frame) => (self.emit)(CaptureEvent::Visualization {
                            service_instance, owner, registration_epoch: self.visualization_epoch,
                            generation: self.generation, continuity: self.continuity, slot, frame,
                        }),
                        Err(error) => {
                            self.visualization_failed = true;
                            self.report("Analyze capture visualization", &error.into());
                        }
                    }
                }
            }
            if metadata.unsilenced && !self.owner.closing.load(Ordering::Acquire)
                && self.generation == id.command_generation && self.active.is_some()
                && self.proof != Some((self.generation, self.input_epoch))
                && self.proof_request.is_none_or(|(_, after)| id.started_at_nanos >= after) {
                if let Some(service_instance) = self.service_instance {
                    self.proof = Some((self.generation, self.input_epoch));
                    (self.emit)(CaptureEvent::PcmAdmitted { service_instance, generation: self.generation,
                        continuity: self.continuity, input_epoch: self.input_epoch, intent_revision: self.intent_revision,
                        request: self.proof_request.map_or(0, |(request, _)| request),
                        read_started_at_nanos: id.started_at_nanos, read_ended_at_nanos: packet.ended_at_nanos() });
                }
            }
        }
        if Instant::now() >= self.next_sync {
            for store in &mut self.stores { store.sync_active_payload()?; }
            self.maintenance_blocked = [false; 2];
            self.next_maintenance = Instant::now();
            self.next_sync = Instant::now() + DURABILITY_INTERVAL;
            self.publish();
        }
        Ok(())
    }

    fn gate_event(&mut self, slot: BufferSlot, generation: u64, began: u64, format: PcmFormat, event: GateOutput<'_>) -> Result<()> {
        match event {
            GateOutput::Gap => {
                // A gap breaks PCM continuity, not sink identity. Retain the
                // slot so same-slot resumed audio does not eagerly flush RVIX
                // through append_sink's destination-change seal.
                self.maintenance_blocked = [false; 2];
                self.next_maintenance = Instant::now();
                let mut failure = None;
                for store in &mut self.stores { retain_error(&mut failure, store.seal_capture_gap().map_err(Error::from)); }
                // FINAL payload/slot durability is immediate; the existing
                // every-packet one-second sync also publishes a gap with no
                // active payload while suppression continues.
                failure.map_or(Ok(()), Err)
            }
            GateOutput::Audio { bytes, source_frame, hop_frames } => {
                let millis = began.saturating_add(source_frame.saturating_mul(1000) / format.sample_rate as u64);
                let timestamps = hop_frames.map(|hop_frames| KeptHopTimestamps {
                    stream_started_at_millis: began, source_frame, sample_rate: format.sample_rate, hop_frames,
                });
                self.append(slot, generation, bytes, millis, timestamps)
            }
        }
    }

    fn flush_gate(&mut self, finish: bool) -> Result<()> {
        let Some(mut run) = self.gate.take() else { return Ok(()); };
        let (slot, generation, began, format) = (run.slot, run.generation, run.began, run.analyzer.format());
        let sink = |event| self.gate_event(slot, generation, began, format, event).map_err(io::Error::other);
        if finish { run.analyzer.finish(sink, None)?; }
        else { run.analyzer.flush(sink, None)?; self.gate = Some(run); }
        Ok(())
    }

    fn finish_gate(&mut self) -> Result<()> { self.flush_gate(true) }

    fn seal_stores(&mut self) -> Result<()> {
        self.sink = None;
        self.maintenance_blocked = [false; 2];
        self.next_maintenance = Instant::now();
        let mut failure = None;
        for store in &mut self.stores { retain_error(&mut failure, store.seal().map_err(Error::from)); }
        failure.map_or(Ok(()), Err)
    }

    fn checkpoint_stores(&mut self) -> Result<()> {
        self.maintenance_blocked = [false; 2];
        self.next_maintenance = Instant::now();
        let mut failure = None;
        for store in &mut self.stores { retain_error(&mut failure, store.checkpoint().map_err(Error::from)); }
        failure.map_or(Ok(()), Err)
    }

    fn append_sink(&mut self, slot: BufferSlot, bytes: &[u8], clock: impl FnMut(u64, u32) -> u64) -> Result<usize> {
        if bytes.is_empty() { return Ok(0); }
        let result = (|| {
            if self.sink != Some(slot) {
                if let Some(old) = self.sink.take() { self.fetch_slot_mut(old).seal()?; }
                self.fetch_slot_mut(slot).seal()?;
                self.sink = Some(slot);
            }
            Ok(self.fetch_slot_mut(slot).append_with_clock(bytes, clock)?)
        })();
        if result.is_err() { self.poison_writer(); }
        result
    }

    fn poison_writer(&mut self) {
        self.writer_poisoned = true;
        self.persistence_blocked = true;
        self.automation = None;
        if let Some(input) = &self.input {
            guard(&input.shared.state).ring.writer_failed();
            input.shared.read_ready.notify_one();
        }
    }

    fn append(&mut self, slot: BufferSlot, generation: u64, bytes: &[u8], start: u64, hops: Option<KeptHopTimestamps>) -> Result<()> {
        let linear = |frames: u64, rate: u32| start.saturating_add(frames.saturating_mul(1000) / rate as u64);
        let clock = |frames: u64, rate: u32| hops.map_or_else(|| linear(frames, rate), |h| h.at_frame(frames as usize));
        if slot == BufferSlot::Looping {
            if self.enabled[index(slot)] && self.append_sink(slot, bytes, clock)? != bytes.len() {
                return Err(invalid("Looping store accepted only a PCM prefix"));
            }
            return Ok(());
        }
        let written = if self.usable(slot) { self.append_sink(slot, bytes, clock)? } else { 0 };
        let full = self.fetch_slot(slot).snapshot().full;
        if !full { return Ok(()); }
        let loop_enabled = self.enabled[index(BufferSlot::Looping)];
        let current = self.prefs.cached_capture_intent()?;
        let Some((revision, intent)) = current else {
            self.poison_writer();
            return Err(io::Error::other("One-shot overflow lost valid durable authority").into());
        };
        if loop_enabled {
            let exact = revision == self.intent_revision && intent == self.intent && generation == self.generation;
            let mut may_overflow = intent.slot == Some(BufferSlot::Looping) || !intent.enabled || !exact;
            if exact && intent.enabled && intent.slot == Some(BufferSlot::OneShot)
                && !matches!(self.drain, Some(Drain::Known | Drain::Timeout | Drain::NativeFailure | Drain::Failed)) {
                // Closing alone is not fallback permission: the current owned
                // teardown prefix still commits the destination before spilling.
                match self.prefs.change_capture_intent(Some(revision), CaptureIntentChange::Select(BufferSlot::Looping)) {
                    Ok(Some((next, value))) => {
                        self.intent_revision = next;
                        self.intent = value;
                        self.bump_generation()?;
                        if self.active.is_some() { self.active = Some(BufferSlot::Looping); }
                        self.update_input_ingress();
                        may_overflow = true;
                    }
                    Ok(None) => {
                        // A real newer durable command permits data-only old PCM,
                        // never a mutation against its refreshed revision.
                        may_overflow = self.prefs.cached_capture_intent()?.is_some_and(|(next, _)| next != revision);
                    }
                    Err(error) => {
                        self.poison_writer();
                        return Err(io::Error::other(error.to_string()).into());
                    }
                }
            } else if exact && matches!(self.drain, Some(Drain::Timeout | Drain::NativeFailure)) {
                // Native failure has retired this input's mutation authority,
                // but the already-returned prefix retains data-only fallback.
                may_overflow = true;
            }
            if may_overflow && written < bytes.len() {
                let offset = written / pcm_format(self.configured_input).frame_bytes();
                let remainder = &bytes[written..];
                let count = self.append_sink(BufferSlot::Looping, remainder, |frames, rate| {
                    hops.map_or_else(|| linear(offset as u64, rate).saturating_add(frames.saturating_mul(1000) / rate as u64), |h| h.at_overflow_frame(offset, frames as usize))
                })?;
                if count != remainder.len() { return Err(invalid("Looping fallback accepted only a PCM prefix")); }
            }
        } else if self.active == Some(BufferSlot::OneShot) && self.generation == generation && self.drain.is_none() {
            self.automation = Some((generation, self.intent_revision));
        }
        self.publish();
        Ok(())
    }

    fn take_prefix_fence(&mut self, pause: bool) -> Result<Option<(Arc<SharedInput>, Fence)>> {
        let (shared, fence) = if let Some(fence) = self.command_prefix.take() { fence }
        else {
            let Some(shared) = self.input.as_ref().map(|input| input.shared.clone()) else { return Ok(None); };
            let fence = guard(&shared.state).ring.reserve_fence(pause, true, false)?;
            (shared, fence)
        };
        let deadline = Instant::now() + NATIVE_STOP_TIMEOUT;
        let result = (|| {
            loop {
                let through = {
                    let mut state = guard(&shared.state);
                    if state.ring.prepare_fence(&fence)? { return Ok(()); }
                    state.ring.through_sequence(&fence)?
                };
                if self.consume_one(&shared, through)? { continue; }
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() { return Err(unavailable("Timed out waiting for the admitted microphone read")); }
                let _ = self.queue.recv_timeout(remaining);
            }
        })();
        if let Err(error) = result {
            let mut failure = Some(error);
            retain_error(&mut failure, self.release_prefix_fence(Some((shared, fence))));
            return Err(failure.unwrap());
        }
        Ok(Some((shared, fence)))
    }

    fn release_prefix_fence(&self, fence: Option<(Arc<SharedInput>, Fence)>) -> Result<()> {
        if let Some((shared, fence)) = fence {
            let result = guard(&shared.state).ring.complete_fence(fence);
            shared.read_ready.notify_one();
            result?;
        }
        Ok(())
    }

    fn pin_range(&mut self, slot: BufferSlot, start: f64, end: f64, recent: Option<f64>) -> Result<Option<CaptureRange>> {
        if !start.is_finite() || !end.is_finite() || start < 0. || end <= start { return Err(invalid("Invalid capture range")); }
        if recent.is_some_and(|seconds| !seconds.is_finite() || seconds <= 0.) { return Err(invalid("Invalid recent capture duration")); }
        if !self.ready || self.persistence_blocked || self.owner.closing.load(Ordering::Acquire) { return Err(unavailable("Retained PCM is unavailable")); }
        let fence = self.take_prefix_fence(false);
        let fence = match fence {
            Ok(fence) => fence,
            Err(error @ Error::Io(_)) => {
                self.interrupt("Prepare range PCM prefix", unavailable(error.to_string()), true);
                return Err(error);
            }
            Err(error) => return Err(error),
        };
        let result = (|| {
            self.flush_gate(false)?;
            self.fetch_slot_mut(slot).seal_continuous()?;
            self.maintenance_blocked[index(slot)] = false;
            self.next_maintenance = Instant::now();
            self.fetch_slot_mut(slot).checkpoint()?;
            if self.owner.closing.load(Ordering::Acquire) { return Err(unavailable("Recorder range retired")); }
            let duration = self.fetch_slot(slot).snapshot().duration_seconds;
            let end = end.min(duration);
            let start = recent.map_or(start, |seconds| (end - seconds).max(0.));
            let lease = if end <= start { None } else { self.fetch_slot(slot).acquire_range(start, end)? };
            Ok(lease.map(|lease| CaptureRange { lease, applied: self.applied() }))
        })();
        let (lease, mut failure) = match result { Ok(lease) => (lease, None), Err(error) => (None, Some(error)) };
        retain_error(&mut failure, self.release_prefix_fence(fence));
        if let Some(error) = &failure {
            if self.active.is_some() && !self.owner.closing.load(Ordering::Acquire) {
                self.interrupt("Seal verified range", unavailable(error.to_string()), true);
            }
        }
        self.publish();
        if self.owner.closing.load(Ordering::Acquire) && failure.is_none() { failure = Some(unavailable("Recorder range retired before delivery")); }
        failure.map_or(Ok(lease), Err)
    }

    fn admit_clear(&mut self, id: u64, slot: BufferSlot, expected_generation: u64, reply: Reply) {
        let result = (|| {
            if self.clear.is_some() || !self.ready || self.persistence_blocked
                || self.owner.closing.load(Ordering::Acquire) {
                return Err(unavailable("Buffer Clear is unavailable"));
            }
            self.refresh_intent()?;
            if self.intent.enabled && self.intent.slot == Some(slot) {
                return Err(unavailable("Cannot clear the active capture buffer"));
            }
            if self.generation != expected_generation { return Err(unavailable("Clear confirmation was superseded")); }
            if self.clear_decision(id)? == ClearState::UserCancelled { return Ok(None); }
            let generation = self.generation;
            let fence = self.take_prefix_fence(false)?;
            let settled = if self.gate.as_ref().is_some_and(|run| run.slot == slot) { self.finish_gate() } else { Ok(()) };
            let mut failure = settled.err();
            retain_error(&mut failure, self.release_prefix_fence(fence));
            if let Some(error) = failure { return Err(error); }
            if self.generation != generation || self.intent.enabled && self.intent.slot == Some(slot) {
                return Err(unavailable("Clear lost its capture generation"));
            }
            if self.generation != expected_generation { return Err(unavailable("Clear confirmation was superseded")); }
            if self.clear_decision(id)? == ClearState::UserCancelled { return Ok(None); }
            Ok(Some((generation, self.fetch_slot(slot).snapshot())))
        })();
        match result {
            Ok(Some((generation, original))) => {
                (self.emit)(CaptureEvent::ClearProgress { slot, original, remaining: original });
                self.clear = Some(ClearJob { id, slot, generation, original, reply });
            }
            Ok(None) => { self.release_clear(id); let _ = reply.send(Ok(CaptureReply::Clear(ClearOutcome::Cancelled))); }
            Err(error) => {
                if self.active.is_some() && matches!(unwrap_reported(&error), Error::Io(_)) {
                    self.interrupt("Settle retained PCM before Clear", unavailable(error.to_string()), true);
                }
                self.release_clear(id);
                let _ = reply.send(Err(error));
            }
        }
    }

    fn clear_decision(&self, id: u64) -> Result<ClearState> {
        let mailbox = guard(&self.owner.mailbox);
        let clear = mailbox.clear.as_ref().filter(|clear| clear.id == id)
            .ok_or_else(|| unavailable("Clear operation no longer owns its admission"))?;
        if clear.state == ClearState::UserCancelled { return Ok(clear.state); }
        if clear.state == ClearState::Failed || mailbox.tearing_down || mailbox.service != self.service_instance {
            return Err(unavailable("Recorder Service ended during Clear"));
        }
        Ok(clear.state)
    }
    fn release_clear(&self, id: u64) {
        let mut mailbox = guard(&self.owner.mailbox);
        if mailbox.clear.as_ref().is_some_and(|clear| clear.id == id) { mailbox.clear = None; }
    }

    fn step_clear(&mut self) {
        let Some(job) = self.clear.take() else { return; };
        let check = (|| {
            self.refresh_intent()?;
            if self.generation != job.generation || self.intent.enabled && self.intent.slot == Some(job.slot) {
                return Ok(Some(ClearOutcome::Superseded));
            }
            // This short claim is AFTER authority refresh. Terminal admission
            // cannot win the gap and still permit a later destructive step.
            if self.clear_decision(job.id)? == ClearState::UserCancelled { return Ok(Some(ClearOutcome::Cancelled)); }
            let step = self.fetch_slot_mut(job.slot).clear_step()?;
            self.maintenance_blocked[index(job.slot)] = false;
            self.maintenance_requested = None;
            self.next_maintenance = Instant::now();
            match step {
                Maintenance::Idle => Ok(Some(ClearOutcome::Completed)),
                Maintenance::Progress => {
                    let remaining = self.fetch_slot(job.slot).snapshot();
                    (self.emit)(CaptureEvent::ClearProgress { slot: job.slot, original: job.original, remaining });
                    self.publish();
                    Ok((remaining.chunk_count == 0).then_some(ClearOutcome::Completed))
                }
                Maintenance::Leased | Maintenance::Blocked => Err(unavailable("Clear could not retire its selected chunk")),
            }
        })();
        match check {
            Ok(None) => self.clear = Some(job),
            Ok(Some(outcome)) => {
                self.release_clear(job.id);
                self.publish();
                let _ = job.reply.send(Ok(CaptureReply::Clear(outcome)));
            }
            Err(error) => {
                self.release_clear(job.id);
                self.fault("Clear buffer", &error);
                let _ = job.reply.send(Err(error));
            }
        }
    }

    fn retire_input(&mut self, drain: Drain) -> Result<RetirementOutcome> {
        let previous_drain = self.drain.replace(drain);
        let Some(input) = &self.input else {
            let result = if drain == Drain::Failed { self.gate = None; Ok(()) } else { self.finish_gate() };
            self.drain = previous_drain;
            return result.map(|()| RetirementOutcome { diagnostic: None });
        };
        let shared = input.shared.clone();
        let survey = input.survey;
        let mut failure = None;
        let mut diagnostic = None;
        {
            let mut state = guard(&shared.state);
            if drain == Drain::Failed { state.ring.writer_failed(); }
            else { state.ring.stop(matches!(drain, Drain::Teardown | Drain::Restart)); }
            state.policy_sealed = true;
        }
        if let Err(error) = self.observe_policy(&shared) { self.fault("Settle microphone policy", &error); }
        if let Err(error) = self.end_policy(if drain == Drain::Known { elapsed_ms() } else { -1 }) { self.fault("Close microphone policy observation", &error); }
        shared.read_ready.notify_one();
        let deadline = Instant::now() + NATIVE_STOP_TIMEOUT;
        let mut escalation_failed = false;
        loop {
            self.report_native_cleanup(&shared);
            let (done, drained, acknowledged) = {
                let state = guard(&shared.state);
                (state.done, state.ring.is_drained(), state.native_lease.is_none()
                    && !state.ring.status().reading && state.metadata_pending.is_none())
            };
            let receipt_finished = { guard(&shared.cleanup).finished };
            if receipt_finished {
                if let Some(input) = &mut self.input {
                    if std::mem::take(&mut input.forced_fence) {
                        retain_error(&mut failure, guard(&shared.state).ring.finish_forced_stop_release().map_err(Error::from));
                    }
                }
            }
            let settled = self.input.as_ref().is_some_and(|input| {
                input.control.release_state() == OpenState::Released && input.thread.is_finished()
                    && input.release_worker.as_ref().is_none_or(JoinHandle::is_finished)
            });
            // A diagnostic Err after physical release does not quarantine the
            // native owner. Conversely, an Ok/lost claim proves no release.
            if done && acknowledged && drained && receipt_finished && settled { break; }
            if Instant::now() >= deadline && !escalation_failed {
                if let Some(input) = &mut self.input {
                    if let Err(error) = input.force_release() {
                        escalation_failed = true;
                        let recorded = self.report_once("Admit microphone release worker", &error);
                        retain_error(&mut failure, Err(if recorded { reported_cleanup(error) } else { error }));
                    }
                }
                shared.read_ready.notify_one();
            }
            if !drained && drain != Drain::Failed {
                match self.consume_one(&shared, u64::MAX) {
                    Ok(true) => continue,
                    Ok(false) => {}
                    Err(error) => {
                        retain_error(&mut failure, Err(error));
                        guard(&shared.state).ring.writer_failed();
                        self.gate = None;
                    }
                }
            }
            if let Err(error) = self.observe_policy(&shared) { self.report("Settle microphone policy", &error); }
            // Other process workers remain independent. Ordered actor commands
            // cannot overtake this exact pending Stop/native ownership boundary.
            let wait = if Instant::now() >= deadline { MAINTENANCE_RETRY }
                else { deadline.saturating_duration_since(Instant::now()).min(MAINTENANCE_RETRY).max(Duration::from_millis(1)) };
            let _ = self.queue.recv_timeout(wait);
        }
        if let Err(error) = self.observe_policy(&shared) { self.report("Settle final microphone policy", &error); }
        let fault = {
            let mut state = guard(&shared.state);
            if let Some(error) = state.close_error.take() { retain_error(&mut diagnostic, Err(error)); }
            state.fault.take()
        };
        let cleanup_error = {
            let mut cleanup = guard(&shared.cleanup);
            cleanup.error.take().map(|error| if cleanup.recorded { reported_cleanup(error) } else { error })
        };
        if let Some(error) = cleanup_error { retain_error(&mut diagnostic, Err(error)); }
        if let Some(input) = self.input.take() {
            if input.thread.join().is_err() {
                retain_error(&mut failure, Err(unavailable("Microphone worker terminated unexpectedly")));
            }
            if let Some(worker) = input.release_worker {
                if worker.join().is_err() { retain_error(&mut failure, Err(unavailable("Native release worker terminated unexpectedly"))); }
            }
        }
        {
            let mut mailbox = guard(&self.owner.mailbox);
            if mailbox.input.as_ref().and_then(Weak::upgrade).is_some_and(|current| Arc::ptr_eq(&current, &shared)) {
                mailbox.input = None;
            }
        }
        if !survey {
            if drain == Drain::Failed { self.gate = None; }
            else { retain_error(&mut failure, self.finish_gate()); }
        }
        if let Some(fault) = fault {
            if !survey && drain == Drain::Restart && fault.dead_object && failure.is_none() {
                let chain = self.restart.unwrap_or((0, fault.observed_at, None, self.continuity));
                if chain.0 < MAX_NATIVE_RESTARTS {
                    self.restart = Some((chain.0 + 1, chain.1, None, chain.3));
                } else { retain_error(&mut failure, Err(fault.error)); }
            } else { retain_error(&mut failure, Err(fault.error)); }
        }
        if let Err(error) = self.end_policy(if drain == Drain::Known { elapsed_ms() } else { -1 }) {
            self.report("Close microphone policy observation", &error);
        }
        self.drain = previous_drain;
        if survey || drain != Drain::Restart || failure.is_some() {
            if let Some(error) = diagnostic.take() { retain_error(&mut failure, Err(error)); }
        } else if let Some(error) = diagnostic.take() {
            let recorded = self.report_once("Retire replaced microphone", &error);
            diagnostic = Some(if recorded { reported_cleanup(error) } else { error });
        }
        match failure { Some(error) => Err(error), None => Ok(RetirementOutcome { diagnostic }) }
    }

    fn check_reader_terminal(&mut self, shared: &Arc<SharedInput>) -> bool {
        self.report_native_cleanup(shared);
        let fault = {
            let mut state = guard(&shared.state);
            if !state.done || !state.ring.is_drained() || state.native_lease.is_some()
                || state.metadata_pending.is_some() || state.ring.status().reading { return false; }
            if !guard(&shared.cleanup).finished || !self.input.as_ref().is_some_and(|input|
                input.control.release_state() == OpenState::Released && input.thread.is_finished()
                    && input.release_worker.as_ref().is_none_or(JoinHandle::is_finished)) { return false; }
            state.fault.take()
        };
        if self.input.as_ref().is_some_and(|input| input.survey) {
            if let Some(fault) = fault { self.fault("Read room silence", &fault.error); }
            if let Err(error) = self.retire_input(Drain::Restart) { self.report("Release calibration input", &error); }
            self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
            return true;
        }
        let Some(fault) = fault else {
            self.interrupt("Microphone input halted", unavailable("Native recorder ended without a Stop boundary"), true);
            return true;
        };
        if fault.dead_object {
            let chain = self.restart.unwrap_or((0, fault.observed_at, None, self.continuity));
            if chain.0 < MAX_NATIVE_RESTARTS {
                self.restart = Some((chain.0 + 1, chain.1, None, chain.3));
                let result = (|| {
                    let retirement = self.retire_input(Drain::Restart)?;
                    let continuation = (|| {
                    self.seal_stores()?;
                    let current = self.prefs.capture_fence()?;
                    if current != (self.intent_revision, Some(self.intent)) || !self.intent.enabled {
                        self.active = None;
                        self.publish();
                        return Ok(()); // a newer command, not this fault, owns intent
                    }
                    if self.owner.closing.load(Ordering::Acquire) { return Ok(()); }
                    let Some(slot) = self.selected_or_fallback() else { return self.known_stop(true); };
                    if self.intent.slot != Some(slot) { self.switch(slot, false)?; }
                    self.start_input(slot, true, false)
                    })();
                    match (continuation, retirement.diagnostic) {
                        (Err(error), Some(diagnostic)) => Err(Error::Secondary { primary: Box::new(error), secondary: Box::new(diagnostic) }),
                        (result, _) => result,
                    }
                })();
                if let Err(error) = result { self.interrupt("Restart disconnected microphone", error, true); }
                return true;
            }
        }
        let exhausted = { guard(&shared.state).ring.status().terminal == Some(Terminal::Exhausted) };
        self.interrupt(
            "Read microphone capture", fault.error,
            fault.dead_object || exhausted,
        );
        true
    }

    fn report_native_cleanup(&self, shared: &SharedInput) {
        let diagnostic = {
            let mut cleanup = guard(&shared.cleanup);
            if cleanup.reported { None } else {
                let diagnostic = cleanup.error.as_ref().map(ToString::to_string);
                if diagnostic.is_some() { cleanup.reported = true; }
                diagnostic
            }
        };
        // Keep the typed error with its exact receipt for eventual aggregation.
        // Quarantine must not hide the failure while native proof is uncertain.
        if let Some(message) = diagnostic {
            let recorded = self.report_once("Release microphone input", &unavailable(message));
            guard(&shared.cleanup).recorded = recorded;
        }
    }

    fn known_stop(&mut self, automatic: bool) -> Result<()> {
        self.stop_exact(automatic.then_some((self.generation, self.intent_revision))).map(|_| ())
    }

    fn stop_exact(&mut self, automatic: Option<(u64, u64)>) -> Result<StopOutcome> {
        let fence = match self.prefs.capture_fence() {
            Ok(fence) => fence,
            Err(error) => {
                let mut error = Error::from(error);
                if automatic.is_some() {
                    self.poison_writer();
                    error = self.interrupt_cause("Read automatic Stop authority", error, true, CaptureFailure::Persistence).1;
                }
                return Err(error);
            }
        };
        if let Some((generation, revision)) = automatic {
            if self.generation != generation || fence != (revision, Some(self.intent)) || !self.intent.enabled {
                return Ok(StopOutcome::Superseded);
            }
        } else {
            if let Some(intent) = fence.1 {
                if fence.0 != self.intent_revision || intent != self.intent { self.bump_generation()?; }
                self.intent = intent;
            }
            // Exact invalidated revision permits only this explicit canonical
            // Stop repair; no automatic path invents authority for None.
            self.intent_revision = fence.0;
        }
        {
            let mut mailbox = guard(&self.owner.mailbox);
            if mailbox.tearing_down || mailbox.service != self.service_instance || mailbox.service.is_none() {
                return Ok(StopOutcome::Superseded);
            }
            mailbox.proof_suspended = true;
        }
        let slot = self.intent.slot.or(self.active).unwrap_or(BufferSlot::Looping);
        let expected = automatic.map_or(fence.0, |(_, revision)| revision);
        let owns_capture = self.session.is_some();
        let live_pcm = self.active.is_some() || self.gate.is_some()
            || self.input.as_ref().is_some_and(|input| !input.survey);
        let pending_stop = &mut self.pending_stop;
        let session = self.session.as_ref();
        let incidents = &self.incidents;
        let reservation = self.prefs.reserve_capture_stop(Some(expected), slot, |_| {
            if !owns_capture {
                if live_pcm { return Err(io::Error::other("Stop has live PCM without its exact capture arm")); }
                // A stopped successor cannot disarm an earlier Service's
                // provisional marker merely by observing it on disk.
                return Ok(());
            }
            let token = incidents.begin_owned_capture_stop(session.ok_or_else(|| io::Error::other("Capture arm disappeared"))?)?;
            if live_pcm && !token.armed() {
                incidents.abandon_unaccepted_stop(token)?;
                return Err(io::Error::other("Stop reservation lost its armed capture session"));
            }
            // Install exact drain ownership before returning across the durable
            // transaction boundary, including a panic after successful reserve.
            *pending_stop = Some(token);
            Ok(())
        });
        let (revision, intent, ()) = match reservation {
            Ok(Some(value)) => value,
            Ok(None) => {
                let mut mailbox = guard(&self.owner.mailbox);
                if !mailbox.tearing_down && mailbox.service == self.service_instance { mailbox.proof_suspended = false; }
                self.proof = None;
                return Ok(StopOutcome::Superseded);
            }
            Err(problem) => {
                let mut error = pref(problem);
                let mut mailbox = guard(&self.owner.mailbox);
                if !mailbox.tearing_down && mailbox.service == self.service_instance { mailbox.proof_suspended = false; }
                drop(mailbox);
                self.proof = None;
                let unavailable_authority = match self.prefs.cached_capture_intent() {
                    Ok(authority) => authority.is_none(),
                    Err(problem) => {
                        error = Error::Secondary { primary: Box::new(error), secondary: Box::new(problem.into()) };
                        true
                    }
                };
                if automatic.is_some() || unavailable_authority {
                    self.poison_writer();
                    error = self.interrupt_cause("Persist known capture Stop", error, true, CaptureFailure::Persistence).1;
                }
                return Err(error);
            }
        };
        self.stop_commit = Some((expected, revision));
        // Accepted durable Stop cuts native admission before any subsequent
        // generation allocation, survey callbacks, seal or incident IO.
        if let Some(input) = &self.input {
            let mut state = guard(&input.shared.state);
            state.ring.stop(false);
            state.policy_sealed = true;
            drop(state);
            input.shared.read_ready.notify_one();
        }
        self.intent_revision = revision;
        self.intent = intent;
        if automatic.is_none() { self.emit_intent_accepted(false); }
        let mut failure = self.bump_generation().err();
        self.automation = None;
        self.finish_survey_for(Err(CalibrationFailure::Cancelled));
        retain_error(&mut failure, self.retire_input(Drain::Known).map(|_| ()));
        retain_error(&mut failure, self.seal_stores());
        retain_error(&mut failure, self.checkpoint_stores());
        self.active = None;
        self.restart = None;
        retain_error(&mut failure, self.bump_continuity());
        if let Some(token) = &mut self.pending_stop {
            if failure.is_none() {
                failure = match self.incidents.complete_known_capture_stop(token) {
                    KnownCaptureStopResult::Durable => None,
                    KnownCaptureStopResult::Superseded => Some(unavailable("Known Stop marker was superseded")),
                    KnownCaptureStopResult::FailedRearmed(error) | KnownCaptureStopResult::FailedUncertain(error) => Some(error.into()),
                };
            }
        }
        if let (Some(token), Some(error)) = (&self.pending_stop, &failure) { self.record_stop_failure(token, error); }
        self.pending_stop = None;
        if failure.is_some() { self.persistence_blocked = true; }
        else if !self.writer_poisoned { self.persistence_blocked = false; }
        self.session = None;
        self.publish_survey_terminal();
        if let Some((reason, stamp)) = self.resume_failure.take() { self.emit_capture_failed(stamp, reason, true); }
        self.publish();
        self.publish_revision();
        failure.map_or(Ok(StopOutcome::Applied), Err)
    }

    fn record_stop_failure(&self, token: &KnownCaptureStopToken, error: &Error) {
        let message = format!("Capture could not finish its accepted Stop: {error}");
        if let Err(problem) = self.incidents.record_known_stop_failure(token, &message) {
            self.fault("Persist failed capture Stop evidence", &problem.into());
        }
        self.fault("Finish accepted capture Stop", error);
    }

    fn interrupt(&mut self, operation: &'static str, primary: Error, unexpected: bool) {
        let reason = if self.writer_poisoned || self.persistence_blocked || matches!(unwrap_reported(&primary), Error::Io(_)) {
            CaptureFailure::Persistence
        } else { CaptureFailure::AudioInput };
        let _ = self.interrupt_cause(operation, primary, unexpected, reason);
    }

    fn interrupt_cause(&mut self, operation: &'static str, primary: Error, unexpected: bool, reason: CaptureFailure) -> (bool, Error) {
        if self.owner.closing.load(Ordering::Acquire) {
            retain_error(&mut self.deferred_failure, Err(primary));
            return (false, unavailable("Capture failure transferred to its accepted terminal owner"));
        }
        let failed = self.resume_failure.take().or_else(|| self.failure_stamp().map(|stamp| (reason, stamp)));
        let preserve_intent = self.writer_poisoned || self.persistence_blocked || matches!(unwrap_reported(&primary), Error::Io(_));
        let revision = self.intent_revision;
        let mut intent_cleared = false;
        let mut failure = Some(primary);
        self.persistence_blocked |= unexpected;
        self.automation = None;
        self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
        let old_slot = self.active.or(self.intent.slot).unwrap_or(BufferSlot::Looping);
        retain_error(&mut failure, self.retire_input(if self.writer_poisoned { Drain::Failed } else { Drain::NativeFailure }).map(|_| ()));
        retain_error(&mut failure, self.seal_stores());
        retain_error(&mut failure, self.checkpoint_stores());
        self.active = None;
        self.restart = None;
        retain_error(&mut failure, self.bump_continuity());
        if !preserve_intent && !self.owner.closing.load(Ordering::Acquire) && self.intent.enabled {
            // Never refresh/rebase the failing operation onto a newer command.
            match self.prefs.change_capture_intent(Some(revision), CaptureIntentChange::FatalStop(old_slot)) {
                Ok(Some((revision, intent))) => { self.intent_revision = revision; self.intent = intent; intent_cleared = true; }
                Ok(None) => {},
                Err(error) => {
                    self.persistence_blocked = true;
                    self.writer_poisoned = true;
                    retain_error(&mut failure, Err(pref(error)));
                }
            }
        }
        let failure = failure.unwrap();
        if let Some(token) = self.session.take() {
            if let Err(error) = self.incidents.record_automatic_stop_failure(&token, &format!("{operation}: {failure}")) {
                self.fault("Persist capture interruption", &error.into());
            }
        }
        if let Some((reason, stamp)) = failed { self.emit_capture_failed(stamp, reason, intent_cleared); }
        if unexpected || unexpected_capture_error(&failure) { self.report(operation, &failure); } else { self.fault(operation, &failure); }
        self.publish();
        self.publish_revision();
        (intent_cleared, failure)
    }

    fn teardown(&mut self) -> Result<()> {
        self.retire_presence();
        if let Some(job) = self.clear.take() {
            let result = if self.clear_decision(job.id).ok() == Some(ClearState::UserCancelled) { Ok(CaptureReply::Clear(ClearOutcome::Cancelled)) }
                else { Err(unavailable("Recorder Service ended during Clear")) };
            self.release_clear(job.id);
            let _ = job.reply.send(result);
        }
        self.automation = None;
        self.finish_survey_for(Err(CalibrationFailure::Cancelled));
        let mut failure = self.deferred_failure.take();
        retain_error(&mut failure, self.retire_input(Drain::Teardown).map(|_| ()));
        retain_error(&mut failure, self.seal_stores());
        retain_error(&mut failure, self.checkpoint_stores());
        self.active = None;
        self.restart = None;
        retain_error(&mut failure, self.bump_generation());
        retain_error(&mut failure, self.bump_continuity());
        if let Some(token) = self.session.take() {
            let message = failure.as_ref().map_or_else(|| "Recorder Service stopped while capture was armed".to_owned(),
                |error| format!("Recorder Service ended before accepted PCM became durable: {error}"));
            retain_error(&mut failure, self.incidents.record_owned_service_stop(&token, &message).map_err(Error::from));
        }
        if let Some(error) = &failure {
            self.persistence_blocked = true;
            self.report("Close recorder Service input", error);
        }
        self.publish_survey_terminal();
        self.publish();
        self.publish_revision();
        failure.map_or(Ok(()), Err)
    }

    fn retire_presence(&mut self) {
        guard(&self.owner.mailbox).presence.clear();
        self.visualizer_owner = None;
        self.visualizer.reset();
        self.proof = None;
        self.proof_request = None;
        self.proof_origin = None;
        if let Some((_, reply)) = self.maintenance.take() {
            let _ = reply.send(Err(unavailable("Recorder Service retired during retention maintenance")));
        }
    }

    fn timeout(&mut self, message: String) -> Result<()> {
        self.retire_presence();
        if let Some(job) = self.clear.take() {
            let result = if self.clear_decision(job.id).ok() == Some(ClearState::UserCancelled) { Ok(CaptureReply::Clear(ClearOutcome::Cancelled)) }
                else { Err(unavailable(&message)) };
            self.release_clear(job.id);
            let _ = job.reply.send(result);
        }
        self.automation = None;
        self.finish_survey_for(Err(CalibrationFailure::Cancelled));
        let mut failure = self.deferred_failure.take();
        retain_error(&mut failure, self.retire_input(Drain::Timeout).map(|_| ()));
        retain_error(&mut failure, self.seal_stores());
        retain_error(&mut failure, self.checkpoint_stores());
        self.active = None;
        self.restart = None;
        retain_error(&mut failure, self.bump_generation());
        retain_error(&mut failure, self.bump_continuity());
        let detail = failure.as_ref().map_or_else(|| message.clone(), |error| format!("{message}; {error}"));
        // A preceding accepted Known Stop consumed its exact token already. A
        // timeout never reserves Stop, disables listening, or adopts a new arm.
        if let Some(token) = self.session.take() {
            retain_error(&mut failure, self.incidents.record_automatic_stop_failure(&token, &detail).map_err(Error::from));
        }
        self.fault("Foreground recorder timed out", &unavailable(detail));
        self.publish_survey_terminal();
        self.publish();
        self.publish_revision();
        failure.map_or(Ok(()), Err)
    }

    fn start_survey(&mut self, id: u64, pressed_at_nanos: u64, held: bool, expected: Option<AudioInput>) -> Result<()> {
        if self.survey.is_some() || self.survey_terminal.is_some() || self.owner.closing.load(Ordering::Acquire) {
            return Err(unavailable("Another silence sample owns the input"));
        }
        let cancelled = guard(&self.owner.mailbox).calibration.as_ref()
            .is_some_and(|sample| sample.id == id && sample.control == Some(CalibrationAction::Cancel));
        if cancelled {
            self.survey_terminal = Some((id, Err(CalibrationFailure::Cancelled)));
            self.publish_survey_terminal();
            return Ok(());
        }
        let requested = self.prefs.configuration()?.input;
        if expected.is_some_and(|input| input != self.config.input || input != requested) || requested != self.config.input {
            return Err(unavailable("Capture settings changed before silence sampling"));
        }
        self.refresh_intent()?;
        if self.input.is_none() && self.intent.enabled { return Err(unavailable("Listening has not admitted its microphone")); }
        self.check_calibration_permission()?;
        if self.policy_silenced == Some(true) { return Err(unavailable("Android has silenced the microphone")); }
        let mut sample = SilenceCalibration::new(pressed_at_nanos, held);
        self.survey = Some(Survey { id, sample, next_progress: Instant::now() });
        self.apply_pending_survey_control();
        if let Some(survey) = &mut self.survey { survey.sample.expire(ns_now()); }
        let terminal = self.survey.as_ref().and_then(|survey| survey.sample.result().cloned());
        if let Some(result) = terminal { self.finish_survey_for(result); }
        if self.survey.is_none() { return Ok(()); }
        if self.input.is_none() {
            if let Err(error) = self.start_input(self.intent.slot.unwrap_or(BufferSlot::Looping), false, true) {
                if self.survey_terminal.is_some() { return Ok(()); }
                let terminal = self.survey.as_ref().and_then(|survey| survey.sample.result().cloned());
                if let Some(result) = terminal { self.finish_survey_for(result); return Ok(()); }
                self.survey = None;
                return Err(error);
            }
        }
        self.update_input_ingress();
        Ok(())
    }

    fn check_calibration_permission(&self) -> Result<()> {
        self.platform.with_env(|env| {
            if !self.platform.permission(env, "android.permission.RECORD_AUDIO")? {
                return Err(unavailable("Microphone permission denied"));
            }
            let app_ops = self.platform.service(env, "appops")?;
            let operation = env.new_string("android:record_audio")?;
            let package = env.new_string(&self.platform.package)?;
            let uid = env.call_static_method("android/os/Process", "myUid", "()I", &[])?.i()?;
            let method = if self.platform.sdk >= 29 { "unsafeCheckOpNoThrow" } else { "checkOpNoThrow" };
            let mode = env.call_method(app_ops, method, "(Ljava/lang/String;ILjava/lang/String;)I",
                &[(&operation).into(), uid.into(), (&package).into()])?.i()?;
            if matches!(mode, 1 | 2) { return Err(unavailable("Android disallows microphone sampling")); }
            Ok(())
        })
    }

    fn control_survey(&mut self, id: u64, action: CalibrationAction) -> Result<()> {
        if self.survey.as_ref().is_none_or(|survey| survey.id != id) { return Ok(()); }
        if matches!(action, CalibrationAction::Cancel) {
            self.finish_survey_for(Err(CalibrationFailure::Cancelled));
            return Ok(());
        }
        if self.check_calibration_permission().is_err() || self.policy_silenced == Some(true) {
            self.finish_survey_for(Err(CalibrationFailure::TimingUnavailable));
            return Ok(());
        }
        {
            let sample = &mut self.survey.as_mut().unwrap().sample;
            match action {
                CalibrationAction::UseTimed => sample.use_timed_sample(),
                CalibrationAction::UseTimedAt { at_nanos } => { if !sample.expire(at_nanos) { sample.use_timed_sample(); } }
                CalibrationAction::Release { at_nanos } => sample.release(at_nanos),
                CalibrationAction::Cancel => unreachable!(),
            }
        }
        if matches!(action, CalibrationAction::Release { .. }) {
            // The sample has the action timestamp before consuming this exact
            // read prefix; its core drops any post-release PCM.
            match self.take_prefix_fence(false).and_then(|fence| self.release_prefix_fence(fence)) {
                Ok(()) => {},
                Err(error) => {
                    self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
                    if matches!(unwrap_reported(&error), Error::Io(_)) && self.active.is_some() {
                        self.interrupt("Settle capture prefix for silence sample", unavailable(error.to_string()), true);
                    }
                    return Err(error);
                }
            }
        }
        if let Some(survey) = &mut self.survey {
            if let Err(error) = survey.sample.process_pending_control() {
                self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
                return Err(error.into());
            }
        }
        Ok(())
    }

    fn apply_pending_survey_control(&mut self) {
        let Some(id) = self.survey.as_ref().map(|survey| survey.id) else { return; };
        let pending = {
            let mut mailbox = guard(&self.owner.mailbox);
            mailbox.calibration.as_mut().filter(|sample| sample.id == id).map(|sample|
                (sample.control.take(), sample.prefix.take(), std::mem::take(&mut sample.failed)))
        };
        let Some((action, prefix, failed)) = pending else { return; };
        if failed { self.finish_survey_for(Err(CalibrationFailure::InvalidPcm)); }
        let previous = self.command_prefix.take();
        self.command_prefix = prefix;
        if let Some(action) = action {
            if let Err(error) = self.control_survey(id, action) { self.fault("Control silence sample", &error); }
        }
        let remaining = self.command_prefix.take();
        if let Err(error) = self.release_prefix_fence(remaining) {
            self.finish_survey_for(Err(CalibrationFailure::InvalidPcm));
            self.fault("Release silence sample prefix", &error);
        }
        self.command_prefix = previous;
    }

    fn release_calibration(&self, id: u64) {
        let prefix = {
            let mut mailbox = guard(&self.owner.mailbox);
            if mailbox.calibration.as_ref().is_some_and(|sample| sample.id == id) {
                mailbox.calibration.take().and_then(|sample| sample.prefix)
            } else { None }
        };
        if let Err(error) = self.release_prefix_fence(prefix) { self.fault("Release calibration admission", &error); }
    }

    fn finish_survey_for(&mut self, result: std::result::Result<CalibrationResult, CalibrationFailure>) {
        if let Some(survey) = self.survey.take() {
            self.survey_terminal = Some((survey.id, result));
            self.update_input_ingress();
        }
    }

    fn publish_survey_terminal(&mut self) {
        if let Some((id, result)) = self.survey_terminal.take() {
            self.release_calibration(id);
            (self.emit)(CaptureEvent::CalibrationFinished { id, result });
        }
    }

    fn stop_idle_survey(&mut self) -> Result<()> {
        if !self.input.as_ref().is_some_and(|input| input.survey) { return Ok(()); }
        self.finish_survey_for(Err(CalibrationFailure::Cancelled));
        let result = self.retire_input(Drain::Known).map(|_| ());
        if let Err(error) = &result {
            self.report("Release silence sampling microphone", error);
            if let Some((_, outcome)) = &mut self.survey_terminal { *outcome = Err(CalibrationFailure::InvalidPcm); }
        }
        self.publish_survey_terminal();
        self.publish();
        result
    }

    fn healthy_microphone(&self) -> bool {
        self.active.is_some() && self.input.as_ref().is_some_and(|input| !input.survey
            && guard(&input.shared.state).ring.status().terminal.is_none())
    }

    fn maintenance_admitted(&self) -> bool {
        let mailbox = guard(&self.owner.mailbox);
        !mailbox.closed && !mailbox.tearing_down && mailbox.service.is_some() && mailbox.service == self.service_instance
            && (self.healthy_microphone() || self.maintenance.as_ref().is_some_and(|(generation, _)| *generation == self.generation))
    }

    fn maintain_retention(&mut self, now: Instant) -> bool {
        if !self.ready || self.persistence_blocked || self.maintenance.as_ref().is_some_and(|(generation, _)| *generation != self.generation) {
            if let Some((_, reply)) = self.maintenance.take() { let _ = reply.send(Err(unavailable("Retention maintenance lost its capture admission"))); }
            return false;
        }
        if self.owner.closing.load(Ordering::Acquire) && self.service_instance.is_some() {
            if let Some((_, reply)) = self.maintenance.take() { let _ = reply.send(Err(unavailable("Retention maintenance Service retired"))); }
            return false;
        }
        let needed = self.stores.iter().any(|store| store.maintenance_needed());
        if !needed {
            if let Some((_, reply)) = self.maintenance.take() { let _ = reply.send(Ok(CaptureReply::Snapshot(self.snapshot()))); }
            self.maintenance_requested = None;
            self.next_maintenance = self.next_sync.max(now);
            return false;
        }
        if !self.maintenance_admitted() {
            if self.maintenance_requested != Some(self.generation) && self.maintenance_declined != Some(self.generation) {
                self.maintenance_requested = Some(self.generation);
                (self.emit)(CaptureEvent::MaintenanceNeeded { generation: self.generation });
            }
            return false;
        }
        if now < self.next_maintenance { return false; }
        // Claim only a bounded durable retirement under this Service's current
        // receipt. Timeout linearizes before this claim or after this one step.
        {
            let mailbox = guard(&self.owner.mailbox);
            if mailbox.tearing_down || mailbox.service != self.service_instance || mailbox.service.is_none() { return false; }
        }
        let slot = self.maintenance_turn % 2;
        self.maintenance_turn = (slot + 1) % 2;
        if self.maintenance_blocked[slot] || !self.stores[slot].maintenance_needed() { return false; }
        match self.stores[slot].maintenance_step() {
            Ok(Maintenance::Progress) => { self.next_maintenance = now; self.publish(); true }
            Ok(Maintenance::Idle) => { self.next_maintenance = now + MAINTENANCE_RETRY; false }
            Ok(Maintenance::Leased) => {
                // Bounded retry only while a counted maintenance/microphone
                // owner exists. It never starts or wakes a microphone.
                self.next_maintenance = now + MAINTENANCE_RETRY;
                false
            }
            Ok(Maintenance::Blocked) => {
                self.maintenance_blocked[slot] = true;
                false
            }
            Err(error) => {
                self.persistence_blocked = true;
                let reply = self.maintenance.take();
                let response = io::Error::new(error.kind(), error.to_string());
                self.interrupt("Retire capture retention", error.into(), true);
                if let Some((_, reply)) = reply { let _ = reply.send(Err(response.into())); }
                true
            }
        }
    }

    fn tick(&mut self) -> bool {
        let now = Instant::now();
        let mut worked = false;
        let terminal = if let Some(survey) = &mut self.survey {
            survey.sample.expire(ns_now());
            if now >= survey.next_progress && survey.sample.running() {
                survey.next_progress = now + Duration::from_millis(100);
                (self.emit)(CaptureEvent::CalibrationProgress { id: survey.id, state: survey.sample.progress() });
            }
            survey.sample.result().cloned()
        } else { None };
        if let Some(result) = terminal { self.finish_survey_for(result); }
        if self.survey_terminal.is_some() {
            if self.input.as_ref().is_some_and(|input| input.survey) {
                if let Err(error) = self.retire_input(Drain::Known) {
                    self.report("Release completed silence sampling microphone", &error);
                    if let Some((_, outcome)) = &mut self.survey_terminal { *outcome = Err(CalibrationFailure::InvalidPcm); }
                }
                self.publish();
            }
            self.publish_survey_terminal();
            worked = true;
        }
        worked |= self.maintain_retention(now);
        self.publish_revision();
        worked
    }

    fn add_observation(&mut self, reason: CaptureInputObservationReason, at: i64, start: Option<i64>) -> Result<ObservationOwner> {
        let token = self.incidents.admit_capture_observation(at, reason, start)?;
        self.evidence.observation(token)
    }

    fn observe_policy(&mut self, shared: &SharedInput) -> Result<()> {
        let (mut changes, error, initial_positive) = {
            let mut state = guard(&shared.state);
            (std::mem::take(&mut state.changes), state.policy_error.take(), state.initial_positive.take())
        };
        if let Some(error) = error { self.fault("Observe Android microphone policy", &error); }
        let is_survey = self.input.as_ref().is_some_and(|input| input.survey);
        if !is_survey {
            if let Some(at) = initial_positive { self.add_observation(CaptureInputObservationReason::PolicySilenced, at, None)?; }
        }
        let mut changed = false;
        while let Some(change) = changes.pop_front() {
            changed |= self.policy_silenced != change.state;
            self.policy_silenced = change.state;
            if is_survey { continue; }
            match change.state {
                Some(true) if !self.policy_episode => {
                    self.policy_episode = true;
                    self.policy_observation = Some(self.add_observation(
                        CaptureInputObservationReason::PolicySilenced, change.wall, Some(change.elapsed),
                    )?);
                }
                Some(false) | None => {
                    if change.state == Some(false) { self.policy_episode = false; }
                    self.finish_policy_episode(if change.state == Some(false) { change.elapsed } else { -1 })?;
                }
                _ => {}
            }
        }
        if changed { self.publish(); }
        Ok(())
    }

    fn finish_policy_episode(&mut self, end: i64) -> Result<()> {
        if let Some(token) = self.policy_observation.take() {
            if self.incidents.end_capture_observation(&token.token, end)? {
                self.evidence.end(&token);
            }
        }
        Ok(())
    }

    fn end_policy(&mut self, end: i64) -> Result<()> {
        self.policy_silenced = None;
        self.policy_episode = false;
        self.finish_policy_episode(end)
    }
}

/// Local reporting provenance, not a replacement for the original typed cause.
/// Native proof and terminal failure semantics are independent of this marker.
#[derive(Debug)]
struct ReportedCleanup(Error);
impl std::fmt::Display for ReportedCleanup {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result { std::fmt::Display::fmt(&self.0, f) }
}
impl std::error::Error for ReportedCleanup {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> { Some(&self.0) }
}
fn reported_cleanup(error: Error) -> Error { Error::Io(io::Error::other(ReportedCleanup(error))) }
fn unwrap_reported(mut error: &Error) -> &Error {
    while let Error::Io(io) = error {
        let Some(reported) = io.get_ref().and_then(|source| source.downcast_ref::<ReportedCleanup>()) else { break; };
        error = &reported.0;
    }
    error
}
fn unreported_diagnostic(error: &Error) -> Option<String> {
    if !std::ptr::eq(error, unwrap_reported(error)) { return None; }
    match error {
        Error::Secondary { primary, secondary } => match (unreported_diagnostic(primary), unreported_diagnostic(secondary)) {
            (Some(first), Some(second)) => Some(format!("{first}; additionally: {second}")),
            (Some(detail), None) | (None, Some(detail)) => Some(detail),
            (None, None) => None,
        },
        Error::PendingJava { primary, exception } => Some(match unreported_diagnostic(primary) {
            Some(primary) => format!("{primary}: {exception}"),
            None => exception.to_string(),
        }),
        _ => Some(error.to_string()),
    }
}

fn unexpected_capture_error(error: &Error) -> bool {
    if !std::ptr::eq(error, unwrap_reported(error)) { return false; }
    match error {
        Error::Io(_) | Error::Invalid(_) => true,
        Error::Unavailable(_) => false,
        Error::Java(error) => !matches!(error, jni::errors::Error::JavaException),
        Error::Secondary { primary, secondary } => unexpected_capture_error(primary) || unexpected_capture_error(secondary),
        Error::PendingJava { primary, exception } => unexpected_capture_error(primary) || !matches!(exception.class.as_deref(),
            Some("java.lang.SecurityException" | "java.lang.IllegalStateException" |
                "java.lang.IllegalArgumentException" | "java.lang.UnsupportedOperationException")),
    }
}

fn retain_error(primary: &mut Option<Error>, result: Result<()>) {
    if let Err(error) = result {
        *primary = Some(match primary.take() {
            Some(first) => Error::Secondary { primary: Box::new(first), secondary: Box::new(error) },
            None => error,
        });
    }
}

const POLICY_CAPACITY: usize = 64;

fn record_policy(state: &mut ReaderState, next: Option<bool>, at: i64, elapsed: i64) {
    if state.policy_sealed { return; }
    if next == Some(true) { state.positive_seen = true; }
    state.policy_version = state.policy_version.saturating_add(1);
    if state.policy == next { return; }
    if state.changes.len() == POLICY_CAPACITY {
        state.policy = None;
        state.policy_sealed = true;
        state.policy_error = Some(unavailable("Microphone policy observation capacity exhausted"));
        state.changes.push_back(PolicyChange { state: None, wall: at, elapsed });
    } else {
        state.policy = next;
        state.changes.push_back(PolicyChange { state: next, wall: at, elapsed });
    }
}

struct CallbackOwner { shared: Weak<SharedInput>, session: i32 }
#[derive(Default)]
struct CallbackRegistry { next: i64, owners: BTreeMap<i64, CallbackOwner> }
fn callbacks() -> &'static Mutex<CallbackRegistry> {
    static CALLBACKS: OnceLock<Mutex<CallbackRegistry>> = OnceLock::new();
    CALLBACKS.get_or_init(|| Mutex::new(CallbackRegistry::default()))
}

struct PolicyBinding {
    token: i64,
    platform: Arc<Platform>,
    access: Option<InputPolicyAccess>,
    callback: GlobalRef,
    shared: Weak<SharedInput>,
    live: bool,
}

#[derive(Default)]
struct PolicySlot { retired: bool, closing: bool, complete: bool, binding: Option<PolicyBinding> }
#[derive(Default)]
struct PolicyOwner { slot: Mutex<PolicySlot>, completed: Condvar }
impl PolicyOwner {
    fn install(&self, mut binding: PolicyBinding) -> Result<()> {
        let mut slot = guard(&self.slot);
        if slot.retired {
            drop(slot);
            return binding.close();
        }
        if slot.binding.is_some() { return Err(invalid("Duplicate microphone policy owner")); }
        slot.binding = Some(binding);
        Ok(())
    }

    fn close(&self) -> Result<()> {
        let binding = {
            let mut slot = guard(&self.slot);
            slot.retired = true;
            while slot.closing && !slot.complete {
                slot = self.completed.wait(slot).unwrap_or_else(|e| e.into_inner());
            }
            if slot.complete { return Ok(()); }
            slot.closing = true;
            slot.binding.take()
        };
        // The slot lock is gone before unregister, callback registry access,
        // exception restoration, or destruction of the counted policy permit.
        struct Completion<'a>(&'a PolicyOwner);
        impl Drop for Completion<'_> {
            fn drop(&mut self) {
                let mut slot = guard(&self.0.slot);
                slot.complete = true;
                slot.closing = false;
                drop(slot);
                self.0.completed.notify_all();
            }
        }
        let _completion = Completion(self);
        match binding { Some(mut binding) => binding.close(), None => Ok(()) }
    }
}

impl PolicyBinding {
    fn register(platform: Arc<Platform>, microphone: &Microphone, shared: &Arc<SharedInput>) -> Result<Self> {
        let access = microphone.policy_access()?;
        let session = platform.with_env(|env| Ok(env.call_method(access.recording_object().as_obj(), "getAudioSessionId", "()I", &[])?.i()?))?;
        if session <= 0 { return Err(unavailable("Microphone audio session unavailable")); }
        let token = {
            let mut owners = guard(callbacks());
            owners.next = owners.next.checked_add(1).ok_or_else(|| invalid("Microphone callback token exhausted"))?;
            let token = owners.next;
            owners.owners.insert(token, CallbackOwner { shared: Arc::downgrade(shared), session });
            token
        };
        let objects = platform.with_env(|env| {
            let class = platform.class(env, "app.smallthingz.reverb.NativeRecordingCallback")?;
            let callback = env.new_object(class, "(J)V", &[token.into()])?;
            let class = platform.class(env, "app.smallthingz.reverb.NativeExecutor")?;
            let executor = env.new_object(class, "()V", &[])?;
            let callback = crate::bridge::global(env, &callback)?;
            let executor = crate::bridge::global(env, &executor)?;
            Ok((callback, executor))
        });
        let (callback, executor) = match objects {
            Ok(value) => value,
            Err(error) => { guard(callbacks()).owners.remove(&token); return Err(error); }
        };
        let mut binding = Self { token, platform, access: Some(access), callback, shared: Arc::downgrade(shared), live: true };
        let registration = binding.platform.with_env(|env| {
            env.call_method(binding.access.as_ref().unwrap().recording_object().as_obj(), "registerAudioRecordingCallback",
                "(Ljava/util/concurrent/Executor;Landroid/media/AudioManager$AudioRecordingCallback;)V",
                &[executor.as_obj().into(), binding.callback.as_obj().into()])?;
            Ok(())
        });
        if let Err(error) = registration {
            let mut primary = Some(error);
            retain_error(&mut primary, binding.close());
            return Err(primary.unwrap());
        }
        Ok(binding)
    }

    fn close(&mut self) -> Result<()> {
        if !self.live { return Ok(()); }
        self.live = false;
        // A local permit drops on EVERY return/panic, even if this retired
        // binding is retained. No raw AudioRecord call outlives this permit.
        let access = self.access.take().ok_or_else(|| invalid("Live microphone policy lost its native permit"))?;
        guard(callbacks()).owners.remove(&self.token);
        if let Some(shared) = self.shared.upgrade() { guard(&shared.state).policy_sealed = true; }
        // Terminal cleanup must execute even with a caller-owned pending Java
        // throwable; restore that exact throwable after our one unregister.
        let mut env = self.platform.vm.attach_current_thread()?;
        let saved = crate::bridge::take_exception(&mut env);
        // Saving can fail AFTER clearing. Do not skip terminal unregister when
        // a fresh probe proves JNI usable, nor call over an uncleared throwable.
        let ready = if saved.is_ok() { Ok(true) } else { env.exception_check().map(|pending| !pending).map_err(Error::from) };
        let (original, mut error) = match saved { Ok(original) => (original, None), Err(error) => (None, Some(error)) };
        match ready {
            Ok(true) => {
                let result = env.call_method(access.recording_object().as_obj(), "unregisterAudioRecordingCallback",
                    "(Landroid/media/AudioManager$AudioRecordingCallback;)V", &[self.callback.as_obj().into()])
                    .map(|_| ()).map_err(Error::from);
                retain_error(&mut error, crate::bridge::normalize_pending(&mut env, result));
            }
            Ok(false) => retain_error(&mut error, Err(unavailable("Policy unregister could not clear caller's Java throwable"))),
            Err(problem) => retain_error(&mut error, Err(problem)),
        }
        if let Some(throwable) = original {
            retain_error(&mut error, env.throw(&*throwable).map_err(Error::from));
        }
        error.map_or(Ok(()), Err)
    }
}

impl Drop for PolicyBinding {
    fn drop(&mut self) {
        let _ = crate::process_errors::guard("Drop microphone policy subscription", || {
            if let Err(error) = self.close() { crate::report_unexpected(&format!("Microphone policy release: {error}")); }
        });
    }
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeExecutor_execute(
    mut env: JNIEnv<'_>, _executor: JObject<'_>, runnable: JObject<'_>,
) {
    // AudioRecord's framework callback copies witnesses on the callback's
    // dispatch thread. Neither the executor nor the callback does disk work.
    crate::entry(&mut env, "microphone policy executor", |env| {
        env.call_method(runnable, "run", "()V", &[])?;
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeRecordingCallback_onRecordingConfigChanged(
    mut env: JNIEnv<'_>, callback: JObject<'_>, configs: JObject<'_>,
) {
    let at = wall_ms();
    let elapsed = elapsed_ms();
    crate::entry(&mut env, "microphone policy callback identity", |env| {
        let token = env.get_field(callback, "token", "J")?.j()?;
        let owned = {
            let registry = guard(callbacks());
            registry.owners.get(&token).and_then(|owner| owner.shared.upgrade().map(|input| (input, owner.session)))
        };
        let Some((input, session)) = owned else { return Ok(()); };
        let state = env.with_local_frame(8, |env| -> Result<Option<bool>> {
            if configs.is_null() { return Ok(None); }
            let count = env.call_method(&configs, "size", "()I", &[])?.i()?;
            let mut found = None;
            for i in 0..count {
                let config = env.call_method(&configs, "get", "(I)Ljava/lang/Object;", &[i.into()])?.l()?;
                let config = env.auto_local(config);
                if env.call_method(&*config, "getClientAudioSessionId", "()I", &[])?.i()? == session {
                    if found.is_some() { return Ok(None); }
                    found = Some(env.call_method(&*config, "isClientSilenced", "()Z", &[])?.z()?);
                }
            }
            Ok(found)
        });
        let state = state.map_err(|error| unavailable(crate::bridge::describe_failure(env, "read microphone policy", &error)));
        let mut reader = guard(&input.state);
        if !reader.policy_sealed {
            match state {
                Ok(value) => record_policy(&mut reader, value, at, elapsed),
                Err(error) => {
                    record_policy(&mut reader, None, at, elapsed);
                    reader.policy_sealed = true;
                    reader.policy_error = Some(error);
                }
            }
        }
        drop(reader);
        kick(&input.wake);
        Ok(())
    });
}

//! Process transport, exact callback authority, and a dedicated native output actor.
//! Window callbacks never decode PCM, touch AudioTrack or wait for a device owner.
mod controls;
mod grains;
mod notice;
mod output;
mod source;
mod actor;
use actor::Actor;

use crate::{bridge::{self, Error, Result}, dispatch, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jint, jobject}};
use reverb_core::{audio::wav::PeakPass, storage::{self, Library, RangeLease, Recording}};
use reverb_ui::{self as ui, Edge, Playback, PreviewPhase, PreviewState, RecordingId, Selection, Timeline, Update, Waveform};
use source::{Asset, Bounds, Job};
use output::{Output, Release};
use std::{collections::VecDeque, io, sync::{Arc, Condvar, Mutex, OnceLock, Weak,
    atomic::{AtomicBool, AtomicI64, Ordering}}, thread, time::{Duration, Instant}};

pub use notice::{consume_open, open_pending_intent};

type Callback = dyn Fn(i64, Update) + Send + Sync;
const START_TIMEOUT: Duration = Duration::from_secs(15);
const PAUSED_TIMEOUT: Duration = Duration::from_secs(60);
const PROGRESS: Duration = Duration::from_millis(40);

fn unavailable(s: &'static str) -> Error { Error::Unavailable(s.into()) }
fn lock<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> { m.lock().unwrap_or_else(|e| e.into_inner()) }

/// Positive opaque cookies, with a fresh process prefix so saved system intents
/// cannot match an unrelated service after process death.
fn token() -> i64 {
    static NEXT: OnceLock<AtomicI64> = OnceLock::new();
    let next = NEXT.get_or_init(|| {
        use std::io::Read;
        let mut seed = [0; 8];
        if std::fs::File::open("/dev/urandom").and_then(|mut f| f.read_exact(&mut seed)).is_err() {
            seed = (std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                .unwrap_or_default().as_nanos() as u64 ^ u64::from(std::process::id())).to_ne_bytes();
        }
        AtomicI64::new((i64::from_ne_bytes(seed) & 0x3fff_ffff_fff0_0000) + 1)
    });
    next.fetch_add(1, Ordering::Relaxed)
}
#[derive(Clone, Default)]
struct Cancel(Arc<AtomicBool>);
impl Cancel {
    fn revoke(&self) { self.0.store(true, Ordering::Release); }
    fn alive(&self) -> bool { !self.0.load(Ordering::Acquire) }
    fn check(&self) -> io::Result<()> {
        if self.alive() { Ok(()) } else { Err(io::Error::new(io::ErrorKind::Interrupted, "retired playback operation")) }
    }
}

#[derive(Clone)]
pub enum PreviewSource {
    Recording { library: Arc<Library>, selected: Recording },
    Buffer(Arc<RangeLease>),
}
impl PreviewSource {
    fn saved(&self) -> Option<&Recording> {
        match self { Self::Recording { selected, .. } => Some(selected), Self::Buffer(_) => None }
    }
    fn provider(&self) -> bool { self.saved().is_some_and(|r| r.key.storage != storage::StorageType::File) }
    fn matches(&self, target: &Timeline) -> bool {
        match (self, target) {
            (Self::Recording { selected, .. }, Timeline::Recording(id)) => &recording_id(selected) == id,
            (Self::Buffer(_), Timeline::Buffer { .. }) => true,
            _ => false,
        }
    }
}
fn recording_id(recording: &Recording) -> RecordingId {
    RecordingId { id: recording.key.id.clone(), revision: recording.identity.clone() }
}
fn same_recording(a: &Recording, b: &Recording) -> bool {
    a.key == b.key && !a.identity.is_empty() && a.identity == b.identity && a.size_bytes == b.size_bytes &&
        a.missing_since_ms.is_none() && b.missing_since_ms.is_none()
}
fn same_input(a: &PreviewSource, b: &PreviewSource) -> bool {
    match (a, b) {
        (PreviewSource::Recording { selected: a, .. }, PreviewSource::Recording { selected: b, .. }) => same_recording(a,b),
        (PreviewSource::Buffer(a), PreviewSource::Buffer(b)) => Arc::ptr_eq(a,b),
        _ => false,
    }
}

#[derive(Clone, Copy, Debug)]
pub enum RecordingCommand { Prepare, Play, Pause, Toggle, Seek(f64), Stop }
#[derive(Clone, Copy)]
pub(super) enum Control { Play, Pause, Stop, SeekMillis(i64), Noisy, FocusLoss }

#[derive(Clone)]
struct PreviewKey { epoch: i64, window: i64, view: i64, target: Timeline, gesture: Option<u64>, permit: Cancel, queue: Cancel }
/// A row attachment is independent of the process transport. A same-ID Play
/// creates a new attachment even when the healthy service/decoder is reused.
#[derive(Clone, Copy, PartialEq, Eq)]
struct DetailKey { window: i64, view: i64 }
#[derive(Clone, Copy, PartialEq, Eq)]
enum DetailOwner { Passive(i64), Ordinary { instance: i64, generation: i64, source: i64 } }
#[derive(Clone, Copy, PartialEq, Eq)]
struct DetailProof { key: DetailKey, owner: DetailOwner }
#[derive(Clone)]
struct PlayingSource { tag: i64, selected: Recording }
#[derive(Clone)]
struct Authority {
    instance: i64, generation: i64, id: RecordingId, focus: Option<i64>, permit: Cancel, wants: bool,
    /// Published only after the actor's native output has successfully started.
    /// Revocation is immediate via permit/wants; replacing a permit clears this.
    playing: Option<PlayingSource>,
}

/// One Library opening's observation of the already-playing process owner.
/// This is metadata and an opaque authority witness, never a source/track owner.
/// Library retains it in its existing opening receipt and must not recapture on
/// refresh. UI interaction/row visibility/mutation eligibility remain its gates.
#[derive(Clone)]
pub struct PlayingRestoreProof {
    instance: i64, generation: i64, source: i64, serial: i64,
    permit: Cancel, selected: Recording,
}
impl PlayingRestoreProof {
    pub fn selected(&self) -> &Recording { &self.selected }
}
struct Gate {
    window: i64, visible: bool,
    view: i64, target: Option<RecordingId>, detail: Option<DetailProof>,
    preview: Option<PreviewKey>, preview_epoch: i64, jog: Option<(f64, Selection)>, preview_format: Option<storage::ExportFormat>,
    authority: Option<Authority>, pending: Option<notice::Bootstrap>,
    /// A delivered onStartCommand can be between promotion and actor adoption.
    service: Option<(i64, i32)>,
    serial: i64,
}
impl Gate {
    fn playing_source(&self) -> Option<(&Authority, &PlayingSource)> {
        if self.pending.is_some() { return None; }
        let authority = self.authority.as_ref()?;
        if !authority.wants || !authority.permit.alive() ||
            self.service.is_none_or(|service| service.0 != authority.instance) { return None; }
        let source = authority.playing.as_ref()?;
        if authority.id != recording_id(&source.selected) || source.selected.missing_since_ms.is_some() { return None; }
        Some((authority, source))
    }
    fn detail_key_live(&self, key: DetailKey, id: &RecordingId) -> bool {
        self.visible && self.window == key.window && self.view == key.view && self.target.as_ref() == Some(id)
    }
    fn detail_live(&self, proof: DetailProof, id: &RecordingId) -> bool {
        self.detail_key_live(proof.key, id) && self.detail == Some(proof) && match proof.owner {
            DetailOwner::Passive(_) => true,
            DetailOwner::Ordinary { instance, generation, .. } => self.authority.as_ref()
                .is_some_and(|a| a.instance == instance && a.generation == generation && &a.id == id),
        }
    }
    fn preview_detail_live(&self, window: i64, view: i64, state: &PreviewState) -> bool {
        match &state.target {
            Timeline::Recording(id) => self.detail_key_live(DetailKey { window, view }, id),
            Timeline::Buffer { .. } => true,
        }
    }
    fn revoke_preview(&mut self) {
        if let Some(key) = self.preview.take() { key.permit.revoke(); key.queue.revoke(); }
        self.preview_epoch = token();
        self.jog = None;
        self.preview_format = None;
    }
    fn preview_live(&self, key: &PreviewKey) -> bool {
        self.window == key.window && self.visible && key.permit.alive() &&
            self.preview.as_ref().is_some_and(|live| live.epoch == key.epoch)
    }
    fn queue_live(&self, key: &PreviewKey) -> bool {
        self.preview_live(key) && key.queue.alive() && self.preview.as_ref()
            .is_some_and(|p| Arc::ptr_eq(&p.queue.0, &key.queue.0))
    }
}
impl Default for Gate {
    fn default() -> Self { Self { window: 0, visible: false, view: 0, target: None, detail: None, preview: None,
        preview_epoch: 0, jog: None, preview_format: None, authority: None, pending: None, service: None, serial: 0 } }
}
#[derive(Clone)]
enum UiProof { Recording(DetailProof), Peaks(i64, Cancel), Preview(i64, Cancel, i64), Stopped(i64, i64), Window }
struct Shared {
    platform: Arc<Platform>, callback: Arc<Callback>,
    gate: Mutex<Gate>, inbox: Mutex<VecDeque<Event>>, wake: Condvar,
    // Coalesce progress by kind until the main looper consumes it. A blocked
    // UI does not accumulate thousands of queued audio callbacks.
    updates: Mutex<[Option<(i64, UiProof, Update)>; 3]>,
    posted: AtomicBool,
}
impl Shared {
    fn send(&self, event: Event) {
        let mut queue = lock(&self.inbox);
        match (&event, queue.back_mut()) {
            (Event::Preview { key, phase: PreviewPhase::Jog { .. }, .. },
                Some(last @ Event::Preview { .. })) if matches!(&*last, Event::Preview { key: old, phase: PreviewPhase::Jog { .. }, .. } if old.epoch == key.epoch) => *last = event,
            _ => queue.push_back(event),
        }
        self.wake.notify_one();
    }
    fn publish(self: &Arc<Self>, window: i64, proof: UiProof, update: Update) {
        if window <= 0 { return; }
        let index = match &proof { UiProof::Recording(_) => 0, UiProof::Preview(..) | UiProof::Stopped(..) => 1, UiProof::Peaks(..) | UiProof::Window => 2 };
        lock(&self.updates)[index] = Some((window, proof, update));
        if self.posted.swap(true, Ordering::AcqRel) { return; }
        let weak = Arc::downgrade(self);
        if let Err(e) = self.platform.with_env(|env| {
            dispatch::post(&self.platform, env, 0, move |_| {
                let Some(shared) = weak.upgrade() else { return Ok(()); };
                shared.posted.store(false, Ordering::Release);
                let pending = std::mem::take(&mut *lock(&shared.updates));
                for (window, proof, update) in pending.into_iter().flatten() {
                    let accepted = {
                        let gate = lock(&shared.gate);
                        gate.window == window && match proof {
                            UiProof::Window => true,
                            UiProof::Recording(proof) => matches!(&update, Update::Playback(p) if gate.detail_live(proof, &p.target)),
                            UiProof::Peaks(view, ref permit) => view == gate.view && permit.alive(),
                            UiProof::Preview(epoch, ref queue, view) => epoch == gate.preview_epoch &&
                                gate.preview.as_ref().is_some_and(|p| Arc::ptr_eq(&queue.0, &p.queue.0)) &&
                                matches!(&update, Update::Preview(p) if gate.preview_detail_live(window, view, p) &&
                                    (!p.playing || (gate.visible && queue.alive()))),
                            UiProof::Stopped(epoch, view) => epoch == gate.preview_epoch && gate.preview.is_none() &&
                                matches!(&update, Update::Preview(p) if gate.preview_detail_live(window, view, p)),
                        }
                    };
                    if accepted { (shared.callback)(window, update); }
                }
                Ok(())
            })?;
            Ok(())
        }) {
            self.posted.store(false, Ordering::Release);
            crate::report_unexpected(&format!("playback UI delivery: {e}"));
        }
    }
}
static RUNTIME: OnceLock<Weak<Shared>> = OnceLock::new();
fn runtime() -> Option<Arc<Shared>> { RUNTIME.get()?.upgrade() }

/// Capture synchronously at LibraryVisible's false-to-true edge. Neither a
/// pending Play nor a paused/preparing decoder is a playing restore candidate.
pub fn playing_restore_snapshot() -> Option<PlayingRestoreProof> {
    let shared = runtime()?;
    let gate = lock(&shared.gate);
    let (authority, source) = gate.playing_source()?;
    Some(PlayingRestoreProof {
        instance: authority.instance, generation: authority.generation, source: source.tag, serial: gate.serial,
        permit: authority.permit.clone(), selected: source.selected.clone(),
    })
}

/// Recheck at accepted-row publication AND immediately before its main-thread UI
/// delivery. This never starts, seeks, prepares, or attaches a player. The UI's
/// existing passive expansion may attach once after its own opening/row guards.
pub fn playing_restore_current(proof: &PlayingRestoreProof) -> bool {
    let Some(shared) = runtime() else { return false; };
    let gate = lock(&shared.gate);
    if gate.serial != proof.serial { return false; }
    let Some((authority, source)) = gate.playing_source() else { return false; };
    authority.instance == proof.instance && authority.generation == proof.generation && source.tag == proof.source &&
        Arc::ptr_eq(&authority.permit.0, &proof.permit.0) && same_recording(&source.selected, &proof.selected)
}

#[derive(Clone)]
pub struct PlaybackRuntime(Arc<Shared>);
impl PlaybackRuntime {
    pub fn new(platform: Arc<Platform>, callback: impl Fn(i64, Update) + Send + Sync + 'static) -> Result<Self> {
        if RUNTIME.get().is_some() { return Err(unavailable("playback already initialized")); }
        let shared = Arc::new(Shared { platform, callback: Arc::new(callback), gate: Mutex::new(Gate::default()),
            inbox: Mutex::new(VecDeque::new()), wake: Condvar::new(), updates: Default::default(), posted: AtomicBool::new(false) });
        let actor = Actor::new(shared.clone())?;
        thread::Builder::new().name("reverb-playback".into()).spawn(move || actor.run())?;
        RUNTIME.set(Arc::downgrade(&shared)).map_err(|_| unavailable("playback already initialized"))?;
        Ok(Self(shared))
    }

    pub fn window(&self, generation: i64, visible: bool) -> Result<()> {
        let mut gate = lock(&self.0.gate);
        if generation <= 0 || (!visible && generation != gate.window) { return Ok(()); }
        if generation == gate.window && gate.visible == visible { return Ok(()); }
        gate.view = token();
        gate.detail = None;
        if generation != gate.window { gate.target = None; }
        gate.window = generation;
        gate.visible = visible;
        gate.revoke_preview();
        self.0.send(Event::Window);
        Ok(())
    }

    pub fn stop_preview(&self, window: i64) -> Result<()> {
        let mut gate = lock(&self.0.gate);
        if window != gate.window { return Ok(()); }
        gate.revoke_preview();
        self.0.send(Event::Window);
        Ok(())
    }

    fn admit_detail(&self, window: i64, id: &RecordingId) -> Option<DetailKey> {
        let mut gate = lock(&self.0.gate);
        if window <= 0 || gate.window != window || !gate.visible { return None; }
        gate.view = token();
        gate.detail = None;
        gate.target = Some(id.clone());
        Some(DetailKey { window, view: gate.view })
    }

    pub fn recording(&self, window: i64, library: Arc<Library>, selected: Recording, op: RecordingCommand) -> Result<()> {
        self.recording_admitted(window, library, selected, op, None)
    }

    fn recording_admitted(&self, window: i64, library: Arc<Library>, selected: Recording, mut op: RecordingCommand,
        admitted: Option<DetailKey>) -> Result<()> {
        let id = recording_id(&selected);
        if id.id.is_empty() || id.revision.is_empty() || selected.missing_since_ms.is_some() {
            return Err(Error::Invalid("playback requires a current selected recording".into()));
        }
        let mut gate = lock(&self.0.gate);
        // Process mutation terminals may revoke an exact playing selection after their
        // window closed. They do not acquire authority to start or seek it.
        let process_stop = matches!(op, RecordingCommand::Stop) && window == 0;
        if !process_stop && (window <= 0 || gate.window != window) { return Ok(()); }
        if matches!(op, RecordingCommand::Toggle) && gate.authority.as_ref().is_some_and(|a| a.id == id && a.wants) {
            op = RecordingCommand::Pause;
        }
        if !process_stop {
            if let Some(key) = admitted {
                if !gate.detail_key_live(key, &id) { return Ok(()); }
            } else if gate.target.as_ref() != Some(&id) || matches!(op, RecordingCommand::Prepare | RecordingCommand::Play | RecordingCommand::Toggle) {
                // Synchronous ingress retires queued row callbacks before this
                // same-ID successor waits for any actor, provider or FGS work.
                gate.view = token();
                gate.detail = None;
            }
            gate.target = Some(id.clone());
        }
        if matches!(op, RecordingCommand::Pause | RecordingCommand::Stop | RecordingCommand::Seek(_)) {
            let conflicts = gate.preview.as_ref().is_some_and(|p| p.target == Timeline::Recording(id.clone())) ||
                matches!(op, RecordingCommand::Play | RecordingCommand::Toggle);
            if conflicts { gate.revoke_preview(); }
            if let Some(owner) = gate.authority.as_ref().filter(|owner| owner.id == id || matches!(op, RecordingCommand::Play | RecordingCommand::Toggle)) {
                owner.permit.revoke();
            }
        }
        if !matches!(op, RecordingCommand::Prepare) &&
            (matches!(op, RecordingCommand::Play | RecordingCommand::Toggle) ||
             gate.authority.as_ref().is_some_and(|a| a.id == id) || gate.pending.as_ref().and_then(|p|p.input.saved()).is_some_and(|r|recording_id(r)==id)) {
            gate.serial = token();
        }
        if matches!(op, RecordingCommand::Pause | RecordingCommand::Stop) {
            if gate.pending.as_ref().and_then(|p| p.input.saved()).is_some_and(|r| recording_id(r) == id) { gate.pending = None; }
            if let Some(a) = gate.authority.as_mut().filter(|a| a.id == id) { a.wants = false; }
        }
        self.0.send(Event::Recording { window, view: gate.view, serial: gate.serial, input: PreviewSource::Recording { library, selected }, op });
        Ok(())
    }

    pub fn preview(&self, window: i64, target: Timeline, input: PreviewSource, selection: Selection, phase: PreviewPhase) -> Result<()> {
        self.preview_with_output(window, target, input, selection, phase, storage::ExportFormat::Wav)
    }

    /// Pass the current configured export codec here for inline trim so audition
    /// and Save use the same source-frame rounding.
    pub fn preview_with_output(&self, window: i64, target: Timeline, input: PreviewSource, selection: Selection,
        phase: PreviewPhase, output: storage::ExportFormat) -> Result<()> {
        let mut gate = lock(&self.0.gate);
        if gate.window != window { return Ok(()); }
        if matches!(phase, PreviewPhase::Stop) {
            if gate.preview.as_ref().is_some_and(|p| p.target == target) {
                gate.revoke_preview();
                self.0.send(Event::Window);
            }
            return Ok(());
        }
        if !gate.visible || !input.matches(&target) { return Ok(()); }
        let gesture = match phase {
            PreviewPhase::Begin { gesture, .. } | PreviewPhase::Jog { gesture, .. } | PreviewPhase::End { gesture, .. } => Some(gesture),
            _ => None,
        };
        let key = match phase {
            PreviewPhase::Begin { .. } | PreviewPhase::Toggle | PreviewPhase::Audition => {
                if matches!(phase, PreviewPhase::Audition) && !matches!(target, Timeline::Buffer { .. }) { return Ok(()); }
                gate.revoke_preview();
                let key = PreviewKey { window, view: gate.view, epoch: gate.preview_epoch, target, gesture, permit: Cancel::default(), queue: Cancel::default() };
                gate.preview = Some(key.clone());
                gate.jog = Some((0., selection));
                gate.preview_format = Some(output);
                key
            }
            PreviewPhase::Jog { source_seconds_per_second, .. } => {
                let Some(prior) = gate.preview.as_ref().filter(|p| p.target == target && p.gesture == gesture).cloned()
                    else { return Ok(()); };
                let rate = source_seconds_per_second;
                let reset = gate.preview_format != Some(output) || gate.jog.is_some_and(|(last, bounds)| {
                    (rate.is_finite() && rate != 0. && last != 0. && rate.signum() != last.signum()) ||
                    selection.start > bounds.start || selection.end < bounds.end
                });
                let sign = if rate.is_finite() && rate != 0. { rate } else { gate.jog.map_or(0., |(r, _)| r) };
                gate.jog = Some((sign, selection));
                gate.preview_format = Some(output);
                if reset {
                    prior.queue.revoke();
                    let key = PreviewKey { queue: Cancel::default(), ..prior };
                    gate.preview = Some(key.clone());
                    key
                } else { prior }
            }
            PreviewPhase::End { cancelled: true, .. } => {
                if gate.preview.as_ref().is_some_and(|p| p.target == target && p.gesture == gesture) {
                    gate.revoke_preview();
                    self.0.send(Event::Window);
                }
                return Ok(());
            }
            PreviewPhase::End { .. } => {
                let Some(key) = gate.preview.as_ref().filter(|p| p.target == target && p.gesture == gesture).cloned()
                    else { return Ok(()); };
                key.queue.revoke();
                let key = PreviewKey { gesture: None, queue: Cancel::default(), ..key };
                gate.preview = Some(key.clone());
                key
            }
            PreviewPhase::Stop => return Ok(()),
        };
        self.0.send(Event::Preview { key, input, selection, phase, output, received: Instant::now() });
        Ok(())
    }

    pub fn load_waveform(&self, window: i64, target: Timeline, input: PreviewSource) -> Result<()> {
        let gate = lock(&self.0.gate);
        if gate.window == window && input.matches(&target) {
            self.0.send(Event::Waveform { window, view: gate.view, target, input });
        }
        Ok(())
    }
}

pub(super) fn control(cookie: i64, command: Control) {
    let Some(shared) = runtime() else { return; };
    let mut gate = lock(&shared.gate);
    if let Some(owner) = gate.authority.as_ref().filter(|o| match command {
        Control::FocusLoss => o.focus == Some(cookie),
        _ => o.generation == cookie,
    }).cloned() {
        owner.permit.revoke();
        if matches!(command, Control::Pause | Control::Stop | Control::Noisy | Control::FocusLoss) {
            if let Some(a) = gate.authority.as_mut() { a.wants = false; }
            if gate.pending.as_ref().and_then(|p| p.input.saved()).is_some_and(|r| recording_id(r) == owner.id) { gate.pending = None; }
        }
        if gate.preview.as_ref().is_some_and(|p| p.target == Timeline::Recording(owner.id.clone())) { gate.revoke_preview(); }
        gate.serial = token();
        shared.send(Event::Control { instance: owner.instance, generation: owner.generation, serial: gate.serial, command });
    } else if matches!(command, Control::Noisy) && gate.preview.as_ref().is_some_and(|p| p.epoch == cookie) {
        gate.revoke_preview();
        shared.send(Event::Window);
    }
}

#[derive(Clone, Copy)]
enum OpenKind { Ordinary, Passive, Preview }
#[derive(Clone, Copy, PartialEq, Eq)]
enum ReadKind { Ordinary, Preview }
enum Event {
    Window,
    Recording { window: i64, view: i64, serial: i64, input: PreviewSource, op: RecordingCommand },
    Preview { key: PreviewKey, input: PreviewSource, selection: Selection, phase: PreviewPhase, output: storage::ExportFormat, received: Instant },
    Waveform { window: i64, view: i64, target: Timeline, input: PreviewSource },
    Peaks { window: i64, view: i64, target: Timeline, waveform: Waveform, detail: bool, permit: Cancel },
    Opened { kind: OpenKind, tag: i64, result: io::Result<Asset> },
    Rendered { kind: ReadKind, tag: i64, job: Job, result: io::Result<Vec<[f32; 2]>> },
    Configured { kind: ReadKind, tag: i64, result: Result<Output> },
    ServiceStart(notice::Delivery),
    ServiceGone(i64),
    Control { instance: i64, generation: i64, serial: i64, command: Control },
    Rename { before: Recording, after: Recording },
    Memory(i32),
}

/// One running and one replaceable pending operation per lane. A hung provider
/// does not consume open lanes for native FILE, block quiet, or spawn extra workers.
type Work = Box<dyn FnOnce() + Send>;
struct LaneSlot { work: Option<Work>, stopped: bool }
struct Lane(Arc<(Mutex<LaneSlot>, Condvar)>);
impl Lane {
    fn new(name: &str) -> Result<Self> {
        let shared = Arc::new((Mutex::new(LaneSlot { work: None, stopped: false }), Condvar::new()));
        let worker = shared.clone();
        thread::Builder::new().name(name.into()).spawn(move || loop {
            let (slot, wake) = &*worker;
            let work = {
                let mut waiting = lock(slot);
                while waiting.work.is_none() && !waiting.stopped { waiting = wake.wait(waiting).unwrap_or_else(|e| e.into_inner()); }
                if waiting.stopped { break; }
                waiting.work.take()
            };
            if let Some(work) = work { crate::process_errors::guard("playback IO task", work); }
        })?;
        Ok(Self(shared))
    }
    fn start(&self, work: impl FnOnce() + Send + 'static) {
        // May hold a last decoder/lease owner; drop displaced jobs on the process
        // IO retirement lane rather than the caller that must silence AudioTrack.
        let (slot, wake) = &*self.0;
        let displaced = lock(slot).work.replace(Box::new(work));
        if let Some(displaced) = displaced { output::dispose(displaced); }
        wake.notify_one();
    }
}
impl Drop for Lane {
    fn drop(&mut self) {
        let (slot, wake) = &*self.0;
        let retired = { let mut slot = lock(slot); slot.stopped = true; slot.work.take() };
        wake.notify_one();
        if let Some(retired) = retired { output::dispose(retired); }
    }
}

static FACADE: OnceLock<(PlaybackRuntime, Arc<Library>)> = OnceLock::new();
static INITIALIZE: Mutex<()> = Mutex::new(());
pub fn initialize(platform: Arc<Platform>, library: Arc<Library>) -> Result<()> {
    let _initialization = lock(&INITIALIZE);
    if let Some((_, current)) = FACADE.get() {
        return if Arc::ptr_eq(current, &library) { Ok(()) } else { Err(unavailable("playback library owner changed")) };
    }
    let runtime = PlaybackRuntime::new(platform.clone(), move |window, update| {
        // Shared::publish already executes on main and checks authority here.
        // Do not add another unguarded Window::publish queue.
        if let Some(host) = crate::window::get(window) {
            if let Err(error) = platform.with_env(|env| host.update(env, update)) {
                crate::report_unexpected(&format!("playback window update: {error}"));
            }
        }
    })?;
    FACADE.set((runtime, library)).map_err(|_| unavailable("playback singleton already installed"))?;
    let platform = facade()?.0.0.platform.clone();
    platform.with_env(|env| {
        dispatch::post(&platform, env, 0, |_| {
            if let Some(window) = crate::window::all().into_iter().filter(|w| w.accepts_input()).max_by_key(|w| w.token) {
                host(window.token, true)?;
            }
            Ok(())
        })?;
        Ok(())
    })
}
fn facade() -> Result<&'static (PlaybackRuntime, Arc<Library>)> {
    FACADE.get().ok_or_else(|| unavailable("Playback is still initializing"))
}
pub fn host(window: i64, visible: bool) -> Result<()> {
    if let Some((runtime, _)) = FACADE.get() { runtime.window(window, visible)?; }
    Ok(())
}
pub fn detach(window: i64) -> Result<()> { host(window, false) }
pub fn trim_memory(level: i32) -> Result<()> {
    if let Some(shared) = runtime() { shared.send(Event::Memory(level)); }
    Ok(())
}
pub fn stop_preview(window: i64) -> Result<()> {
    if let Some((runtime, _)) = FACADE.get() { runtime.stop_preview(window)?; }
    Ok(())
}
pub fn stop_target(window: i64, target: &Timeline) -> Result<()> {
    if let Some(shared) = runtime() {
        let mut gate = lock(&shared.gate);
        if gate.window == window && gate.preview.as_ref().is_some_and(|p| &p.target == target) {
            gate.revoke_preview(); shared.send(Event::Window);
        }
    }
    Ok(())
}
pub fn cancel_gesture(window: i64, target: &Timeline, gesture: u64) -> Result<()> {
    if let Some(shared) = runtime() {
        let mut gate = lock(&shared.gate);
        if gate.window == window && gate.preview.as_ref().is_some_and(|p| &p.target == target && p.gesture == Some(gesture)) {
            gate.revoke_preview(); shared.send(Event::Window);
        }
    }
    Ok(())
}
pub fn stop_selected(selected: &Recording) -> Result<()> {
    let (runtime, library) = facade()?;
    runtime.recording(0, library.clone(), selected.clone(), RecordingCommand::Stop)
}
pub fn recording_renamed(before: &Recording, after: &Recording) -> Result<()> {
    if let Some(shared) = runtime() {
        let mut gate = lock(&shared.gate);
        if let Some(owner) = gate.authority.as_ref().filter(|o| o.id == recording_id(before)) { owner.permit.revoke(); }
        if gate.preview.as_ref().is_some_and(|p| p.target == Timeline::Recording(recording_id(before))) { gate.revoke_preview(); }
        shared.send(Event::Rename { before: before.clone(), after: after.clone() });
    }
    Ok(())
}
fn export_format() -> Result<storage::ExportFormat> {
    let preferences = crate::application::preferences().ok_or_else(|| unavailable("Audio settings unavailable"))?;
    Ok(match preferences.configuration()?.output_format {
        reverb_core::preferences::ExportFormat::Wav => storage::ExportFormat::Wav,
        reverb_core::preferences::ExportFormat::Flac => storage::ExportFormat::Flac,
    })
}
pub fn buffer_preview(window: i64, target: Timeline, lease: Arc<RangeLease>, selection: Selection, phase: PreviewPhase) -> Result<()> {
    if let PreviewPhase::Stop = phase { return stop_target(window, &target); }
    if let PreviewPhase::End { gesture, cancelled: true, .. } = phase { return cancel_gesture(window, &target, gesture); }
    facade()?.0.preview(window, target, PreviewSource::Buffer(lease), selection, phase)
}
pub fn buffer_waveform(window: i64, target: Timeline, lease: Arc<RangeLease>) -> Result<()> {
    facade()?.0.load_waveform(window, target, PreviewSource::Buffer(lease))
}
pub fn submit(window: i64, action: ui::Action) -> Result<()> {
    let (runtime, library) = facade()?;
    let (id, op) = match action {
        ui::Action::PrepareRecording(id) => (id, RecordingCommand::Prepare),
        ui::Action::PlayRecording(id) => (id, RecordingCommand::Play),
        ui::Action::PauseRecording(id) => (id, RecordingCommand::Pause),
        ui::Action::TogglePlayback(id) => (id, RecordingCommand::Toggle),
        ui::Action::Seek { target, seconds } => (target, RecordingCommand::Seek(seconds)),
        ui::Action::Preview { target, selection, phase } => {
            if matches!(phase, PreviewPhase::Stop) { return stop_target(window, &target); }
            if let PreviewPhase::End { gesture, cancelled: true, .. } = phase { return cancel_gesture(window, &target, gesture); }
            let Timeline::Recording(ref id) = target else { return Err(Error::Invalid("Buffer preview requires its leased source".into())); };
            let selected = crate::library::selected_for_window(window, id)?;
            return runtime.preview_with_output(window, target, PreviewSource::Recording { library: library.clone(), selected },
                selection, phase, export_format()?);
        }
        _ => return Err(Error::Invalid("Not a playback action".into())),
    };
    // Retire the previous row callback before even the fallible, memory-only
    // selected lookup. A rejected new expansion must not accept an old error.
    let admitted = if matches!(op, RecordingCommand::Prepare | RecordingCommand::Play) {
        let Some(key) = runtime.admit_detail(window, &id) else { return Ok(()); };
        Some(key)
    } else { None };
    let selected = crate::library::selected_for_window(window, &id)?;
    runtime.recording_admitted(window, library.clone(), selected, op, admitted)
}

//! Process-owned Android Library. Windows own only presentation epochs; accepted
//! storage work, exact delete snapshots and counted Service receipts are independent.
mod delete;
mod presentation;
mod refresh;
mod waveform;
mod external;
mod saves;

use crate::{bridge::{self, Error, Result}, database::AndroidSql, dispatch, platform::Platform,
    provider_backend::AndroidProvider, settings, window};
use reverb_core::{storage::{
    self, CatalogBackend, Destination, ExportFormat, Library, RangeLease, Recording, SqlCatalog,
}};
use reverb_ui::{self as ui, Action, RecordingId, Request, Update};
use std::{collections::{BTreeMap, BTreeSet, VecDeque}, io, sync::{
    Arc, Mutex, OnceLock, atomic::{AtomicBool, Ordering}, mpsc::{self, Sender, Receiver, RecvTimeoutError},
}, thread, time::{Duration, Instant}};

const POLL: Duration = Duration::from_secs(2);
const FIRST_PAINT: Duration = Duration::from_millis(250);
const CONSENT_BASE: i32 = 0x6000;
const CONSENT_END: i32 = 0x7fff;
type Terminal = std::result::Result<(), String>;
type Job = Box<dyn FnOnce() + Send>;

#[derive(Clone, Debug, Eq, PartialEq)]
pub struct OutputConfig {
    pub tree_uri: Option<String>,
    pub format: ExportFormat,
    pub compression: u8,
}
impl OutputConfig {
    fn read(prefs: &settings::Preferences) -> Result<Self> {
        let value = prefs.read_settings()?.snapshot;
        Ok(Self { tree_uri: value.export_tree, format: match value.format {
            Some(reverb_core::preferences::ExportFormat::Flac) => ExportFormat::Flac, _ => ExportFormat::Wav,
        }, compression: value.flac_compression.clamp(0, 8) as u8 })
    }
}

/// This value is transferred, not cloned. Its terminal path releases exactly the
/// admitted Service ticket, never a start ID or another command's count.
pub struct WorkLifetime((i64, u64));
impl WorkLifetime {
    pub fn service(ticket: i64, instance: u64) -> Self { Self((ticket, instance)) }
    fn check(&self) -> io::Result<()> {
        crate::application::check_service_work(self.0.0, self.0.1).map_err(as_io)
    }
}
impl Drop for WorkLifetime {
    fn drop(&mut self) {
        crate::application::forget_service_work(self.0.0, self.0.1);
        if let Err(error) = crate::service::finish(self.0.0, self.0.1) {
            crate::report_unexpected(&format!("Finish Library service work: {error}"));
        }
    }
}

pub fn recording_id(row: &Recording) -> RecordingId {
    RecordingId { id: row.key.id.clone(), revision: row.identity.clone() }
}

struct Storage {
    platform: Arc<Platform>,
    prefs: Arc<settings::Preferences>,
    roots: presentation::Roots,
    sql: AndroidSql,
    provider: Arc<AndroidProvider>,
    library: Arc<Library>,
    catalog: Arc<SqlCatalog<AndroidSql>>,
    imported: Mutex<bool>,
    saves: Mutex<Option<Arc<storage::SaveCoordinator>>>,
}
impl Storage {
    fn open(platform: Arc<Platform>, prefs: Arc<settings::Preferences>) -> Result<Self> {
        let roots = presentation::Roots::load(&platform)?;
        let sql = AndroidSql::open(platform.clone())?;
        let provider = Arc::new(AndroidProvider::new(platform.clone()));
        let catalog = Arc::new(SqlCatalog::new(sql.clone(), roots.managed()));
        let library = Arc::new(Library::open(&platform.no_backup, roots.managed(), provider.clone(), catalog.clone())?);
        library.set_catalog_error_reporter(|error| {
            if crate::process_errors::record_native(&format!("Recording catalog registration: {error}"))? { Ok(()) }
            else { Err(io::Error::other("Catalog failure incident was not durably acknowledged")) }
        })?;
        Ok(Self { platform, prefs, roots, sql, provider, library, catalog, imported: Mutex::new(false), saves: Mutex::new(None) })
    }
    /// Legacy authority is imported as one retryable Library-only barrier. Nothing
    /// can be delegated to the providers or scanned before that barrier succeeds.
    fn coordinator(&self) -> Result<Arc<storage::SaveCoordinator>> {
        self.ready()?;
        let mut slot = self.saves.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(owner) = &*slot { return Ok(owner.clone()); }
        let owner = Arc::new(storage::SaveCoordinator::open(&self.platform.no_backup)?);
        *slot = Some(owner.clone());
        Ok(owner)
    }
    fn ready(&self) -> Result<()> {
        let mut imported = self.imported.lock().unwrap_or_else(|e| e.into_inner());
        if !*imported {
            self.library.journal().import(self.prefs.as_ref())?;
            crate::content_provider::install_library(self.library.clone())?;
            *imported = true;
        }
        Ok(())
    }
}

#[derive(Clone, Default)]
struct View { epoch: u64, visible: bool, ready: bool, request: Option<Request>, spinner: bool,
    awaiting_frame: bool, scan_after: Option<Instant>, wave: u64, external: u64,
    playing_restore: Option<crate::playback::PlayingRestoreProof> }
#[derive(Clone, Copy, PartialEq, Eq)]
struct ViewKey { window: i64, epoch: u64 }
#[derive(Clone, Default)]
struct AcceptedProjection {
    rows: Vec<ui::Recording>,
    recordings: Vec<Recording>,
    failure: Option<String>,
}
#[derive(Default)]
struct Projection {
    views: BTreeMap<i64, View>,
    selected: BTreeMap<RecordingId, Recording>,
    shown: BTreeMap<(i64, RecordingId), Recording>,
    config: Option<OutputConfig>,
    /// Metadata only: absent/loading, failed first paint, or the last catalog /
    /// main-accepted scan snapshot. Worker-only scan results never enter here.
    catalog: Option<std::result::Result<AcceptedProjection, String>>,
    accepted: BTreeMap<i64, AcceptedProjection>,
    published: BTreeMap<i64, ui::LibraryData>,
    claims: BTreeMap<i64, crate::activity_intent::Claim>,
    retired_hosts: BTreeMap<i64, bool>, // true: configuration replacement, false: permanent
    revision: u64,
    change: u64,
    presentation: u64,
    hidden: BTreeSet<RecordingId>,
    exports: BTreeMap<(i64, Request), Arc<AtomicBool>>,
}

#[derive(Clone)]
pub struct LibraryRuntime {
    storage: Arc<Storage>,
    send: Sender<Event>,
    view: Arc<Mutex<Projection>>,
}
struct Held { permit: storage::Mutation, row: Recording }
struct HeldWork {
    target: Held,
    owner: ViewKey,
    request: Request,
    lifetime: Option<WorkLifetime>,
    saved: bool,
}
struct Batch {
    owner: ViewKey,
    request: Request,
    rows: Vec<Held>,
    lifetime: Option<WorkLifetime>,
}
struct Export {
    window: i64,
    request: Request,
    lease: Arc<RangeLease>,
    selection: ui::Selection,
    config: OutputConfig,
    pcm: reverb_core::audio::PcmFormat,
    slot: ui::Buffer,
    cancelled: Arc<AtomicBool>,
    lifetime: Option<WorkLifetime>,
}
enum Mutation {
    Rename(HeldWork, String),
    Trim(HeldWork, OutputConfig, u64, u64),
    Recompress(storage::SelectorMutation, u8, OutputConfig, Option<WorkLifetime>),
}

enum Event {
    View(i64, bool),
    Destroy(i64),
    Refresh(ViewKey, Request, bool),
    Reconcile,
    FrameReady(ViewKey),
    Presentation(u64),
    Formatted(u64, Result<Vec<(Option<i64>, Vec<Recording>, Vec<ui::Recording>)>>),
    Configure(OutputConfig),
    Mutation(Mutation),
    Mutated(HeldWork, Option<Recording>, Terminal),
    RenameConsent(HeldWork, storage::RenameProof),
    Moved(Vec<Held>, Vec<(Recording, Recording, bool)>, Vec<String>, Option<WorkLifetime>, bool),
    Delete(Batch),
    Undo(i64, u64),
    Commit(i64, u64),
    DeletePlanned(Batch, Result<DeletePlan>),
    DeleteDone(DeleteRun),
    ConsentResult(i32, bool),
    ConsentLaunched(i32, Result<()>),
    PromptPrepared(Prompt, Result<PromptResult>),
    PromptResolved(Prompt, Result<PromptResult>),
    ScanDone(Scan, Result<refresh::Snapshot>),
    FirstPaint(u64, Result<refresh::Snapshot>),
    Ready(Result<OutputConfig>),
    Cached(Recording, String, String),
    LoadWaveform(ViewKey, u64, Recording),
    BufferWaveform(i64, ui::Timeline, Arc<RangeLease>),
    External(ViewKey, u64, Vec<Recording>, bool),
    Export(Export),
    Recover(Option<WorkLifetime>),
    SaveState(saves::State),
    SaveRetired(Vec<String>),
    SaveFailure(String),
    ExternalReady(ViewKey, u64, Vec<Recording>, bool, Result<jni::objects::GlobalRef>),
    Reconfigure(bool),
    SavedClaim(crate::activity_intent::Claim),
    SavedFinished(i64, String),
    Move(OutputConfig, Option<WorkLifetime>),
    SaveAccepted(i64, Request, Terminal),
    SaveDone(i64, Request, Terminal, Option<Recording>, Option<WorkLifetime>),
}

fn stopped() -> Error { Error::Unavailable("Recording Library worker unavailable".into()) }
fn invalid(message: &str) -> Error { Error::Invalid(message.into()) }
fn missing() -> Error { Error::Unavailable("Recording changed or is no longer available.".into()) }

impl LibraryRuntime {
    pub fn start(platform: Arc<Platform>, prefs: Arc<settings::Preferences>) -> Result<Self> {
        let storage = Arc::new(Storage::open(platform, prefs)?);
        let (send, recv) = mpsc::channel();
        let new = Self { storage, send, view: Arc::default() };
        let actor = Actor::new(new.clone())?;
        thread::Builder::new().name("reverb-library".into()).spawn(move || actor.run(recv))?;
        Ok(new)
    }
    pub fn core(&self) -> Arc<Library> { self.storage.library.clone() }
    fn send(&self, event: Event) -> Result<()> { self.send.send(event).map_err(|_| stopped()) }
    fn view(&self) -> std::sync::MutexGuard<'_, Projection> {
        self.view.lock().unwrap_or_else(|error| error.into_inner())
    }
    fn stamp(&self, token: i64) -> ViewKey {
        ViewKey { window: token, epoch: self.view().views.get(&token).map_or(0, |view| view.epoch) }
    }
    pub fn selected(&self, id: &RecordingId) -> Result<Recording> {
        let state = self.view();
        if state.hidden.contains(id) || self.storage.library.is_mutating(&id.id) { return Err(missing()); }
        state.selected.get(id).cloned().ok_or_else(missing)
    }
    pub fn visible_selection(&self, window: i64, id: &RecordingId) -> Result<Recording> {
        let state = self.view();
        if !state.views.get(&window).is_some_and(|view| view.visible && view.ready)
            || state.hidden.contains(id) || self.storage.library.is_mutating(&id.id) { return Err(missing()); }
        state.shown.get(&(window, id.clone())).cloned().ok_or_else(missing)
    }
    fn hold(&self, row: Recording) -> Result<Held> {
        if row.identity.trim().is_empty() { return Err(missing()); }
        let permit = self.storage.library.reserve_mutation(&row)?;
        { let mut state = self.view(); state.change = state.change.saturating_add(1);
            for claim in state.claims.values() { if claim.request().recording_id == row.key.id && claim.request().identity == row.identity { let _ = claim.invalidate(); } }
        }
        Ok(Held { permit, row })
    }
    fn exact_batch(&self, owner: i64, ids: Vec<RecordingId>) -> Result<Vec<Recording>> {
        if ids.is_empty() { return Err(invalid("No recordings selected")); }
        let state = self.view();
        if !state.views.get(&owner).is_some_and(|view| view.visible && view.ready) { return Err(missing()); }
        let mut seen = BTreeSet::new();
        ids.into_iter().filter(|id| seen.insert(id.clone())).map(|id| {
            if state.hidden.contains(&id) || self.storage.library.is_mutating(&id.id) { return Err(missing()); }
            state.shown.get(&(owner, id)).cloned().ok_or_else(missing)
        }).collect()
    }
    fn flag_visibility(&self, token: i64, visible: bool) -> Result<()> {
        let opening = {
            let mut projection = self.view();
            let view = projection.views.entry(token).or_default();
            if view.visible != visible {
                view.epoch = view.epoch.checked_add(1).ok_or_else(|| invalid("Library epochs exhausted"))?;
                view.visible = visible;
                view.ready = false;
                view.request = None;
                view.spinner = false;
                view.awaiting_frame = false;
                view.scan_after = None;
                view.playing_restore = None;
                visible.then_some(ViewKey { window: token, epoch: view.epoch })
            } else { None }
        };
        if let Some(opening) = opening {
            // Snapshot once at the opening edge, never on a later status/scan.
            // Do not nest the playback gate under the Library projection lock.
            let playing = crate::playback::playing_restore_snapshot();
            let mut state = self.view();
            if let Some(view) = state.views.get_mut(&token).filter(|view| view.visible && view.epoch == opening.epoch) {
                view.playing_restore = playing;
            }
        }
        self.send(Event::View(token, visible))
    }
    pub fn window_destroyed(&self, token: i64) -> Result<()> {
        { let mut state = self.view(); state.views.remove(&token); state.shown.retain(|(window,_),_| *window != token);
            state.accepted.remove(&token); state.published.remove(&token); state.claims.remove(&token); state.retired_hosts.entry(token).or_insert(false); }
        self.send(Event::Destroy(token))
    }
    pub fn configure(&self, config: OutputConfig) -> Result<()> { self.send(Event::Configure(config)) }

    pub fn submit(&self, window: i64, action: Action, lifetime: Option<WorkLifetime>) -> Result<()> {
        let owner = self.stamp(window);
        match action {
            Action::LibraryVisible(visible) => self.flag_visibility(window, visible),
            Action::RefreshLibrary { request, user } => {
                let owner = {
                    let mut state = self.view();
                    let view = state.views.get_mut(&window).filter(|view| view.visible).ok_or_else(missing)?;
                    view.request = Some(request);
                    view.spinner |= user;
                    ViewKey { window, epoch: view.epoch }
                };
                self.send(Event::Refresh(owner, request, user))
            }
            Action::RetrySaves => self.send(Event::Recover(lifetime)),
            Action::LoadWaveform(ui::Timeline::Recording(id)) => {
                let row = self.visible_selection(window, &id)?;
                let wave = self.next_wave(window)?;
                self.send(Event::LoadWaveform(owner, wave, row))
            }
            Action::CancelExport(request) => {
                if let Some(active) = self.view().exports.get(&(window, request)) { active.store(true, Ordering::Release); }
                Ok(())
            }
            Action::Rename { request, target, name } => {
                let name = name.trim().to_owned();
                if name.is_empty() || name.chars().any(|ch| ch.is_control() || "\\/*?\"<>|".contains(ch)) {
                    return Err(invalid("Enter a valid recording name."));
                }
                let row = self.visible_selection(window, &target)?;
                self.send(Event::Mutation(Mutation::Rename(HeldWork { target: self.hold(row)?, owner, request, lifetime, saved: false }, name)))
            }
            Action::Trim { request, target, selection } => {
                let config = self.view().config.clone().ok_or_else(|| Error::Unavailable("Output settings are loading".into()))?;
                let row = self.visible_selection(window, &target)?;
                if !selection.start.is_finite() || !selection.end.is_finite() || selection.start < 0. || selection.end <= selection.start {
                    return Err(invalid("Invalid trim selection"));
                }
                let (start, end) = (selection.start, selection.end);
                crate::playback::stop_preview(window)?;
                self.send(Event::Mutation(Mutation::Trim(HeldWork { target: self.hold(row)?, owner, request, lifetime, saved: true }, config,
                    (start * 1000.).round() as u64, (end * 1000.).round() as u64)))
            }
            Action::Share(ids) => {
                let rows = self.exact_batch(window, ids)?;
                let generation = self.next_external(window)?;
                self.send(Event::External(owner, generation, rows, true))
            }
            Action::OpenExternal(id) => {
                let rows = self.exact_batch(window, vec![id])?;
                let generation = self.next_external(window)?;
                self.send(Event::External(owner, generation, rows, false))
            }
            Action::DeleteRecordings { request, targets } => {
                let rows = self.exact_batch(window, targets)?;
                let rows = rows.into_iter().map(|row| self.hold(row)).collect::<Result<Vec<_>>>()?;
                for held in &rows { crate::playback::stop_selected(&held.row)?; }
                self.send(Event::Delete(Batch { owner, request, rows, lifetime }))
            }
            Action::UndoDelete(id) => self.send(Event::Undo(window, id)),
            Action::CommitDelete(id) => self.send(Event::Commit(window, id)),
            _ => Err(invalid("Action does not belong to the saved-recording Library")),
        }
    }
    fn next_wave(&self, window: i64) -> Result<u64> {
        let mut process = self.view();
        let view = process.views.get_mut(&window).filter(|view| view.visible).ok_or_else(missing)?;
        view.wave = view.wave.checked_add(1).ok_or_else(|| invalid("Library detail generations exhausted"))?;
        Ok(view.wave)
    }
    fn export(&self, window: i64, request: Request, lease: Arc<RangeLease>, selection: ui::Selection,
        config: OutputConfig, pcm: reverb_core::audio::PcmFormat, slot: ui::Buffer, lifetime: Option<WorkLifetime>) -> Result<()> {
        bounds(selection, lease.duration_seconds)?;
        let cancelled = Arc::new(AtomicBool::new(false));
        if window != 0 {
            let mut state = self.view();
            if state.exports.contains_key(&(window, request)) { return Err(invalid("Save already submitted")); }
            state.exports.insert((window, request), cancelled.clone());
        }
        let result = self.send(Event::Export(Export { window, request, lease, selection, config, pcm, slot, cancelled, lifetime }));
        if result.is_err() { self.view().exports.remove(&(window, request)); }
        result
    }
    pub fn consent_result(&self, window: i64, code: i32, approved: bool) -> Result<bool> {
        if !(CONSENT_BASE..=CONSENT_END).contains(&code) { return Ok(false); }
        // Android may return to a recreated Activity. Never reuse a code in this
        // process, and let the matching outstanding prompt consume it only once.
        let _ = window;
        self.send(Event::ConsentResult(code, approved))?;
        Ok(true)
    }

    fn next_external(&self, token: i64) -> Result<u64> {
        let mut state = self.view();
        let view = state.views.get_mut(&token).filter(|view| view.visible && view.ready).ok_or_else(missing)?;
        view.external = view.external.checked_add(1).ok_or_else(|| invalid("External request IDs exhausted"))?;
        Ok(view.external)
    }
    fn external_current(&self, owner: ViewKey, generation: u64, rows: &[Recording]) -> bool {
        let state = self.view();
        state.views.get(&owner.window).is_some_and(|view| view.visible && view.ready && view.epoch == owner.epoch && view.external == generation)
            && rows.iter().all(|row| !state.hidden.contains(&recording_id(row)) && !self.storage.library.is_mutating(&row.key.id)
                && state.shown.get(&(owner.window, recording_id(row))).is_some_and(|shown| same_content(shown, row)))
    }
    fn live(&self, owner: ViewKey) -> bool {
        self.view().views.get(&owner.window).is_some_and(|view| view.visible && view.epoch == owner.epoch)
    }
    fn detail_current(&self, owner: ViewKey, generation: u64, row: &Recording) -> bool {
        let state = self.view();
        let id = recording_id(row);
        state.views.get(&owner.window).is_some_and(|view|
            view.visible && view.ready && view.epoch == owner.epoch && view.wave == generation)
            && state.shown.get(&(owner.window, id.clone())).is_some_and(|shown| same_content(shown, row))
            && !state.hidden.contains(&id) && !self.storage.library.is_mutating(&id.id)
    }
    fn post(&self, work: impl FnOnce(&mut jni::JNIEnv<'_>) -> Result<()> + Send + 'static) -> Result<()> {
        let platform = &self.storage.platform;
        platform.with_env(|env| { dispatch::post(platform, env, 0, work)?; Ok(()) })
    }
}

fn bounds(selection: ui::Selection, duration: f64) -> Result<(f64, f64)> {
    if !duration.is_finite() || !selection.start.is_finite() || !selection.end.is_finite() ||
        selection.start < 0. || selection.end <= selection.start || selection.end > duration + 0.0005 {
        return Err(invalid("Invalid audio range."));
    }
    let end = selection.end.min(duration);
    if end <= selection.start { return Err(invalid("Audio range is empty.")); }
    Ok((selection.start, end))
}

fn lane(name: &str) -> Result<Sender<Job>> {
    let (send, recv) = mpsc::channel::<Job>();
    thread::Builder::new().name(name.into()).spawn(move || {
        while let Ok(job) = recv.recv() { job(); }
    })?;
    Ok(send)
}
/// Keep the accepted value outside the fallible work closure. Rejected queues
/// and native unwinds both settle the same value; neither can replay physical IO.
fn accepted<T: Send + 'static, R: Send + 'static>(lane: &Sender<Job>, source: &'static str, value: T,
    work: impl FnOnce(&mut T) -> Result<R> + Send + 'static,
    done: impl FnOnce(T, Result<R>) + Send + 'static)
{
    let slot = Arc::new(Mutex::new(Some((value, work, done))));
    let queued = slot.clone();
    let result = lane.send(Box::new(move || {
        let Some((mut value, work, done)) = queued.lock().unwrap_or_else(|e| e.into_inner()).take() else { return; };
        let result = crate::process_errors::guard(source, || work(&mut value))
            .unwrap_or_else(|| Err(Error::Unavailable(format!("{source} was interrupted"))));
        done(value, result);
    }));
    if result.is_err() {
        if let Some((value, _, done)) = slot.lock().unwrap_or_else(|e| e.into_inner()).take() { done(value, Err(stopped())); }
    }
}

static RUNTIME: OnceLock<LibraryRuntime> = OnceLock::new();
static INITIALIZE: Mutex<()> = Mutex::new(());
fn runtime() -> Result<&'static LibraryRuntime> { RUNTIME.get().ok_or_else(stopped) }

/// ActivityResult is process work. Neither Activity recreation nor a hidden
/// Library can revoke the one outstanding consent receipt.
pub fn consent_result(code: i32, approved: bool) -> Result<bool> {
    if !(CONSENT_BASE..=CONSENT_END).contains(&code) { return Ok(false); }
    let Some(runtime) = RUNTIME.get() else { return Ok(false); };
    runtime.send(Event::ConsentResult(code, approved))?;
    Ok(true)
}

pub fn initialize(platform: Arc<Platform>, prefs: Arc<settings::Preferences>) -> Result<()> {
    let result = (|| {
        let _serial = INITIALIZE.lock().unwrap_or_else(|error| error.into_inner());
        if RUNTIME.get().is_none() {
            let owner = LibraryRuntime::start(platform, prefs)?;
            RUNTIME.set(owner).map_err(|_| invalid("Library already initialized"))?;
        }
        // Independent application readiness IO worker, never the UI callback.
        runtime()?.storage.ready()
    })();
    if let Err(error) = &result { crate::content_provider::library_attempt_failed(error.to_string()); }
    result
}

pub fn core() -> Result<Arc<Library>> {
    let owner = runtime()?;
    if !*owner.storage.imported.lock().unwrap_or_else(|error| error.into_inner()) {
        return Err(Error::Unavailable("Recording recovery authority is loading".into()));
    }
    Ok(owner.core())
}
pub fn selected(id: &RecordingId) -> Result<Recording> { runtime()?.selected(id) }
pub fn selected_for_window(window: i64, id: &RecordingId) -> Result<Recording> { runtime()?.visible_selection(window, id) }
pub fn detach(window: i64) -> Result<()> { runtime()?.window_destroyed(window) }
/// Called by the real Activity destroy boundary before registry removal. A
/// configuration replacement retains permission ownership, an unrelated future
/// Activity cannot revive an ungranted rename from a permanently retired host.
pub fn host_retiring(window: i64, configuration_change: bool) -> Result<()> {
    if let Some(runtime) = RUNTIME.get() { runtime.view().retired_hosts.insert(window, configuration_change); }
    Ok(())
}
/// Successful native draw acknowledgement, not a Handler approximation of a
/// frame. Catalog-first paint must have been installed before this is armed.
pub fn frame_drawn(window: i64) -> Result<()> {
    let Some(runtime) = RUNTIME.get() else { return Ok(()); };
    let owner = {
        let mut state = runtime.view();
        let Some(view) = state.views.get_mut(&window).filter(|view| view.visible && view.awaiting_frame) else { return Ok(()); };
        view.awaiting_frame = false;
        view.scan_after = Instant::now().checked_add(FIRST_PAINT);
        ViewKey { window, epoch: view.epoch }
    };
    runtime.send(Event::FrameReady(owner))
}
pub fn configuration_changed(move_existing: bool) -> Result<()> { runtime()?.send(Event::Reconfigure(move_existing)) }
/// Locale/timezone/clock-format changes reproject accepted metadata only. They do
/// not mint fresh storage authority or satisfy an outstanding refresh receipt.
pub fn presentation_changed() -> Result<()> {
    let Some(runtime) = RUNTIME.get() else { return Ok(()); };
    let epoch = { let mut state = runtime.view();
        state.presentation = state.presentation.checked_add(1).ok_or_else(|| invalid("Library presentation epochs exhausted"))?;
        state.presentation };
    runtime.send(Event::Presentation(epoch))
}
pub fn buffer_waveform(window: i64, target: ui::Timeline, lease: Arc<RangeLease>) -> Result<()> {
    crate::playback::buffer_waveform(window, target, lease)
}

/// Consume a counted receipt on every return path. The caller must not finish it.
pub fn submit_with_lifetime(window: i64, action: Action, receipt: Option<(i64, u64)>) -> Result<()> {
    let lifetime = receipt.map(|(ticket, instance)| WorkLifetime::service(ticket, instance));
    submit_with_owned_lifetime(window, action, lifetime)
}
pub fn submit_with_owned_lifetime(window: i64, action: Action, lifetime: Option<WorkLifetime>) -> Result<()> {
    let request = match &action {
        Action::Rename { request, .. } | Action::Trim { request, .. } | Action::DeleteRecordings { request, .. }
            | Action::RefreshLibrary { request, .. } => Some(*request), _ => None,
    };
    let result = runtime().and_then(|owner| owner.submit(window, action, lifetime));
    if let Err(error) = &result {
        if let Some(request) = request { terminal(runtime().ok(), ViewKey { window, epoch: 0 }, request, Err(error.to_string()), None, None); }
        else { feedback(error.to_string(), true); }
    }
    result
}
pub fn submit(window: i64, action: Action) -> Result<()> { submit_with_lifetime(window, action, None) }
pub fn recover_saves(receipt: Option<(i64, u64)>) -> Result<()> {
    let lifetime = receipt.map(|(ticket, instance)| WorkLifetime::service(ticket, instance));
    recover_saves_owned(lifetime)
}
pub fn recover_saves_owned(lifetime: Option<WorkLifetime>) -> Result<()> {
    runtime()?.send(Event::Recover(lifetime))
}
pub fn recompress(id: String, identity: String, compression: i32, receipt: Option<(i64, u64)>) -> Result<()> {
    let lifetime = receipt.map(|(ticket, instance)| WorkLifetime::service(ticket, instance));
    recompress_owned(id, identity, compression, lifetime)
}
pub fn recompress_owned(id: String, identity: String, compression: i32, lifetime: Option<WorkLifetime>) -> Result<()> {
    let owner = runtime()?;
    if !(0..=8).contains(&compression) || id.trim().is_empty() || identity.trim().is_empty() {
        return Err(invalid("Invalid recompression request"));
    }
    let config = owner.view().config.clone().ok_or_else(|| invalid("Output settings are loading"))?;
    let selector = owner.storage.library.reserve_selector(&id, &identity)?;
    owner.send(Event::Mutation(Mutation::Recompress(selector, compression as u8, config, lifetime)))
}
pub fn inspect_directory(tree: Option<&str>) -> Result<settings::DirectoryInfo> {
    let owner = runtime()?;
    owner.storage.ready()?;
    let config = OutputConfig { tree_uri: tree.map(str::to_owned), format: ExportFormat::Wav, compression: 0 };
    let destination = owner.storage.roots.output(&config)?;
    let rows = owner.storage.library.list_known(false)?;
    let mut can_move = false;
    for row in &rows {
        if (row.key.storage == destination.storage && row.key.directory_id == destination.directory_id)
            || owner.view().hidden.contains(&recording_id(row)) { continue; }
        // This off-main observation is an affordance, not a reservation or a
        // reusable mutation proof. The accepted Move still obtains its own permit.
        match owner.storage.library.can_move_selection(row, &mut || Ok(())) {
            Ok(true) => { can_move = true; break; }
            Ok(false) => {},
            Err(error) => { let _ = owner.storage.platform.with_env(|env| {
                bridge::log(env, 5, &format!("Move availability remains uncertain: {error}")); Ok(())
            }); },
        }
    }
    Ok(settings::DirectoryInfo { label: presentation::output_directory(&owner.storage.platform, tree)?, can_move })
}
pub fn move_existing(tree: Option<String>) -> Result<()> {
    let owner = runtime()?;
    let mut config = owner.view().config.clone().ok_or_else(|| invalid("Output settings are loading"))?;
    config.tree_uri = tree;
    owner.send(Event::Move(config, None))
}

pub fn export_frozen(payload: crate::service::FrozenExport, receipt: (i64, u64)) -> Result<()> {
    let lifetime = WorkLifetime::service(receipt.0, receipt.1);
    export_frozen_owned(payload, lifetime)
}
pub fn export_frozen_owned(payload: crate::service::FrozenExport, lifetime: WorkLifetime) -> Result<()> {
    let window = payload.window;
    let request = payload.request;
    let result = (|| {
        lifetime.check()?;
        let pcm = pcm_format(payload.config.input)?;
        let format = match payload.config.output_format {
            reverb_core::preferences::ExportFormat::Wav => ExportFormat::Wav,
            reverb_core::preferences::ExportFormat::Flac => ExportFormat::Flac,
        };
        let compression = u8::try_from(payload.config.flac_compression).ok().filter(|v| *v <= 8)
            .ok_or_else(|| invalid("Invalid FLAC compression"))?;
        runtime()?.export(window, request, payload.parent, payload.selection,
            OutputConfig { tree_uri: payload.destination, format, compression }, pcm, payload.slot, Some(lifetime))
    })();
    if let Err(error) = &result {
        admission_terminal(window, request, Err(error.to_string()));
        terminal(runtime().ok(), ViewKey { window, epoch: 0 }, request, Err(error.to_string()), None, None);
    }
    result
}
fn pcm_format(input: reverb_core::preferences::AudioInput) -> Result<reverb_core::audio::PcmFormat> {
    use reverb_core::{audio::{PcmFormat, SampleEncoding}, preferences::PcmSampleFormat};
    let result = PcmFormat { sample_rate: u32::try_from(input.rate).map_err(|_| invalid("Invalid output rate"))?,
        channels: u16::try_from(input.channel.channels()).map_err(|_| invalid("Invalid output channels"))?,
        encoding: match input.sample_format { PcmSampleFormat::Pcm8 => SampleEncoding::U8,
            PcmSampleFormat::Pcm16 => SampleEncoding::I16, PcmSampleFormat::Float => SampleEncoding::F32 } };
    result.validate()?;
    Ok(result)
}
fn as_io(error: Error) -> io::Error { match error { Error::Io(error) => error, error => io::Error::other(error) } }
fn same_content(a: &Recording, b: &Recording) -> bool {
    a.key == b.key && a.identity == b.identity && a.size_bytes == b.size_bytes && a.duration_ms == b.duration_ms
}
fn feedback(message: String, error: bool) {
    if let Err(failure) = crate::application::feedback(None, message, error) {
        crate::report_unexpected(&format!("Library feedback delivery: {failure}"));
    }
}

#[derive(Clone)]
struct Scan {
    serial: u64,
    change: u64,
    presentation: u64,
    tickets: Vec<(ViewKey, Option<Request>)>,
    claims: BTreeMap<i64, crate::activity_intent::Claim>,
    resolved: BTreeMap<i64, Recording>,
}
struct DeletePlan { items: Vec<(storage::DeleteProof, bool)> }
struct DeleteItem { held: Held, proof: storage::DeleteProof, ask: bool }
struct DeleteRun {
    id: u64, window: i64, items: VecDeque<DeleteItem>,
    deleted: Vec<Recording>, errors: Vec<String>,
    waiting: Option<(DeleteItem, storage::ProviderConsent)>,
    lifetimes: Vec<Arc<WorkLifetime>>,
    retained: Vec<Held>,
    targets: Vec<Recording>,
    group: VecDeque<DeleteItem>,
}
impl DeleteRun {
    fn new(id: u64, window: i64, items: VecDeque<DeleteItem>, lifetimes: Vec<Arc<WorkLifetime>>) -> Self {
        let targets = items.iter().map(|item| item.held.row.clone()).collect();
        Self { id, window, items, lifetimes, targets, group: VecDeque::new(), deleted: Vec::new(), errors: Vec::new(), waiting: None, retained: Vec::new() }
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum ConsentOwner { Delete(u64, i64), Rename(i64, Request) }
enum ConsentWork {
    Delete { run: DeleteRun, item: DeleteItem },
    Rename { work: HeldWork, proof: storage::RenameProof },
}
struct Prompt { code: i32, work: ConsentWork, pending: Option<jni::objects::GlobalRef>, launched: bool }
enum PromptResult { Pending(jni::objects::GlobalRef), Deleted(storage::DeleteReceipt), GroupApplied, Renamed(Recording) }
impl Prompt {
    fn owner(&self) -> ConsentOwner { match &self.work {
        ConsentWork::Delete { run, .. } => ConsentOwner::Delete(run.id, run.window),
        ConsentWork::Rename { work, .. } => ConsentOwner::Rename(work.owner.window, work.request),
    } }
    fn window(&self) -> i64 { match &self.work {
        ConsentWork::Delete { run, .. } => run.window,
        ConsentWork::Rename { work, .. } => work.owner.window,
    } }
    fn selected(&self) -> &Recording { match &self.work {
        ConsentWork::Delete { item, .. } => &item.held.row,
        ConsentWork::Rename { work, .. } => &work.target.row,
    } }
}
struct UndoBatch { undo: delete::Undo<DeleteItem>, lifetimes: Vec<Arc<WorkLifetime>> }
struct ExternalReady { owner: ViewKey, generation: u64, rows: Vec<Recording>, share: bool, intent: jni::objects::GlobalRef }

struct Actor {
    runtime: LibraryRuntime,
    reader: Sender<Job>, writer: Sender<Job>, saver: Sender<Job>, waves: Sender<Job>,
    records: Vec<Recording>, rows: Vec<ui::Recording>, proven: BTreeSet<RecordingId>,
    unavailable: Vec<(storage::AssetKey, String)>,
    config: Option<OutputConfig>, ready: bool, first_paint: bool, loading: bool,
    failure: Option<String>, next_ready: Instant, retry: Duration,
    next_scan: Instant, pending_scan: bool, scanning: bool, serial: u64, change: u64,
    saves: saves::State,
    undo: Option<UndoBatch>, planning: usize, deferred_commit: Option<(i64,u64)>,
    deleting: BTreeSet<u64>, hidden: BTreeMap<RecordingId, Recording>,
    prompt: Option<Prompt>, prompts: VecDeque<Prompt>, next_prompt: i32, next_delete: u64,
    consent_owner: Option<ConsentOwner>, preparing_prompt: Option<i32>,
    prompt_paused: BTreeSet<i64>,
    planned: VecDeque<(Batch, DeletePlan)>,
    external: BTreeMap<i64, ExternalReady>,
    migrating: bool,
    saved: BTreeMap<i64, crate::activity_intent::Claim>,
}
impl Actor {
    fn new(runtime: LibraryRuntime) -> Result<Self> {
        // Lanes only allocate Rust queues here. Provider verification is forbidden
        // until ready() imported the actual journal and installed this same Arc.
        Ok(Self { runtime, reader: lane("reverb-library-read")?, writer: lane("reverb-library-write")?,
            saver: lane("reverb-library-save")?, waves: lane("reverb-library-waveform")?,
            records: Vec::new(), rows: Vec::new(), proven: BTreeSet::new(), config: None,
            unavailable: Vec::new(),
            ready: false, first_paint: false, loading: false, failure: None,
            next_ready: Instant::now(), retry: Duration::from_millis(250), next_scan: Instant::now(),
            pending_scan: false, scanning: false, serial: 0, change: 0, saves: saves::State::default(),
            undo: None, planning: 0, deferred_commit: None, deleting: BTreeSet::new(), hidden: BTreeMap::new(),
            prompt: None, prompts: VecDeque::new(), next_prompt: CONSENT_BASE, next_delete: 0,
            consent_owner: None, preparing_prompt: None, planned: VecDeque::new(),
            prompt_paused: BTreeSet::new(),
            external: BTreeMap::new(), migrating: false, saved: BTreeMap::new() })
    }
    fn run(mut self, receive: Receiver<Event>) {
        loop {
            match receive.recv_timeout(Duration::from_millis(100)) {
                Ok(event) => self.handle(event),
                Err(RecvTimeoutError::Timeout) => {},
                Err(RecvTimeoutError::Disconnected) => break,
            }
            self.tick();
        }
    }
    fn handle(&mut self, event: Event) {
        match event {
            Event::View(token, visible) => {
                if visible {
                    if self.runtime.view().views.get(&token).is_some_and(|view| view.visible)
                        && window::get(token).is_some_and(|window| window.is_resumed()) { self.prompt_paused.remove(&token); }
                    self.pending_scan = true; self.next_scan = Instant::now() + if self.first_paint { Duration::ZERO } else { FIRST_PAINT };
                }
                else {
                    self.external.remove(&token);
                    if self.consent_holds_window(token) { self.prompt_paused.insert(token); }
                    else {
                        if let Some(id) = self.undo.as_ref().filter(|batch| batch.undo.window == token).map(|batch| batch.undo.id) { self.commit(token, id); }
                    }
                }
                self.publish(None, None);
            }
            Event::Destroy(token) => {
                self.prompt_paused.remove(&token);
                self.external.remove(&token); self.saved.remove(&token);
                self.retire_rename_prompts(token);
                if let Some(id) = self.undo.as_ref().filter(|batch| batch.undo.window == token).map(|batch| batch.undo.id) { self.commit(token, id); }
            }
            Event::Refresh(owner, request, user) => {
                if self.runtime.live(owner) {
                    self.pending_scan = true;
                    if self.first_paint { self.next_scan = Instant::now(); }
                    self.publish(None, None);
                    if user && self.saves.retry { self.recover(None); }
                } else { terminal(Some(&self.runtime), owner, request, Err("Library is no longer visible".into()), None, None); }
            }
            Event::Reconcile => { self.pending_scan = true; self.next_scan = Instant::now(); }
            Event::FrameReady(owner) => if self.runtime.live(owner) { self.pending_scan = true; self.next_scan = Instant::now(); },
            Event::Presentation(epoch) => {
                let snapshots: Vec<_> = { let state = self.runtime.view();
                    state.catalog.as_ref().and_then(|catalog| catalog.as_ref().ok())
                        .map(|catalog| (None, catalog.recordings.clone())).into_iter()
                        .chain(state.accepted.iter().map(|(&window, accepted)| (Some(window), accepted.recordings.clone()))).collect() };
                let runtime = self.runtime.clone(); let completion = runtime.clone();
                accepted(&self.reader, "Library locale projection", snapshots, move |snapshots| snapshots.iter().map(|(window, records)| {
                    Ok((*window, records.clone(), presentation::rows(&runtime.storage.platform, records)?))
                }).collect(), move |_, result| completion.complete(Event::Formatted(epoch, result)));
            }
            Event::Formatted(epoch, result) => { if self.runtime.view().presentation != epoch { return; } match result {
                Ok(rows) => {
                    { let mut state = self.runtime.view();
                        if state.presentation != epoch { return; }
                        for (window, records, rows) in rows {
                            let current = match window { Some(window) => state.accepted.get_mut(&window),
                                None => state.catalog.as_mut().and_then(|catalog| catalog.as_mut().ok()) };
                            if let Some(current) = current {
                            if current.recordings == records { current.rows = rows; }
                        } }
                    }
                    self.publish(None, None);
                }
                Err(error) => feedback(format!("Library formatting: {error}"), true),
            } },
            Event::Configure(config) => {
                let different = self.config.as_ref() != Some(&config);
                self.runtime.view().config = Some(config.clone()); self.config = Some(config);
                if different { self.changed(); } else { self.pending_scan = true; self.next_scan = Instant::now(); }
            }
            Event::Reconfigure(moving) => {
                let runtime = self.runtime.clone(); let completion = runtime.clone();
                accepted(&self.reader, "Library output configuration", runtime,
                    |runtime| OutputConfig::read(&runtime.storage.prefs), move |_, result| {
                    match result {
                        Ok(config) => { completion.complete(Event::Configure(config.clone())); if moving { completion.complete(Event::Move(config, None)); } }
                        Err(error) => feedback(format!("Output configuration: {error}"), true),
                    }
                });
            }
            Event::Ready(result) => {
                self.loading = false;
                match result {
                    Ok(config) => {
                        self.ready = true; self.retry = Duration::from_millis(250); self.failure = None;
                        self.config = Some(config.clone()); self.runtime.view().config = Some(config);
                        self.load_first_paint(); self.recover(None);
                    }
                    Err(error) => { self.failure = Some(error.to_string());
                        self.runtime.view().catalog = Some(Err(error.to_string()));
                        self.next_ready = Instant::now() + self.retry;
                        self.retry = (self.retry * 2).min(Duration::from_secs(30)); self.publish(None, None); }
                }
            }
            Event::FirstPaint(epoch, mut result) => {
                self.first_paint = true;
                if epoch != self.runtime.view().presentation {
                    result = result.and_then(|mut snapshot| {
                        snapshot.rows = presentation::rows(&self.runtime.storage.platform, &snapshot.recordings)?;
                        Ok(snapshot)
                    });
                }
                { let mut state = self.runtime.view();
                    if !matches!(state.catalog.as_ref(), Some(Ok(_))) {
                        state.catalog = Some(match &result {
                            Ok(snapshot) => Ok(AcceptedProjection { rows: snapshot.rows.clone(), recordings: snapshot.recordings.clone(), failure: None }),
                            Err(error) => Err(error.to_string()),
                        });
                    }
                }
                match result {
                    Ok(snapshot) if self.proven.is_empty() => {
                        if !snapshot.rows.is_empty() || self.rows.is_empty() { self.records = snapshot.recordings; self.rows = snapshot.rows; }
                    }
                    Err(error) => self.failure = Some(error.to_string()),
                    _ => {},
                }
                self.pending_scan = true; self.next_scan = Instant::now() + FIRST_PAINT;
                self.publish(None, None);
            }
            Event::ScanDone(mut scan, mut result) => {
                self.scanning = false;
                if scan.change != self.runtime.view().change { self.pending_scan = true; self.next_scan = Instant::now(); return; }
                let presentation = self.runtime.view().presentation;
                if scan.presentation != presentation {
                    result = result.and_then(|mut snapshot| {
                        snapshot.rows = presentation::rows(&self.runtime.storage.platform, &snapshot.recordings)?;
                        Ok(snapshot)
                    });
                    scan.presentation = presentation;
                }
                match result {
                    Ok(snapshot) => {
                        self.records = snapshot.recordings; self.rows = snapshot.rows; self.proven = snapshot.proven;
                        self.unavailable = snapshot.unavailable;
                        self.failure = None; self.publish(Some(scan), Some(Ok(()))); self.maybe_migrate();
                    }
                    Err(error) => {
                        self.proven.clear(); self.unavailable.clear(); self.failure = Some(error.to_string());
                        self.publish(Some(scan), Some(Err(error.to_string())));
                    }
                }
                self.next_scan = Instant::now() + if self.pending_scan { Duration::ZERO } else { POLL };
            }
            Event::Mutation(mutation) => { self.invalidate_saved(); self.changed(); self.run_mutation(mutation); self.publish(None, None); }
            Event::RenameConsent(work, proof) => self.queue_prompt(ConsentWork::Rename { work, proof }),
            Event::Mutated(work, row, result) => {
                if let Some(row) = &row {
                    if !work.saved && recording_id(row) != recording_id(&work.target.row) { self.remove_exact(&work.target.row); }
                    self.upsert(row.clone());
                }
                // Core permit survives result adoption. Terminal owns its service
                // lifetime independently of an optional Activity callback.
                mutation_terminal(&self.runtime, work, row, result);
                self.changed(); self.publish(None, None);
            }
            Event::Move(config, lifetime) => self.move_records(config, lifetime, None, false),
            Event::Moved(held, copied, errors, lifetime, quiet) => {
                if quiet { self.migrating = false; }
                for (before, after, retired) in copied {
                    if retired { self.remove_exact(&before); }
                    self.upsert(after);
                }
                if quiet {
                    for error in &errors { let _ = self.runtime.storage.platform.with_env(|env| { bridge::log(env, 5, &format!("Legacy recording migration: {error}")); Ok(()) }); }
                } else if !errors.is_empty() { feedback(errors.join("\n"), true); }
                else if !held.is_empty() { feedback("Recordings moved.".into(), false); }
                drop(held); drop(lifetime); self.changed(); self.publish(None, None);
            }
            Event::Delete(batch) => self.plan_delete(batch),
            Event::DeletePlanned(batch, result) => self.delete_planned(batch, result),
            Event::Undo(window, id) => {
                if self.undo.as_ref().is_some_and(|batch| batch.undo.matches(id, window)) {
                    let batch = self.undo.take().unwrap();
                    if self.deferred_commit == Some((window,id)) { self.deferred_commit = None; }
                    for item in &batch.undo.targets { self.hidden.remove(&recording_id(&item.held.row)); }
                    drop(batch); self.changed(); self.publish(None, None);
                }
            }
            Event::Commit(window, id) => {
                if self.undo.as_ref().is_some_and(|batch| batch.undo.matches(id, window)) {
                    self.prompt_paused.remove(&window); // exact explicit committed panel exit
                }
                self.commit(window, id);
            }
            Event::DeleteDone(run) => self.delete_done(run),
            Event::ConsentResult(code, approved) => self.consent(code, approved),
            Event::PromptPrepared(prompt, result) => self.prepared_prompt(prompt, result),
            Event::PromptResolved(prompt, result) => {
                if self.preparing_prompt == Some(prompt.code) && self.consent_owner == Some(prompt.owner()) { self.resolve_prompt(prompt, result, true); }
                else { fallback_prompt_result(&self.runtime, prompt, result); }
            }
            Event::ConsentLaunched(code, result) => if result.is_err() && self.prompt.as_ref().is_some_and(|prompt| prompt.code == code) {
                if let Err(error) = result { feedback(format!("Recording permission: {error}"), true); }
                self.consent(code, false);
            },
            Event::LoadWaveform(owner, generation, row) => self.load_waveform(owner, generation, row),
            Event::Cached(before, data, revision) => {
                if let Some(row) = self.records.iter_mut().find(|row| same_content(row, &before)) {
                    row.waveform_data = data; row.waveform_revision = revision;
                }
            }
            Event::BufferWaveform(window, target, lease) => { if let Err(error) = crate::playback::buffer_waveform(window, target, lease) { feedback(error.to_string(), true); } }
            Event::External(owner, generation, rows, share) => {
                self.external.remove(&owner.window);
                let runtime = self.runtime.clone(); let completion = runtime.clone();
                accepted(&self.reader, "Library external preparation", rows, move |rows|
                    runtime.storage.ready().and_then(|()| external::prepare(&runtime.storage.platform, rows, share)),
                    move |rows, result| completion.complete(Event::ExternalReady(owner, generation, rows, share, result)));
            }
            Event::ExternalReady(owner, generation, rows, share, result) => {
                match result {
                    Ok(intent) if self.runtime.external_current(owner, generation, &rows) => {
                        self.external.insert(owner.window, ExternalReady { owner, generation, rows, share, intent });
                    }
                    Err(error) => external::failure(&self.runtime.storage.platform, share, &error),
                    _ => {},
                }
            }
            Event::Export(export) => {
                saves::enqueue_export(&self.saver, self.runtime.clone(), export);
            }
            Event::Recover(lifetime) => self.recover(lifetime),
            Event::SaveState(state) => { self.saves = state; self.publish(None, None); }
            Event::SaveRetired(ids) => {
                for id in &ids { self.saves.owners.remove(id); }
                self.saves.rows.retain(|row| !ids.contains(&row.id));
                self.saves.hidden = self.saves.owners.values().cloned().collect();
                self.publish(None, None);
            }
            Event::SaveFailure(error) => { self.saves.retry = true; feedback(error, true); self.publish(None, None); }
            Event::SaveAccepted(window, request, result) => self.runtime.admitted(window, request, result),
            Event::SaveDone(window, request, result, row, lifetime) => {
                self.runtime.view().exports.remove(&(window, request));
                if let Some(row) = &row { self.upsert(row.clone()); }
                self.changed(); self.publish(None, None);
                terminal(Some(&self.runtime), self.runtime.stamp(window), request, result, row, lifetime);
            }
            Event::SavedClaim(claim) => {
                if !claim.current() { return; }
                let window = claim.window(); self.saved.insert(window, claim.clone());
                let runtime = self.runtime.clone();
                if let Err(error) = self.runtime.post(move |env| {
                    if !claim.current() { return Ok(()); }
                    let request = claim.request();
                    if let Some(window) = window::get(window) {
                        window.update(env, Update::OpenSavedRecording(RecordingId { id: request.recording_id.clone(), revision: request.identity.clone() }))?;
                    }
                    let _ = runtime;
                    Ok(())
                }) { feedback(error.to_string(), true); }
            }
            Event::SavedFinished(window, token) => {
                if self.saved.get(&window).is_some_and(|claim| claim.request().token == token && !claim.current()) { self.saved.remove(&window); }
                let mut state = self.runtime.view();
                if state.claims.get(&window).is_some_and(|claim| claim.request().token == token && !claim.current()) { state.claims.remove(&window); }
            }
        }
    }
    fn tick(&mut self) {
        let now = Instant::now();
        if !self.ready && !self.loading && now >= self.next_ready {
            self.loading = true; let runtime = self.runtime.clone(); let completion = runtime.clone();
            accepted(&self.reader, "Library readiness", runtime, |runtime|
                runtime.storage.ready().and_then(|()| OutputConfig::read(&runtime.storage.prefs)),
                move |_, result| completion.complete(Event::Ready(result)));
        }
        let visible = self.runtime.view().views.values().any(|view| view.visible && view.scan_after.is_some_and(|after| now >= after));
        if self.ready && self.first_paint && visible && !self.scanning && now >= self.next_scan {
            self.start_scan();
        }
        self.settle_deferred();
        if self.planning == 0 && self.consent_owner.is_none() && self.prompts.is_empty() {
            if let Some((window, id)) = self.undo.as_ref().filter(|batch| batch.undo.deadline.is_some_and(|deadline| now >= deadline))
                .map(|batch| (batch.undo.window, batch.undo.id)) { self.commit(window, id); }
        }
        self.launch_prompt(); self.drain_external();
    }
    fn changed(&mut self) {
        self.change = self.change.saturating_add(1);
        { let mut state = self.runtime.view(); state.change = state.change.saturating_add(1); }
        self.proven.clear(); self.pending_scan = true; self.next_scan = Instant::now();
    }
    fn invalidate_saved(&self) { for claim in self.saved.values() { let _ = claim.invalidate(); } }
    fn upsert(&mut self, row: Recording) {
        if let Some(current) = self.records.iter_mut().find(|current| current.key == row.key) { *current = row; }
        else { self.records.push(row); }
        self.records.sort_by(|a, b| b.started_at_ms.cmp(&a.started_at_ms).then_with(|| b.created_at_ms.cmp(&a.created_at_ms)));
        // Reformat off-main on the writer terminal actor, never from a click.
        match presentation::rows(&self.runtime.storage.platform, &self.records) { Ok(rows) => self.rows = rows, Err(error) => self.failure = Some(error.to_string()) }
    }
    fn remove_exact(&mut self, row: &Recording) {
        let id = recording_id(row); self.records.retain(|current| recording_id(current) != id); self.rows.retain(|current| current.id != id);
        // Per-window accepted baselines, not only the worker cache, must retire
        // successful selected rows before hidden ownership is released.
        let mut state = self.runtime.view();
        state.selected.remove(&id);
        state.shown.retain(|(_, selected), _| *selected != id);
        if let Some(Ok(catalog)) = &mut state.catalog {
            catalog.rows.retain(|row| row.id != id);
            catalog.recordings.retain(|row| recording_id(row) != id);
        }
        for accepted in state.accepted.values_mut() {
            accepted.rows.retain(|row| row.id != id);
            accepted.recordings.retain(|row| recording_id(row) != id);
        }
    }
    fn load_first_paint(&mut self) {
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        let epoch = runtime.view().presentation;
        accepted(&self.reader, "Library first paint", runtime, |runtime| {
                let recordings = runtime.storage.library.list_known(false)?;
                let rows = presentation::rows(&runtime.storage.platform, &recordings)?;
                Ok(refresh::Snapshot { recordings, rows, proven: BTreeSet::new(), unavailable: Vec::new() })
        }, move |_, result| completion.complete(Event::FirstPaint(epoch, result)));
    }
    fn start_scan(&mut self) {
        let Some(config) = self.config.clone() else { return; };
        self.serial = self.serial.saturating_add(1);
        let (tickets, change, presentation) = { let state = self.runtime.view();
            (state.views.iter().filter(|(_, view)| view.visible && view.scan_after.is_some_and(|after| Instant::now() >= after))
                .map(|(&window, view)| (ViewKey { window, epoch: view.epoch }, view.request)).collect(), state.change, state.presentation) };
        let scan = Scan { serial: self.serial, change, presentation, tickets, claims: self.saved.clone(), resolved: BTreeMap::new() };
        self.scanning = true; self.pending_scan = false;
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.reader, "Library reconciliation", scan, move |scan| {
            runtime.storage.ready()?;
            let mut snapshot = refresh::reconcile(&runtime.storage.platform, &runtime.storage.roots, &runtime.storage.library,
                &runtime.storage.sql, &config, &mut || Ok(()))?;
            // The original selector survives catalog A->B adoption; its evidence
            // does not. Re-probe it on EVERY new scan captured for this claim.
            for (&window, claim) in &scan.claims {
                if !claim.current() { continue; }
                let request = claim.request();
                let key = storage::storage_key(request.storage, request.recording_id.clone())?;
                snapshot.unavailable.retain(|(before, identity)| *before != key || identity != &request.identity);
                match runtime.storage.library.classify_selection(&key, &request.identity, &mut || Ok(())) {
                    Ok(storage::SelectionObservation::Unavailable) => snapshot.unavailable.push((key, request.identity.clone())),
                    Ok(storage::SelectionObservation::Current) => {
                        if let Ok(selected) = runtime.storage.library.resolve_selected(&key, &request.identity, &mut || Ok(())) {
                            if snapshot.proven.contains(&recording_id(&selected)) && snapshot.recordings.iter()
                                .any(|row| same_content(row, &selected) && row.display_name == selected.display_name) {
                                scan.resolved.insert(window, selected);
                            }
                        }
                    },
                    Err(error) => { let _ = runtime.storage.platform.with_env(|env| {
                        bridge::log(env, 5, &format!("Saved notification selector remains uncertain: {error}")); Ok(())
                    }); },
                }
            }
            Ok(snapshot)
        },
            move |scan, result| completion.complete(Event::ScanDone(scan, result)));
    }
    fn publish(&self, scan: Option<Scan>, result: Option<Terminal>) {
        let runtime = self.runtime.clone(); let records = self.records.clone(); let proven = self.proven.clone();
        let unavailable = self.unavailable.clone();
        let first_paint = self.first_paint;
        let hidden: BTreeSet<_> = self.hidden.keys().cloned().chain(self.saves.hidden.iter().cloned()).collect();
        let mut rows = self.rows.clone();
        for row in &mut rows { row.busy = hidden.contains(&row.id) || runtime.storage.library.is_mutating(&row.id.id); }
        let undo = self.undo.as_ref().map(|batch| ui::Undo { id: batch.undo.id,
            message: if batch.undo.targets.len() == 1 { "Recording deleted.".into() } else { format!("{} recordings deleted.", batch.undo.targets.len()) },
            hidden: batch.undo.targets.iter().map(|item| recording_id(&item.held.row)).collect::<Vec<_>>().into() });
        let data = ui::LibraryData { revision: 0, rows: rows.into(), pending: self.saves.rows.clone().into(),
            authoritative: false, refreshing: false, failure: self.failure.clone(),
            retry_saves: self.saves.retry, undo, hidden: hidden.iter().cloned().collect::<Vec<_>>().into(), refreshed: None };
        // Hidden ownership is process authority, not a visibility callback. Update it
        // synchronously before any renderer can try to admit another command.
        runtime.view().hidden = hidden;
        let views: Vec<_> = runtime.view().views.iter().filter(|(_, view)| view.visible)
            .map(|(&window, view)| (ViewKey { window, epoch: view.epoch }, view.request)).collect();
        let posted = self.runtime.post(move |env| {
            for (owner, request) in views {
                let Some(window) = window::get(owner.window) else { continue; };
                let scan_ticket = scan.as_ref().and_then(|scan| scan.tickets.iter().find(|(key, r)| *key == owner && *r == request));
                let is_scan = scan.is_some();
                if is_scan && scan_ticket.is_none() { continue; }
                {
                    let state = runtime.view();
                    if is_scan && scan.as_ref().is_some_and(|scan| scan.change != state.change) { continue; }
                    if !state.views.get(&owner.window).is_some_and(|view| view.visible && view.epoch == owner.epoch && (!is_scan || view.request == request)) { continue; }
                }
                let (ui_accepts, ui_refreshing, ui_restore) = { let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
                    (if is_scan { ui.accepts_library_ticket(request) }
                    else { ui.accepts_library_updates() }, ui.library_refreshing(),
                        is_scan && request.is_some() && ui.accepts_playing_restore()) };
                if !ui_accepts { continue; }
                let claim = scan.as_ref().and_then(|scan| scan.claims.get(&owner.window));
                let explicit_open = claim.is_some_and(|claim| claim.current());
                let claim_ready = claim.is_none_or(|claim| claim.current() && window.accepts_input()
                    && !runtime.storage.library.is_mutating(&claim.request().recording_id)
                    && !runtime.view().hidden.contains(&RecordingId { id: claim.request().recording_id.clone(), revision: claim.request().identity.clone() })
                    && (scan.as_ref().and_then(|scan| scan.resolved.get(&owner.window)).is_some_and(|selected|
                        selected.key.id == claim.request().recording_id && selected.key.storage == claim.request().storage
                        && records.iter().any(|row| same_content(row, selected)) && proven.contains(&recording_id(selected))
                        && !runtime.storage.library.is_mutating(&selected.key.id) && !runtime.view().hidden.contains(&recording_id(selected)))
                        || unavailable.iter().any(|(key, identity)| key.id == claim.request().recording_id
                            && key.storage == claim.request().storage && identity == &claim.request().identity)));
                let mut next = data.clone();
                let mut state = runtime.view();
                if scan.as_ref().is_some_and(|scan| scan.change != state.change || scan.presentation != state.presentation)
                    || !state.views.get(&owner.window).is_some_and(|view| view.visible && view.epoch == owner.epoch
                        && (!is_scan || view.request == request)) { continue; }
                if first_paint && !is_scan { if let Some(view) = state.views.get_mut(&owner.window) {
                    if view.scan_after.is_none() { view.awaiting_frame = true; }
                } }
                let ready = is_scan && result.as_ref().is_some_and(|result| result.is_ok());
                let mut playing_restore = None;
                if is_scan {
                    if result.as_ref().is_some_and(|result| result.is_ok()) {
                        let accepted = AcceptedProjection { rows: data.rows.to_vec(), recordings: records.clone(), failure: data.failure.clone() };
                        state.catalog = Some(Ok(accepted.clone()));
                        state.accepted.insert(owner.window, accepted);
                    }
                    if let Some(view) = state.views.get_mut(&owner.window) {
                        view.ready = ready; view.spinner = false;
                        if !ui_restore || explicit_open { view.playing_restore = None; }
                        else if ready { playing_restore = view.playing_restore.take(); }
                        else { playing_restore = view.playing_restore.clone(); }
                    }
                    state.shown.retain(|(token, _), _| *token != owner.window);
                    state.selected.clear();
                    let still_shown: Vec<_> = state.shown.values().cloned().collect();
                    for row in still_shown { state.selected.insert(recording_id(&row), row); }
                    if ready { for row in &records { if proven.contains(&recording_id(row)) {
                        state.shown.insert((owner.window, recording_id(row)), row.clone());
                        state.selected.insert(recording_id(row), row.clone());
                    }} }
                }
                if !state.accepted.contains_key(&owner.window) {
                    if let Some(Ok(catalog)) = &state.catalog {
                        let catalog = catalog.clone();
                        state.accepted.insert(owner.window, catalog);
                    }
                }
                if is_scan && result.as_ref().is_some_and(|result| result.is_err()) {
                    state.accepted.entry(owner.window).or_default().failure = data.failure.clone();
                }
                if let Some(accepted) = state.accepted.get(&owner.window) {
                    let mut rows = accepted.rows.clone();
                    for row in &mut rows { row.busy = !state.shown.contains_key(&(owner.window, row.id.clone()))
                        || state.hidden.contains(&row.id) || runtime.storage.library.is_mutating(&row.id.id); }
                    next.rows = rows.into(); next.failure = accepted.failure.clone();
                } else {
                    // A status arriving before catalog first paint must not pin
                    // an empty baseline, nor leak a rejected scan's worker rows.
                    next.rows = Arc::default();
                    next.failure = state.catalog.as_ref().and_then(|catalog| catalog.as_ref().err()).cloned();
                }
                state.revision = state.revision.checked_add(1).ok_or_else(|| invalid("Library revisions exhausted"))?;
                next.revision = state.revision;
                next.authoritative = state.views.get(&owner.window).is_some_and(|view| view.ready);
                next.refreshing = !is_scan && ui_refreshing;
                if ready && claim_ready {
                    if let Some(request) = request { next.refreshed = Some(ui::LibraryRefreshReceipt { request,
                        proven: proven.iter().cloned().collect::<Vec<_>>().into(),
                        unavailable: unavailable.iter().map(|(key, identity)| RecordingId { id: key.id.clone(), revision: identity.clone() }).collect::<Vec<_>>().into(),
                        resolved: claim.and_then(|claim| scan.as_ref().and_then(|scan| scan.resolved.get(&owner.window)).map(|selected|
                            (RecordingId { id: claim.request().recording_id.clone(), revision: claim.request().identity.clone() }, recording_id(selected))))
                            .into_iter().collect::<Vec<_>>().into(), restore_playing: None }); }
                }
                state.published.insert(owner.window, next.clone());
                drop(state);
                if let (Some(proof), Some(receipt)) = (playing_restore.as_ref(), next.refreshed.as_mut()) {
                    let selected = proof.selected();
                    let id = recording_id(selected);
                    // Only a proven row from this accepted opening may be attached.
                    // Recheck live row and native transport without either lock
                    // spanning the direct reducer call. Never retain this candidate
                    // in the process projection or a later generic publication.
                    if window.accepts_input() && receipt.proven.contains(&id)
                        && next.rows.iter().any(|row| row.id == id && !row.busy)
                        && !next.hidden.contains(&id)
                        && runtime.visible_selection(owner.window, &id).is_ok_and(|row| same_content(&row, selected))
                        && crate::playback::playing_restore_current(proof) {
                        receipt.restore_playing = Some(id);
                    }
                }
                // This update can synchronously emit PlayRecording; all proof and
                // route checks are above it, never deferred until after delivery.
                window.update(env, Update::Library(next))?;
                if is_scan {
                    // UI may retain the exact notification while an editor, mutation
                    // or uncertain storage proof prevents consumption. Poll again with
                    // this same request, but obtain fresh proof on every pass.
                    let pending = request.is_some_and(|request| window.ui.lock().unwrap_or_else(|e| e.into_inner())
                        .pending_saved_open_refresh(request));
                    if pending { continue; }
                    // A failed scan delivered its error but is not a settled
                    // catalog miss. Keep this exact ticket for a fresh first
                    // success only while the original opening remains eligible.
                    if !ready && window.accepts_input() && playing_restore.as_ref().is_some_and(|proof|
                        crate::playback::playing_restore_current(proof))
                        && window.ui.lock().unwrap_or_else(|e| e.into_inner()).accepts_playing_restore() { continue; }
                    if let Some(request) = request {
                        let completion = result.clone().unwrap_or_else(|| Err("Library reconciliation incomplete".into()));
                        window.update(env, Update::Finished { request, result: completion })?;
                        let mut state = runtime.view();
                        if let Some(view) = state.views.get_mut(&owner.window).filter(|view| view.epoch == owner.epoch && view.request == Some(request)) { view.request = None; }
                    }
                    if ready && claim_ready { if let Some(claim) = claim { if claim.finish() {
                        runtime.complete(Event::SavedFinished(owner.window, claim.request().token.clone()));
                    } } }
                }
            }
            Ok(())
        });
        if let Err(error) = posted { feedback(format!("Library delivery: {error}"), true); }
    }
    fn recover(&mut self, lifetime: Option<WorkLifetime>) {
        saves::enqueue_recover(&self.saver, self.runtime.clone(), lifetime);
    }
}

impl Actor {
    fn maybe_migrate(&mut self) {
        if self.migrating { return; }
        let Some(config) = self.config.as_ref().filter(|config| config.tree_uri.is_none()).cloned() else { return; };
        let private = self.runtime.storage.roots.private.to_string_lossy();
        if self.runtime.storage.roots.default().ok().is_none_or(|target| target.directory_id == private) { return; }
        let candidates: Vec<_> = self.records.iter().filter(|row| row.key.storage == storage::StorageType::File
            && row.key.directory_id == private && self.proven.contains(&recording_id(row))
            && !self.runtime.storage.library.is_mutating(&row.key.id)).cloned().collect();
        if candidates.is_empty() { return; }
        // The default destination is pinned at batch admission, never reinterpreted
        // after a Settings tree change. Only proven private legacy rows migrate.
        self.migrating = true;
        self.move_records(config, None, Some(candidates), true);
    }
    fn move_records(&mut self, config: OutputConfig, lifetime: Option<WorkLifetime>, candidates: Option<Vec<Recording>>, quiet: bool) {
                let runtime = self.runtime.clone(); let completion = runtime.clone();
                accepted(&self.writer, "Library move", (config, lifetime, candidates, Vec::<Held>::new(), Vec::new(), Vec::<String>::new()),
                    move |(config, lifetime, candidates, held, copied, errors)| {
                        runtime.storage.ready()?;
                        let destination = runtime.storage.roots.writable(config)?;
                        let candidates = match candidates.take() { Some(rows) => rows, None => runtime.storage.library.list_known(false)? };
                        for row in candidates {
                            if row.key.directory_id == destination.directory_id || row.identity.trim().is_empty() { continue; }
                            if runtime.view().hidden.contains(&recording_id(&row)) { continue; }
                            let target = match runtime.hold(row) {
                                Ok(target) => target,
                                Err(Error::Io(error)) if error.kind() == io::ErrorKind::WouldBlock => continue,
                                Err(error) => { errors.push(error.to_string()); continue; }
                            };
                            held.push(target); // accepted value retains permit even on unwind
                            let target = held.last_mut().unwrap();
                            let result = runtime.storage.library.move_reserved(&mut target.permit, &destination, &mut || {
                                if let Some(lifetime) = lifetime.as_ref() { lifetime.check()?; } Ok(())
                            });
                            match result {
                                Ok((after, storage::DeleteOutcome::Deleted)) => copied.push((target.row.clone(), after, true)),
                                Ok((after, _)) => { copied.push((target.row.clone(), after, false)); errors.push("Moved copy verified, but source retirement remains pending".into()); }
                                Err(error) => errors.push(error.to_string()),
                            }
                        }
                        Ok(())
                    }, move |(_, lifetime, _, held, copied, mut errors), result| {
                        if let Err(error) = result { errors.push(error.to_string()); }
                        completion.complete(Event::Moved(held, copied, errors, lifetime, quiet));
                    });
    }
    fn run_mutation(&mut self, mutation: Mutation) {
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.writer, "Library mutation", mutation, move |mutation| {
            runtime.storage.ready()?;
            match mutation {
                Mutation::Rename(work, name) => runtime.storage.library.rename_reserved_receipt(
                    &mut work.target.permit, name, &mut || {
                        if let Some(lifetime) = &work.lifetime { lifetime.check()?; } Ok(())
                    }).map_err(Error::from),
                Mutation::Trim(work, config, start, end) => {
                    let destination = runtime.storage.roots.writable(config)?;
                    // Exact parser geometry, not catalog floor milliseconds, owns EOF.
                    let source = runtime.storage.library.inspect_recording(&work.target.row)?;
                    let actual = (u128::from(source.frames) * 1000 / u128::from(source.format.sample_rate)).max(1);
                    if u128::from(*start) >= actual || *end <= *start || u128::from(*end) > actual.saturating_add(1) {
                        return Err(invalid("Selected trim range no longer fits the recording"));
                    }
                    runtime.storage.library.trim_reserved(&mut work.target.permit, &destination, *start, *end,
                        config.format, config.compression, &mut || {
                            if let Some(lifetime) = &work.lifetime { lifetime.check()?; } Ok(())
                        }).map(storage::RenameReceipt::Terminal).map_err(Error::from)
                }
                Mutation::Recompress(selector, level, config, lifetime) => {
                    let destination = runtime.storage.roots.writable(config)?;
                    runtime.storage.library.recompress_reserved_from_catalog_fenced(selector, &destination, ExportFormat::Flac,
                        *level, &mut || { if let Some(lifetime) = lifetime.as_ref() { lifetime.check()?; } Ok(()) },
                        &mut || { if let Some(lifetime) = lifetime.as_ref() { lifetime.check()?; } Ok(()) })
                        .map(storage::RenameReceipt::Terminal).map_err(Error::from)
                }
            }
        }, move |mutation, result| match mutation {
            Mutation::Rename(work, _) => match result {
                Ok(storage::RenameReceipt::NeedsConsent { proof, consent: _ }) => completion.complete(Event::RenameConsent(work, proof)),
                result => completion.mutated(work, result.and_then(rename_terminal)),
            },
            Mutation::Trim(work, ..) => completion.mutated(work, result.and_then(rename_terminal)),
            Mutation::Recompress(selector, _, _, lifetime) => {
                drop(selector);
                let (row, result) = split(result.and_then(rename_terminal));
                completion.complete(Event::SaveDone(0, 0, result, row, lifetime));
            }
        });
    }
    fn plan_delete(&mut self, batch: Batch) {
        self.planning += 1;
        if let Some(undo) = &mut self.undo { undo.undo.suspend(); }
        self.invalidate_saved();
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.writer, "Library delete planning", batch, move |batch| {
                runtime.storage.ready()?;
                let mut items = Vec::with_capacity(batch.rows.len());
                for held in &batch.rows {
                    let proof = runtime.storage.library.snapshot_delete_proof(&held.row, &mut || {
                        if let Some(lifetime) = &batch.lifetime { lifetime.check()?; } Ok(())
                    })?;
                    // Permission planning is advisory. A failed owner query cannot
                    // grant deletion; the exact core proof still guards every attempt.
                    let prompt = delete::needs_consent(&runtime.storage.platform, &held.row).unwrap_or(false);
                    items.push((proof, prompt));
                }
                Ok(DeletePlan { items })
        }, move |batch, result| completion.complete(Event::DeletePlanned(batch, result)));
        self.publish(None, None);
    }
    fn next_batch(&mut self) -> Result<u64> {
        self.next_delete = self.next_delete.checked_add(1).ok_or_else(|| invalid("Delete batch identities exhausted"))?;
        Ok(self.next_delete)
    }
    fn delete_planned(&mut self, batch: Batch, result: Result<DeletePlan>) {
        self.planning = self.planning.saturating_sub(1);
        let plan = match result {
            Ok(plan) => plan,
            Err(error) => {
                let Batch { owner, request, rows, lifetime } = batch;
                drop(rows); self.settle_deferred(); self.changed(); self.publish(None, None);
                terminal(Some(&self.runtime), owner, request, Err(error.to_string()), None, lifetime); return;
            }
        };
        self.adopt_delete_plan(batch, plan);
    }
    fn adopt_delete_plan(&mut self, batch: Batch, plan: DeletePlan) {
        // A second Activity never inherits another Activity's Undo. Keep its exact
        // accepted permits/proofs queued until the prior ownership can be claimed.
        if let Some(previous) = self.undo.as_ref().filter(|prior| prior.undo.window != batch.owner.window) {
            let previous = (previous.undo.window, previous.undo.id);
            self.commit(previous.0, previous.1);
            if self.undo.is_some() { self.planned.push_back((batch, plan)); return; }
        }
        let Batch { owner, request, rows, lifetime } = batch;
        let mut direct = Vec::new(); let mut prompt = VecDeque::new();
        for (held, (proof, ask)) in rows.into_iter().zip(plan.items) {
            if !ask { self.hidden.insert(recording_id(&held.row), held.row.clone()); }
            let item = DeleteItem { held, proof, ask };
            if ask { prompt.push_back(item); } else { direct.push(item); }
        }
        let lifetimes: Vec<_> = lifetime.into_iter().map(Arc::new).collect();
        if !direct.is_empty() {
            match self.next_batch() {
                Ok(id) => {
                    let mut prior = self.undo.take().unwrap_or_else(|| UndoBatch { undo: delete::Undo { id, window: owner.window,
                        deadline: None, targets: Vec::new() }, lifetimes: Vec::new() });
                    let inherited_exit = self.deferred_commit == Some((prior.undo.window, prior.undo.id));
                    prior.undo.id = id;
                    if inherited_exit { self.deferred_commit = Some((prior.undo.window, id)); }
                    prior.undo.targets.append(&mut direct);
                    prior.lifetimes.extend(lifetimes.iter().cloned());
                    self.undo = Some(prior);
                }
                Err(error) => { feedback(error.to_string(), true); for item in &direct { self.hidden.remove(&recording_id(&item.held.row)); } }
            }
        }
        if !prompt.is_empty() {
            match self.next_batch() {
                Ok(id) => {
                    self.deleting.insert(id);
                    self.execute_delete(DeleteRun::new(id, owner.window, prompt, lifetimes), None);
                }
                Err(error) => { feedback(error.to_string(), true); for item in &prompt { self.hidden.remove(&recording_id(&item.held.row)); } }
            }
        }
        // Work::Delete is a planning handoff, not the 4.5s Undo timer. Clearing it
        // here permits additional exact selections to extend the cumulative batch.
        terminal(Some(&self.runtime), owner, request, Ok(()), None, None);
        self.rearm_undo(); self.changed(); self.publish(None, None);
        if self.deferred_commit.is_some_and(|(window,id)| self.undo.as_ref().is_some_and(|batch| batch.undo.matches(id,window))) || !self.runtime.live(owner) {
            if let Some((window, id)) = self.undo.as_ref().map(|batch| (batch.undo.window, batch.undo.id)) { self.commit(window, id); }
        }
    }
    fn rearm_undo(&mut self) {
        if self.planning != 0 || self.consent_owner.is_some() || !self.prompts.is_empty() { return; }
        if let Some(batch) = &mut self.undo {
            if self.prompt_paused.contains(&batch.undo.window) { return; }
            if batch.undo.deadline.is_none() { batch.undo.arm(Instant::now(), presentation::undo_timeout(&self.runtime.storage.platform)); }
        }
    }
    fn consent_holds_window(&self, window: i64) -> bool {
        self.consent_owner.is_some_and(|owner| match owner {
            ConsentOwner::Delete(_, token) | ConsentOwner::Rename(token, _) => token == window,
        }) || self.prompt.as_ref().is_some_and(|prompt| prompt.window() == window)
            || self.prompts.iter().any(|prompt| prompt.window() == window)
    }
    fn settle_deferred(&mut self) {
        if self.planning != 0 || self.consent_owner.is_some() || !self.prompts.is_empty() { return; }
        if let Some((window, id)) = self.deferred_commit.take() { self.commit(window, id); }
        if let Some((window, id)) = self.undo.as_ref().filter(|batch|
            !self.prompt_paused.contains(&batch.undo.window) &&
            !self.runtime.view().views.get(&batch.undo.window).is_some_and(|view| view.visible))
            .map(|batch| (batch.undo.window, batch.undo.id)) { self.commit(window, id); }
        while let Some((batch, plan)) = self.planned.pop_front() {
            self.adopt_delete_plan(batch, plan);
            if self.consent_owner.is_some() || !self.prompts.is_empty() { break; }
        }
        self.rearm_undo();
    }
    fn commit(&mut self, window: i64, id: u64) {
        if !self.undo.as_ref().is_some_and(|batch| batch.undo.matches(id, window)) { return; }
        if self.planning != 0 || self.consent_owner.is_some() || !self.prompts.is_empty() {
            self.deferred_commit = Some((window, id)); return;
        }
        // Compare-and-take is the single timer, panel-exit and detach linearization.
        let batch = self.undo.take().unwrap(); self.deferred_commit = None;
        self.deleting.insert(id);
        self.execute_delete(DeleteRun::new(id, window, batch.undo.targets.into(), batch.lifetimes), None);
        self.publish(None, None);
    }
    fn execute_delete(&self, run: DeleteRun, approved: Option<DeleteItem>) {
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.writer, "Library deletion", (run, approved), move |(run, approved)| {
            let lifetimes = run.lifetimes.clone();
            let mut check = || { for lifetime in &lifetimes { lifetime.check()?; } Ok(()) };
            if let Some(item) = approved.as_mut() {
                let row = item.held.row.clone();
                let result = runtime.storage.library.delete_after_consent_receipt(&mut item.held.permit, item.proof.clone(), &mut check);
                record_delete_receipt(run, &row, result.map_err(Error::from));
                if let Some(item) = approved.take() { run.retained.push(item.held); }
            }
            while !run.items.is_empty() {
                let (row, result) = {
                    let item = run.items.front_mut().unwrap();
                    let row = item.held.row.clone();
                    let result = if item.ask && runtime.storage.platform.sdk >= 30 {
                    // The queued proof stays immutable. Only the active prompt
                    // performs its full revalidation and creates a write request.
                    Ok(storage::DeleteReceipt::NeedsConsent { proof: item.proof.clone(), consent: storage::ProviderConsent::marker() })
                } else {
                    runtime.storage.library.prepare_delete_consent(&mut item.held.permit, item.proof.clone(), &mut check)
                    };
                    (row, result)
                };
                match result {
                    Ok(storage::DeleteReceipt::NeedsConsent { proof, consent }) => {
                        let mut item = run.items.pop_front().unwrap();
                        item.proof = proof; run.waiting = Some((item, consent)); break;
                    }
                    result => record_delete_receipt(run, &row, result.map_err(Error::from)),
                }
                let item = run.items.pop_front().unwrap();
                run.retained.push(item.held);
            }
            Ok(())
        }, move |(mut run, approved), result| {
            if let Some(item) = approved { run.retained.push(item.held); }
            if let Err(error) = result { run.errors.push(error.to_string()); }
            completion.complete(Event::DeleteDone(run));
        });
    }
    fn delete_done(&mut self, mut run: DeleteRun) {
        if !self.deleting.contains(&run.id) { return; }
        if let Some((item, _old_transport)) = run.waiting.take() {
            self.hidden.remove(&recording_id(&item.held.row));
            self.queue_prompt(ConsentWork::Delete { run, item });
            self.publish(None, None);
        } else { self.finish_delete(run); }
    }
    fn finish_delete(&mut self, run: DeleteRun) {
        if !self.deleting.remove(&run.id) { return; }
        if self.consent_owner == Some(ConsentOwner::Delete(run.id, run.window)) { self.consent_owner = None; }
        // Report before optimistic release. A successful physical receipt remains
        // deleted even when metadata cleanup failed; never retry those bytes.
        reconcile_delete_projection(&self.runtime, &run);
        for row in &run.deleted {
            let id = recording_id(row);
            self.records.retain(|recording| recording_id(recording) != id);
            self.rows.retain(|recording| recording.id != id);
        }
        for row in &run.targets { self.hidden.remove(&recording_id(row)); }
        drop(run); self.changed(); self.settle_deferred(); self.publish(None, None);
    }
    fn queue_prompt(&mut self, work: ConsentWork) {
        if let ConsentWork::Rename { work: rename, .. } = &work {
            if self.runtime.view().retired_hosts.get(&rename.owner.window) == Some(&false) {
                if let ConsentWork::Rename { work, .. } = work { self.runtime.mutated(work, Err(invalid("Rename permission host retired"))); }
                return;
            }
        }
        if self.next_prompt > CONSENT_END {
            let error = "Recording permission request identities exhausted".to_owned();
            match work {
                ConsentWork::Rename { work, .. } => self.runtime.mutated(work, Err(invalid(&error))),
                ConsentWork::Delete { mut run, item } => {
                    run.errors.push(error); run.retained.push(item.held);
                    while let Some(item) = run.items.pop_front() { run.retained.push(item.held); }
                    self.finish_delete(run);
                }
            }
            return;
        }
        let code = self.next_prompt; self.next_prompt += 1;
        let prompt = Prompt { code, work, pending: None, launched: false };
        if self.consent_owner == Some(prompt.owner()) { self.prompts.push_front(prompt); }
        else { self.prompts.push_back(prompt); }
        if let Some(undo) = &mut self.undo { undo.undo.suspend(); }
        self.launch_prompt();
    }
    fn launch_prompt(&mut self) {
        if self.preparing_prompt.is_some() { return; }
        if self.prompt.is_none() {
            let index = match self.consent_owner {
                Some(owner) => self.prompts.iter().position(|prompt| prompt.owner() == owner),
                None => (!self.prompts.is_empty()).then_some(0),
            };
            let Some(index) = index else { return; };
            self.prompt = self.prompts.remove(index);
        }
        let Some(prompt) = self.prompt.as_ref() else { return; };
        if prompt.launched { return; }
        let may_transfer = match &prompt.work {
            ConsentWork::Delete { .. } => true,
            ConsentWork::Rename { work, .. } => self.runtime.view().retired_hosts.get(&work.owner.window) == Some(&true),
        };
        let target = window::get(prompt.window()).filter(|window| window.accepts_input())
            .or_else(|| may_transfer.then(|| window::all().into_iter().find(|window| window.accepts_input())).flatten());
        let Some(window) = target else { return; };
        if prompt.pending.is_none() {
            let prompt = self.prompt.take().unwrap();
            self.consent_owner = Some(prompt.owner()); self.preparing_prompt = Some(prompt.code);
            let runtime = self.runtime.clone(); let completion = runtime.clone();
            accepted(&self.writer, "Recording permission preparation", prompt, move |prompt| {
                match &mut prompt.work {
                    ConsentWork::Delete { run, item } => {
                        let lifetimes = run.lifetimes.clone();
                        let mut check = || { for lifetime in &lifetimes { lifetime.check()?; } Ok(()) };
                        if runtime.storage.platform.sdk >= 30 {
                            while run.group.len() + 1 < delete::WRITE_REQUEST_LIMIT
                                && run.items.front().is_some_and(|item| item.held.row.key.storage == storage::StorageType::MediaStore) {
                                run.group.push_back(run.items.pop_front().unwrap());
                            }
                            runtime.storage.library.validate_delete_proof(&item.proof, &mut check)?;
                            let mut index = 0;
                            while index < run.group.len() {
                                let result = runtime.storage.library.validate_delete_proof(&run.group[index].proof, &mut check);
                                match result {
                                    Ok(()) => index += 1,
                                    Err(error) => {
                                        let invalid = run.group.remove(index).unwrap();
                                        run.errors.push(format!("{}: {error}", invalid.held.row.display_name));
                                        run.retained.push(invalid.held);
                                    }
                                }
                            }
                            check()?;
                            let targets: Vec<_> = std::iter::once(&item.held.row).chain(run.group.iter().map(|item| &item.held.row)).cloned().collect();
                            delete::write_request(&runtime.storage.platform, &targets).map(PromptResult::Pending)
                        } else {
                            match runtime.storage.library.prepare_delete_consent(&mut item.held.permit, item.proof.clone(), &mut check)? {
                                storage::DeleteReceipt::NeedsConsent { proof, consent } => {
                                    item.proof = proof;
                                    Ok(PromptResult::Pending(consent.into_platform::<jni::objects::GlobalRef>()?))
                                }
                                receipt => Ok(PromptResult::Deleted(receipt)),
                            }
                        }
                    }
                    ConsentWork::Rename { work, proof } => {
                        let mut check = || { if let Some(lifetime) = &work.lifetime { lifetime.check()?; } Ok(()) };
                        if runtime.storage.platform.sdk >= 30 {
                            runtime.storage.library.validate_rename_proof(&mut work.target.permit, proof, &mut check)?;
                            check()?;
                            delete::write_request(&runtime.storage.platform, std::slice::from_ref(&work.target.row)).map(PromptResult::Pending)
                        } else {
                            match runtime.storage.library.prepare_rename_consent(&mut work.target.permit, proof, &mut check)? {
                                storage::RenameReceipt::Terminal(row) => Ok(PromptResult::Renamed(row)),
                                storage::RenameReceipt::NeedsConsent { proof: same, consent } => {
                                    *proof = same;
                                    Ok(PromptResult::Pending(consent.into_platform::<jni::objects::GlobalRef>()?))
                                }
                            }
                        }
                    }
                }
            }, move |prompt, result| completion.complete(Event::PromptPrepared(prompt, result)));
            return;
        }
        let prompt = self.prompt.as_mut().unwrap();
        let token = window.token; let code = prompt.code; let pending = prompt.pending.as_ref().unwrap().clone();
        let mut selected = vec![prompt.selected().clone()];
        if let ConsentWork::Delete { run, .. } = &prompt.work { selected.extend(run.group.iter().map(|item| item.held.row.clone())); }
        prompt.launched = true; // claim before JNI/reentrant Activity result
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        if let Err(error) = runtime.post(move |env| {
            let result = selected.iter().try_for_each(crate::playback::stop_selected).and_then(|()| {
                window::get(token).filter(|window| window.accepts_input())
                    .ok_or_else(|| Error::Unavailable("Recording permission host retired".into()))
                    .and_then(|window| delete::launch(env, window.activity.as_obj(), code, &pending))
            });
            completion.complete(Event::ConsentLaunched(code, result)); Ok(())
        }) { self.runtime.complete(Event::ConsentLaunched(code, Err(error))); }
    }
    fn prepared_prompt(&mut self, mut prompt: Prompt, result: Result<PromptResult>) {
        if self.preparing_prompt != Some(prompt.code) || self.consent_owner != Some(prompt.owner()) {
            fallback_prompt_result(&self.runtime, prompt, result); return;
        }
        self.preparing_prompt = None;
        match result {
            Ok(PromptResult::Pending(pending)) => {
                let retired = matches!(&prompt.work, ConsentWork::Rename { work, .. }
                    if self.runtime.view().retired_hosts.get(&work.owner.window) == Some(&false));
                if retired { self.resolve_prompt(prompt, Err(invalid("Rename permission host retired")), false); }
                else {
                    if let ConsentWork::Delete { run, .. } = &prompt.work { for item in &run.group { self.hidden.remove(&recording_id(&item.held.row)); } }
                    prompt.pending = Some(pending); self.prompt = Some(prompt); self.publish(None, None); self.launch_prompt();
                }
            }
            result => self.resolve_prompt(prompt, result, false),
        }
    }
    fn retire_rename_prompts(&mut self, window: i64) {
        if self.runtime.view().retired_hosts.get(&window) != Some(&false) { return; }
        let matches = |prompt: &Prompt| matches!(&prompt.work, ConsentWork::Rename { work, .. } if work.owner.window == window);
        let mut retired = Vec::new();
        if self.prompt.as_ref().is_some_and(&matches) { if let Some(prompt) = self.prompt.take() { retired.push(prompt); } }
        let mut retained = VecDeque::new();
        while let Some(prompt) = self.prompts.pop_front() {
            if matches(&prompt) { retired.push(prompt); } else { retained.push_back(prompt); }
        }
        self.prompts = retained;
        for prompt in retired {
            if self.consent_owner == Some(prompt.owner()) { self.consent_owner = None; }
            abandon_prompt(&self.runtime, prompt, "Rename permission host retired".into());
        }
        // A worker already executing may have physically succeeded. Its result
        // remains owned; only a returned ungranted Pending is cancelled above.
    }
    fn consent(&mut self, code: i32, approved: bool) {
        if self.prompt.as_ref().is_none_or(|prompt| prompt.code != code || !prompt.launched) { return; }
        let prompt = self.prompt.take().unwrap();
        if !approved {
            match prompt.work {
                ConsentWork::Delete { mut run, item } => {
                    run.retained.push(item.held);
                    while let Some(item) = run.group.pop_front() { run.retained.push(item.held); }
                    while let Some(item) = run.items.pop_front() { run.retained.push(item.held); }
                    self.finish_delete(run);
                }
                ConsentWork::Rename { work, .. } => {
                    self.consent_owner = None;
                    self.runtime.mutated(work, Err(Error::Unavailable("Rename cancelled".into())));
                    self.settle_deferred();
                }
            }
            return;
        }
        // Keep consent_owner and code claimed while exact granted retry runs. No
        // unrelated prompt or Undo deadline may pass this logical batch boundary.
        self.preparing_prompt = Some(code);
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.writer, "Granted recording mutation", prompt, move |prompt| match &mut prompt.work {
            ConsentWork::Delete { run, item } => {
                let lifetimes = run.lifetimes.clone();
                let mut check = || { for lifetime in &lifetimes { lifetime.check()?; } Ok(()) };
                let result = runtime.storage.library.delete_after_consent_receipt(&mut item.held.permit, item.proof.clone(), &mut check);
                record_delete_receipt(run, &item.held.row, result.map_err(Error::from));
                while !run.group.is_empty() {
                    let (row, result) = { let item = run.group.front_mut().unwrap();
                        (item.held.row.clone(), runtime.storage.library.delete_after_consent_receipt(&mut item.held.permit, item.proof.clone(), &mut check)) };
                    record_delete_receipt(run, &row, result.map_err(Error::from));
                    let item = run.group.pop_front().unwrap(); run.retained.push(item.held);
                }
                Ok(PromptResult::GroupApplied)
            }
            ConsentWork::Rename { work, proof } => runtime.storage.library.rename_after_consent(&mut work.target.permit, proof,
                &mut || { if let Some(lifetime) = &work.lifetime { lifetime.check()?; } Ok(()) })
                .map(PromptResult::Renamed).map_err(Error::from),
        }, move |prompt, result| completion.complete(Event::PromptResolved(prompt, result)));
    }
    fn resolve_prompt(&mut self, prompt: Prompt, result: Result<PromptResult>, granted: bool) {
        let owner = prompt.owner();
        if self.preparing_prompt == Some(prompt.code) { self.preparing_prompt = None; }
        match prompt.work {
            ConsentWork::Delete { mut run, item } => {
                match result {
                    Ok(PromptResult::GroupApplied) => {},
                    Ok(PromptResult::Deleted(receipt)) => record_delete_receipt(&mut run, &item.held.row, Ok(receipt)),
                    result => {
                        record_delete_receipt(&mut run, &item.held.row, Err(result.err().unwrap_or_else(|| invalid("Unexpected repeated recording permission challenge"))));
                        if granted { while let Some(item) = run.items.pop_front() { run.retained.push(item.held); } }
                    }
                }
                run.retained.push(item.held);
                if granted { while let Some(item) = run.group.pop_front() { run.retained.push(item.held); } }
                else { while let Some(item) = run.group.pop_back() { run.items.push_front(item); } }
                self.execute_delete(run, None);
            }
            ConsentWork::Rename { work, .. } => {
                if self.consent_owner == Some(owner) { self.consent_owner = None; }
                let result = match result {
                    Ok(PromptResult::Renamed(row)) => Ok(row),
                    Ok(_) => Err(invalid("Unexpected repeated recording permission challenge")),
                    Err(error) => Err(error),
                };
                self.runtime.mutated(work, result); self.settle_deferred();
            }
        }
    }
    fn load_waveform(&self, owner: ViewKey, generation: u64, row: Recording) {
        let runtime = self.runtime.clone(); let completion = runtime.clone();
        accepted(&self.waves, "Library waveform", row, move |row| {
            let id = recording_id(row);
            let trusted = runtime.detail_current(owner, generation, row);
            let mut check = || if runtime.detail_current(owner, generation, row) { Ok(()) }
                else { Err(io::Error::new(io::ErrorKind::Interrupted, "Waveform owner retired")) };
            let cache = waveform::load(&runtime.storage.library, row, trusted, &mut check, |waveform| {
                let id = id.clone(); let selected = row.clone(); let callback = runtime.clone();
                if let Err(error) = runtime.post(move |env| {
                    if !callback.detail_current(owner, generation, &selected) { return Ok(()); }
                    if let Some(window) = window::get(owner.window) {
                        let accepts = window.ui.lock().unwrap_or_else(|e| e.into_inner()).accepts_recording_detail(&id);
                        if accepts { window.update(env, Update::Waveform { target: ui::Timeline::Recording(id), waveform })?; }
                    }
                    Ok(())
                }) { feedback(error.to_string(), true); }
            })?;
            if let Some((data, revision)) = &cache {
                check()?;
                match runtime.storage.library.update_waveform(row, data.clone(), revision.clone()) {
                    Ok(()) => {},
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => return Ok(None),
                    Err(error) => return Err(error.into()),
                }
            }
            Ok(cache)
        }, move |row, result| match result {
            Ok(Some((data, revision))) => completion.complete(Event::Cached(row, data, revision)),
            Err(Error::Io(error)) if error.kind() == io::ErrorKind::Interrupted => {},
            Err(error) => { feedback(format!("Couldn't load waveform: {error}"), true);
                completion.complete(Event::Reconcile); },
            _ => {},
        });
    }
    fn drain_external(&mut self) {
        let tokens: Vec<_> = self.external.keys().copied().collect();
        for token in tokens {
            let Some(pending) = self.external.get(&token) else { continue; };
            if !self.runtime.external_current(pending.owner, pending.generation, &pending.rows) {
                self.external.remove(&token); continue;
            }
            if window::get(token).is_none_or(|window| !window.accepts_input()) { continue; }
            // Consume before dispatch; the helper parks only this exact prepared
            // request on focus-only loss and never re-verifies/submits a new one.
            let pending = self.external.remove(&token).unwrap();
            external::deliver(self.runtime.clone(), pending);
        }
    }
}
fn split(result: Result<Recording>) -> (Option<Recording>, Terminal) {
    match result { Ok(row) => (Some(row), Ok(())), Err(error) => (None, Err(error.to_string())) }
}
fn rename_terminal(receipt: storage::RenameReceipt) -> Result<Recording> {
    match receipt { storage::RenameReceipt::Terminal(row) => Ok(row),
        storage::RenameReceipt::NeedsConsent { .. } => Err(invalid("Unexpected repeated recording permission challenge")) }
}
fn record_delete_receipt(run: &mut DeleteRun, row: &Recording, result: Result<storage::DeleteReceipt>) {
    match result {
        Ok(storage::DeleteReceipt::Deleted { cleanup_error }) => {
            run.deleted.push(row.clone());
            if let Some(error) = cleanup_error { run.errors.push(format!("{}: metadata cleanup: {error}", row.display_name)); }
        }
        Ok(storage::DeleteReceipt::Terminal(storage::DeleteOutcome::Deleted)) => run.deleted.push(row.clone()),
        Ok(storage::DeleteReceipt::NeedsConsent { .. }) => run.errors.push(format!("{}: repeated permission challenge rejected", row.display_name)),
        Ok(storage::DeleteReceipt::Terminal(_)) => run.errors.push(format!("{}: deletion could not be confirmed", row.display_name)),
        Err(error) => run.errors.push(format!("{}: {error}", row.display_name)),
    }
}

/// Common normal/disconnected terminal. Every permit is still held here, so a
/// later same-ID operation cannot own any of the exact targets being released.
fn reconcile_delete_projection(runtime: &LibraryRuntime, run: &DeleteRun) {
    if !run.errors.is_empty() { feedback(run.errors.join("\n"), true); }
    let deleted: BTreeSet<_> = run.deleted.iter().map(recording_id).collect();
    let targets: BTreeSet<_> = run.targets.iter().map(recording_id).collect();
    let mut state = runtime.view();
    // Successful physical deletion is retired before releasing hidden targets,
    // including success whose metadata cleanup reported a secondary failure.
    state.selected.retain(|id, _| !deleted.contains(id));
    state.shown.retain(|(_, id), _| !deleted.contains(id));
    if let Some(Ok(catalog)) = &mut state.catalog {
        catalog.rows.retain(|row| !deleted.contains(&row.id));
        catalog.recordings.retain(|row| !deleted.contains(&recording_id(row)));
    }
    for accepted in state.accepted.values_mut() {
        accepted.rows.retain(|row| !deleted.contains(&row.id));
        accepted.recordings.retain(|row| !deleted.contains(&recording_id(row)));
    }
    state.hidden.retain(|id| !targets.contains(id));
    for data in state.published.values_mut() {
        data.rows = data.rows.iter().filter(|row| !deleted.contains(&row.id)).cloned().collect::<Vec<_>>().into();
        data.hidden = data.hidden.iter().filter(|id| !targets.contains(*id)).cloned().collect::<Vec<_>>().into();
        if data.undo.as_ref().is_some_and(|undo| undo.id == run.id) { data.undo = None; }
        data.refreshed = None;
    }
    state.change = state.change.saturating_add(1);
}
fn finish_detached_delete(runtime: &LibraryRuntime, run: DeleteRun) {
    reconcile_delete_projection(runtime, &run);
    let terminal_id = run.id;
    // Retire the permits and counted lifetimes before main computes current busy
    // state. This is cleanup only: no provider call, proof refresh or retry.
    drop(run);
    let callback = runtime.clone();
    if let Err(error) = runtime.post(move |env| {
        let owners: Vec<_> = callback.view().views.iter().filter(|(_, view)| view.visible)
            .map(|(&window, view)| ViewKey { window, epoch: view.epoch }).collect();
        for owner in owners {
            let Some(window) = window::get(owner.window) else { continue; };
            let refreshing = { let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
                if !ui.accepts_library_updates() { continue; } ui.library_refreshing() };
            let data = {
                let mut state = callback.view();
                if !state.views.get(&owner.window).is_some_and(|view| view.visible && view.epoch == owner.epoch) { continue; }
                let Some(mut data) = state.published.get(&owner.window).cloned() else { continue; };
                if data.undo.as_ref().is_some_and(|undo| undo.id == terminal_id) { data.undo = None; }
                if let Some(accepted) = state.accepted.get(&owner.window) { data.rows = accepted.rows.clone().into(); }
                let mut rows = data.rows.to_vec();
                for row in &mut rows { row.busy = !state.shown.contains_key(&(owner.window, row.id.clone()))
                    || state.hidden.contains(&row.id) || callback.storage.library.is_mutating(&row.id.id); }
                data.rows = rows.into(); data.hidden = state.hidden.iter().cloned().collect::<Vec<_>>().into();
                data.refreshed = None; data.refreshing = refreshing;
                state.revision = state.revision.checked_add(1).ok_or_else(|| invalid("Library revisions exhausted"))?;
                data.revision = state.revision; state.published.insert(owner.window, data.clone()); data
            };
            window.update(env, Update::Library(data))?;
        }
        Ok(())
    }) { crate::report_unexpected(&format!("Delete terminal projection: {error}")); }
}

impl LibraryRuntime {
    fn mutated(&self, work: HeldWork, result: Result<Recording>) {
        if !work.saved { if let Ok(row) = &result {
            if let Err(error) = crate::playback::recording_renamed(&work.target.row, row) {
                feedback(format!("Recording renamed; player metadata: {error}"), true);
            }
        } }
        let (row, result) = split(result);
        self.complete(Event::Mutated(work, row, result));
    }
    /// A disconnected actor cannot consume ownership. Still settle exact UI and
    /// process receipts once, without retrying a possibly committed physical call.
    fn complete(&self, event: Event) {
        let Err(error) = self.send.send(event) else { return; };
        match error.0 {
            Event::Mutated(work, row, result) => mutation_terminal(self, work, row, result),
            Event::SaveDone(window, request, result, row, lifetime) => {
                self.view().exports.remove(&(window, request));
                terminal(Some(self), self.stamp(window), request, result, row, lifetime);
            }
            Event::SaveAccepted(window, request, result) => self.admitted(window, request, result),
            Event::DeletePlanned(batch, result) => {
                let error = result.err().map_or_else(|| stopped().to_string(), |e| e.to_string());
                terminal(Some(self), batch.owner, batch.request, Err(error), None, batch.lifetime);
            }
            Event::DeleteDone(run) => finish_detached_delete(self, run),
            Event::RenameConsent(work, _) => mutation_terminal(self, work, None, Err(stopped().to_string())),
            Event::PromptPrepared(prompt, result) | Event::PromptResolved(prompt, result) => fallback_prompt_result(self, prompt, result),
            Event::ExternalReady(_, _, _, share, result) => external::failure(&self.storage.platform, share,
                &result.err().unwrap_or_else(stopped)),
            Event::Moved(_, _, errors, _, quiet) => {
                if quiet { for error in errors { let _ = self.storage.platform.with_env(|env| {
                    bridge::log(env, 5, &format!("Legacy recording migration: {error}")); Ok(())
                }); } }
                else { feedback(if errors.is_empty() { "Recordings moved; Library delivery unavailable".into() } else { errors.join("\n") }, !errors.is_empty()); }
            }
            _ => feedback(stopped().to_string(), true),
        }
    }
}
fn mutation_terminal(runtime: &LibraryRuntime, work: HeldWork, row: Option<Recording>, result: Terminal) {
    let HeldWork { target, owner, request, lifetime, saved } = work;
    let message = (!saved).then(|| row.as_ref().map(|row| format!("Renamed to {}", row.display_name))).flatten();
    drop(target);
    terminal_named(Some(runtime), owner, request, result, if saved { row } else { None }, lifetime, message);
}
fn abandon_prompt(runtime: &LibraryRuntime, prompt: Prompt, error: String) {
    match prompt.work {
        ConsentWork::Rename { work, .. } => mutation_terminal(runtime, work, None, Err(error)),
        ConsentWork::Delete { mut run, item } => { run.errors.push(error); run.retained.push(item.held); finish_detached_delete(runtime, run); },
    }
}
fn fallback_prompt_result(runtime: &LibraryRuntime, prompt: Prompt, result: Result<PromptResult>) {
    match prompt.work {
        ConsentWork::Rename { work, .. } => {
            let result = match result { Ok(PromptResult::Renamed(row)) => Ok(row),
                Err(error) => Err(error), _ => Err(stopped()) };
            runtime.mutated(work, result);
        }
        ConsentWork::Delete { mut run, item } => {
            match result {
                Ok(PromptResult::GroupApplied) => {},
                Ok(PromptResult::Deleted(receipt)) => record_delete_receipt(&mut run, &item.held.row, Ok(receipt)),
                Err(error) => record_delete_receipt(&mut run, &item.held.row, Err(error)),
                _ => record_delete_receipt(&mut run, &item.held.row, Err(stopped())),
            }
            run.retained.push(item.held);
            finish_detached_delete(runtime, run);
        }
    }
}

pub fn submit_saved_playback(claim: crate::activity_intent::Claim) -> Result<()> {
    let owner = runtime()?;
    { let mut state = owner.view();
        if let Some(view) = state.views.get_mut(&claim.window()) { view.playing_restore = None; }
        state.claims.insert(claim.window(), claim.clone());
    }
    owner.send(Event::SavedClaim(claim))
}
impl LibraryRuntime {
    fn admitted(&self, owner: i64, request: Request, result: Terminal) {
        admission_terminal(owner, request, result);
    }
}
fn main_post(platform: &Platform, work: impl FnOnce(&mut jni::JNIEnv<'_>) -> Result<()> + Send + 'static) -> Result<()> {
    platform.with_env(|env| { dispatch::post(platform, env, 0, work)?; Ok(()) })
}
fn admission_terminal(owner: i64, request: Request, result: Terminal) {
    if owner == 0 { return; }
    let posted = Platform::get().and_then(|platform| main_post(&platform, move |env| {
        if let Some(window) = window::get(owner) { window.update(env, Update::ExportAdmitted { request, result })?; }
        Ok(())
    }));
    if let Err(error) = posted { feedback(format!("Save admission presentation: {error}"), true); }
}
fn terminal(runtime: Option<&LibraryRuntime>, owner: ViewKey, request: Request, result: Terminal,
    saved: Option<Recording>, lifetime: Option<WorkLifetime>) {
    terminal_named(runtime, owner, request, result, saved, lifetime, None);
}
fn terminal_named(runtime: Option<&LibraryRuntime>, owner: ViewKey, request: Request, result: Terminal,
    saved: Option<Recording>, lifetime: Option<WorkLifetime>, message: Option<String>) {
    struct Receipt { result: Terminal, saved: Option<Recording>, lifetime: Option<WorkLifetime>, message: Option<String> }
    let receipt = Arc::new(Mutex::new(Some(Receipt { result, saved, lifetime, message })));
    let fallback = |receipt: Receipt, platform: Option<&Platform>| {
        match receipt.result {
            Ok(()) => if let Some(row) = receipt.saved {
                if let Some(platform) = platform {
                    if let Err(error) = saves::completed(platform, &row) { feedback(format!("Saved {}. Notification unavailable: {error}", row.display_name), false); }
                } else { feedback(format!("Saved {}", row.display_name), false); }
            } else if let Some(message) = receipt.message { feedback(message, false); },
            Err(error) => feedback(error, true),
        }
        drop(receipt.lifetime);
    };
    let platform = runtime.map(|runtime| runtime.storage.platform.clone()).or_else(|| Platform::get().ok());
    let Some(platform) = platform else {
        if let Some(receipt) = receipt.lock().unwrap_or_else(|e| e.into_inner()).take() {
            fallback(receipt, None);
        }
        return;
    };
    let callback_receipt = receipt.clone(); let runtime_copy = runtime.cloned(); let callback_platform = platform.clone();
    let posted = main_post(&platform, move |env| {
        let Some(receipt) = callback_receipt.lock().unwrap_or_else(|e| e.into_inner()).take() else { return Ok(()); };
        let window = window::get(owner.window);
        let visible = window.as_ref().is_some_and(|window| window.is_resumed())
            && (owner.epoch == 0 || runtime_copy.as_ref().is_some_and(|runtime| runtime.live(owner)));
        let outcome = if let Some(window) = window {
            // Even a hidden retained row clears its exact busy/request state, but
            // UI::finished itself forbids hidden reconciliation/navigation.
            window.update(env, Update::Finished { request, result: receipt.result.clone() })
        } else { Ok(()) };
        if !visible || outcome.is_err() { fallback(receipt, Some(&callback_platform)); }
        else { drop(receipt.lifetime); }
        outcome
    });
    if let Err(error) = posted {
        if let Some(receipt) = receipt.lock().unwrap_or_else(|e| e.into_inner()).take() { fallback(receipt, Some(&platform)); }
        crate::report_unexpected(&format!("Library terminal dispatch: {error}"));
    }
}

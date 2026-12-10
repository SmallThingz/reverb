//! Process controller for typed Settings, first-run Finish and quick-save definitions.
//! Native callbacks accept immutable work before returning; a retired window owns no IO.
use crate::{
    bridge::{self, Error, Result}, dispatch, documents::Documents, mapping, platform::Platform,
    preferences::AndroidPreferences, window,
};
use jni::{JNIEnv, objects::{JObject, JObjectArray, JString}};
use reverb_core::{ownership::{ServiceLease, ServiceLifetimes}, preferences as core};
use reverb_ui::{self as ui, Action, Request, Update};
use std::{collections::BTreeMap, io, sync::{Arc, Mutex, MutexGuard, mpsc}, thread};

pub type Preferences = core::RecorderPreferences<Arc<AndroidPreferences>>;
type Work = Box<dyn FnOnce() + Send + 'static>;
pub type TileAddCompletion = Box<dyn FnOnce(bool) + Send + 'static>;
pub type CalibrationCompletion = Box<dyn FnOnce(Result<CalibratedAudio>) + Send + 'static>;
pub const DIRECTORY_REQUEST_CODE: i32 = 0x5244;
const TILE_COMPONENTS: [&str; 8] = [
    "LoopingQuickSaveTileService", "OneShotQuickSaveTileService", "QuickSaveTile3", "QuickSaveTile4",
    "QuickSaveTile5", "QuickSaveTile6", "QuickSaveTile7", "QuickSaveTile8",
];

#[derive(Debug, Clone)]
pub struct DirectoryInfo { pub label: String, pub can_move: bool }
#[derive(Debug, Clone)]
pub struct CalibrationRequest {
    pub token: i64, pub request: Request, pub input: ui::AudioInput, pub audio: ui::AudioEdits,
    pub phase: ui::CalibrationPhase,
}
#[derive(Debug)]
pub struct CalibratedAudio { pub audio: ui::AudioEdits, pub measured_rate: i32 }
impl CalibratedAudio {
    pub fn from_capture(request: &CalibrationRequest,
        result: reverb_core::audio::silence::CalibrationResult) -> Result<Self> {
        let mut audio = request.audio.clone();
        // The capture analyzer returns a fit at its default clearance. The editor owns the
        // requested clearance, so refit measured bins against that exact draft parameter.
        let points = reverb_core::audio::silence::sampled_silence_curve(&result.peaks,
            (result.sample_rate / 2).min(20_000), audio.clearance_db)?;
        audio.curve = points.into_iter().map(|point| ui::CurvePoint { hz: point.hz, dbfs: i32::from(point.db) }).collect();
        audio.histogram = Some(ui::CalibrationHistogram { input: request.input,
            measured_hz: result.sample_rate, peaks: result.peaks });
        let measured_rate = i32::try_from(result.sample_rate).map_err(|_| invalid("calibration rate out of range"))?;
        Ok(Self { audio, measured_rate })
    }
}
#[derive(Debug, Clone)]
pub enum SettingsEvent {
    SettingsCommitted {
        window: i64, request: Request, theme: ui::Theme, auto_start: bool, output: ui::Output,
        /// One exact durable cohort, synchronously published under the core transaction.
        configuration: core::RecorderConfiguration, destination: Option<String>,
    },
    /// The process owns the Finish permit before this notification; replacement windows
    /// must remain on disabled onboarding until its matching terminal event.
    OnboardingFinishing { window: i64, request: Request },
    OnboardingFinished { window: i64, request: Request, result: std::result::Result<(), String> },
}
pub trait SettingsHost: Send + Sync + 'static {
    fn accept_bound_reload(&self, lease: ServiceLease) -> io::Result<bool>;
    fn start_reload(&self, lease: ServiceLease) -> io::Result<bool>;
    fn refresh_stopped_tiles(&self);
    /// Inspect verified recording move availability; this is never called on a UI callback.
    fn inspect_directory(&self, tree: Option<&str>) -> Result<DirectoryInfo>;
    /// Takes ownership of the admitted immutable destination in the process repository.
    fn move_existing(&self, tree: Option<String>) -> Result<()>;
    /// Must retain the completion with the exact request; false never proves tile absence.
    fn request_add_tile(&self, slot: usize, title: &str, completion: TileAddCompletion) -> Result<()>;
    /// Owns the recorder/FGS lifetime and the timed or held calibration episode.
    fn calibrate(&self, request: CalibrationRequest, completion: CalibrationCompletion) -> Result<()>;
    fn feedback(&self, message: String, error: bool);
    /// Process event, not an Activity receiver. A detached commit still emits its terminal.
    /// SettingsCommitted runs under the preference transaction: synchronously cache its
    /// immutable tuple before returning; never reenter preferences or wait for actor work.
    fn event(&self, event: SettingsEvent);
}
struct Runtime<'a>(&'a dyn SettingsHost);
impl core::SettingsRuntimeApply for Runtime<'_> {
    fn accept_bound_reload(&mut self, lease: ServiceLease) -> io::Result<bool> { self.0.accept_bound_reload(lease) }
    fn start_reload(&mut self, lease: ServiceLease) -> io::Result<bool> { self.0.start_reload(lease) }
    fn refresh_stopped_tiles(&mut self) { self.0.refresh_stopped_tiles(); }
}

#[derive(Default)]
struct WindowSettings {
    settings_load: Option<Request>, onboarding_load: Option<Request>,
    baseline: Option<core::SettingsBaseline>, data: Option<ui::SettingsData>,
    onboarding: Option<core::OnboardingConfiguration>,
    options_request: Option<Request>, inspect_request: u64,
    saving: Option<Request>, finishing: Option<Request>,
    picker: Option<Request>, calibration: Option<CalibrationRequest>,
    tile_challenge: Option<(ui::TileDraft, core::QuickTileCapacities)>,
}
#[derive(Default)]
struct Windows { values: BTreeMap<i64, WindowSettings> }
struct Inner {
    platform: Arc<Platform>,
    prefs: Arc<Preferences>,
    host: Arc<dyn SettingsHost>,
    lifetimes: ServiceLifetimes,
    windows: Mutex<Windows>,
}
#[derive(Clone)]
pub struct SettingsController {
    inner: Arc<Inner>,
    reads: mpsc::Sender<Work>,
    writes: mpsc::Sender<Work>,
}
pub struct TileObservationOwner { unbound: core::QuickSaveObservationSession, bound: Arc<Mutex<core::QuickSaveObservationSession>> }
fn lock<T>(value: &Mutex<T>) -> MutexGuard<'_, T> { value.lock().unwrap_or_else(std::sync::PoisonError::into_inner) }
fn enqueue(queue: &mpsc::Sender<Work>, work: impl FnOnce() + Send + 'static) -> Result<()> {
    queue.send(Box::new(work)).map_err(|_| Error::Unavailable("settings process worker is closed".into()))
}
fn worker(name: &str) -> Result<mpsc::Sender<Work>> {
    let (sender, receiver) = mpsc::channel::<Work>();
    thread::Builder::new().name(name.into()).spawn(move || {
        while let Ok(work) = receiver.recv() { work(); }
    })?;
    Ok(sender)
}
fn invalid(message: impl Into<String>) -> Error { Error::Invalid(message.into()) }
fn rust_error(error: core::PreferenceError) -> Error { Error::Io(io::Error::other(error)) }
fn message(error: &Error) -> String { error.to_string() }

impl SettingsController {
    pub fn new(platform: Arc<Platform>, prefs: Arc<Preferences>, host: Arc<dyn SettingsHost>,
        lifetimes: ServiceLifetimes) -> Result<Self> {
        let controller = Self {
            inner: Arc::new(Inner { platform, prefs, host, lifetimes, windows: Mutex::default() }),
            reads: worker("reverb-settings-read")?, writes: worker("reverb-settings-commit")?,
        };
        controller.refresh_tiles()?;
        Ok(controller)
    }
    pub fn detach_window(&self, token: i64) {
        let cancelled = lock(&self.inner.windows).values.remove(&token).and_then(|w| w.calibration);
        if let Some(mut request) = cancelled {
            request.phase = ui::CalibrationPhase::Cancel;
            if let Err(error) = self.inner.host.calibrate(request, Box::new(|_| {})) {
                self.inner.host.feedback(message(&error), true);
            }
        }
    }
    /// Call directly from the native callback. An unhandled Action still belongs to the app
    /// actor. Calling this after enqueueing that actor would reopen the Activity disposal gap.
    pub fn submit(&self, token: i64, action: &Action) -> Result<bool> {
        match action {
            Action::HydrateSettings(request) => self.hydrate_settings(token, *request)?,
            Action::CancelSettingsHydration(request) => {
                if let Some(w) = lock(&self.inner.windows).values.get_mut(&token) {
                    if w.settings_load == Some(*request) { w.settings_load = None; w.baseline = None; }
                }
            }
            Action::ResolveAudio { request, input, preserve_input } => self.resolve_audio(token, *request, *input, *preserve_input)?,
            Action::SaveSettings { request, value, move_existing } => self.save_settings(token, *request, value.clone(), *move_existing)?,
            Action::ChooseDirectory(request) => self.choose_directory(token, *request)?,
            Action::InspectDirectory(tree) => self.inspect_directory(token, tree.clone())?,
            Action::HydrateOnboarding(request) => self.hydrate_onboarding(token, *request)?,
            Action::FinishOnboarding { request, draft } => self.finish_onboarding(token, *request, draft.clone())?,
            Action::Calibration { request, input, audio, phase } => self.calibration(CalibrationRequest {
                token, request: *request, input: *input, audio: audio.clone(), phase: *phase,
            })?,
            Action::PutTile { request, target, draft } => self.put_tile(token, *request, target.clone(), draft.clone())?,
            Action::DeleteTile { request, target } => self.delete_tile(token, *request, target.clone())?,
            Action::AddTile(target) => self.add_tile(target.clone())?,
            _ => return Ok(false),
        }
        Ok(true)
    }
    fn hydrate_settings(&self, token: i64, request: Request) -> Result<()> {
        lock(&self.inner.windows).values.entry(token).or_default().settings_load = Some(request);
        self.queue_hydration(token, request)
    }
    fn queue_hydration(&self, token: i64, request: Request) -> Result<()> {
        let controller = self.clone();
        enqueue(&self.reads, move || {
            let inner = &controller.inner;
            if !lock(&inner.windows).values.get(&token).is_some_and(|w| w.settings_load == Some(request)) { return; }
            // Tag failures too: neither outcome may replace a newer committed baseline.
            let loaded = inner.prefs.settings_barrier.read_settled_tagged(|| Ok((|| -> io::Result<_> {
                let mut baseline = inner.prefs.read_committed_settings()?;
                let data = inner.settings_data(&mut baseline).map_err(io::Error::other)?;
                Ok((baseline, data))
            })()));
            let delivery = controller.clone();
            if let Err(error) = inner.platform.with_env(|env| {
                dispatch::post(&inner.platform, env, 0, move |env| {
                    let inner = &delivery.inner;
                    if !lock(&inner.windows).values.get(&token).is_some_and(|w| w.settings_load == Some(request)) {
                        return Ok(());
                    }
                    if loaded.as_ref().is_ok_and(|(epoch, _)| !inner.prefs.settings_barrier.is_current(*epoch)) {
                        return delivery.queue_hydration(token, request);
                    }
                    let Some(window) = window::get(token) else { return Ok(()); };
                    let result = {
                        let mut windows = lock(&inner.windows);
                        let Some(w) = windows.values.get_mut(&token).filter(|w| w.settings_load == Some(request)) else { return Ok(()); };
                        w.settings_load = None;
                        match loaded.and_then(|(_, result)| result) {
                            Ok((baseline, data)) => {
                                w.baseline = Some(baseline);
                                w.data = Some(data.clone());
                                Ok(data)
                            }
                            Err(error) => { w.baseline = None; Err(error.to_string()) }
                        }
                    };
                    // Deliver directly on main after request/epoch validation.
                    window.update(env, Update::Settings { request, result })
                })?;
                Ok(())
            }) { inner.publish(token, Update::Settings { request, result: Err(message(&error)) }); }
        })
    }
    fn resolve_audio(&self, token: i64, request: Request, input: ui::AudioInput, preserve_input: bool) -> Result<()> {
        let initial = {
            let mut windows = lock(&self.inner.windows);
            let Some(w) = windows.values.get_mut(&token) else { return Ok(()); };
            let Some(data) = w.data.clone() else { return Ok(()); };
            w.options_request = Some(request);
            data
        };
        let inner = self.inner.clone();
        enqueue(&self.reads, move || {
            let mut data = initial;
            data.value.input = input;
            let routes = inner.available_routes();
            inner.options(&mut data, routes, !preserve_input);
            {
                let mut windows = lock(&inner.windows);
                let Some(w) = windows.values.get_mut(&token).filter(|w| w.options_request == Some(request)) else { return; };
                w.options_request = None;
                w.data = Some(data.clone());
            }
            inner.publish(token, Update::AudioOptions { request, data });
        })
    }
    fn save_settings(&self, token: i64, request: Request, value: ui::Settings, move_existing: bool) -> Result<()> {
        let prepared = (|| -> Result<_> {
            let mut windows = lock(&self.inner.windows);
            let w = windows.values.get_mut(&token).ok_or_else(|| invalid("Settings window retired"))?;
            if w.saving.is_some() || w.picker.is_some() || w.calibration.is_some() {
                return Err(invalid("Settings is busy"));
            }
            let baseline = w.baseline.clone().ok_or_else(|| invalid("Settings is not hydrated"))?;
            let submission = mapping::settings_submission(baseline, &value)?;
            let permit = self.inner.prefs.settings_barrier.accept()?;
            w.saving = Some(request);
            Ok((submission, permit))
        })();
        let (submission, permit) = match prepared {
            Ok(value) => value,
            Err(error) => { self.inner.publish(token, Update::SettingsSaved { request, result: Err(message(&error)) }); return Ok(()); }
        };
        let inner = self.inner.clone();
        let queued = enqueue(&self.writes, move || {
            let mut runtime = Runtime(inner.host.as_ref());
            let result = inner.prefs.save_settings(permit, &submission, || inner.overlay_available(),
                |baseline| {
                    let value = &baseline.snapshot;
                    let theme = mapping::ui_theme(value.theme);
                    let configuration = mapping::committed_configuration(baseline);
                    inner.host.event(SettingsEvent::SettingsCommitted { window: token, request, theme,
                        auto_start: configuration.auto_start_after_restart, output: mapping::ui_output(configuration.output_format),
                        configuration, destination: value.export_tree.clone() });
                    let _ = inner.platform.with_env(|env| {
                        crate::appearance::apply_launch_theme(env, &inner.platform, theme);
                        Ok(())
                    });
                    if let Err(error) = window::broadcast(Update::CommittedTheme(theme)) {
                        inner.host.feedback(message(&error), true);
                    }
                }, &mut runtime, &inner.lifetimes).map_err(rust_error);
            match result {
                Err(error) => inner.finish_settings_update(token, request, Err(error)),
                Ok(commit) => {
                    if let Some(error) = commit.runtime_failure {
                        inner.host.feedback(format!("Could not apply committed Settings: {error}"), true);
                    }
                    if move_existing {
                        // Visibility/destruction cannot revoke an admitted Move. Check only
                        // actual draft changes, not the lifetime of its screen or presentation.
                        let superseded = window::get(token).is_some_and(|window| {
                            lock(&window.ui).settings_save_superseded(request) == Some(true)
                        });
                        if !superseded {
                            if let Err(error) = inner.host.move_existing(commit.baseline.snapshot.export_tree.clone()) {
                                inner.host.feedback(message(&error), true);
                            }
                        }
                    }
                    // Exact accepted baseline; optional directory/tiles rereads do not
                    // substitute another revision or turn a durable commit into failure.
                    let data = inner.committed_settings_data(token, &commit.baseline);
                    inner.finish_settings_update(token, request, Ok((commit.baseline, data)));
                }
            }
        });
        if let Err(error) = queued {
            if let Some(w) = lock(&self.inner.windows).values.get_mut(&token) { if w.saving == Some(request) { w.saving = None; } }
            self.inner.publish(token, Update::SettingsSaved { request, result: Err(message(&error)) });
        }
        Ok(())
    }
    fn hydrate_onboarding(&self, token: i64, request: Request) -> Result<()> {
        lock(&self.inner.windows).values.entry(token).or_default().onboarding_load = Some(request);
        let inner = self.inner.clone();
        enqueue(&self.reads, move || {
            let loaded = inner.prefs.read_onboarding();
            let result = {
                let mut windows = lock(&inner.windows);
                let Some(w) = windows.values.get_mut(&token).filter(|w| w.onboarding_load == Some(request)) else { return; };
                w.onboarding_load = None;
                match loaded {
                    Ok(loaded) => {
                        let data = mapping::ui_onboarding(&loaded);
                        w.onboarding = Some(loaded);
                        Ok(data)
                    }
                    Err(error) => Err(error.to_string()),
                }
            };
            inner.publish(token, Update::Onboarding { request, result });
        })
    }
    fn finish_onboarding(&self, token: i64, request: Request, draft: ui::OnboardingDraft) -> Result<()> {
        let prepared = (|| -> Result<_> {
            let mut windows = lock(&self.inner.windows);
            let w = windows.values.get_mut(&token).ok_or_else(|| invalid("Onboarding window retired"))?;
            if w.finishing.is_some() || w.calibration.is_some() { return Err(invalid("Onboarding is busy")); }
            let loaded = w.onboarding.as_ref().ok_or_else(|| invalid("Onboarding is not hydrated"))?;
            let submission = mapping::onboarding_submission(loaded, &draft)?;
            let permit = self.inner.prefs.onboarding_finish.accept().ok_or_else(|| invalid("Onboarding Finish already owned"))?;
            w.finishing = Some(request);
            Ok((submission, permit))
        })();
        let (submission, permit) = match prepared {
            Ok(value) => value,
            Err(error) => {
                let result = if self.inner.prefs.onboarding_finish.state() == core::OnboardingFinishState::Succeeded { Ok(()) }
                    else { Err(message(&error)) };
                self.inner.publish(token, Update::OnboardingFinished { request, result });
                return Ok(());
            }
        };
        self.inner.host.event(SettingsEvent::OnboardingFinishing { window: token, request });
        let inner = self.inner.clone();
        let queued = enqueue(&self.writes, move || {
            let mut runtime = Runtime(inner.host.as_ref());
            let result = match inner.prefs.finish_onboarding(permit, &submission, &mut runtime, &inner.lifetimes) {
                Ok(runtime_error) => {
                    if let Some(error) = runtime_error { inner.host.feedback(format!("Could not apply onboarding Settings: {error}"), true); }
                    Ok(())
                }
                Err(error) => Err(error.to_string()),
            };
            inner.host.event(SettingsEvent::OnboardingFinished { window: token, request, result: result.clone() });
            let delivered = {
                let mut windows = lock(&inner.windows);
                if let Some(w) = windows.values.get_mut(&token).filter(|w| w.finishing == Some(request)) {
                    w.finishing = None;
                    true
                } else { false }
            };
            if delivered { inner.publish(token, Update::OnboardingFinished { request, result }); }
            else if let Err(error) = result { inner.host.feedback(error, true); }
        });
        if let Err(error) = queued {
            if let Some(w) = lock(&self.inner.windows).values.get_mut(&token) { w.finishing = None; }
            let result = Err(message(&error));
            self.inner.host.event(SettingsEvent::OnboardingFinished { window: token, request, result: result.clone() });
            self.inner.publish(token, Update::OnboardingFinished { request, result });
        }
        Ok(())
    }
    fn choose_directory(&self, token: i64, request: Request) -> Result<()> {
        {
            let mut windows = lock(&self.inner.windows);
            let w = windows.values.entry(token).or_default();
            if w.picker.is_some() || w.saving.is_some() {
                drop(windows);
                self.inner.publish(token, Update::Directory { request, result: Err("Directory chooser is busy".into()) });
                return Ok(());
            }
            w.picker = Some(request);
        }
        let inner = self.inner.clone();
        let launch = inner.platform.with_env(|env| {
            let window = window::get(token).ok_or_else(|| invalid("Settings window retired"))?;
            let action = env.new_string("android.intent.action.OPEN_DOCUMENT_TREE")?;
            let intent = env.new_object("android/content/Intent", "(Ljava/lang/String;)V", &[(&action).into()])?;
            env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[0xc3.into()])?;
            if inner.platform.sdk >= 26 {
                let draft_tree = lock(&window.ui).snapshot().settings.map(|draft| draft.value.directory);
                let durable_tree = lock(&inner.windows).values.get(&token).and_then(|w| w.data.as_ref())
                    .and_then(|d| d.value.directory.clone());
                let location = if let Some(tree) = draft_tree.unwrap_or(durable_tree).as_deref().and_then(core::canonical_document_tree) {
                    let uri = Documents::uri(env, &tree)?;
                    let id = env.call_static_method("android/provider/DocumentsContract", "getTreeDocumentId",
                        "(Landroid/net/Uri;)Ljava/lang/String;", &[(&uri).into()])?.l()?;
                    env.call_static_method("android/provider/DocumentsContract", "buildDocumentUriUsingTree",
                        "(Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;", &[(&uri).into(), (&id).into()])?.l()?
                } else {
                    let authority = env.new_string("com.android.externalstorage.documents")?;
                    let id = env.new_string("primary:Music/Reverb")?;
                    env.call_static_method("android/provider/DocumentsContract", "buildDocumentUri",
                        "(Ljava/lang/String;Ljava/lang/String;)Landroid/net/Uri;", &[(&authority).into(), (&id).into()])?.l()?
                };
                let key = env.new_string("android.provider.extra.INITIAL_URI")?;
                env.call_method(&intent, "putExtra", "(Ljava/lang/String;Landroid/os/Parcelable;)Landroid/content/Intent;",
                    &[(&key).into(), (&location).into()])?;
            }
            env.call_method(window.activity.as_obj(), "startActivityForResult", "(Landroid/content/Intent;I)V",
                &[(&intent).into(), DIRECTORY_REQUEST_CODE.into()])?;
            Ok(())
        });
        if let Err(error) = launch {
            if let Some(w) = lock(&inner.windows).values.get_mut(&token).filter(|w| w.picker == Some(request)) { w.picker = None; }
            inner.publish(token, Update::Directory { request, result: Err(message(&error)) });
        }
        Ok(())
    }
    pub fn on_activity_result(&self, token: i64, env: &mut JNIEnv<'_>, request_code: i32, result_code: i32,
        data: &JObject<'_>) -> Result<bool> {
        if request_code != DIRECTORY_REQUEST_CODE { return Ok(false); }
        let Some(request) = lock(&self.inner.windows).values.get_mut(&token).and_then(|w| w.picker.take()) else { return Ok(true); };
        if !window::get(token).is_some_and(|window| lock(&window.ui).screen() == ui::Screen::Settings) {
            return Ok(true);
        }
        let selected = (|| -> Result<_> {
            if result_code != -1 || data.is_null() { return Ok(None); }
            let uri = env.call_method(data, "getData", "()Landroid/net/Uri;", &[])?.l()?;
            if uri.is_null() { return Ok(None); }
            let spelling = env.call_method(uri, "toString", "()Ljava/lang/String;", &[])?.l()?;
            let core::PrefValue::String(spelling) = crate::preferences::decode_preference_string(env, &JString::from(spelling))?
                else { return Err(invalid("Invalid export document tree text")); };
            let tree = core::canonical_document_tree(&spelling)
                .ok_or_else(|| invalid("Invalid export document tree"))?;
            let flags = env.call_method(data, "getFlags", "()I", &[])?.i()?;
            Ok(Some((tree, flags)))
        })().map_err(|e| {
            let detail = bridge::describe_failure(env, "select export directory", &e);
            Error::Unavailable(detail)
        });
        let (tree, flags) = match selected {
            Ok(Some(v)) => v,
            Ok(None) => { self.inner.publish(token, Update::Directory { request, result: Ok(None) }); return Ok(true); }
            Err(e) => { self.inner.publish(token, Update::Directory { request, result: Err(message(&e)) }); return Ok(true); }
        };
        let inner = self.inner.clone();
        enqueue(&self.reads, move || {
            let document = Documents { platform: inner.platform.clone() };
            let grant = if flags & 3 != 3 { Err(invalid("Export directory did not grant read and write access")) }
                else { document.persist_permission(&tree, flags) };
            let result = grant.map(|()| {
                let info = inner.directory_info(Some(&tree));
                Some((tree, info.label))
            }).map_err(|e| message(&e));
            inner.publish(token, Update::Directory { request, result });
        })?;
        Ok(true)
    }
    fn inspect_directory(&self, token: i64, tree: Option<String>) -> Result<()> {
        let id = {
            let mut windows = lock(&self.inner.windows);
            let w = windows.values.entry(token).or_default();
            w.inspect_request = w.inspect_request.wrapping_add(1);
            w.inspect_request
        };
        let inner = self.inner.clone();
        enqueue(&self.reads, move || {
            if !window::get(token).is_some_and(|window| lock(&window.ui).screen() == ui::Screen::Settings) ||
                !lock(&inner.windows).values.get(&token).is_some_and(|w| w.inspect_request == id) { return; }
            let info = inner.directory_info(tree.as_deref());
            if lock(&inner.windows).values.get(&token).is_some_and(|w| w.inspect_request == id) {
                inner.publish(token, Update::DirectoryInfo { directory: tree, label: info.label, can_move: info.can_move });
            }
        })
    }

    fn calibration(&self, request: CalibrationRequest) -> Result<()> {
        let CalibrationRequest { token, request: id, input, phase, .. } = request;
        let starting = matches!(phase, ui::CalibrationPhase::Timed | ui::CalibrationPhase::Hold { .. });
        {
            let mut windows = lock(&self.inner.windows);
            let w = windows.values.entry(token).or_default();
            if starting {
                if w.calibration.is_some() { return Ok(()); }
                w.calibration = Some(request.clone());
            } else if w.calibration.as_ref().map(|p| p.request) != Some(id) { return Ok(()); }
            else if phase == ui::CalibrationPhase::Cancel { w.calibration = None; }
        }
        let callback: CalibrationCompletion = if starting {
            let inner = self.inner.clone();
            Box::new(move |result| inner.calibration_result(token, id, input, result))
        } else { Box::new(|_| {}) };
        if let Err(error) = self.inner.host.calibrate(request.clone(), callback) {
            if phase != ui::CalibrationPhase::Cancel {
                if !starting {
                    let mut cancel = request;
                    cancel.phase = ui::CalibrationPhase::Cancel;
                    let _ = self.inner.host.calibrate(cancel, Box::new(|_| {}));
                }
                self.inner.calibration_result(token, id, input, Err(error));
            } else { self.inner.host.feedback(message(&error), true); }
        }
        Ok(())
    }

    pub fn refresh_tiles(&self) -> Result<()> {
        let inner = self.inner.clone();
        enqueue(&self.writes, move || inner.publish_tiles())
    }
    fn put_tile(&self, token: i64, request: Request, target: Option<ui::TileIdentity>, draft: ui::TileDraft) -> Result<()> {
        let inner = self.inner.clone();
        enqueue(&self.writes, move || {
            let result = (|| -> Result<()> {
                if target.is_some() { return Err(invalid("Existing quick-save definitions are immutable")); }
                let amount = draft.amount.parse::<i32>().map_err(|_| invalid("Invalid quick-save duration"))?;
                let buffer = mapping::buffer(draft.buffer);
                let unit = mapping::unit(draft.unit);
                let seconds = unit.seconds(amount).ok_or_else(|| invalid("Invalid quick-save duration"))?;
                let capacity = inner.prefs.read_quick_tile_capacities()?;
                if seconds > capacity.maximum_seconds { return Err(invalid("Quick-save duration exceeds the output limit")); }
                let retained = capacity.retained_seconds[if buffer == core::BufferSlot::OneShot { 0 } else { 1 }]
                    .ok_or_else(|| invalid("This buffer is disabled"))?;
                if f64::from(seconds) > retained {
                    let mut windows = lock(&inner.windows);
                    let w = windows.values.get_mut(&token).ok_or_else(|| invalid("Quick-save editor retired"))?;
                    let expected = (draft.clone(), capacity);
                    if w.tile_challenge.as_ref() != Some(&expected) {
                        w.tile_challenge = Some(expected);
                        return Err(invalid("This buffer retains less than the requested duration. Save again to confirm."));
                    }
                    w.tile_challenge = None;
                } else if let Some(w) = lock(&inner.windows).values.get_mut(&token) { w.tile_challenge = None; }
                let id = inner.random_revision()?;
                let created = inner.prefs.create_quick_save_tile(id, buffer, amount, unit).map_err(rust_error);
                inner.publish_tiles();
                created.map(|_| ())
            })();
            inner.finish(token, request, result);
        })
    }
    fn delete_tile(&self, token: i64, request: Request, target: ui::TileIdentity) -> Result<()> {
        let inner = self.inner.clone();
        enqueue(&self.writes, move || {
            let result = inner.find_tile(&target).and_then(|option| inner.prefs.remove_quick_save_tile(&option).map_err(rust_error));
            inner.publish_tiles();
            inner.finish(token, request, result);
        })
    }
    fn add_tile(&self, target: ui::TileIdentity) -> Result<()> {
        let inner = self.inner.clone();
        let writer = self.writes.clone();
        enqueue(&self.writes, move || {
            let result = (|| -> Result<()> {
                let option = inner.find_tile(&target)?;
                let expected = inner.prefs.tile_lifetimes.begin_add_request(option.clone())
                    .ok_or_else(|| invalid("Invalid quick-save tile owner"))?;
                let title = format!("{} {}", if option.buffer == core::BufferSlot::OneShot { "One-shot" } else { "Looping" },
                    option.seconds().map(|n| format!("{}:{:02}", n / 60, n % 60)).unwrap_or_default());
                let callback_inner = inner.clone();
                inner.host.request_add_tile(option.slot, &title, Box::new(move |added| {
                    let owner = callback_inner.clone();
                    if let Err(error) = enqueue(&writer, move || {
                        match owner.prefs.record_quick_save_add_result(&expected, added) {
                            Ok(true) => owner.publish_tiles(),
                            Ok(false) => (),
                            Err(error) => owner.host.feedback(error.to_string(), true),
                        }
                    }) { callback_inner.host.feedback(message(&error), true); }
                }))
            })();
            if let Err(error) = result { inner.host.feedback(message(&error), true); }
        })
    }
    /// Call from a native TileService's begin callback. Bind is queued before any observation.
    pub fn begin_tile_observation(&self, slot: usize) -> Result<TileObservationOwner> {
        let session = self.inner.prefs.tile_lifetimes.begin_observation(slot).ok_or_else(|| invalid("Invalid tile observation slot"))?;
        let owner = Arc::new(Mutex::new(session.clone()));
        let pending = owner.clone();
        let inner = self.inner.clone();
        enqueue(&self.writes, move || {
            if let Err(error) = inner.prefs.bind_quick_save_observation(&mut lock(&pending)) {
                inner.host.feedback(error.to_string(), true);
            }
        })?;
        Ok(TileObservationOwner { unbound: session, bound: owner })
    }
    pub fn record_tile_observation(&self, owner: &TileObservationOwner, added: bool) -> Result<()> {
        self.inner.prefs.tile_lifetimes.observation_queued(&owner.unbound);
        let pending = owner.bound.clone();
        let inner = self.inner.clone();
        enqueue(&self.writes, move || {
            let state = if added { core::QuickSaveAdded::Added } else { core::QuickSaveAdded::NotAdded };
            match inner.prefs.record_quick_save_observation(&lock(&pending), state) {
                Ok(true) => inner.publish_tiles(),
                Ok(false) => (),
                Err(error) => inner.host.feedback(error.to_string(), true),
            }
        })
    }
}

impl Inner {
    fn publish(&self, token: i64, update: Update) {
        if let Err(error) = window::publish(token, update) { self.host.feedback(message(&error), true); }
    }
    fn finish(&self, token: i64, request: Request, result: Result<()>) {
        let result = result.map_err(|e| message(&e));
        if window::get(token).is_some() { self.publish(token, Update::Finished { request, result }); }
        else if let Err(error) = result { self.host.feedback(error, true); }
    }
    fn overlay_available(&self) -> io::Result<bool> {
        if self.platform.sdk < 23 { return Ok(true); }
        self.platform.with_env(|env| Ok(env.call_static_method("android/provider/Settings", "canDrawOverlays",
            "(Landroid/content/Context;)Z", &[self.platform.context.as_obj().into()])?.z()?))
            .map_err(|e| io::Error::other(e.to_string()))
    }
    fn available_routes(&self) -> Vec<ui::Route> {
        let builtin = self.platform.with_env(|env| -> Result<bool> {
            let manager = self.platform.service(env, "audio")?;
            let devices = env.call_method(manager, "getDevices", "(I)[Landroid/media/AudioDeviceInfo;", &[1.into()])?.l()?;
            if devices.is_null() { return Ok(false); }
            let devices = JObjectArray::from(devices);
            for index in 0..env.get_array_length(&devices)? {
                if env.with_local_frame(8, |env| -> Result<bool> {
                    let device = env.get_object_array_element(&devices, index)?;
                    Ok(env.call_method(device, "getType", "()I", &[])?.i()? == 15)
                })? { return Ok(true); }
            }
            Ok(false)
        }).unwrap_or(false);
        if builtin { vec![ui::Route::System, ui::Route::BuiltinMic] } else { vec![ui::Route::System] }
    }
    fn options(&self, data: &mut ui::SettingsData, routes: Vec<ui::Route>, normalize_input: bool) {
        let mut value = data.value.input;
        let sources: Vec<_> = core::AudioSourceMode::available(self.platform.sdk.max(0) as u32).map(mapping::ui_source).collect();
        if normalize_input {
            if !sources.contains(&value.source) { value.source = ui::Source::VoiceRecognition; }
            if !routes.contains(&value.route) { value.route = ui::Route::System; }
            if value.hz == 0 { value.hz = 48_000; }
        }
        let mut rates: Vec<_> = core::STANDARD_SAMPLE_RATES.into_iter().map(|rate| rate as u32)
            .filter(|&rate| rate != value.hz).collect();
        rates.sort_by_key(|&rate| if rate > value.hz { (0, rate) } else { (1, u32::MAX - rate) });
        rates.insert(0, value.hz);
        data.value.input = value;
        data.can_compress = value.sample_format == ui::SampleFormat::I16;
        data.notification_max_seconds = mapping::input(value).map(|input| {
            [core::ExportFormat::Wav, core::ExportFormat::Flac].map(|format| {
                core::export_frame_limit(format, input).checked_div(i64::from(input.rate))
                    .unwrap_or(0).clamp(1, 86_400) as u32
            })
        }).unwrap_or([1; 2]);
        data.rates = rates;
        data.sources = sources;
        data.routes = routes;
        data.channels = vec![ui::Channels::Mono, ui::Channels::Stereo];
        data.formats = vec![ui::SampleFormat::U8, ui::SampleFormat::I16, ui::SampleFormat::F32];
    }
    fn directory_info(&self, tree: Option<&str>) -> DirectoryInfo {
        self.host.inspect_directory(tree).unwrap_or_else(|_| DirectoryInfo {
            label: tree.map(str::to_owned).unwrap_or_else(|| "Default directory".to_owned()),
            can_move: false,
        })
    }
    fn settings_data(&self, baseline: &mut core::SettingsBaseline) -> Result<ui::SettingsData> {
        let value = mapping::ui_settings(&baseline.snapshot, &baseline.silence.config);
        let info = self.directory_info(value.directory.as_deref());
        let mut data = ui::SettingsData { value, directory_label: info.label, can_move: info.can_move, ..Default::default() };
        self.options(&mut data, self.available_routes(), true);
        let input = mapping::input(data.value.input)?;
        baseline.snapshot.source = Some(input.source);
        baseline.snapshot.route = Some(input.route);
        baseline.snapshot.sample_rate = input.rate;
        match self.prefs.read_quick_save_tiles() {
            Ok(config) => {
                data.tile_capacity = config.options.len() < TILE_COMPONENTS.len();
                data.tiles = mapping::ui_tiles(&config);
            }
            Err(error) => data.tile_error = Some(error.to_string()),
        }
        Ok(data)
    }
    fn finish_settings_update(&self, token: i64, request: Request,
        data: Result<(core::SettingsBaseline, ui::SettingsData)>) {
        let result = {
            let mut windows = lock(&self.windows);
            let Some(w) = windows.values.get_mut(&token).filter(|w| w.saving == Some(request)) else {
                drop(windows);
                if let Err(error) = data { self.host.feedback(message(&error), true); }
                return;
            };
            w.saving = None;
            match data {
                Ok((baseline, data)) => {
                    w.baseline = Some(baseline);
                    w.data = Some(data.clone());
                    Ok(data)
                }
                Err(error) => Err(message(&error)),
            }
        };
        self.publish(token, Update::SettingsSaved { request, result });
    }
    fn committed_settings_data(&self, token: i64, baseline: &core::SettingsBaseline) -> ui::SettingsData {
        let mut data = lock(&self.windows).values.get(&token).and_then(|w| w.data.clone()).unwrap_or_default();
        let value = mapping::ui_settings(&baseline.snapshot, &baseline.silence.config);
        if value.directory != data.value.directory {
            data.directory_label = value.directory.clone().unwrap_or_else(|| "Default directory".into());
            data.can_move = false;
        }
        data.value = value;
        let routes = if data.routes.is_empty() { vec![ui::Route::System] } else { data.routes.clone() };
        self.options(&mut data, routes, false);
        data
    }
    fn calibration_result(&self, token: i64, id: Request, input: ui::AudioInput, result: Result<CalibratedAudio>) {
        let result = result.and_then(|result| {
            mapping::silence(&result.audio)?;
            let witness = result.audio.histogram.as_ref().ok_or_else(|| invalid("Missing calibration spectrum"))?;
            let origin = mapping::input(input)?;
            if witness.input != input || i32::try_from(witness.measured_hz).ok() != Some(result.measured_rate) {
                return Err(invalid("Calibration measurement identity changed"));
            }
            core::SilenceHistogram { input: origin, measured_rate: result.measured_rate, peaks: witness.peaks }.encode()?;
            Ok(result.audio)
        });
        {
            let mut windows = lock(&self.windows);
            let Some(w) = windows.values.get_mut(&token).filter(|w| w.calibration.as_ref().map(|p| p.request) == Some(id)) else { return; };
            w.calibration = None;
        }
        self.publish(token, Update::Calibration { request: id, result: result.map_err(|e| message(&e)) });
    }

    fn find_tile(&self, identity: &ui::TileIdentity) -> Result<core::QuickSaveTileOption> {
        self.prefs.read_quick_save_tiles()?.options.into_iter()
            .find(|o| o.slot == usize::from(identity.slot) && o.revision == identity.revision)
            .ok_or_else(|| invalid("Quick-save tile changed"))
    }
    fn random_revision(&self) -> Result<String> {
        self.platform.with_env(|env| {
            let uuid = env.call_static_method("java/util/UUID", "randomUUID", "()Ljava/util/UUID;", &[])?.l()?;
            let id = env.call_method(uuid, "toString", "()Ljava/lang/String;", &[])?.l()?;
            Ok(bridge::string(env, id)?.replace('-', ""))
        })
    }
    fn synchronize_components(&self, options: &[core::QuickSaveTileOption]) -> Result<()> {
        self.platform.with_env(|env| {
            let context = self.platform.context.as_obj();
            let manager = env.call_method(context, "getPackageManager", "()Landroid/content/pm/PackageManager;", &[])?.l()?;
            for (slot, class) in TILE_COMPONENTS.iter().enumerate() {
                let enabled = options.iter().any(|o| o.slot == slot);
                env.with_local_frame(16, |env| -> Result<()> {
                    let package = env.new_string(&self.platform.package)?;
                    let class = env.new_string(format!("app.smallthingz.reverb.{class}"))?;
                    let component = env.new_object("android/content/ComponentName", "(Ljava/lang/String;Ljava/lang/String;)V",
                        &[(&package).into(), (&class).into()])?;
                    let desired = if enabled { 1 } else { 2 };
                    let observed = env.call_method(&manager, "getComponentEnabledSetting",
                        "(Landroid/content/ComponentName;)I", &[(&component).into()])?.i()?;
                    if observed != desired && !(observed == 0 && !enabled) {
                        env.call_method(&manager, "setComponentEnabledSetting", "(Landroid/content/ComponentName;II)V",
                            &[(&component).into(), desired.into(), 1.into()])?;
                    }
                    Ok(())
                })?;
            }
            Ok(())
        })
    }
    fn publish_tiles(&self) {
        let update = match self.prefs.load_quick_save_tiles() {
            Ok(config) => {
                let sync_error = self.synchronize_components(&config.options).err();
                let error = sync_error.as_ref().map(message);
                crate::tiles::publish_options(if error.is_none() { Some(config.options.clone()) } else { None });
                if let Some(error) = config.observation_error.as_ref() { self.host.feedback(error.to_string(), true); }
                let capacity = config.options.len() < TILE_COMPONENTS.len();
                Update::Tiles { tiles: mapping::ui_tiles(&config), capacity, error }
            }
            Err(error) => {
                crate::tiles::publish_options(None);
                Update::Tiles { tiles: Vec::new(), capacity: false, error: Some(error.to_string()) }
            },
        };
        if let Err(error) = window::broadcast(update) { self.host.feedback(message(&error), true); }
    }
}

//! SystemUI component glue. The registry owns strong Java identities, never weak keys.
//! Capture samples are memory-only; durable stopped-state reads run on the tile IO worker.
use crate::{bridge::{self, Error, Result}, dispatch, notifications::{self, Channel, Notice},
    permissions, platform::Platform, preferences::AndroidPreferences, service};
use jni::{JNIEnv, objects::{GlobalRef, JObject}};
use reverb_core::preferences::{BufferSlot, QuickSaveTileOption, QuickSaveUnit, RecorderPreferences,
    RecordingTileSnapshot, RecordingTileState};
use reverb_ui::Buffer;
use std::{collections::{BTreeMap, VecDeque}, sync::{Arc, Mutex, MutexGuard, OnceLock, mpsc}, thread};

pub type Prefs = RecorderPreferences<Arc<AndroidPreferences>>;
const RECORDING: [&str; 2] = ["OneShotRecordingTileService", "LoopingRecordingTileService"];
const SAVING: [&str; 8] = ["LoopingQuickSaveTileService", "OneShotQuickSaveTileService", "QuickSaveTile3",
    "QuickSaveTile4", "QuickSaveTile5", "QuickSaveTile6", "QuickSaveTile7", "QuickSaveTile8"];
#[derive(Clone, Copy, PartialEq, Eq)]
enum Kind { Recording(BufferSlot), Save(usize) }
impl Kind {
    fn index(self) -> usize { match self { Self::Recording(BufferSlot::OneShot) => 0,
        Self::Recording(BufferSlot::Looping) => 1, Self::Save(slot) => slot + 2 } }
}
#[derive(Clone, PartialEq, Eq)]
struct OptionVersion { option: QuickSaveTileOption, epoch: u64 }
struct Listener {
    id: u64, object: GlobalRef, kind: Kind, listening: bool, removed: bool,
    action_epoch: u64, unlocks: Vec<i64>, shown: Option<OptionVersion>, icon: Option<GlobalRef>,
}
#[derive(Clone, Copy)]
enum Observation { Begin { id: u64, slot: usize, epoch: u64 }, Presence { id: u64, added: bool }, End(u64) }
#[derive(Clone, Copy)]
struct Retry { id: u64, source: BufferSlot, attempts: u8, queued: bool }
#[derive(Default)]
struct State {
    next: u64, listeners: BTreeMap<usize, Listener>, prefs: Option<Arc<Prefs>>,
    recorder: Option<u64>, highest_recorder: u64, actor_epoch: u64, runtime_generation: Option<u64>, live: bool,
    publication: u64, snapshot: RecordingTileSnapshot, last_live: Option<RecordingTileSnapshot>,
    hydrating: Option<u64>, next_wake: u64, render_queued: Option<u64>, system_refresh: bool,
    observation_queue: VecDeque<Observation>, observations: BTreeMap<u64, Arc<crate::settings::TileObservationOwner>>,
    observations_draining: bool,
    options: Option<Vec<OptionVersion>>,
    // Actual ACTIVE sent to SystemUI survives unbind, service teardown and replacement.
    // Only a successful source deactivation or explicit source removal can release it.
    sent_active: Option<BufferSlot>, next_delivery: u64, deliveries: [u64; 2], retry: Option<Retry>, next_retry: u64,
}
static STATE: OnceLock<Mutex<State>> = OnceLock::new();
fn state() -> MutexGuard<'static, State> { STATE.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner()) }
fn bump(s: &mut State) { s.publication = s.publication.checked_add(1).expect("tile publication exhausted"); }
fn report(error: Error) { crate::report_unexpected(&format!("Quick Settings: {error}")); }
type Job = Box<dyn FnOnce() + Send>;
static IO: OnceLock<Mutex<Option<mpsc::Sender<Job>>>> = OnceLock::new();
fn io(job: impl FnOnce() + Send + 'static) -> Result<()> {
    let mut owner = IO.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner());
    if owner.is_none() {
        let (send, receive) = mpsc::channel::<Job>();
        thread::Builder::new().name("reverb-tile-state".into()).spawn(move || {
            while let Ok(job) = receive.recv() {
                if std::panic::catch_unwind(std::panic::AssertUnwindSafe(job)).is_err() {
                    crate::report_unexpected("Quick Settings worker panicked");
                }
            }
        })?;
        *owner = Some(send);
    }
    owner.as_ref().unwrap().send(Box::new(job)).map_err(|_| Error::Unavailable("tile worker closed".into()))
}

pub fn initialize(prefs: Arc<Prefs>) -> Result<()> {
    { let mut s = state(); if s.prefs.is_none() { s.prefs = Some(prefs); } }
    let hydration = hydrate(false);
    let platform = Platform::get()?;
    let queued = platform.with_env(|env| {
        dispatch::post(&platform, env, 0, |env| {
            // Cold callbacks may precede asynchronous Application initialization.
            initialize_observations()?;
            if let Some(settings) = crate::application::settings_controller() { settings.refresh_tiles()?; }
            render(env)
        })?;
        Ok(())
    });
    hydration.and(queued)
}
/// Call immediately after the Service registry accepts this instance, outside its lock.
pub fn begin_recorder(instance: u64) {
    let accepted = {
        let mut s = state();
        if instance <= s.highest_recorder { false } else {
            s.highest_recorder = instance; s.recorder = Some(instance); s.actor_epoch = 0; s.runtime_generation = None; s.live = false;
            s.snapshot = s.snapshot.fail_closed(); s.hydrating = None; bump(&mut s); true
        }
    };
    if accepted { if let Err(e) = wake(false).and(hydrate(false)) { report(e); } }
}
/// Fail closed synchronously, before any queued main callback can render the retired Service.
pub fn retire_recorder(instance: u64) {
    let accepted = {
        let mut s = state();
        if s.recorder != Some(instance) { false } else {
            s.recorder = None; s.live = false; s.snapshot = s.snapshot.fail_closed();
            s.hydrating = None; bump(&mut s); true
        }
    };
    if accepted { if let Err(e) = wake(true).and(hydrate(true)) { report(e); } }
}
/// Samples must already carry the exact Service instance stamped by the capture actor.
/// actor_epoch distinguishes capture-writer replacements within a still-live Service.
/// refresh_system is an explicit lifecycle/command transition, never a 1 Hz duration tick.
pub fn publish_runtime(instance: u64, actor_epoch: u64, snapshot: RecordingTileSnapshot, refresh_system: bool) -> Result<()> {
    let changed = {
        let mut s = state();
        if s.recorder != Some(instance) || actor_epoch < s.actor_epoch { return Ok(()); }
        if actor_epoch == s.actor_epoch && snapshot.command_generation.zip(s.runtime_generation)
            .is_some_and(|(new, old)| new < old) { return Ok(()); }
        let changed = !s.live || s.snapshot != snapshot || s.actor_epoch != actor_epoch;
        if actor_epoch != s.actor_epoch { s.runtime_generation = None; }
        s.actor_epoch = actor_epoch;
        if let Some(generation) = snapshot.command_generation { s.runtime_generation = Some(generation); }
        s.live = true; s.last_live = Some(snapshot); s.snapshot = snapshot; s.hydrating = None;
        // Equal samples are still newer runtime authority for a failed-start fence.
        // Only actual value changes need rendering; equal stopped hydration remains inert.
        bump(&mut s);
        changed
    };
    let rendered = if changed || refresh_system { wake(refresh_system) } else { Ok(()) };
    let persisted = if refresh_system { persist_current_durations(instance, actor_epoch) } else { Ok(()) };
    rendered.and(persisted)
}
fn persist_current_durations(instance: u64, actor_epoch: u64) -> Result<()> {
    io(move || {
        let current = {
            let s = state();
            if s.recorder != Some(instance) || s.actor_epoch != actor_epoch || !s.live
                || !s.snapshot.duration_counters_known { None }
            else { s.prefs.clone().map(|prefs| (prefs, s.snapshot)) }
        };
        // Read the latest counters when this explicit transition reaches IO, including a
        // later Clear. Never persist full/enabled/destination or hold the registry on disk.
        if let Some((prefs, snapshot)) = current {
            if let Err(error) = prefs.cache_tile_durations(snapshot) { report(error.into()); }
        }
    })
}
/// A command/Clear reply may be delivered after a newer same-generation State sample.
/// Mark that explicit transition without republishing the reply's older snapshot.
pub fn refresh_runtime(instance: u64, actor_epoch: u64) -> Result<()> {
    {
        let s = state();
        if s.recorder != Some(instance) || s.actor_epoch != actor_epoch || !s.live { return Ok(()); }
    }
    wake(true).and(persist_current_durations(instance, actor_epoch))
}
/// Compatibility for callers with one actor epoch. New integrations should pass the epoch.
pub fn publish(instance: u64, snapshot: RecordingTileSnapshot, refresh_system: bool) -> Result<()> {
    publish_runtime(instance, 0, snapshot, refresh_system)
}
/// Durable Settings commit invalidates stopped authority, never a live recorder sample.
pub fn refresh_stopped() -> Result<()> {
    {
        let mut s = state();
        if s.live { return Ok(()); }
        s.snapshot = s.snapshot.fail_closed(); s.hydrating = None; bump(&mut s);
    }
    wake(false).and(hydrate(false))
}
pub fn preferences_changed() -> Result<()> { refresh_stopped() }
fn hydrate(persist_counters: bool) -> Result<()> {
    let admission = {
        let mut s = state();
        if s.live || s.hydrating == Some(s.publication) { return Ok(()); }
        let Some(prefs) = s.prefs.clone() else { return Ok(()); };
        let revision = s.publication;
        s.hydrating = Some(revision);
        (prefs, revision, s.recorder, s.last_live)
    };
    let (prefs, revision, recorder, last_live) = admission;
    let queued = io(move || {
        // Counters are convenience cache only; no full/enabled/destination write on teardown.
        if persist_counters && state().publication == revision {
            if let Some(last) = last_live { if let Err(e) = prefs.cache_tile_durations(last) { report(e.into()); } }
        }
        let loaded = prefs.read_stopped_tile_snapshot();
        let mut changed = false;
        {
            let mut s = state();
            if s.hydrating == Some(revision) { s.hydrating = None; }
            if !s.live && s.publication == revision && s.recorder == recorder {
                if let Ok(snapshot) = loaded.as_ref() {
                    let snapshot = snapshot.stopped(last_live);
                    if snapshot != s.snapshot { s.snapshot = snapshot; bump(&mut s); changed = true; }
                }
            }
        }
        if let Err(e) = loaded { report(e.into()); }
        // Unchanged hydration does not advance revision or request a listening cycle.
        if changed { if let Err(e) = wake(true) { report(e); } }
    });
    if queued.is_err() { let mut s = state(); if s.hydrating == Some(revision) { s.hydrating = None; } }
    queued
}

/// Settings worker owns definition and component-enable proof. Observation-history errors
/// are deliberately not definition errors. None revokes displayed/click authority at once.
pub fn publish_options(options: Option<Vec<QuickSaveTileOption>>) {
    let prefs = state().prefs.clone().or_else(crate::application::preferences);
    let options = options.and_then(|items| {
        let prefs = prefs.as_ref()?;
        items.into_iter().map(|option| {
            let epoch = prefs.tile_lifetimes.definition_epoch(option.slot)?;
            Some(OptionVersion { option, epoch })
        }).collect::<Option<Vec<_>>>()
    });
    let changed = { let mut s = state(); if s.options == options { false } else { s.options = options; true } };
    if changed { if let Err(e) = wake(false) { report(e); } }
}
fn wake(refresh: bool) -> Result<()> {
    let ticket = {
        let mut s = state(); s.system_refresh |= refresh;
        if s.render_queued.is_some() { return Ok(()); }
        s.next_wake = s.next_wake.checked_add(1).ok_or_else(|| Error::Unavailable("tile wake IDs exhausted".into()))?;
        let ticket = s.next_wake; s.render_queued = Some(ticket); ticket
    };
    let result = Platform::get().and_then(|platform| platform.with_env(|env| {
        dispatch::post(&platform, env, 0, move |env| {
            { let mut s = state(); if s.render_queued != Some(ticket) { return Ok(()); } s.render_queued = None; }
            render(env)
        }).map(|_| ())
    }));
    if result.is_err() { let mut s = state(); if s.render_queued == Some(ticket) { s.render_queued = None; } }
    result
}
fn component<'a>(platform: &Platform, env: &mut JNIEnv<'a>, name: &str) -> Result<JObject<'a>> {
    let package = env.new_string(&platform.package)?;
    let name = env.new_string(format!("{}.{}", platform.package, name))?;
    Ok(env.new_object("android/content/ComponentName", "(Ljava/lang/String;Ljava/lang/String;)V", &[(&package).into(), (&name).into()])?)
}
fn request_refresh(env: &mut JNIEnv<'_>, only: Option<BufferSlot>) -> Result<()> {
    let platform = Platform::get()?;
    for (slot, name) in [BufferSlot::OneShot, BufferSlot::Looping].into_iter().zip(RECORDING) {
        if only.is_some_and(|only| only != slot) { continue; }
        let result = bridge::rust_frame(env, 8, |env| {
            let component = component(&platform, env, name)?;
            env.call_static_method("android/service/quicksettings/TileService", "requestListeningState",
                "(Landroid/content/Context;Landroid/content/ComponentName;)V", &[platform.context.as_obj().into(), (&component).into()])?;
            Ok(())
        });
        bridge::normalize_pending(env, result)?;
    }
    Ok(())
}
fn render(env: &mut JNIEnv<'_>) -> Result<()> {
    let (ids, refresh) = {
        let mut s = state();
        let refresh = std::mem::take(&mut s.system_refresh);
        let mut ids: Vec<_> = s.listeners.values().filter(|o| o.listening && !o.removed).map(|o| (o.kind, o.id)).collect();
        let active = s.snapshot.active.filter(|_| s.snapshot.listening);
        ids.sort_by_key(|(kind, _)| usize::from(matches!(kind, Kind::Recording(slot) if Some(*slot) == active)));
        (ids, refresh)
    };
    let mut first_error = None;
    for (kind, id) in ids {
        if let Err(error) = render_one(env, kind, id, false) {
            let message = bridge::describe_failure(env, "Render Quick Settings tile", &error);
            if first_error.is_none() { first_error = Some(Error::Unavailable(message)); }
        }
    }
    if refresh { if let Err(error) = request_refresh(env, None) { if first_error.is_none() { first_error = Some(error); } } }
    source_retry(env)?;
    first_error.map_or(Ok(()), Err)
}
fn source_retry(env: &mut JNIEnv<'_>) -> Result<()> {
    let pending = {
        let mut s = state();
        let target = s.snapshot.active.filter(|_| s.snapshot.listening);
        let source = s.sent_active.filter(|source| target.is_some_and(|target| *source != target));
        match source {
            None => { s.retry = None; None }
            Some(source) => {
                // Duration publications must not continually reset retries.
                if !s.retry.is_some_and(|retry| retry.source == source) {
                    s.next_retry = s.next_retry.checked_add(1).ok_or_else(|| Error::Unavailable("tile retry IDs exhausted".into()))?;
                    s.retry = Some(Retry { id: s.next_retry, source, attempts: 0, queued: false });
                }
                let retry = s.retry.as_mut().unwrap();
                if retry.queued || retry.attempts >= 50 { None }
                else { retry.queued = true; Some((retry.id, source)) }
            }
        }
    };
    if let Some((generation, source)) = pending { retry_source(env, generation, source)?; }
    Ok(())
}
fn retry_source(env: &mut JNIEnv<'_>, generation: u64, source: BufferSlot) -> Result<()> {
    let again = {
        let mut s = state();
        let Some(retry) = s.retry else { return Ok(()); };
        if retry.id != generation || retry.source != source { return Ok(()); }
        if s.sent_active != Some(source) || !s.snapshot.active.is_some_and(|target| s.snapshot.listening && target != source) {
            s.retry = None; return Ok(());
        }
        let retry = s.retry.as_mut().unwrap(); retry.queued = false;
        if retry.attempts >= 50 { return Ok(()); } // Timeout is never removal proof.
        retry.attempts += 1; retry.queued = retry.attempts < 50; retry.queued
    };
    // Arm the next wake before the Binder request: a failed request cannot strand it.
    let queued = if again { Platform::get().and_then(|platform|
        dispatch::post(&platform, env, 100, move |env| retry_source(env, generation, source)).map(|_| ()))
    } else { Ok(()) };
    if queued.is_err() {
        let mut s = state();
        if let Some(retry) = s.retry.as_mut().filter(|retry| retry.id == generation) { retry.queued = false; }
    }
    let refreshed = request_refresh(env, Some(source));
    queued.and(refreshed)
}
fn timer(seconds: f32) -> String {
    let total = if seconds.is_finite() { seconds.max(0.).min(i32::MAX as f32) as u64 } else { 0 };
    if total >= 3600 { format!("{}:{:02}:{:02}", total / 3600, total / 60 % 60, total % 60) }
    else { format!("{}:{:02}", total / 60, total % 60) }
}
fn set_text(env: &mut JNIEnv<'_>, tile: &JObject<'_>, method: &str, text: &str) -> Result<()> {
    let text = env.new_string(text)?;
    env.call_method(tile, method, "(Ljava/lang/CharSequence;)V", &[(&text).into()])?; Ok(())
}
fn resource_icon<'a>(platform: &Platform, env: &mut JNIEnv<'a>, name: &str) -> Result<JObject<'a>> {
    let resource = platform.resource(env, "drawable", name)?;
    Ok(env.call_static_method("android/graphics/drawable/Icon", "createWithResource", "(Landroid/content/Context;I)Landroid/graphics/drawable/Icon;",
        &[platform.context.as_obj().into(), resource.into()])?.l()?)
}
fn render_one(env: &mut JNIEnv<'_>, kind: Kind, id: u64, added: bool) -> Result<()> {
    bridge::rust_frame(env, 48, |env| {
        let (object, snapshot, active, stamp, option, previous, cached_icon) = {
            let s = state(); let Some(owner) = s.listeners.get(&kind.index()).filter(|o| o.id == id && !o.removed && (o.listening || added)) else { return Ok(()); };
            let option = current_option(&s, kind).cloned();
            (owner.object.clone(), s.snapshot, s.sent_active, (s.recorder, s.actor_epoch, s.publication, owner.action_epoch), option, owner.shown.clone(), owner.icon.clone())
        };
        let tile = env.call_method(object.as_obj(), "getQsTile", "()Landroid/service/quicksettings/Tile;", &[])?.l()?;
        if tile.is_null() { return Ok(()); }
        let platform = Platform::get()?;
        let (label, status, duration, value, icon) = match kind {
            Kind::Recording(slot) => {
                let permission = platform.permission(env, permissions::MICROPHONE)?;
                let raw = snapshot.state(slot);
                let recording = raw == RecordingTileState::Recording && active.is_none_or(|source| source == slot);
                let status = platform.text(env, if !permission { "quick_tile_permission" } else { match raw {
                    RecordingTileState::Recording if recording => "quick_tile_recording",
                    RecordingTileState::Recording | RecordingTileState::Active | RecordingTileState::Available => "quick_tile_stopped",
                    RecordingTileState::Full => "quick_tile_full", RecordingTileState::Disabled => "quick_tile_off",
                }})?;
                let duration = (permission && snapshot.shows_duration(slot)).then(|| timer(if slot == BufferSlot::OneShot { snapshot.one_shot_seconds } else { snapshot.looping_seconds }));
                let value = if !permission || matches!(raw, RecordingTileState::Disabled | RecordingTileState::Full) { 0 } else if recording { 2 } else { 1 };
                let (label, icon) = if slot == BufferSlot::OneShot { ("quick_tile_one_shot", "ic_qs_one_shot") } else { ("quick_tile_looping", "ic_qs_looping") };
                let icon = match cached_icon { Some(icon) => icon, None => { let icon = resource_icon(&platform, env, icon)?; bridge::global(env, &icon)? } };
                (platform.text(env, label)?, status, duration, value, icon)
            }
            Kind::Save(slot) => {
                let valid = option.as_ref();
                let label = match valid {
                    Some(option) => platform.text(env, if option.option.buffer == BufferSlot::Looping { "quick_save_looping" } else { "quick_save_one_shot" })?,
                    None => platform.text(env, &format!("quick_save_option_{}", slot + 1))?,
                };
                let duration = valid.map(|o| duration_label(&platform, env, &o.option)).transpose()?;
                let icon = if previous == option && cached_icon.is_some() { cached_icon.unwrap() } else {
                    let icon = match valid { Some(o) => quick_save_icon(env, &o.option)?, None => resource_icon(&platform, env, "ic_qs_quick_save")? };
                    bridge::global(env, &icon)?
                };
                (label, String::new(), duration, if valid.is_some() { 1 } else { 0 }, icon)
            }
        };
        set_text(env, &tile, "setLabel", &label)?;
        env.call_method(&tile, "setIcon", "(Landroid/graphics/drawable/Icon;)V", &[icon.as_obj().into()])?;
        env.call_method(&tile, "setState", "(I)V", &[value.into()])?;
        let description = [Some(label.as_str()), (!status.is_empty()).then_some(status.as_str()), duration.as_deref()].into_iter().flatten().collect::<Vec<_>>().join(", ");
        set_text(env, &tile, "setContentDescription", &description)?;
        if platform.sdk >= 29 { set_text(env, &tile, "setSubtitle", duration.as_deref().unwrap_or(&status))?; }
        if platform.sdk >= 30 && matches!(kind, Kind::Recording(_)) {
            set_text(env, &tile, "setStateDescription", &duration.as_ref().map_or(status.clone(), |d| format!("{status}, {d}")))?;
        }
        // Recheck at the side-effect boundary, not just when preparing Java fields.
        // Never hold the registry over JNI; an ambiguous ACTIVE attempt stays reserved.
        let delivery = {
            let mut s = state();
            let current = s.listeners.get(&kind.index()).is_some_and(|o|
                o.id == id && !o.removed && (o.listening || added) && o.action_epoch == stamp.3);
            let authority = match kind {
                Kind::Recording(_) => (s.recorder, s.actor_epoch, s.publication) == (stamp.0, stamp.1, stamp.2) && s.sent_active == active,
                Kind::Save(_) => current_option(&s, kind) == option.as_ref(),
            };
            if !current || !authority { None } else {
                s.next_delivery = s.next_delivery.checked_add(1).ok_or_else(|| Error::Unavailable("tile delivery IDs exhausted".into()))?;
                let delivery = s.next_delivery;
                if let Kind::Recording(slot) = kind {
                    s.deliveries[kind.index()] = delivery;
                    if value == 2 { s.sent_active = Some(slot); }
                }
                Some(delivery)
            }
        };
        let Some(delivery) = delivery else { wake(false)?; return Ok(()); };
        env.call_method(&tile, "updateTile", "()V", &[])?;
        let (source_released, retired_icon) = {
            let mut s = state();
            let current = s.listeners.get(&kind.index()).is_some_and(|o| o.id == id && !o.removed && o.action_epoch == stamp.3);
            let mut retired_icon = None;
            let authority = match kind {
                Kind::Recording(_) => (s.recorder, s.actor_epoch, s.publication) == (stamp.0, stamp.1, stamp.2),
                Kind::Save(_) => current_option(&s, kind) == option.as_ref(),
            };
            if current && authority {
                if let Some(owner) = s.listeners.get_mut(&kind.index()) { retired_icon = owner.icon.replace(icon); owner.shown = option; }
            }
            // A nested newer render cannot be acknowledged by this older return.
            if let Kind::Recording(slot) = kind {
                if current && s.deliveries[kind.index()] == delivery && value != 2 && s.sent_active == Some(slot) {
                    s.sent_active = None; s.retry = None; (true, retired_icon)
                } else { (false, retired_icon) }
            } else { (false, retired_icon) }
        };
        drop(retired_icon);
        if source_released { wake(true)?; }
        Ok(())
    })
}
fn current_option(s: &State, kind: Kind) -> Option<&OptionVersion> {
    let Kind::Save(slot) = kind else { return None; };
    s.options.as_ref()?.iter().find(|o| o.option.slot == slot &&
        s.prefs.as_ref().and_then(|p| p.tile_lifetimes.definition_epoch(slot)) == Some(o.epoch))
}
fn duration_label(platform: &Platform, env: &mut JNIEnv<'_>, option: &QuickSaveTileOption) -> Result<String> {
    let key = match (option.unit, option.amount == 1) {
        (QuickSaveUnit::Seconds, true) => "tile_second", (QuickSaveUnit::Seconds, false) => "tile_seconds",
        (QuickSaveUnit::Minutes, true) => "tile_minute", (QuickSaveUnit::Minutes, false) => "tile_minutes",
        (QuickSaveUnit::Hours, true) => "tile_hour", (QuickSaveUnit::Hours, false) => "tile_hours",
    };
    Ok(format!("{} {}", option.amount, platform.text(env, key)?))
}
/// Alpha-only native-ui tile art, shared by installed tiles and the Settings add prompt.
pub fn quick_save_icon<'a>(env: &mut JNIEnv<'a>, option: &QuickSaveTileOption) -> Result<JObject<'a>> {
    env.with_local_frame_returning_local(48, |env| {
        let config = env.get_static_field("android/graphics/Bitmap$Config", "ARGB_8888", "Landroid/graphics/Bitmap$Config;")?.l()?;
        let bitmap = env.call_static_method("android/graphics/Bitmap", "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;", &[96.into(), 96.into(), (&config).into()])?.l()?;
        let canvas = env.new_object("android/graphics/Canvas", "(Landroid/graphics/Bitmap;)V", &[(&bitmap).into()])?;
        env.call_method(&canvas, "scale", "(FF)V", &[4f32.into(), 4f32.into()])?;
        let paint = env.new_object("android/graphics/Paint", "(I)V", &[1.into()])?;
        env.call_method(&paint, "setColor", "(I)V", &[(-1).into()])?;
        let stroke = env.get_static_field("android/graphics/Paint$Style", "STROKE", "Landroid/graphics/Paint$Style;")?.l()?;
        env.call_method(&paint, "setStyle", "(Landroid/graphics/Paint$Style;)V", &[(&stroke).into()])?;
        env.call_method(&paint, "setStrokeWidth", "(F)V", &[1.7f32.into()])?;
        let cap = env.get_static_field("android/graphics/Paint$Cap", "ROUND", "Landroid/graphics/Paint$Cap;")?.l()?;
        let join = env.get_static_field("android/graphics/Paint$Join", "ROUND", "Landroid/graphics/Paint$Join;")?.l()?;
        env.call_method(&paint, "setStrokeCap", "(Landroid/graphics/Paint$Cap;)V", &[(&cap).into()])?;
        env.call_method(&paint, "setStrokeJoin", "(Landroid/graphics/Paint$Join;)V", &[(&join).into()])?;
        let path = env.new_object("android/graphics/Path", "()V", &[])?;
        let points: &[(&str, f32, f32)] = if option.buffer == BufferSlot::Looping {
            &[("moveTo",21.,7.), ("moveTo",3.,6.), ("lineTo",3.,2.), ("moveTo",3.,6.), ("lineTo",7.,6.),
              ("moveTo",3.,17.), ("moveTo",21.,18.), ("lineTo",21.,22.), ("moveTo",21.,18.), ("lineTo",17.,18.)]
        } else {
            &[("moveTo",3.,3.), ("lineTo",3.,21.), ("lineTo",21.,21.), ("moveTo",8.,4.),
              ("lineTo",21.,4.), ("lineTo",18.,1.), ("moveTo",21.,4.), ("lineTo",18.,7.)]
        };
        for (i, &(method, x, y)) in points.iter().enumerate() {
            env.call_method(&path, method, "(FF)V", &[x.into(), y.into()])?;
            if option.buffer == BufferSlot::Looping && (i == 0 || i == 5) {
                let p = if i == 0 { [18f32,0.,8.,0.,3.,6.] } else { [6f32,24.,16.,24.,21.,18.] };
                env.call_method(&path, "cubicTo", "(FFFFFF)V", &p.map(|v| v.into()))?;
            }
        }
        env.call_method(&canvas, "drawPath", "(Landroid/graphics/Path;Landroid/graphics/Paint;)V", &[(&path).into(), (&paint).into()])?;
        let fill = env.get_static_field("android/graphics/Paint$Style", "FILL", "Landroid/graphics/Paint$Style;")?.l()?;
        env.call_method(&paint, "setStyle", "(Landroid/graphics/Paint$Style;)V", &[(&fill).into()])?;
        let family = env.new_string("sans-serif-condensed")?;
        let face = env.call_static_method("android/graphics/Typeface", "create", "(Ljava/lang/String;I)Landroid/graphics/Typeface;", &[(&family).into(), 1.into()])?.l()?;
        env.call_method(&paint, "setTypeface", "(Landroid/graphics/Typeface;)Landroid/graphics/Typeface;", &[(&face).into()])?;
        let align = env.get_static_field("android/graphics/Paint$Align", "CENTER", "Landroid/graphics/Paint$Align;")?.l()?;
        env.call_method(&paint, "setTextAlign", "(Landroid/graphics/Paint$Align;)V", &[(&align).into()])?;
        env.call_method(&paint, "setTextSize", "(F)V", &[10f32.into()])?;
        let digits = env.new_string(option.amount.to_string())?;
        let width = env.call_method(&paint, "measureText", "(Ljava/lang/String;)F", &[(&digits).into()])?.f()?;
        if width > 15. { env.call_method(&paint, "setTextSize", "(F)V", &[(150f32 / width).into()])?; }
        env.call_method(&canvas, "drawText", "(Ljava/lang/String;FFLandroid/graphics/Paint;)V", &[(&digits).into(), 12f32.into(), 15f32.into(), (&paint).into()])?;
        env.call_method(&paint, "setTextSize", "(F)V", &[5f32.into()])?;
        let unit = env.new_string(match option.unit { QuickSaveUnit::Seconds => "s", QuickSaveUnit::Minutes => "m", QuickSaveUnit::Hours => "h" })?;
        env.call_method(&canvas, "drawText", "(Ljava/lang/String;FFLandroid/graphics/Paint;)V", &[(&unit).into(), 12f32.into(), 20f32.into(), (&paint).into()])?;
        Ok(env.call_static_method("android/graphics/drawable/Icon", "createWithBitmap", "(Landroid/graphics/Bitmap;)Landroid/graphics/drawable/Icon;", &[(&bitmap).into()])?.l()?)
    })
}
fn identify(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<Kind> {
    let class = env.call_method(object, "getClass", "()Ljava/lang/Class;", &[])?.l()?;
    let name = env.call_method(class, "getSimpleName", "()Ljava/lang/String;", &[])?.l()?;
    let name = bridge::string(env, name)?;
    if let Some(slot) = RECORDING.iter().position(|s| *s == name) { return Ok(Kind::Recording(if slot == 0 { BufferSlot::OneShot } else { BufferSlot::Looping })); }
    SAVING.iter().position(|s| *s == name).map(Kind::Save).ok_or_else(|| Error::Invalid("unknown tile component".into()))
}
fn current(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<Option<(Kind, u64)>> {
    // JNI local/global handles are not Java identity, and no JNI runs under this lock.
    let candidates: Vec<_> = state().listeners.values().map(|o| (o.kind, o.id, o.object.clone())).collect();
    for (kind, id, owner) in candidates {
        if env.is_same_object(owner.as_obj(), object)? { return Ok(Some((kind, id))); }
    }
    Ok(None)
}
fn initialize_observations() -> Result<()> {
    let Some(settings) = crate::application::settings_controller() else { return Ok(()); };
    let Some(prefs) = state().prefs.clone().or_else(crate::application::preferences) else { return Ok(()); };
    { let mut s = state(); if s.observations_draining { return Ok(()); } s.observations_draining = true; }
    struct Drain;
    impl Drop for Drain { fn drop(&mut self) { state().observations_draining = false; } }
    let _drain = Drain;
    // This FIFO owns accepted facts even if their TileService is already destroyed.
    // Settings accepts bind and writes in the same order, without main-thread IO.
    loop {
        let Some(next) = state().observation_queue.front().copied() else { return Ok(()); };
        match next {
            Observation::Begin { id, slot, epoch } => {
                let current = prefs.tile_lifetimes.definition_epoch(slot);
                if current == Some(epoch) {
                    let observation = Arc::new(settings.begin_tile_observation(slot)?);
                    if prefs.tile_lifetimes.definition_epoch(slot) == Some(epoch) { state().observations.insert(id, observation); }
                }
            }
            Observation::Presence { id, added } => {
                let observation = state().observations.get(&id).cloned();
                if let Some(observation) = observation { settings.record_tile_observation(&observation, added)?; }
            }
            Observation::End(id) => { let retired = state().observations.remove(&id); drop(retired); }
        }
        state().observation_queue.pop_front();
    }
}
fn observation(kind: Kind, id: u64, added: bool) -> Result<()> {
    if matches!(kind, Kind::Save(_)) {
        state().observation_queue.push_back(Observation::Presence { id, added });
        initialize_observations()?;
    }
    Ok(())
}
fn create(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<()> {
    unsafe { bridge::super_void(env, object, "android/service/quicksettings/TileService", "onCreate", "()V", &[])?; }
    let kind = identify(env, object)?;
    let object = bridge::global(env, object)?;
    let prefs = state().prefs.clone().or_else(crate::application::preferences);
    let previous = {
        let mut s = state(); s.next = s.next.checked_add(1).ok_or_else(|| Error::Unavailable("tile incarnation exhausted".into()))?;
        let id = s.next;
        let previous = s.listeners.insert(kind.index(), Listener { id, object, kind, listening: false, removed: false,
            action_epoch: 0, unlocks: Vec::new(), shown: None, icon: None });
        if let Kind::Save(slot) = kind {
            if let Some(previous) = &previous { s.observation_queue.push_back(Observation::End(previous.id)); }
            // Before Preferences exists no definition mutation can have occurred.
            // Its process-local counters start at zero; a delayed bind must not
            // silently attach this cold observation to a subsequently recycled slot.
            let epoch = prefs.as_ref().and_then(|p| p.tile_lifetimes.definition_epoch(slot)).unwrap_or(0);
            s.observation_queue.push_back(Observation::Begin { id, slot, epoch });
        }
        previous
    };
    // Old callbacks are revoked by replacement before captured owners are dropped.
    if let Some(previous) = previous { for token in &previous.unlocks { dispatch::cancel(*token); } }
    initialize_observations()
}
fn lifecycle(env: &mut JNIEnv<'_>, object: &JObject<'_>, method: &str) -> Result<()> {
    let result = (|| -> Result<()> {
    let found = current(env, object)?;
    let mut retired = None;
    let mut unlocks = Vec::new();
    if let Some((kind, id)) = found {
        {
            let mut s = state();
            if let Some(owner) = s.listeners.get_mut(&kind.index()).filter(|o| o.id == id) {
                match method {
                    "onStartListening" => { owner.listening = true; owner.removed = false; }
                    "onTileAdded" => owner.removed = false,
                    "onStopListening" => owner.listening = false,
                    "onTileRemoved" | "onDestroy" => {
                        owner.listening = false; owner.removed = true;
                        owner.action_epoch = owner.action_epoch.checked_add(1).expect("tile action epoch exhausted");
                        unlocks = std::mem::take(&mut owner.unlocks);
                    }
                    _ => (),
                }
            }
            if method == "onTileRemoved" {
                if let Kind::Recording(slot) = kind { if s.sent_active == Some(slot) { s.sent_active = None; s.retry = None; } }
            }
            if method == "onDestroy" {
                retired = s.listeners.remove(&kind.index());
                if matches!(kind, Kind::Save(_)) { s.observation_queue.push_back(Observation::End(id)); }
            }
        }
        for token in unlocks { dispatch::cancel(token); }
        // Destruction is not removal. Accepted observations are process-owned writes.
        if matches!(method, "onStartListening" | "onTileAdded" | "onTileRemoved") {
            observation(kind, id, method != "onTileRemoved")?;
        }
        if matches!(method, "onStartListening" | "onTileAdded") {
            render_one(env, kind, id, method == "onTileAdded")?;
            hydrate(false)?;
            if let Kind::Save(_) = kind {
                if let Some(settings) = crate::application::settings_controller() { settings.refresh_tiles()?; }
            }
        }
        if method == "onTileRemoved" { wake(true)?; }
        if method == "onDestroy" { initialize_observations()?; }
    }
    drop(retired);
    Ok(())
    })();
    let result = bridge::normalize_pending(env, result);
    // Observation/render failures cannot skip the framework lifecycle boundary.
    let ended = unsafe { bridge::super_void(env, object, "android/service/quicksettings/TileService", method, "()V", &[]) };
    let ended = bridge::normalize_pending(env, ended);
    match (result, ended) {
        (Err(primary), Err(secondary)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}
fn modeled_start(error: &Error) -> bool {
    match error {
        Error::PendingJava { primary, exception } => matches!(primary.as_ref(), Error::Java(jni::errors::Error::JavaException)) && matches!(exception.class.as_deref(),
            Some("java.lang.SecurityException" | "android.app.ForegroundServiceStartNotAllowedException" |
                "android.app.BackgroundServiceStartNotAllowedException")),
        Error::Unavailable(message) => message == "service lifetime handoff rejected",
        _ => false,
    }
}
fn quick_save_failed(message: String) -> Result<()> {
    io(move || {
        let result = Platform::get().and_then(|platform| platform.with_env(|env| {
            let title = platform.text(env, "save_failed")?;
            let message = format!("{title}\n{message}");
            permissions::feedback(message.clone(), true);
            let (app, channel) = permissions::notification_availability(&platform, env, Channel::Saves)?;
            if app && channel { notifications::publish(&platform, env, 44, &Notice { channel: Channel::Saves,
                title: &title, message: &message, icon: "ic_notification_recording", ongoing: false, only_once: false,
                progress: None, actions: &[] })?; }
            Ok(())
        }));
        if let Err(error) = result { if !modeled_start(&error) { report(error); } }
    })
}
fn click_current(s: &State, kind: Kind, id: u64, epoch: u64, expected: Option<&OptionVersion>) -> bool {
    let Some(owner) = s.listeners.get(&kind.index()).filter(|o| o.id == id && !o.removed && o.action_epoch == epoch) else { return false; };
    !matches!(kind, Kind::Save(_)) || expected.is_some() && owner.shown.as_ref() == expected && current_option(s, kind) == expected
}
fn execute_click(env: &mut JNIEnv<'_>, kind: Kind, id: u64, epoch: u64, expected: Option<OptionVersion>) -> Result<()> {
    if !click_current(&state(), kind, id, epoch, expected.as_ref()) { return Ok(()); }
    let payload = match kind {
        Kind::Recording(slot) => {
            if !Platform::get()?.permission(env, permissions::MICROPHONE)? { wake(false)?; return Ok(()); }
            // The Service alone samples START/SWITCH/STOP against the command generation.
            service::Payload::Tile(if slot == BufferSlot::OneShot { Buffer::OneShot } else { Buffer::Looping })
        }
        Kind::Save(_) => {
            let option = &expected.as_ref().unwrap().option;
            let Some(seconds) = option.seconds().and_then(|n| u32::try_from(n).ok()) else { return Ok(()); };
            service::Payload::QuickSave { buffer: Some(if option.buffer == BufferSlot::OneShot { Buffer::OneShot } else { Buffer::Looping }), seconds: Some(seconds) }
        }
    };
    // Permission JNI may reenter lifecycle code. Removal/re-addition of the same
    // instance revokes the old action even though its Java identity did not change.
    let publication = {
        let s = state();
        if !click_current(&s, kind, id, epoch, expected.as_ref()) { return Ok(()); }
        s.publication
    };
    if let Err(error) = service::request(payload) {
        let modeled = modeled_start(&error);
        let message = bridge::describe_failure(env, "Quick Settings foreground handoff", &error);
        bridge::log(env, 5, &message);
        if !modeled { crate::report_unexpected(&message); }
        match kind {
            Kind::Recording(_) => {
                { let mut s = state(); if s.publication == publication {
                    s.live = false; s.snapshot = s.snapshot.fail_closed(); s.hydrating = None; bump(&mut s);
                } }
                wake(true).and(hydrate(false))?;
            }
            Kind::Save(_) => quick_save_failed(message.clone())?,
        }
    }
    Ok(())
}
fn click(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<()> {
    unsafe { bridge::super_void(env, object, "android/service/quicksettings/TileService", "onClick", "()V", &[])?; }
    let Some((kind, id)) = current(env, object)? else { return Ok(()); };
    let (epoch, expected) = {
        let s = state(); let Some(owner) = s.listeners.get(&kind.index()).filter(|o| o.id == id && !o.removed) else { return Ok(()); };
        if matches!(kind, Kind::Save(_)) && owner.shown.is_none() { return Ok(()); }
        (owner.action_epoch, owner.shown.clone())
    };
    let platform = Platform::get()?;
    if matches!(kind, Kind::Recording(_)) && !platform.permission(env, permissions::MICROPHONE)? { wake(false)?; return Ok(()); }
    if !env.call_method(object, "isLocked", "()Z", &[])?.z()? { return execute_click(env, kind, id, epoch, expected); }
    let pending = Arc::new(OnceLock::<i64>::new());
    let claimed = pending.clone();
    let (token, runnable) = dispatch::callback(&platform, env, move |env| {
        let Some(&token) = claimed.get() else { return Err(Error::Invalid("unlock callback was not registered".into())); };
        {
            let mut s = state();
            let Some(owner) = s.listeners.get_mut(&kind.index()).filter(|o| o.id == id && !o.removed && o.action_epoch == epoch) else { return Ok(()); };
            let Some(index) = owner.unlocks.iter().position(|t| *t == token) else { return Ok(()); };
            owner.unlocks.swap_remove(index);
        }
        execute_click(env, kind, id, epoch, expected)
    })?;
    let _ = pending.set(token); // Before unlockAndRun, which may run synchronously.
    let runnable = env.auto_local(runnable);
    let accepted = {
        let mut s = state();
        if let Some(owner) = s.listeners.get_mut(&kind.index()).filter(|o| o.id == id && !o.removed && o.action_epoch == epoch) {
            owner.unlocks.push(token); true
        } else { false }
    };
    if !accepted { dispatch::cancel(token); return Ok(()); }
    if let Err(error) = env.call_method(object, "unlockAndRun", "(Ljava/lang/Runnable;)V", &[(&*runnable).into()]) {
        let error = Error::from(error);
        let message = bridge::describe_failure(env, "Unlock Quick Settings tile", &error);
        dispatch::cancel(token);
        if let Some(owner) = state().listeners.get_mut(&kind.index()).filter(|o| o.id == id) { owner.unlocks.retain(|t| *t != token); }
        return Err(Error::Unavailable(message));
    }
    Ok(())
}
macro_rules! tile_entry {
    ($symbol:ident, $method:literal) => {
        #[no_mangle]
        pub extern "system" fn $symbol(mut env: JNIEnv<'_>, object: JObject<'_>) {
            crate::entry(&mut env, concat!("Quick Settings ", $method), |env| match $method {
                "onCreate" => create(env, &object), "onClick" => click(env, &object), _ => lifecycle(env, &object, $method),
            });
        }
    };
}
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onCreate, "onCreate");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onTileAdded, "onTileAdded");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onTileRemoved, "onTileRemoved");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onStartListening, "onStartListening");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onStopListening, "onStopListening");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onClick, "onClick");
tile_entry!(Java_app_smallthingz_reverb_RecordingTileService_onDestroy, "onDestroy");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onCreate, "onCreate");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onTileAdded, "onTileAdded");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onTileRemoved, "onTileRemoved");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onStartListening, "onStartListening");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onStopListening, "onStopListening");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onClick, "onClick");
tile_entry!(Java_app_smallthingz_reverb_QuickSaveTileService_onDestroy, "onDestroy");
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeTileUnlock_run(env: JNIEnv<'_>, object: JObject<'_>) {
    crate::dispatch::Java_app_smallthingz_reverb_NativeDispatch_run(env, object);
}

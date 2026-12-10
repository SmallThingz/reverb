//! Generation-bound windows. Process work can outlive a window; a retired window can
//! never receive a delayed update or revive an editor through a queued callback.
use crate::{appearance, back, bridge::{self, Error, Result}, canvas::AndroidCanvas, dispatch, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jboolean, jint, jvalue}};
use reverb_ui::{Action, AppUi, Dispatch, Input, Key, Point, PointerContact, PointerPacket, PointerPhase, PointerSample, PointerTool, Update, Viewport};
use std::{collections::BTreeMap, sync::{Arc, Mutex, OnceLock}};

pub struct Window {
    pub token: i64,
    pub activity: GlobalRef,
    pub view: GlobalRef,
    pub ui: Mutex<AppUi>,
    pub density: f32,
    pub scaled_density: f32,
    pub(crate) appearance: appearance::WindowInsetsState,
    pub(crate) back: back::Back,
    blob_resources: Arc<crate::canvas::BlobResources>,
    life: Mutex<Life>,
}
#[derive(Default)]
struct Life {
    ready: bool,
    closing: bool,
    application_attach_attempted: bool,
    started: bool,
    resumed: bool,
    attached: bool,
    available: bool,
    host: Option<(bool, bool)>,
    wake: Option<(u64, i64)>,
    system_dark: bool,
    applied_dark: Option<bool>,
    size: (i32, i32),
    viewport: Option<Viewport>,
    view_observer: Option<GlobalRef>,
    touch: Option<TouchStream>,
    key_sequence: u64,
    keys: Vec<HeldKey>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct TouchStream { down_time: i64, device: i32, source: i32 }
#[derive(Clone, Copy, PartialEq, Eq)]
struct KeyStream { code: i32, down_time: i64, device: i32 }
#[derive(Clone, Copy)]
struct HeldKey { raw: KeyStream, token: u64, scene: bool }
#[derive(Default)]
struct Windows { next: i64, values: BTreeMap<i64, Arc<Window>> }
static WINDOWS: OnceLock<Mutex<Windows>> = OnceLock::new();
fn windows() -> &'static Mutex<Windows> { WINDOWS.get_or_init(|| Mutex::new(Windows::default())) }
pub fn get(token: i64) -> Option<Arc<Window>> { windows().lock().unwrap_or_else(|e| e.into_inner()).values.get(&token).cloned() }
pub fn all() -> Vec<Arc<Window>> { windows().lock().unwrap_or_else(|e| e.into_inner()).values.values().cloned().collect() }
pub fn for_activity(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<Option<Arc<Window>>> {
    for window in all() {
        if !window.life().closing && env.is_same_object(window.activity.as_obj(), activity)? {
            return Ok(Some(window));
        }
    }
    Ok(None)
}
pub fn from_view(env: &mut JNIEnv<'_>, view: &JObject<'_>) -> Result<Option<Arc<Window>>> {
    let Some(window) = get(env.get_field(view, "token", "J")?.j()?) else { return Ok(None); };
    if window.life().closing || !env.is_same_object(window.view.as_obj(), view)? { return Ok(None); }
    Ok(Some(window))
}

// Async/accepted work and terminal cleanup are independent even when an earlier
// Java call threw. Capture the exception before attempting any more JNI calls.
#[derive(Default)]
struct Failures(Option<String>);
impl Failures {
    fn run(&mut self, env: &mut JNIEnv<'_>, operation: &str, f: impl FnOnce(&mut JNIEnv<'_>) -> Result<()>) {
        let result = f(env);
        let error = match result {
            Err(error) => error,
            Ok(()) => match env.exception_check() {
                Ok(false) => return,
                Ok(true) => jni::errors::Error::JavaException.into(),
                Err(error) => error.into(),
            },
        };
        let next = bridge::describe_failure(env, operation, &error);
        if let Some(primary) = &mut self.0 {
            primary.push_str("; additionally: ");
            primary.push_str(&next);
        } else { self.0 = Some(next); }
    }
    fn finish(self) -> Result<()> { self.0.map_or(Ok(()), |error| Err(Error::Unavailable(error))) }
    fn report(self, env: &mut JNIEnv<'_>) {
        if let Some(message) = self.0 {
            bridge::log(env, 6, &message);
            crate::report_unexpected(&message);
        }
    }
}

impl Window {
    fn life(&self) -> std::sync::MutexGuard<'_, Life> {
        self.life.lock().unwrap_or_else(|error| error.into_inner())
    }

    pub(crate) fn accepts_input(&self) -> bool {
        let life = self.life();
        !life.closing && life.host == Some((true, true))
    }

    pub(crate) fn is_resumed(&self) -> bool {
        let life = self.life();
        life.ready && !life.closing && life.resumed
    }

    pub fn input(&self, env: &mut JNIEnv<'_>, input: Input) -> Result<bool> {
        self.input_owned(env, input, None, None)
    }
    fn owns_key(&self, held: HeldKey) -> bool {
        let life = self.life();
        !life.closing && life.keys.iter().any(|key| key.raw == held.raw && key.token == held.token)
    }
    fn forget_key(&self, held: HeldKey) {
        self.life().keys.retain(|key| key.raw != held.raw || key.token != held.token);
    }
    fn input_owned(&self, env: &mut JNIEnv<'_>, mut input: Input, owner: Option<HeldKey>, timeout: Option<u64>) -> Result<bool> {
        if self.life().closing { return Ok(false); }
        let semantic_change = !matches!(&input, Input::Pointer { phase: PointerPhase::Hover | PointerPhase::HoverExit, .. });
        let terminal_key = matches!(&input, Input::KeyEvent { down: false, .. });
        let mut failures = Failures::default();
        let now = match Platform::uptime(env) {
            Ok(now) => now,
            Err(error) if matches!(&input, Input::KeyEvent { down: false, .. }) => {
                failures.run(env, "sample activation release time", |_| Err(error));
                if let Input::KeyEvent { cancelled, .. } = &mut input { *cancelled = true; }
                0
            }
            Err(error) => return Err(error),
        };
        if terminal_key && !self.accepts_input() {
            if let Input::KeyEvent { cancelled, .. } = &mut input { *cancelled = true; }
        }
        let cancelled_key = matches!(&input, Input::KeyEvent { down: false, cancelled: true, .. });
        let retiring_text = !terminal_key && self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?.text_retirement_due(now);
        // Cancellation must retire the press before any text receipt can advance
        // its long-press deadline. It neither clicks nor retires an editor.
        if !cancelled_key && (matches!(&input, Input::BackCommitted | Input::Key { .. } | Input::KeyEvent { .. } | Input::Semantic { .. } | Input::SetProgress { .. } |
            Input::Pointer { phase: PointerPhase::Down | PointerPhase::Up, .. }) || retiring_text) {
            failures.run(env, "flush editor before input", |env| crate::input::flush(self, env));
        }
        if self.life().closing { failures.report(env); return Ok(false); }
        if owner.is_some_and(|held| !self.owns_key(held)) { failures.report(env); return Ok(false); }
        if !self.accepts_input() {
            match &mut input {
                Input::KeyEvent { down: false, cancelled, .. } => *cancelled = true,
                Input::KeyEvent { .. } | Input::Key { .. } | Input::BackStarted |
                Input::BackProgress(_) | Input::BackCommitted | Input::Scroll { .. } |
                Input::RotaryScroll { .. } => { failures.report(env); return Ok(false); }
                _ => {}
            }
        }
        let key_release = if let Input::KeyEvent { physical, down, .. } = &input {
            if !self.life().keys.iter().any(|held| held.token == *physical && held.scene) {
                failures.report(env);
                return Ok(false);
            }
            (!*down).then_some(*physical)
        } else { None };
        let viewport = if let Input::Viewport(viewport) = &input { Some(*viewport) } else { None };
        let result = {
            let mut ui = match self.ui.lock() {
                Ok(ui) => ui,
                Err(error) if terminal_key => error.into_inner(),
                Err(_) => return Err(Error::Unavailable("window state poisoned".into())),
            };
            // Initial key policy and DOWN are one reduction batch: no flush/JNI
            // between them can substitute another key's sampled timeout.
            let prefix = timeout.map(|timeout| ui.input(Input::LongPressTimeout(timeout), now));
            let mut result = ui.input(input, now);
            if let Some(mut prefix) = prefix {
                result.redraw |= prefix.redraw;
                prefix.actions.append(&mut result.actions);
                result.actions = prefix.actions;
            }
            result
        };
        // The canceled/released scene token is retired before reentrant effects
        // can admit its successor. Never delete by logical Key or device alone.
        if let Some(physical) = key_release { self.life().keys.retain(|held| held.token != physical); }
        let consumed = result.consumed;
        // Publish only after reduction, before effects can re-enter layout.
        // Failed sampling/clock reads are retryable; a nested newer layout wins.
        if consumed {
            if let Some(viewport) = viewport { self.life().viewport = Some(viewport); }
        }
        failures.run(env, "deliver input", |env| self.deliver_inner(env, result, semantic_change, false));
        // The framework must not replay an already-applied gesture/Back press.
        failures.report(env);
        Ok(consumed)
    }
    pub fn update(&self, env: &mut JNIEnv<'_>, update: Update) -> Result<()> {
        if self.life().closing { return Ok(()); }
        let semantic_change = !matches!(&update, Update::Blob(_) | Update::Waveform { .. });
        let mut failures = Failures::default();
        let now = Platform::uptime(env)?;
        let retiring_text = {
            let ui = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?;
            ui.update_replaces_text(&update) || ui.text_retirement_due(now)
        };
        let semantic_change = semantic_change || retiring_text;
        if retiring_text {
            failures.run(env, "flush editor before scene update", |env| crate::input::flush(self, env));
        }
        if self.life().closing { return failures.finish(); }
        // A queued completion is not durable theme authority, including after
        // editor flushing has re-entered application work.
        let update = match update {
            Update::CommittedTheme(_) => Update::CommittedTheme(crate::application::committed_theme()),
            update => update,
        };
        let result = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?.update(update, now);
        failures.run(env, "deliver update", |env| self.deliver_inner(env, result, semantic_change, false));
        failures.finish()
    }
    pub fn deliver(&self, env: &mut JNIEnv<'_>, result: Dispatch) -> Result<()> {
        self.deliver_inner(env, result, true, false)
    }
    fn deliver_inner(&self, env: &mut JNIEnv<'_>, result: Dispatch, semantic_change: bool, painting: bool) -> Result<()> {
        let mut failures = Failures::default();
        let (available, resumed) = {
            let life = self.life();
            (!life.closing && life.available, life.resumed)
        };
        if semantic_change && result.redraw { crate::accessibility::scene_invalidated(self.token); }
        if available && ((!painting && result.redraw) || (resumed && result.animate)) {
            failures.run(env, "invalidate", |env| self.invalidate(env));
        }
        failures.run(env, "schedule frame deadline", |env| self.schedule_wake(env, result.wake_at.filter(|_| available && resumed)));
        for action in result.actions {
            failures.run(env, "dispatch window action", |env| match action {
                Action::EditText(edit) => crate::input::begin(self, env, edit),
                Action::EndTextEdit(request) => crate::input::end(self, env, request),
                Action::Announce(text) => {
                    let text = env.new_string(text)?;
                    env.call_method(self.view.as_obj(), "announceForAccessibility", "(Ljava/lang/CharSequence;)V", &[(&text).into()])?;
                    Ok(())
                }
                Action::AnnounceResource(key) => bridge::rust_frame(env, 16, |env| {
                    let context = env.call_method(self.view.as_obj(), "getContext", "()Landroid/content/Context;", &[])?.l()?;
                    let resources = crate::localized_resources::Resources::from_context(env, &context)?;
                    let text = resources.string(env, key, &[])?
                        .ok_or_else(|| Error::Invalid(format!("missing announcement resource: {key}")))?;
                    let text = env.new_string(text)?;
                    bridge::normalize_pending(env, Ok(()))?;
                    if text.is_null() { return Err(Error::Unavailable("cannot allocate announcement".into())); }
                    env.call_method(self.view.as_obj(), "announceForAccessibility", "(Ljava/lang/CharSequence;)V", &[(&text).into()])?;
                    Ok(())
                }),
                action => crate::application::submit(self.token, action),
            });
        }
        if !self.life().closing {
            if result.redraw { failures.run(env, "synchronize theme", |env| self.sync_theme(env)); }
            let host_active = {
                let life = self.life();
                !life.closing && life.host == Some((true, true))
            };
            failures.run(env, "synchronize Back", |env| back::sync(env, self, host_active));
            failures.run(env, "synchronize Capture binding", |env| self.sync_capture_binding(env));
            if semantic_change && result.redraw {
                failures.run(env, "resume saved-recording route", |env| crate::activity_intent::scene_changed(env, self.token));
            }
        }
        failures.finish()
    }
    fn frame_for_draw(&self, env: &mut JNIEnv<'_>, now: u64) -> Result<()> {
        let mut failures = Failures::default();
        let retiring_text = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?.text_retirement_due(now);
        if retiring_text { failures.run(env, "flush editor before frame retirement", |env| crate::input::flush(self, env)); }
        if self.life().closing { return failures.finish(); }
        let result = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?.input(Input::Frame, now);
        failures.run(env, "deliver frame", |env| self.deliver_inner(env, result, true, true));
        failures.finish()
    }
    fn sync_capture_binding(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        let started = {
            let life = self.life();
            !life.closing && life.ready && life.started
        };
        let eligible = started && self.ui.lock().unwrap_or_else(|e| e.into_inner()).capture_host_mounted();
        crate::capture_binding::set_enabled(env, self.token, eligible)
    }
    fn invalidate(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        env.call_method(self.view.as_obj(), "postInvalidateOnAnimation", "()V", &[])?;
        Ok(())
    }
    fn schedule_wake(&self, env: &mut JNIEnv<'_>, at: Option<u64>) -> Result<()> {
        let old = {
            let mut life = self.life();
            // Do not enqueue a new Handler callback on each animation sample.
            if life.wake.map(|(time, _)| time) == at { return Ok(()); }
            life.wake.take()
        };
        if let Some((_, job)) = old { dispatch::cancel(job); }
        if let Some(at) = at {
            let token = self.token;
            let delay = at.saturating_sub(Platform::uptime(env)?);
            let platform = Platform::get()?;
            let job = dispatch::post(&platform, env, delay, move |env| {
                if let Some(window) = get(token) {
                    let current = {
                        let mut life = window.life();
                        if life.closing || !life.available || !life.resumed || life.wake.is_none_or(|wake| wake.0 != at) {
                            false
                        } else { life.wake = None; true }
                    };
                    if current { window.input(env, Input::Frame)?; }
                }
                Ok(())
            })?;
            self.life().wake = Some((at, job));
        }
        Ok(())
    }
    fn set_host(&self, env: &mut JNIEnv<'_>, available: bool, focused: bool) -> Result<()> {
        let (was_available, previous, next) = {
            let life = self.life();
            if !life.ready || life.closing { return Ok(()); }
            (life.available, life.host, (available && life.resumed, available && focused))
        };
        let mut failures = Failures::default();
        if previous.is_some_and(|(resumed, focused)| (resumed && !next.0) || (focused && !next.1)) {
            failures.run(env, "flush editor before withdrawing host", |env| crate::input::flush(self, env));
        }
        {
            let mut life = self.life();
            life.available = available;
            life.host = Some(next);
            if next != (true, true) {
                life.touch = None;
                life.keys.clear();
                life.key_sequence = life.key_sequence.saturating_add(1);
            }
        }
        if was_available != available {
            failures.run(env, "accessibility host", |env| crate::accessibility::host_changed(env, self, available));
        } else if previous.is_some_and(|(_, focused)| focused) && !next.1 {
            failures.run(env, "clear pointer hover", |env| crate::accessibility::ordinary_hover_lost(env, self));
        }
        if previous != Some(next) {
            let (resumed, focused) = next;
            // Withdrawal is mandatory even if reading Android's clock fails.
            // AppUi's monotonic clock retains its last value with this fallback.
            let mut now = 0;
            failures.run(env, "sample host time", |env| { now = Platform::uptime(env)?; Ok(()) });
            let result = self.ui.lock().unwrap_or_else(|e| e.into_inner()).input(Input::Host { resumed, focused }, now);
            failures.run(env, "publish window host", |env| self.deliver_inner(env, result, true, false));
        } else if was_available != available && available {
            failures.run(env, "invalidate shown window", |env| self.invalidate(env));
        }
        if next != (true, true) {
            failures.run(env, "revoke inactive Back", |env| back::sync(env, self, false));
        }
        failures.run(env, "publish audition host", |_| crate::playback::host(self.token, next == (true, true)));
        failures.run(env, "publish saved-recording host", |env| crate::activity_intent::host_changed(env, self.token));
        failures.run(env, "publish boot host", publish_boot_host);
        failures.finish()
    }
    fn refresh_host(&self, env: &mut JNIEnv<'_>, allow_focus: bool) -> Result<()> {
        let showing = {
            let life = self.life();
            if !life.ready || life.closing { return Ok(()); }
            life.started && life.attached
        };
        let view = self.view.as_obj();
        let state = (|| -> Result<(bool, bool)> {
            let available = showing && env.call_method(view, "isAttachedToWindow", "()Z", &[])?.z()? &&
                env.call_method(view, "getWindowVisibility", "()I", &[])?.i()? == 0 &&
                env.call_method(view, "isShown", "()Z", &[])?.z()?;
            let focused = available && allow_focus && env.call_method(view, "hasWindowFocus", "()Z", &[])?.z()?;
            Ok((available, focused))
        })();
        match state {
            Ok((available, focused)) => self.set_host(env, available, focused),
            Err(error) => {
                let mut failures = Failures::default();
                failures.run(env, "sample window host", |_| Err(error));
                failures.run(env, "revoke unavailable host", |env| self.set_host(env, false, false));
                failures.finish()
            }
        }
    }
    fn layout(&self, env: &mut JNIEnv<'_>, width: i32, height: i32) -> Result<()> {
        if self.life().closing { return Ok(()); }
        self.life().size = (width, height);
        let viewport = self.appearance.viewport(env, self.view.as_obj(), width, height, self.density)?;
        // Pre-draw/global-layout also sample screen origin while IME pan/resize
        // can change panel occlusion without changing either insets or View size.
        // Equal geometry must not re-enter the reducer and schedule another draw.
        if self.life().viewport == Some(viewport) { return Ok(()); }
        self.input(env, Input::Viewport(viewport))?;
        Ok(())
    }
    fn observe_viewport(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        {
            let life = self.life();
            if life.closing || !life.attached { return Ok(()); }
        }
        // Repeated attach must not duplicate either listener. Keep failed
        // removals owned so a later detach/retire can retry the exact observer.
        self.unobserve_viewport(env)?;
        let observer = env.call_method(self.view.as_obj(), "getViewTreeObserver", "()Landroid/view/ViewTreeObserver;", &[])?.l()?;
        let observer = env.auto_local(observer);
        let observer = retain(env, &observer)?;
        if !env.call_method(observer.as_obj(), "isAlive", "()Z", &[])?.z()? {
            return Err(Error::Unavailable("window tree observer is not alive".into()));
        }
        {
            let mut life = self.life();
            if life.closing || !life.attached { return Ok(()); }
            // Own even partially installed listeners before either Java call.
            life.view_observer = Some(observer.clone());
        }
        let mut failures = Failures::default();
        failures.run(env, "register pre-draw geometry", |env| {
            env.call_method(observer.as_obj(), "addOnPreDrawListener", "(Landroid/view/ViewTreeObserver$OnPreDrawListener;)V", &[self.view.as_obj().into()])?;
            Ok(())
        });
        failures.run(env, "register global-layout geometry", |env| {
            env.call_method(observer.as_obj(), "addOnGlobalLayoutListener", "(Landroid/view/ViewTreeObserver$OnGlobalLayoutListener;)V", &[self.view.as_obj().into()])?;
            Ok(())
        });
        if failures.0.is_some() {
            failures.run(env, "rollback viewport observers", |env| self.unobserve_viewport(env));
        }
        failures.finish()
    }
    fn unobserve_viewport(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        let Some(observer) = self.life().view_observer.clone() else { return Ok(()); };
        let mut failures = Failures::default();
        let mut alive = true;
        failures.run(env, "sample tree observer lifetime", |env| {
            alive = env.call_method(observer.as_obj(), "isAlive", "()Z", &[])?.z()?;
            Ok(())
        });
        if alive {
            failures.run(env, "remove pre-draw geometry", |env| {
                env.call_method(observer.as_obj(), "removeOnPreDrawListener", "(Landroid/view/ViewTreeObserver$OnPreDrawListener;)V", &[self.view.as_obj().into()])?;
                Ok(())
            });
            failures.run(env, "remove global-layout geometry", |env| {
                env.call_method(observer.as_obj(), "removeOnGlobalLayoutListener", "(Landroid/view/ViewTreeObserver$OnGlobalLayoutListener;)V", &[self.view.as_obj().into()])?;
                Ok(())
            });
        }
        if failures.0.is_none() {
            let mut life = self.life();
            if life.view_observer.as_ref().is_some_and(|current| current.as_obj().as_raw() == observer.as_obj().as_raw()) {
                life.view_observer = None;
            }
        }
        failures.finish()
    }
    pub(crate) fn appearance_layout(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        let (width, height) = self.view_size(env)?;
        self.layout(env, width, height)
    }
    fn view_size(&self, env: &mut JNIEnv<'_>) -> Result<(i32, i32)> {
        let view = self.view.as_obj();
        Ok((env.call_method(view, "getWidth", "()I", &[])?.i()?,
            env.call_method(view, "getHeight", "()I", &[])?.i()?))
    }
    fn configure_touch(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        let context = env.call_method(self.view.as_obj(), "getContext", "()Landroid/content/Context;", &[])?.l()?;
        let config = env.call_static_method("android/view/ViewConfiguration", "get",
            "(Landroid/content/Context;)Landroid/view/ViewConfiguration;", &[(&context).into()])?.l()?;
        let slop = env.call_method(config, "getScaledTouchSlop", "()I", &[])?.i()? as f32 / self.density;
        self.input(env, Input::TouchSlop(slop))?;
        Ok(())
    }
    fn sync_theme(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        let theme = self.ui.lock().unwrap_or_else(|error| error.into_inner()).theme();
        let dark = {
            let life = self.life();
            let dark = appearance::is_dark(theme, life.system_dark);
            if life.closing || life.applied_dark == Some(dark) { return Ok(()); }
            dark
        };
        let platform = Platform::get()?;
        appearance::apply_theme(env, &platform, self.activity.as_obj(), dark)?;
        self.life().applied_dark = Some(dark);
        Ok(())
    }
    pub(crate) fn refresh_appearance(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        if self.life().closing { return Ok(()); }
        let platform = Platform::get()?;
        let appearance = appearance::read(env, &platform, self.activity.as_obj())?;
        self.life().system_dark = appearance.system_dark;
        let now = Platform::uptime(env)?;
        let mut failures = Failures::default();
        let retiring_text = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?.text_retirement_due(now);
        if retiring_text { failures.run(env, "flush editor before appearance retirement", |env| crate::input::flush(self, env)); }
        if self.life().closing { return failures.finish(); }
        let result = self.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?
            .input(Input::Appearance(appearance), now);
        failures.run(env, "deliver appearance", |env| self.deliver_inner(env, result, true, false));
        failures.finish()
    }
}

/// Activity lifecycle alone is not proof of ordinary foreground visibility, and
/// retiring one Activity must not revoke another Activity's boot exclusion.
fn publish_boot_host(env: &mut JNIEnv<'_>) -> Result<()> {
    let focused = all().iter().any(|window| {
        let life = window.life();
        !life.closing && life.host == Some((true, true))
    });
    let visible = (|| -> Result<bool> {
        if !focused { return Ok(false); }
        let platform = Platform::get()?;
        let power = platform.service(env, "power")?;
        if !env.call_method(power, "isInteractive", "()Z", &[])?.z()? { return Ok(false); }
        let keyguard = platform.service(env, "keyguard")?;
        Ok(!env.call_method(keyguard, "isKeyguardLocked", "()Z", &[])?.z()?)
    })();
    crate::boot::main_visible(visible.as_ref().map_or(focused, |visible| *visible));
    visible.map(|_| ())
}

pub(crate) fn refresh_view_host(env: &mut JNIEnv<'_>, view: &JObject<'_>) -> Result<()> {
    refresh_view_host_with_focus(env, view, true)
}

pub(crate) fn refresh_view_host_with_focus(env: &mut JNIEnv<'_>, view: &JObject<'_>, allow_focus: bool) -> Result<()> {
    if let Some(window) = from_view(env, view)? { window.refresh_host(env, allow_focus)?; }
    Ok(())
}

pub(crate) fn refresh_view_visibility(env: &mut JNIEnv<'_>, view: &JObject<'_>, visible: bool) -> Result<()> {
    if let Some(window) = from_view(env, view)? {
        if visible { window.refresh_host(env, true)?; }
        else { window.set_host(env, false, false)?; }
    }
    Ok(())
}

pub(crate) fn refresh_viewport(env: &mut JNIEnv<'_>, view: &JObject<'_>) -> Result<()> {
    if let Some(window) = from_view(env, view)? { window.appearance_layout(env)?; }
    Ok(())
}

pub fn publish(token: i64, update: Update) -> Result<()> {
    let platform = Platform::get()?;
    platform.with_env(|env| {
        dispatch::post(&platform, env, 0, move |env| { if let Some(window) = get(token) { window.update(env, update)?; } Ok(()) })?;
        Ok(())
    })
}
pub fn broadcast(update: Update) -> Result<()> {
    let mut first = None;
    for window in all() {
        if let Err(error) = publish(window.token, update.clone()) { first.get_or_insert(error); }
    }
    first.map_or(Ok(()), Err)
}

fn retain(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<GlobalRef> {
    let reference = env.new_global_ref(object)?;
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if reference.as_obj().is_null() { return Err(Error::Unavailable("cannot retain window owner".into())); }
    Ok(reference)
}

fn retire(env: &mut JNIEnv<'_>, window: &Window, failures: &mut Failures) {
    if window.life().closing { return; }
    failures.run(env, "flush editor before retirement", |env| crate::input::flush(window, env));
    let (job, available, application_attach_attempted) = {
        let mut life = window.life();
        if life.closing { return; }
        life.closing = true;
        let available = std::mem::take(&mut life.available);
        (life.wake.take(), available, life.application_attach_attempted)
    };
    // Only the live Activity can grant configuration-replacement continuity.
    // Publish the exact retiring owner before scene effects or async Detach.
    let mut configuration_change = false;
    failures.run(env, "sample configuration retirement", |env| {
        configuration_change = env.call_method(window.activity.as_obj(), "isChangingConfigurations", "()Z", &[])?.z()?;
        Ok(())
    });
    failures.run(env, "retire Library host", |_| crate::library::host_retiring(window.token, configuration_change));
    if let Some((_, job)) = job { dispatch::cancel(job); }
    failures.run(env, "retire viewport observers", |env| window.unobserve_viewport(env));
    failures.run(env, "retire Capture binding", |env| crate::capture_binding::set_enabled(env, window.token, false));
    failures.run(env, "retire audition host", |_| crate::playback::host(window.token, false));
    crate::activity_intent::detach(window.token);
    failures.run(env, "retire Back", |env| back::retire(env, window));
    window.appearance.clear();
    if available {
        failures.run(env, "retire accessibility host", |env| crate::accessibility::host_changed(env, window, false));
    }
    // Terminal scene actions still need the application owner, but Java callbacks
    // and posted window work can no longer re-enter it through this View.
    let mut now = 0;
    failures.run(env, "sample retirement time", |env| { now = Platform::uptime(env)?; Ok(()) });
    let result = window.ui.lock().unwrap_or_else(|error| error.into_inner()).input(Input::Detach, now);
    if application_attach_attempted {
        failures.run(env, "retire window scene", |env| window.deliver_inner(env, result, false, false));
    }
    windows().lock().unwrap_or_else(|error| error.into_inner()).values.remove(&window.token);
    crate::input::detach(window.token);
    crate::accessibility::detach(window.token);
    crate::permissions::destroyed(window.token);
    if application_attach_attempted {
        failures.run(env, "detach application window", |_| crate::application::detach_window(window.token));
    }
    failures.run(env, "retire boot host", publish_boot_host);
}

fn create(env: &mut JNIEnv<'_>, activity: &JObject<'_>, state: &JObject<'_>) -> Result<()> {
    let mut platform = None;
    let mut failures = Failures::default();
    let committed_theme = crate::application::committed_theme();
    failures.run(env, "prepare window", |env| {
        let owner = Platform::initialize(env, activity)?;
        appearance::prepare_grain(owner.clone());
        appearance::configure_orientation(env, activity)?;
        let system_dark = appearance::read(env, &owner, activity)?.system_dark;
        appearance::bind_platform_theme(env, &owner, activity, appearance::is_dark(committed_theme, system_dark))?;
        platform = Some(owner);
        Ok(())
    });
    failures.run(env, "super onCreate", |env| unsafe {
        bridge::super_void(env, activity, "android/app/Activity", "onCreate", "(Landroid/os/Bundle;)V", &[jvalue { l: state.as_raw() }])
    });
    failures.finish()?;
    let platform = platform.ok_or_else(|| Error::Unavailable("window platform unavailable".into()))?;
    appearance::configure_window(env, activity, platform.sdk)?;
    let resources = env.call_method(activity, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
    let metrics = env.call_method(&resources, "getDisplayMetrics", "()Landroid/util/DisplayMetrics;", &[])?.l()?;
    let density = env.get_field(&metrics, "density", "F")?.f()?;
    let scaled_density = env.get_field(&metrics, "scaledDensity", "F")?.f()?;
    if !density.is_finite() || density <= 0. || !scaled_density.is_finite() || scaled_density <= 0. {
        return Err(Error::Invalid("invalid window density".into()));
    }
    let class = platform.class(env, "app.smallthingz.reverb.NativeView")?;
    let view = env.new_object(class, "(Landroid/content/Context;)V", &[activity.into()])?;
    env.call_method(&view, "setFocusable", "(Z)V", &[true.into()])?;
    env.call_method(&view, "setFocusableInTouchMode", "(Z)V", &[true.into()])?;
    env.call_method(&view, "setImportantForAccessibility", "(I)V", &[1.into()])?;
    if platform.sdk >= 29 { env.call_method(&view, "setForceDarkAllowed", "(Z)V", &[false.into()])?; }
    let mut snapshot = crate::saved_state::restore(env, state)?;
    snapshot.committed_theme = committed_theme;
    let activity = retain(env, activity)?;
    let view_ref = retain(env, &view)?;
    let token = {
        let mut owner = windows().lock().unwrap_or_else(|e| e.into_inner());
        let token = owner.next.checked_add(1).ok_or_else(|| Error::Unavailable("window tokens exhausted".into()))?;
        owner.next = token;
        token
    };
    env.set_field(&view, "token", "J", token.into())?;
    let window = Arc::new(Window { token, activity, view: view_ref,
        ui: Mutex::new(AppUi::new(snapshot)), density, scaled_density,
        appearance: appearance::WindowInsetsState::default(), back: back::Back::default(),
        blob_resources: Arc::new(Default::default()),
        life: Mutex::new(Life::default()) });
    windows().lock().unwrap_or_else(|e| e.into_inner()).values.insert(token, window.clone());
    let mut failures = Failures::default();
    failures.run(env, "install window", |env| {
        crate::permissions::restore(token, env, state)?;
        let intent = env.call_method(window.activity.as_obj(), "getIntent", "()Landroid/content/Intent;", &[])?.l()?;
        crate::activity_intent::restore(env, token, state, &intent)?;
        appearance::install_insets_animation(env, &platform, &view, token)?;
        window.refresh_appearance(env)?;
        env.call_method(window.activity.as_obj(), "setContentView", "(Landroid/view/View;)V", &[(&view).into()])?;
        window.life().application_attach_attempted = true;
        crate::application::attach_window(token)?;
        window.life().ready = true;
        window.configure_touch(env)?;
        window.refresh_host(env, true)?;
        window.appearance_layout(env)?;
        Ok(())
    });
    if failures.0.is_some() { retire(env, &window, &mut failures); }
    failures.finish()
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onCreate(mut env: JNIEnv<'_>, activity: JObject<'_>, state: JObject<'_>) {
    crate::entry(&mut env, "create window", |env| create(env, &activity, &state));
}

macro_rules! lifecycle {
    ($name:ident, $method:literal, $entering:expr) => {
        #[no_mangle]
        pub extern "system" fn $name(mut env: JNIEnv<'_>, activity: JObject<'_>) {
            crate::entry(&mut env, $method, |env| {
                let call_super = |env: &mut JNIEnv<'_>| unsafe {
                    bridge::super_void(env, &activity, "android/app/Activity", $method, "()V", &[])
                };
                if $entering { call_super(env)?; }
                let mut failures = Failures::default();
                failures.run(env, "update lifecycle owner", |env| {
                    if let Some(window) = for_activity(env, &activity)? {
                        activity_phase(env, &window, $method)?;
                    }
                    Ok(())
                });
                if !$entering { failures.run(env, "super lifecycle", call_super); }
                failures.finish()
            });
        }
    };
}
fn activity_phase(env: &mut JNIEnv<'_>, window: &Window, method: &str) -> Result<()> {
    {
        let mut life = window.life();
        match method {
            "onStart" => life.started = true,
            "onResume" => life.resumed = true,
            "onPause" => life.resumed = false,
            "onStop" => { life.resumed = false; life.started = false; }
            _ => unreachable!("unknown window lifecycle"),
        }
    }
    let mut failures = Failures::default();
    match method {
        "onResume" => {
            if let Ok(platform) = Platform::get() { appearance::prepare_grain(platform); }
            failures.run(env, "refresh display night", appearance::resample_display_night);
            failures.run(env, "refresh resumed appearance", |env| window.refresh_appearance(env));
            failures.run(env, "resume permission owner", |_| crate::permissions::resumed(window.token));
        }
        "onPause" | "onStop" => crate::permissions::paused(window.token),
        _ => {}
    }
    failures.run(env, "refresh lifecycle host", |env| window.refresh_host(env, true));
    failures.run(env, "refresh lifecycle Capture binding", |env| window.sync_capture_binding(env));
    if method == "onResume" {
        failures.run(env, "resume saved-recording route", |env| crate::activity_intent::resumed(env, window.token));
    } else {
        failures.run(env, "refresh saved-recording lifecycle", |env| crate::activity_intent::host_changed(env, window.token));
    }
    failures.finish()
}
lifecycle!(Java_app_smallthingz_reverb_MainActivity_onStart, "onStart", true);
lifecycle!(Java_app_smallthingz_reverb_MainActivity_onResume, "onResume", true);
lifecycle!(Java_app_smallthingz_reverb_MainActivity_onPause, "onPause", false);
lifecycle!(Java_app_smallthingz_reverb_MainActivity_onStop, "onStop", false);

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onWindowFocusChanged(mut env: JNIEnv<'_>, activity: JObject<'_>, focused: jboolean) {
    crate::entry(&mut env, "window focus", |env| {
        let mut failures = Failures::default();
        failures.run(env, "super window focus", |env| unsafe {
            bridge::super_void(env, &activity, "android/app/Activity", "onWindowFocusChanged", "(Z)V", &[jvalue { z: focused }])
        });
        failures.run(env, "refresh Activity focus", |env| {
            if let Some(window) = for_activity(env, &activity)? { window.refresh_host(env, focused != 0)?; }
            Ok(())
        });
        failures.finish()
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onNewIntent(mut env: JNIEnv<'_>, activity: JObject<'_>, intent: JObject<'_>) {
    crate::entry(&mut env, "new window intent", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onNewIntent", "(Landroid/content/Intent;)V", &[jvalue { l: intent.as_raw() }])?; }
        env.call_method(&activity, "setIntent", "(Landroid/content/Intent;)V", &[(&intent).into()])?;
        if let Some(window) = for_activity(env, &activity)? { crate::activity_intent::accept_new(env, window.token, &intent)?; }
        Ok(())
    });
}

fn find_activity(env: &mut JNIEnv<'_>, activity: &JObject<'_>, failures: &mut Failures) -> Option<Arc<Window>> {
    let mut owner = None;
    failures.run(env, "find Activity owner", |env| { owner = for_activity(env, activity)?; Ok(()) });
    owner
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onSaveInstanceState(mut env: JNIEnv<'_>, activity: JObject<'_>, state: JObject<'_>) {
    crate::entry(&mut env, "save window", |env| {
        let mut failures = Failures::default();
        if let Some(window) = find_activity(env, &activity, &mut failures) {
            failures.run(env, "flush editor before save", |env| crate::input::flush(&window, env));
            let snapshot = window.ui.lock().unwrap_or_else(|e| e.into_inner()).snapshot();
            failures.run(env, "save scene", |env| crate::saved_state::store(env, &state, &snapshot));
            failures.run(env, "save permission owner", |env| crate::permissions::save(window.token, env, &state));
            failures.run(env, "save playback route", |env| crate::activity_intent::save(env, window.token, &state));
        }
        failures.run(env, "super onSaveInstanceState", |env| unsafe {
            bridge::super_void(env, &activity, "android/app/Activity", "onSaveInstanceState", "(Landroid/os/Bundle;)V", &[jvalue { l: state.as_raw() }])
        });
        failures.finish()
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onDestroy(mut env: JNIEnv<'_>, activity: JObject<'_>) {
    crate::entry(&mut env, "destroy window", |env| {
        let mut failures = Failures::default();
        if let Some(window) = find_activity(env, &activity, &mut failures) { retire(env, &window, &mut failures); }
        failures.run(env, "super onDestroy", |env| unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onDestroy", "()V", &[]) });
        failures.finish()
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onBackPressed(mut env: JNIEnv<'_>, activity: JObject<'_>) {
    crate::entry(&mut env, "back", |env| {
        if let Some(window) = for_activity(env, &activity)? {
            if back::legacy_press(env, &window)? { return Ok(()); }
        }
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onBackPressed", "()V", &[])?; }
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onDraw(mut env: JNIEnv<'_>, view: JObject<'_>, canvas: JObject<'_>) {
    crate::entry(&mut env, "draw", |env| {
        let Some(window) = from_view(env, &view)? else { return Ok(()); };
        let platform = Platform::get()?;
        let now = Platform::uptime(env)?;
        let mut failures = Failures::default();
        failures.run(env, "advance frame", |env| window.frame_for_draw(env, now));
        if window.life().closing { return failures.finish(); }
        let mut painted = false;
        failures.run(env, "paint window scene", |env| {
            let context = env.call_method(&view, "getContext", "()Landroid/content/Context;", &[])?.l()?;
            let target = env.new_local_ref(&canvas)?;
            bridge::normalize_pending(env, Ok(()))?;
            if target.is_null() { return Err(Error::Unavailable("cannot retain render canvas".into())); }
            let mut painter = AndroidCanvas::new_with_context(env, target, &platform, &context, window.density, window.scaled_density)?;
            painter.set_blob_resources(window.blob_resources.clone());
            window.ui.lock().unwrap_or_else(|e| e.into_inner()).render(&mut painter, now);
            painter.finish()?;
            painted = true;
            Ok(())
        });
        if painted {
            // Acknowledge this scene before later JNI can arm a newer epoch.
            failures.run(env, "notify Library of drawn frame", |_| crate::library::frame_drawn(window.token));
            let (width, height) = window.life().size;
            failures.run(env, "paint status protection", |env| appearance::paint_status_bar(env, &canvas, &window.appearance, width, height));
            failures.run(env, "publish accessibility scene", |env| crate::accessibility::scene_changed(env, &window));
            failures.run(env, "notify Capture of first frame", |env| crate::capture_binding::first_frame(env, window.token));
        }
        failures.finish()
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onSizeChanged(mut env: JNIEnv<'_>, view: JObject<'_>, w: jint, h: jint, oldw: jint, oldh: jint) {
    crate::entry(&mut env, "view size", |env| {
        let mut failures = Failures::default();
        failures.run(env, "super view size", |env| unsafe {
            bridge::super_void(env, &view, "android/view/View", "onSizeChanged", "(IIII)V", &[jvalue{i:w},jvalue{i:h},jvalue{i:oldw},jvalue{i:oldh}])
        });
        failures.run(env, "layout window", |env| {
            if let Some(window) = from_view(env, &view)? { window.layout(env, w, h)?; }
            Ok(())
        });
        failures.finish()
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onAttachedToWindow(mut env: JNIEnv<'_>, view: JObject<'_>) {
    crate::entry(&mut env, "attach window view", |env| {
        let mut failures = Failures::default();
        failures.run(env, "super attach view", |env| unsafe { bridge::super_void(env, &view, "android/view/View", "onAttachedToWindow", "()V", &[]) });
        let mut window = None;
        failures.run(env, "find attached window", |env| { window = from_view(env, &view)?; Ok(()) });
        if let Some(window) = window {
            window.life().attached = true;
            failures.run(env, "observe attached viewport", |env| window.observe_viewport(env));
            failures.run(env, "install attached insets callback", |env| {
                let platform = Platform::get()?;
                appearance::install_insets_animation(env, &platform, &view, window.token)
            });
            failures.run(env, "request window insets", |env| {
                env.call_method(&view, "requestApplyInsets", "()V", &[])?;
                Ok(())
            });
            failures.run(env, "refresh attached host", |env| window.refresh_host(env, true));
        }
        failures.finish()
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onDetachedFromWindow(mut env: JNIEnv<'_>, view: JObject<'_>) {
    crate::entry(&mut env, "detach window view", |env| {
        let mut failures = Failures::default();
        let mut window = None;
        failures.run(env, "find detached window", |env| { window = from_view(env, &view)?; Ok(()) });
        if let Some(window) = window {
            window.life().attached = false;
            failures.run(env, "unobserve detached viewport", |env| window.unobserve_viewport(env));
            window.appearance.clear();
            failures.run(env, "withdraw detached host", |env| window.set_host(env, false, false));
            crate::input::detach(window.token);
        }
        failures.run(env, "super detach view", |env| unsafe { bridge::super_void(env, &view, "android/view/View", "onDetachedFromWindow", "()V", &[]) });
        failures.finish()
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onWindowVisibilityChanged(mut env: JNIEnv<'_>, view: JObject<'_>, visibility: jint) {
    crate::entry(&mut env, "view visibility", |env| {
        let mut failures = Failures::default();
        failures.run(env, "super view visibility", |env| unsafe {
            bridge::super_void(env, &view, "android/view/View", "onWindowVisibilityChanged", "(I)V", &[jvalue { i: visibility }])
        });
        failures.run(env, "refresh root visibility", |env| refresh_view_visibility(env, &view, visibility == 0));
        failures.finish()
    });
}

fn cancel_touch(env: &mut JNIEnv<'_>, window: &Window) -> Result<bool> {
    if window.life().touch.take().is_none() { return Ok(false); }
    let mut failures = Failures::default();
    let mut now = 0;
    failures.run(env, "sample pointer cancellation time", |env| { now = Platform::uptime(env)?; Ok(()) });
    let result = window.ui.lock().unwrap_or_else(|e| e.into_inner()).pointer_packet(PointerPacket {
        phase: PointerPhase::Cancel, changed: -1, contacts: &[], history: &[],
        event_time: now, buttons: 0, cancelled_up: false,
    }, now);
    failures.run(env, "cancel pointer episode", |env| window.deliver_inner(env, result, true, false));
    failures.report(env);
    Ok(true)
}

fn touch_packet(env: &mut JNIEnv<'_>, window: &Window, event: &JObject<'_>, action: i32) -> Result<bool> {
    // Cancel is stream-global: some devices give it a meaningless pointer index or ID.
    if action == 3 { return cancel_touch(env, window); }
    let phase = match action {
        0 | 5 => PointerPhase::Down,
        1 | 6 => PointerPhase::Up,
        2 => PointerPhase::Move,
        _ => return Ok(false),
    };
    if action == 0 { cancel_touch(env, window)?; }
    let stream = TouchStream {
        down_time: env.call_method(event, "getDownTime", "()J", &[])?.j()?,
        device: env.call_method(event, "getDeviceId", "()I", &[])?.i()?,
        source: env.call_method(event, "getSource", "()I", &[])?.i()?,
    };
    {
        let life = window.life();
        if life.host != Some((true, true)) || (action != 0 && life.touch != Some(stream)) { return Ok(false); }
    }
    let when = env.call_method(event, "getEventTime", "()J", &[])?.j()?.max(0) as u64;
    let index = env.call_method(event, "getActionIndex", "()I", &[])?.i()?;
    let count = env.call_method(event, "getPointerCount", "()I", &[])?.i()?;
    if count <= 0 || index < 0 || index >= count { return cancel_touch(env, window); }
    let buttons = env.call_method(event, "getButtonState", "()I", &[])?.i()? as u32;
    let mouse_source = [0x2002, 0x0010_0008].iter().any(|mask| stream.source & *mask == *mask);
    let read_point = |x: f32, y: f32| Point::new(x / window.density, y / window.density);
    let mut contacts = Vec::with_capacity(count as usize);
    for i in 0..count {
        let id = env.call_method(event, "getPointerId", "(I)I", &[i.into()])?.i()?;
        let tool = match env.call_method(event, "getToolType", "(I)I", &[i.into()])?.i()? {
            1 if mouse_source => PointerTool::Mouse,
            1 => PointerTool::Touch,
            2 | 4 => PointerTool::Stylus,
            3 => PointerTool::Mouse,
            _ => PointerTool::Unknown,
        };
        let x = env.call_method(event, "getX", "(I)F", &[i.into()])?.f()?;
        let y = env.call_method(event, "getY", "(I)F", &[i.into()])?.f()?;
        if !x.is_finite() || !y.is_finite() { return cancel_touch(env, window); }
        contacts.push(PointerContact { id, point: read_point(x, y), pressed: action != 1 && !(action == 6 && i == index), tool });
    }
    if action == 0 && (mouse_source || contacts.iter().any(|contact| contact.tool == PointerTool::Mouse)) {
        if mouse_source && buttons == 0 { return Ok(false); }
        if Platform::get()?.sdk >= 34 {
            let classification = env.call_method(event, "getClassification", "()I", &[])?.i()?;
            let class = "android/view/MotionEvent";
            let swipe = env.get_static_field(class, "CLASSIFICATION_TWO_FINGER_SWIPE", "I")?.i()?;
            let pinch = env.get_static_field(class, "CLASSIFICATION_PINCH", "I")?.i()?;
            if classification == swipe || classification == pinch { return Ok(false); }
        }
    }
    let cancelled_up = phase == PointerPhase::Up && env.call_method(event, "getFlags", "()I", &[])?.i()? & 0x20 != 0;
    let mut times = Vec::new();
    let mut past = Vec::new();
    let history_size = if action == 2 { env.call_method(event, "getHistorySize", "()I", &[])?.i()? } else { 0 };
    for history in 0..history_size {
        let time = env.call_method(event, "getHistoricalEventTime", "(I)J", &[history.into()])?.j()?;
        for (index, contact) in contacts.iter().enumerate() {
            let args = [(index as i32).into(), history.into()];
            let x = env.call_method(event, "getHistoricalX", "(II)F", &args)?.f()?;
            let y = env.call_method(event, "getHistoricalY", "(II)F", &args)?.f()?;
            past.push(PointerContact { point: read_point(x, y), ..*contact });
        }
        // Drop malformed coordinates as one sample, without mixing contact membership/times.
        let start = past.len() - contacts.len();
        if past[start..].iter().any(|c| !c.point.x.is_finite() || !c.point.y.is_finite()) { past.truncate(start); }
        else { times.push(time.max(0) as u64); }
    }
    let history = past.chunks_exact(contacts.len()).zip(times)
        .map(|(contacts, event_time)| PointerSample { event_time, contacts }).collect::<Vec<_>>();
    let packet = PointerPacket {
        phase, changed: contacts[index as usize].id, contacts: &contacts, history: &history,
        event_time: when, buttons, cancelled_up,
    };
    let mut failures = Failures::default();
    let now = Platform::uptime(env)?;
    let retiring_text = {
        let ui = window.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?;
        ui.text_pointer_retirement_due(&packet) || ui.text_retirement_due(now)
    };
    if matches!(phase, PointerPhase::Down | PointerPhase::Up) || retiring_text {
        failures.run(env, "flush editor before pointer", |env| crate::input::flush(window, env));
    }
    let still_current = {
        let life = window.life();
        !life.closing && life.host == Some((true, true)) && (action == 0 || life.touch == Some(stream))
    };
    if !still_current {
        failures.report(env);
        return Ok(action != 0);
    }
    let result = {
        let mut ui = window.ui.lock().map_err(|_| Error::Unavailable("window state poisoned".into()))?;
        // The View continues to consume its accepted stream after a recognizer
        // retires, but a secondary DOWN cannot create a new recognizer in it.
        if action != 0 && !ui.pointer_active() {
            drop(ui);
            if action == 1 { window.life().touch = None; }
            failures.report(env);
            return Ok(true);
        }
        ui.pointer_packet(packet, now)
    };
    let consumed = action != 0 || result.consumed;
    if action == 0 && result.consumed { window.life().touch = Some(stream); }
    if action == 1 { window.life().touch = None; }
    failures.run(env, "deliver pointer packet", |env| window.deliver_inner(env, result, true, false));
    failures.report(env);
    Ok(consumed)
}

pub fn motion(env: &mut JNIEnv<'_>, view: &JObject<'_>, event: &JObject<'_>) -> Result<bool> {
    let Some(window) = from_view(env, view)? else { return Ok(false); };
    let mut handled = false;
    let mut failures = Failures::default();
    failures.run(env, "read motion packet", |env| {
        let action = env.call_method(event, "getActionMasked", "()I", &[])?.i()?;
        handled = touch_packet(env, &window, event, action)?;
        Ok(())
    });
    if failures.0.is_some() {
        failures.run(env, "cancel malformed motion stream", |env| {
            handled |= cancel_touch(env, &window)?;
            Ok(())
        });
    }
    failures.report(env);
    Ok(handled)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onTouchEvent(mut env: JNIEnv<'_>, view: JObject<'_>, event: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "pointer", |env| motion(env,&view,&event)).unwrap_or(false).into()
}
pub fn key(value: jint) -> Option<Key> { Some(match value { 4=>Key::Back,111=>Key::Escape,23|66|160=>Key::Enter,62=>Key::Space,61=>Key::Tab,
    21=>Key::Left,22=>Key::Right,19=>Key::Up,20=>Key::Down,92=>Key::PageUp,93=>Key::PageDown,122=>Key::Home,123=>Key::End,_=>return None }) }
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onKeyDown(mut env: JNIEnv<'_>, view: JObject<'_>, code: jint, event: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "key down", |env| {
        // Android owns KEYCODE_BACK tracking, cancellation and dispatch to the
        // Activity/OnBackInvoked callback. Never invoke a second Back on key-down.
        if code != 4 {
            if let Some(window) = from_view(env, &view)? {
                if window.accepts_input() && key_down(env, &window, code, &event)? { return Ok(true); }
            }
        }
        super_key(env, &view, "onKeyDown", code, &event)
    }).unwrap_or(false).into()
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeView_onKeyUp(mut env: JNIEnv<'_>, view: JObject<'_>, code: jint, event: JObject<'_>) -> jboolean {
    crate::entry(&mut env, "key up", |env| {
        if code != 4 {
            if let Some(window) = from_view(env, &view)? {
                let stream = key_stream(env, code, &event)?;
                let held = window.life().keys.iter().find(|held| held.raw == stream).copied();
                if let Some(held) = held {
                    if held.scene {
                        if let Some(key) = key(code) {
                            let mut failures = Failures::default();
                            let mut cancelled = true;
                            failures.run(env, "sample activation key release", |env| {
                                cancelled = env.call_method(&event, "isCanceled", "()Z", &[])?.z()?;
                                Ok(())
                            });
                            cancelled |= !window.accepts_input();
                            failures.run(env, "release activation key", |env| window.input_owned(env,
                                Input::KeyEvent { physical: held.token, key, down: false, cancelled, repeat: false }, Some(held), None).map(|_| ()));
                            // If an earlier stage failed, still retire this exact
                            // press, never a reentrant successor with the same key.
                            failures.run(env, "finish activation release", |env| cancel_key(env, &window, held));
                            failures.report(env);
                        }
                    } else { window.forget_key(held); }
                    return Ok(true);
                }
            }
        }
        super_key(env, &view, "onKeyUp", code, &event)
    }).unwrap_or(false).into()
}

fn cancel_key(env: &mut JNIEnv<'_>, window: &Window, held: HeldKey) -> Result<()> {
    if !window.owns_key(held) { return Ok(()); }
    if held.scene {
        if let Some(key) = key(held.raw.code) {
            window.input_owned(env, Input::KeyEvent { physical: held.token, key, down: false, cancelled: true, repeat: false }, Some(held), None)?;
        }
    }
    window.forget_key(held);
    Ok(())
}

fn key_down(env: &mut JNIEnv<'_>, window: &Window, code: i32, event: &JObject<'_>) -> Result<bool> {
    let raw = key_stream(env, code, event)?;
    let repeated = env.call_method(event, "getRepeatCount", "()I", &[])?.i()? > 0;
    let owned = window.life().keys.iter().find(|held| held.raw == raw).copied();
    if !window.accepts_input() { return Ok(owned.is_some()); }
    let activation = matches!(code, 23 | 66 | 160 | 62);
    if repeated {
        if owned.is_some() && code == 111 { return Ok(true); }
        let mut handled = owned.is_some();
        let mut failures = Failures::default();
        failures.run(env, "repeat owned key", |env| {
            if let Some(held) = owned.filter(|held| held.scene) {
                if let Some(key) = key(code) {
                    window.input_owned(env, Input::KeyEvent { physical: held.token, key, down: true, cancelled: false, repeat: true }, Some(held), None)?;
                }
                return Ok(());
            }
            // Editor-held Space keeps repeating; Enter suppression stays in the
            // editor. Neither an ended editor nor an unowned repeat can acquire
            // a new scene press halfway through the physical hold.
            if owned.is_some_and(|held| !window.owns_key(held)) { return Ok(()); }
            let edited = crate::input::hardware(window, env, event)?;
            handled |= edited;
            if activation || edited || !window.accepts_input() { return Ok(()); }
            if let Some(key) = key(code) {
                let shift = env.call_method(event, "isShiftPressed", "()Z", &[])?.z()?;
                handled |= window.input_owned(env, Input::Key { key, shift }, owned, None)?;
            }
            Ok(())
        });
        if failures.0.is_some() {
            if let Some(held) = owned.filter(|held| held.scene) {
                failures.run(env, "cancel failed key repeat", |env| cancel_key(env, window, held));
            }
        }
        failures.report(env);
        return Ok(handled);
    }
    // A duplicate initial event cannot click twice or reclassify an editor hold.
    if owned.is_some() { return Ok(true); }
    let (mut held, stale) = {
        let mut life = window.life();
        if life.closing || life.host != Some((true, true)) { return Ok(false); }
        let token = life.key_sequence.checked_add(1).ok_or_else(|| Error::Unavailable("physical key tokens exhausted".into()))?;
        life.key_sequence = token;
        let stale = life.keys.iter().find(|held| held.raw.code == raw.code && held.raw.device == raw.device).copied();
        (HeldKey { raw, token, scene: false }, stale)
    };
    let mut failures = Failures::default();
    if let Some(stale) = stale { failures.run(env, "cancel replaced physical key", |env| cancel_key(env, window, stale)); }
    let reserved = {
        let mut life = window.life();
        // Cancellation effects may have closed/reopened the host or reserved a
        // newer DOWN. The older callback must never publish over that owner.
        if life.closing || life.host != Some((true, true)) || life.key_sequence != held.token ||
            life.keys.iter().any(|key| key.raw.code == raw.code && key.raw.device == raw.device) {
            false
        } else { life.keys.push(held); true }
    };
    if !reserved { failures.report(env); return Ok(true); }
    let mut handled = false;
    failures.run(env, "admit physical key", |env| {
        if crate::input::hardware(window, env, event)? { handled = true; return Ok(()); }
        if !window.owns_key(held) || !window.accepts_input() { handled = true; return Ok(()); }
        let Some(key) = key(code) else { return Ok(()); };
        if activation {
            let timeout = env.call_static_method("android/view/ViewConfiguration", "getLongPressTimeout", "()I", &[])?.i()?;
            let timeout = u64::try_from(timeout).map_err(|_| Error::Invalid("negative long-press timeout".into()))?;
            {
                let mut life = window.life();
                if life.closing || life.host != Some((true, true)) { handled = true; return Ok(()); }
                let Some(current) = life.keys.iter_mut().find(|key| key.raw == held.raw && key.token == held.token) else {
                    handled = true; return Ok(());
                };
                current.scene = true;
                held.scene = true;
            }
            handled = window.input_owned(env, Input::KeyEvent { physical: held.token, key, down: true, cancelled: false, repeat: false }, Some(held), Some(timeout))?;
        } else {
            let shift = env.call_method(event, "isShiftPressed", "()Z", &[])?.z()?;
            handled = window.input_owned(env, Input::Key { key, shift }, Some(held), None)?;
        }
        Ok(())
    });
    handled |= !window.owns_key(held);
    if !handled || failures.0.is_some() {
        failures.run(env, "cancel rejected physical key", |env| cancel_key(env, window, held));
    }
    failures.report(env);
    Ok(handled)
}

fn key_stream(env: &mut JNIEnv<'_>, code: i32, event: &JObject<'_>) -> Result<KeyStream> {
    Ok(KeyStream { code,
        down_time: env.call_method(event, "getDownTime", "()J", &[])?.j()?,
        device: env.call_method(event, "getDeviceId", "()I", &[])?.i()?,
    })
}

fn super_key(env: &mut JNIEnv<'_>, view: &JObject<'_>, method: &str, code: jint, event: &JObject<'_>) -> Result<bool> {
    let class = env.find_class("android/view/View")?;
    let class = env.auto_local(class);
    let method = env.get_method_id(&*class, method, "(ILandroid/view/KeyEvent;)Z")?;
    let args = [jvalue { i: code }, jvalue { l: event.as_raw() }];
    let raw = env.get_raw();
    let call = unsafe { (**raw).CallNonvirtualBooleanMethodA }
        .ok_or_else(|| Error::Unavailable("JNI nonvirtual key dispatch unavailable".into()))?;
    let consumed = unsafe { call(raw, view.as_raw(), class.as_raw(), method.into_raw(), args.as_ptr()) };
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    Ok(consumed != 0)
}

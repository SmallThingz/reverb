//! Boot reminder and opt-in visible-window resume. The broadcast never starts a microphone
//! foreground service. Only a drawn, resumed, focused, unlocked helper may admit that handoff.
use crate::{appearance, bridge::{self, Error, Result}, dispatch, notifications::{self, Channel},
    permissions, platform::Platform, tiles::Prefs};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jboolean, jvalue}};
use reverb_ui::{Canvas, Rect, Theme};
use std::{sync::{Arc, Mutex, MutexGuard, OnceLock, mpsc, atomic::{AtomicU8, Ordering}}, thread};

const EXTRA: &str = "boot-resume-launch";
const REMINDER: i32 = 45;
const TRYING: i32 = 47;
const FAILED: i32 = 48;
const WINDOW_MS: u64 = 60_000;
const HELPER_MS: u64 = 15_000;
const PENDING_MS: u64 = 2_000;

#[derive(Clone, Copy, Debug)]
pub enum Failure { Timeout, MicrophonePermission, OverlayPermission, Unexpected, AudioInput, NoWritableBuffer }
impl Failure {
    fn key(self) -> &'static str { match self {
        Self::Timeout => "boot_auto_start_timeout", Self::MicrophonePermission => "boot_auto_start_microphone_unavailable",
        Self::OverlayPermission => "boot_auto_start_overlay_unavailable", Self::Unexpected => "boot_auto_start_error",
        Self::AudioInput => "audio_input_init_failed", Self::NoWritableBuffer => "boot_auto_start_no_writable_buffer",
    } }
}
/// Carried unchanged into the counted Service payload. Capture must use capture_revision
/// as a strict expected revision, never enable intent or translate this into Toggle.
#[derive(Clone)]
pub struct Admission {
    pub owner: u64,
    pub capture_revision: u64,
    pub after_nanos: u64,
    pub deadline_elapsed_ms: u64,
    session: u64,
    gate: Arc<AtomicU8>, // pending / accepted / revoked
}
impl Admission {
    /// Pending automatic authority can be revoked by Main takeover, opt-out or departure.
    pub fn current(&self) -> bool {
        if self.gate.load(Ordering::Acquire) == 1 { return true; }
        if self.gate.load(Ordering::Acquire) == 2 { return false; }
        let pending = {
            let s = state();
            !s.main_visible && boot_now().is_some_and(|now| now < self.deadline_elapsed_ms)
                && s.session.as_ref().is_some_and(|session| !session.terminal && session.id == self.session && session.policy == s.policy && session.main == s.main_revision)
                && s.helper.as_ref().is_some_and(|helper| helper.id == self.owner && !helper.closed && helper.resumed && helper.drawn && helper.observed)
        };
        if !pending { return false; }
        // Pending admission is only used by the synchronous main-thread Service handoff.
        // Re-sample actual View/keyguard/grants after Android may have reentered lifecycle.
        let sampled = Platform::get().and_then(|platform| platform.with_env(|env| {
            Ok(visible(env, self.owner)? && permission_failure(&platform, env)?.is_none())
        }));
        match sampled { Ok(value) => value, Err(error) => { report(error); false } }
    }
    /// Called after the non-null foreground handoff receipt, before dispatching its payload.
    /// The Service checks current() before starting and parks any early delivery until here.
    /// Accepted work survives helper disposal; a newer real Stop is fenced by the actor.
    pub fn accept(&self) -> bool {
        if !self.current() { return false; }
        let s = state();
        if s.main_visible || !boot_now().is_some_and(|now| now < self.deadline_elapsed_ms)
            || !s.session.as_ref().is_some_and(|session| !session.terminal && session.id == self.session && session.policy == s.policy && session.main == s.main_revision)
            || !s.helper.as_ref().is_some_and(|helper| helper.id == self.owner && !helper.closed && helper.resumed && helper.drawn && helper.observed) { return false; }
        self.gate.compare_exchange(0, 1, Ordering::AcqRel, Ordering::Acquire).is_ok()
    }
    pub fn accepted(&self) -> bool { self.gate.load(Ordering::Acquire) == 1 }
}
type Start = fn(Admission) -> Result<Option<i64>>;
struct Session {
    id: u64, policy: u64, main: u64, deadline: Option<u64>, delay: u64, timer: Option<i64>,
    timer_revision: u64, waiting_for_window: bool, terminal: bool, accepted_ticket: Option<i64>,
}
struct Launch { id: u64, session: u64, created: u64, deadline: u64, capture_revision: u64, theme: Theme }
struct Helper {
    id: u64, session: u64, object: GlobalRef, root: GlobalRef, draw: Option<GlobalRef>, back: Option<GlobalRef>,
    resumed: bool, drawn: bool, observed: bool, closed: bool, checking: bool,
    deadline: u64, gate: Arc<AtomicU8>, ticket: Option<i64>, timeout: Option<i64>,
}
#[derive(Default)]
struct State {
    prefs: Option<Arc<Prefs>>, start: Option<Start>, boot_pending: bool, boot_seen: bool,
    next: u64, policy: u64, main_revision: u64, main_visible: bool,
    session: Option<Session>, launch: Option<Launch>, helper: Option<Helper>,
    receiver: Option<GlobalRef>, overlay_listener: Option<GlobalRef>,
    discovered: bool, reminder_offered: bool, reminder: bool, automatic: bool,
    dismissed: bool, automatic_dismissed: bool,
}
static STATE: OnceLock<Mutex<State>> = OnceLock::new();
fn state() -> MutexGuard<'static, State> { STATE.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner()) }
fn next(s: &mut State) -> Result<u64> {
    s.next = s.next.checked_add(1).ok_or_else(|| Error::Unavailable("boot owner exhausted".into()))?; Ok(s.next)
}
type Job = Box<dyn FnOnce() -> Result<()> + Send>;
static WORKER: OnceLock<Mutex<Option<mpsc::Sender<Job>>>> = OnceLock::new();
fn enqueue(job: impl FnOnce() -> Result<()> + Send + 'static) -> Result<()> {
    let mut worker = WORKER.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner());
    if worker.is_none() {
        let (send, receive) = mpsc::channel::<Job>();
        thread::Builder::new().name("reverb-boot-notice".into()).spawn(move || {
            while let Ok(job) = receive.recv() {
                match std::panic::catch_unwind(std::panic::AssertUnwindSafe(job)) {
                    Ok(Ok(())) => (), Ok(Err(error)) => report(error),
                    Err(_) => crate::report_unexpected("Boot resume worker panicked"),
                }
            }
        })?;
        *worker = Some(send);
    }
    worker.as_ref().unwrap().send(Box::new(job)).map_err(|_| Error::Unavailable("boot worker unavailable".into()))
}
fn report(error: Error) {
    let message = format!("Recording resume: {error}");
    // Baseline notice/platform permission denials are logged, not app incidents.
    // A secondary cleanup failure or arbitrary Rust primary remains unexpected.
    if matches!(&error, Error::PendingJava { primary, exception }
        if matches!(primary.as_ref(), Error::Java(jni::errors::Error::JavaException))
            && exception.class.as_deref() == Some("java.lang.SecurityException")) {
        if let Ok(platform) = Platform::get() { let _ = platform.with_env(|env| { bridge::log(env, 5, &message); Ok(()) }); }
    } else { crate::report_unexpected(&message); }
}
fn combine(first: Result<()>, second: Result<()>) -> Result<()> {
    match (first, second) {
        (Err(primary), Err(secondary)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}
fn post(delay: u64, job: impl FnOnce(&mut JNIEnv<'_>) -> Result<()> + Send + 'static) -> Result<i64> {
    let platform = Platform::get()?;
    platform.with_env(|env| dispatch::post(&platform, env, delay, job))
}
fn elapsed(env: &mut JNIEnv<'_>) -> Result<u64> {
    Ok(env.call_static_method("android/os/SystemClock", "elapsedRealtime", "()J", &[])?.j()?.max(0) as u64)
}
fn monotonic(env: &mut JNIEnv<'_>) -> Result<u64> {
    Ok(env.call_static_method("java/lang/System", "nanoTime", "()J", &[])?.j()?.max(0) as u64)
}
fn boot_now() -> Option<u64> {
    let mut time = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    if unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut time) } != 0 || time.tv_sec < 0 { return None; }
    Some((time.tv_sec as u64).saturating_mul(1000).saturating_add(time.tv_nsec.max(0) as u64 / 1_000_000))
}
pub fn initialize(prefs: Arc<Prefs>, start: Start) -> Result<()> {
    { let mut s = state(); s.prefs = Some(prefs); s.start = Some(start); }
    enqueue(|| { if let Err(e) = discover() { report(e); } on_boot() })
}
fn current(session: u64) -> bool {
    let s = state();
    !s.dismissed && !s.automatic_dismissed && s.session.as_ref().is_some_and(|owner|
        !owner.terminal && owner.id == session && owner.policy == s.policy && owner.main == s.main_revision && !s.main_visible)
}
fn notice_current(session: u64) -> bool {
    let s = state();
    !s.dismissed && !s.automatic_dismissed && s.session.as_ref().is_some_and(|owner|
        owner.id == session && owner.policy == s.policy && owner.main == s.main_revision && !s.main_visible)
}
pub fn policy_changed(enabled: bool) {
    if enabled { return; }
    { let mut s = state(); s.policy = s.policy.checked_add(1).expect("boot policy exhausted"); }
    cancel_automatic();
}
pub fn main_visible(visible: bool) {
    let took_over = {
        let mut s = state();
        let rising = visible && !s.main_visible;
        if rising { s.main_revision = s.main_revision.checked_add(1).expect("Main visibility exhausted"); }
        s.main_visible = visible; visible && s.session.is_some()
    };
    if took_over { cancel_automatic(); }
}
pub fn dismiss() {
    { state().dismissed = true; }
    cancel_automatic();
    if let Err(e) = enqueue(cancel_notices) { report(e); }
}
pub fn dismiss_automatic_status() {
    { state().automatic_dismissed = true; }
    cancel_automatic();
}
pub fn needs_capture_proof() -> bool { let s = state(); !s.dismissed && (s.reminder || s.automatic) }
fn cancel_automatic() {
    cancel_automatic_owner(None);
}
fn cancel_automatic_owner(expected: Option<u64>) {
    let (session, pending, helper) = {
        let mut s = state();
        // A retry that read disabled intent must not erase the failure which cleared it.
        // Explicit Main/Stop/policy cancellation still revokes the whole automatic offer.
        if expected.is_some_and(|id| !s.session.as_ref().is_some_and(|o| o.id == id && !o.terminal)) { return; }
        let session = s.session.take(); let pending = s.launch.take();
        let helper = s.helper.as_ref().map(|h| { let _ = h.gate.compare_exchange(0,2,Ordering::AcqRel,Ordering::Acquire); h.id });
        (session, pending, helper)
    };
    drop(pending);
    if let Some(timer) = session.and_then(|s| s.timer) { dispatch::cancel(timer); }
    if let Some(helper) = helper { if let Err(e) = post(0, move |env| close_helper(env, helper)) { report(e); } }
    if let Err(e) = enqueue(|| combine(unwatch(), cancel_automatic_notices())) { report(e); }
}
pub fn unlocked_interactive(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<bool> {
    bridge::rust_frame(env, 12, |env| {
        let user = platform.service(env, "user")?;
        let power = platform.service(env, "power")?;
        let keyguard = platform.service(env, "keyguard")?;
        Ok(env.call_method(user, "isUserUnlocked", "()Z", &[])?.z()?
            && env.call_method(power, "isInteractive", "()Z", &[])?.z()?
            && !env.call_method(keyguard, "isKeyguardLocked", "()Z", &[])?.z()?)
    })
}
fn permission_failure(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<Option<Failure>> {
    Ok(if !platform.permission(env, permissions::MICROPHONE)? { Some(Failure::MicrophonePermission) }
        else if !permissions::overlay_available(platform, env)? { Some(Failure::OverlayPermission) } else { None })
}
fn on_boot() -> Result<()> {
    let prefs = {
        let mut s = state();
        if !s.boot_pending || s.boot_seen || s.dismissed { return Ok(()); }
        let Some(prefs) = s.prefs.clone() else { return Ok(()); };
        s.boot_pending = false; s.boot_seen = true; prefs
    };
    if !prefs.capture_intent()?.1.enabled { return cancel_notices(); }
    if let Err(e) = discover().and_then(|_| offer_reminder()) { report(e); }
    if !prefs.configuration()?.auto_start_after_restart { return Ok(()); }
    let id = {
        let mut s = state();
        if s.dismissed || s.automatic_dismissed || s.main_visible || s.session.is_some() { return Ok(()); }
        let id = next(&mut s)?;
        s.session = Some(Session { id, policy: s.policy, main: s.main_revision, deadline: None, delay: 1_000,
            timer: None, timer_revision: 0, waiting_for_window: true, terminal: false, accepted_ticket: None }); id
    };
    if let Err(error) = watch() {
        let cleanup = end_session(id, Some(Failure::Unexpected), false);
        return combine(Err(error), cleanup);
    }
    attempt(id)
}
fn attempt(id: u64) -> Result<()> {
    let result = attempt_inner(id);
    if let Err(error) = result {
        // Unexpected worker failure terminates this attempt, not the process-owned receiver.
        if let Err(cleanup) = end_session(id, Some(Failure::Unexpected), false) { report(cleanup); }
        return Err(error);
    }
    Ok(())
}
fn attempt_inner(id: u64) -> Result<()> {
    if !current(id) { return Ok(()); }
    let (prefs, timer, timer_revision) = {
        let mut s = state();
        let prefs = s.prefs.clone().ok_or_else(|| Error::Unavailable("boot preferences unavailable".into()))?;
        let Some(session) = s.session.as_mut().filter(|o| o.id == id) else { return Ok(()); };
        session.timer_revision = session.timer_revision.checked_add(1).ok_or_else(|| Error::Unavailable("boot timer exhausted".into()))?;
        (prefs, session.timer.take(), session.timer_revision)
    };
    if let Some(timer) = timer { dispatch::cancel(timer); }
    // This worker read is never capture authority after a later Stop or opted-out commit.
    let (capture_revision, intent) = prefs.capture_intent()?;
    let config = prefs.configuration()?;
    if !current(id) { return Ok(()); }
    if !intent.enabled || !config.auto_start_after_restart { cancel_automatic_owner(Some(id)); return Ok(()); }
    let platform = Platform::get()?;
    let (ready, failure, now) = platform.with_env(|env| Ok((unlocked_interactive(&platform, env)?, permission_failure(&platform, env)?, elapsed(env)?)))?;
    if let Some(failure) = failure { return end_session(id, Some(failure), false); }
    let (deadline, first, delay) = {
        let mut s = state();
        let Some(session) = s.session.as_mut().filter(|s| s.id == id && !s.terminal) else { return Ok(()); };
        session.waiting_for_window = !ready;
        let first = session.deadline.is_none();
        let deadline = match session.deadline { Some(value) => value, None if ready => {
            let value = now.saturating_add(WINDOW_MS); session.deadline = Some(value); value
        }, None => return Ok(()) }; // No timeout runs while waiting for first unlock.
        let delay = session.delay.min(deadline.saturating_sub(now));
        if ready { session.delay = (session.delay * 2).min(15_000); }
        (deadline, first, delay)
    };
    if now >= deadline { return end_session(id, Some(Failure::Timeout), false); }
    if !current(id) { return Ok(()); }
    if ready {
        let theme = crate::mapping::ui_theme(config.theme);
        post(0, move |env| launch(env, id, capture_revision, deadline, theme))?;
    }
    // Arm before optional notification work. Notification availability never owns resume.
    let delay = delay.min(deadline.saturating_sub(platform.with_env(elapsed)?));
    let token = post(delay, move |_| enqueue(move || {
        let valid = state().session.as_ref().is_some_and(|s| s.id == id && s.timer_revision == timer_revision && !s.terminal);
        if valid { attempt(id)?; }
        Ok(())
    }))?;
    let retained = {
        let mut s = state();
        if let Some(session) = s.session.as_mut().filter(|s| s.id == id && s.timer_revision == timer_revision && !s.terminal) { session.timer = Some(token); true } else { false }
    };
    if !retained { dispatch::cancel(token); }
    if first { if let Err(e) = automatic_notice(id, None, Some(deadline), false) { report(e); } }
    Ok(())
}
#[derive(Clone, Copy)]
struct Terminal { id: u64, timer: Option<i64>, helper: Option<u64>, failure: Option<Failure>, intent_cleared: bool }
fn reserve_terminal(s: &mut State, id: u64, failure: Option<Failure>, intent_cleared: bool) -> Option<Terminal> {
    if s.dismissed || s.automatic_dismissed || s.main_visible
        || !s.session.as_ref().is_some_and(|o| o.id == id && !o.terminal && o.policy == s.policy && o.main == s.main_revision) { return None; }
    let session = s.session.as_mut().unwrap();
    session.terminal = true;
    let timer = session.timer.take();
    s.launch = None;
    let helper = s.helper.as_ref().filter(|h| h.session == id).map(|h| {
        let _ = h.gate.compare_exchange(0,2,Ordering::AcqRel,Ordering::Acquire); h.id
    });
    Some(Terminal { id, timer, helper, failure, intent_cleared })
}
fn finish_terminal(terminal: Terminal) -> Result<()> {
    let Terminal { id, timer, helper, failure, intent_cleared } = terminal;
    if let Some(timer) = timer { dispatch::cancel(timer); }
    let close = helper.map(|helper| post(0, move |env| close_helper(env, helper))).transpose().map(|_| ());
    let unwatch = unwatch();
    let notice = failure.map(|failure| automatic_notice(id, Some(failure), None, intent_cleared)).unwrap_or_else(cancel_automatic_notices);
    { let mut s = state(); if s.session.as_ref().is_some_and(|s| s.id == id) { s.session = None; } }
    combine(combine(close, unwatch), notice)
}
fn end_session(id: u64, failure: Option<Failure>, intent_cleared: bool) -> Result<()> {
    let terminal = reserve_terminal(&mut state(), id, failure, intent_cleared);
    terminal.map_or(Ok(()), finish_terminal)
}
/// Only a qualified current-input PCM proof, after admission.after_nanos, may call this.
/// The application must recheck service/actor/command/continuity at main delivery as well.
pub fn capture_confirmed_checked(ticket: i64, check: Arc<dyn Fn() -> bool + Send + Sync>) -> Result<()> {
    post(0, move |env| {
        let helper = state().helper.as_ref().filter(|h| h.ticket == Some(ticket) && !h.closed).map(|h| h.id);
        let Some(id) = helper else { return Ok(()); };
        if !visible(env, id)? { return Ok(()); }
        let now = elapsed(env)?;
        let valid = { let s = state(); s.helper.as_ref().is_some_and(|h| h.id == id && h.deadline > now && h.gate.load(Ordering::Acquire) == 1) };
        if !valid { return close_helper(env, id); }
        // Must be the last capture-authority read on this main dispatch, after visibility JNI.
        if !check() { return Ok(()); }
        // A notification/reminder is dismissed by PCM, never logical STATE_LISTENING.
        dismiss();
        close_helper(env, id)
    })?;
    Ok(())
}
pub fn capture_failed(ticket: i64, failure: Failure, intent_cleared: bool) -> Result<()> {
    // Claim terminal before enqueueing: a retry may already be reading the intent this
    // failure cleared. Neither that retry nor a later timer may replace its exact cause.
    queue_terminal(reserve_ticket(ticket, Some(failure), intent_cleared))
}
fn reserve_ticket(ticket: i64, failure: Option<Failure>, intent_cleared: bool) -> Option<Terminal> {
    let mut s = state();
    let id = s.session.as_ref().filter(|s| s.accepted_ticket == Some(ticket)).map(|s| s.id);
    id.and_then(|id| reserve_terminal(&mut s, id, failure, intent_cleared))
}
fn queue_terminal(terminal: Option<Terminal>) -> Result<()> {
    if let Some(terminal) = terminal {
        if let Some(timer) = terminal.timer { dispatch::cancel(timer); }
        if let Err(error) = enqueue(move || finish_terminal(terminal)) {
            // Queue rejection means no cleanup was accepted; do not strand the terminal
            // helper/watch. This fallback performs no preference or filesystem IO.
            return combine(Err(error), finish_terminal(terminal));
        }
    }
    Ok(())
}
/// Exact asynchronous Service promotion rejection. Preserve its typed error until this
/// boundary; setup/IO/secondary failures are never disguised as Android admission denial.
pub fn admission_failed(ticket: i64, error: Error) -> Result<()> {
    // Fence retries before any permission JNI or worker dispatch can observe cleared work.
    let mut terminal = reserve_ticket(ticket, Some(Failure::Unexpected), false);
    if modeled(&error) {
        if let Ok(platform) = Platform::get() {
            let message = format!("Boot foreground admission: {error}");
            let _ = platform.with_env(|env| { bridge::log(env, 5, &message); Ok(()) });
        }
    } else { report(error); }
    if let Some(terminal) = terminal.as_mut() {
        match Platform::get().and_then(|platform| platform.with_env(|env| permission_failure(&platform, env))) {
            Ok(Some(failure)) => terminal.failure = Some(failure),
            Ok(None) => (),
            Err(error) => report(error),
        }
    }
    queue_terminal(terminal)
}
/// A retired exact Service ticket is not an audio error. Retire only its automatic
/// helper/notice owner, with no recorder Stop, capture-intent write or failure notice.
pub fn admission_superseded(ticket: i64) -> Result<()> {
    queue_terminal(reserve_ticket(ticket, None, false))
}
/// Ordinary foreground capture also needs the actor's PCM proof before clearing old notices.
pub fn capture_resumed_checked(check: Arc<dyn Fn() -> bool + Send + Sync>) -> Result<()> {
    post(0, move |_| { if check() { dismiss(); } Ok(()) })?;
    Ok(())
}

/// Service creation/capture admission may retry a previously unavailable notification
/// registry. No platform or preference work runs on that caller's thread.
pub fn discover_existing_notice() -> Result<()> { enqueue(discover) }
fn discover() -> Result<()> {
    // The original notice controller retries one transient registry failure immediately.
    match discover_once() { Ok(()) => Ok(()), Err(_) => discover_once() }
}
fn discover_once() -> Result<()> {
    if state().discovered { return Ok(()); }
    let platform = Platform::get()?;
    let (reminder, automatic) = platform.with_env(|env| {
        let manager = platform.service(env, "notification")?;
        let notices = jni::objects::JObjectArray::from(env.call_method(manager, "getActiveNotifications", "()[Landroid/service/notification/StatusBarNotification;", &[])?.l()?);
        let mut reminder = false; let mut automatic = false;
        for i in 0..env.get_array_length(&notices)? {
            bridge::rust_frame(env, 8, |env| {
                let item = env.get_object_array_element(&notices, i)?;
                let tag = env.call_method(&item, "getTag", "()Ljava/lang/String;", &[])?.l()?;
                if !tag.is_null() { return Ok(()); }
                match env.call_method(item, "getId", "()I", &[])?.i()? {
                    REMINDER => reminder = true, TRYING | FAILED => automatic = true, _ => (),
                }
                Ok(())
            })?;
        }
        Ok((reminder, automatic))
    })?;
    let mut s = state(); s.discovered = true; s.reminder |= reminder; s.reminder_offered |= reminder; s.automatic |= automatic;
    Ok(())
}
fn cancel_ids(ids: &[i32]) -> Result<()> {
    let platform = Platform::get()?;
    let mut failure = None;
    for &id in ids {
        if let Err(error) = platform.with_env(|env| notifications::cancel(&platform, env, id)) {
            if failure.is_none() { failure = Some(error); } else { report(error); }
        }
    }
    failure.map_or(Ok(()), Err)
}
fn cancel_automatic_notices() -> Result<()> {
    let result = cancel_ids(&[TRYING, FAILED]);
    if result.is_ok() { state().automatic = false; }
    result
}
fn cancel_notices() -> Result<()> {
    let result = cancel_ids(&[REMINDER, TRYING, FAILED]);
    if result.is_ok() { let mut s = state(); s.reminder = false; s.automatic = false; }
    result
}
fn offer_reminder() -> Result<()> {
    {
        let s = state();
        if s.dismissed || !s.discovered || s.reminder || s.automatic || s.reminder_offered { return Ok(()); }
    }
    if notice(Channel::Restart, REMINDER, "boot_resume_title", "boot_resume_detail", None)? {
        let mut s = state(); s.reminder = true; s.reminder_offered = true;
    }
    Ok(())
}
fn automatic_notice(id: u64, failure: Option<Failure>, deadline: Option<u64>, intent_cleared: bool) -> Result<()> {
    if !notice_current(id) || (failure.is_none() && !current(id)) { return Ok(()); }
    if intent_cleared {
        // A recorder failure which disabled durable intent retires the ordinary reminder
        // independently of notification discovery/channel availability.
        match cancel_ids(&[REMINDER]) { Ok(()) => state().reminder = false, Err(error) => report(error) }
    }
    discover()?;
    let platform = Platform::get()?;
    let delivered = (|| -> Result<bool> {
        let available = platform.with_env(|env| permissions::notification_availability(&platform, env, Channel::AutoStart))?;
        if available != (true, true) { return Ok(false); }
        cancel_automatic_notices()?;
        cancel_ids(&[REMINDER])?; state().reminder = false;
        if !notice_current(id) || (failure.is_none() && !current(id)) { return Ok(false); }
        // An ambiguous notify owns this exact slot until explicit cancellation succeeds.
        state().automatic = true;
        notice(Channel::AutoStart, if failure.is_some() { FAILED } else { TRYING },
            if failure.is_some() { "boot_auto_start_failed" } else { "boot_auto_start_trying" },
            failure.map_or("boot_auto_start_trying_detail", Failure::key), deadline)
    })();
    if matches!(delivered, Ok(true)) { return Ok(()); }
    // This also retires an older Trying notice when its channel became unavailable.
    // Never fall back to a second channel while an ambiguous automatic slot survives.
    let cancelled = cancel_automatic_notices();
    let fallback = if cancelled.is_ok() && !intent_cleared && notice_current(id) {
        { state().reminder_offered = false; }
        offer_reminder()
    } else { Ok(()) };
    combine(delivered.map(|_| ()), combine(cancelled, fallback))
}
fn notice(channel: Channel, id: i32, title: &str, detail: &str, deadline: Option<u64>) -> Result<bool> {
    let platform = Platform::get()?;
    platform.with_env(|env| {
        notifications::channel(&platform, env, channel, true)?;
        if permissions::notification_availability(&platform, env, channel)? != (true, true) { return Ok(false); }
        let remaining = deadline.map(|end| elapsed(env).map(|now| end.saturating_sub(now))).transpose()?;
        if remaining == Some(0) { return Ok(false); }
        let channel_id = env.new_string(channel.id())?;
        let builder = env.new_object("android/app/Notification$Builder", "(Landroid/content/Context;Ljava/lang/String;)V", &[platform.context.as_obj().into(), (&channel_id).into()])?;
        let title = platform.text(env, title)?;
        let detail = if detail == "audio_input_init_failed" {
            let message = platform.text(env, detail)?;
            let message = env.new_string(message)?;
            let args = env.new_object_array(1, "java/lang/Object", &message)?;
            let resource = platform.resource(env, "string", "boot_auto_start_capture_error")?;
            let formatted = env.call_method(platform.context.as_obj(), "getString", "(I[Ljava/lang/Object;)Ljava/lang/String;", &[resource.into(), (&args).into()])?.l()?;
            bridge::string(env, formatted)?
        } else { platform.text(env, detail)? };
        let title = env.new_string(title)?;
        let detail = env.new_string(detail)?;
        let icon = platform.resource(env, "drawable", "ic_notification_recording")?;
        env.call_method(&builder, "setSmallIcon", "(I)Landroid/app/Notification$Builder;", &[icon.into()])?;
        env.call_method(&builder, "setContentTitle", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&title).into()])?;
        env.call_method(&builder, "setContentText", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&detail).into()])?;
        let style = env.new_object("android/app/Notification$BigTextStyle", "()V", &[])?;
        env.call_method(&style, "bigText", "(Ljava/lang/CharSequence;)Landroid/app/Notification$BigTextStyle;", &[(&detail).into()])?;
        env.call_method(&builder, "setStyle", "(Landroid/app/Notification$Style;)Landroid/app/Notification$Builder;", &[(&style).into()])?;
        let intent = platform.intent(env, "app.smallthingz.reverb.MainActivity", Some("app.smallthingz.reverb.REVIEW_RECORDING_AFTER_BOOT"))?;
        env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[0x24000000.into()])?;
        let pending = env.call_static_method("android/app/PendingIntent", "getActivity", "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",
            &[platform.context.as_obj().into(), 0.into(), (&intent).into(), 0x0c000000.into()])?.l()?;
        env.call_method(&builder, "setContentIntent", "(Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;", &[(&pending).into()])?;
        env.call_method(&builder, "setOnlyAlertOnce", "(Z)Landroid/app/Notification$Builder;", &[true.into()])?;
        env.call_method(&builder, "setOngoing", "(Z)Landroid/app/Notification$Builder;", &[remaining.is_some().into()])?;
        env.call_method(&builder, "setAutoCancel", "(Z)Landroid/app/Notification$Builder;", &[remaining.is_none().into()])?;
        env.call_method(&builder, "setPriority", "(I)Landroid/app/Notification$Builder;", &[(-1).into()])?;
        let category = env.new_string(if remaining.is_some() { "progress" } else { "reminder" })?;
        env.call_method(&builder, "setCategory", "(Ljava/lang/String;)Landroid/app/Notification$Builder;", &[(&category).into()])?;
        if let Some(remaining) = remaining { env.call_method(&builder, "setTimeoutAfter", "(J)Landroid/app/Notification$Builder;", &[(remaining as i64).into()])?; }
        let notice = env.call_method(builder, "build", "()Landroid/app/Notification;", &[])?.l()?;
        let manager = platform.service(env, "notification")?;
        match env.call_method(manager, "notify", "(ILandroid/app/Notification;)V", &[id.into(), (&notice).into()]) {
            Ok(_) => Ok(true), Err(_) if permissions::expected_platform_error(env) => Ok(false), Err(e) => Err(e.into()),
        }
    })
}
fn watch() -> Result<()> {
    if state().receiver.is_some() { return Ok(()); }
    let platform = Platform::get()?;
    platform.with_env(|env| {
        let class = platform.class(env, "app.smallthingz.reverb.NativeBootAvailabilityReceiver")?;
        let receiver = env.new_object(class, "()V", &[])?;
        let retained = bridge::global(env, &receiver)?;
        let filter = env.new_object("android/content/IntentFilter", "()V", &[])?;
        for action in ["android.intent.action.USER_PRESENT", "android.intent.action.USER_UNLOCKED", "android.intent.action.SCREEN_ON", "android.intent.action.SCREEN_OFF"] {
            let action = env.new_string(action)?;
            env.call_method(&filter, "addAction", "(Ljava/lang/String;)V", &[(&action).into()])?;
        }
        if platform.sdk >= 33 {
            env.call_method(platform.context.as_obj(), "registerReceiver", "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;I)Landroid/content/Intent;",
                &[(&receiver).into(), (&filter).into(), 2.into()])?;
        } else {
            env.call_method(platform.context.as_obj(), "registerReceiver", "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;)Landroid/content/Intent;",
                &[(&receiver).into(), (&filter).into()])?;
        }
        state().receiver = Some(retained);
        let watch_overlay = (|| -> Result<()> {
            let class = platform.class(env, "app.smallthingz.reverb.NativeBootOverlayListener")?;
            let listener = env.new_object(class, "()V", &[])?;
            let retained = bridge::global(env, &listener)?;
            let manager = platform.service(env, "appops")?;
            let operation = env.new_string("android:system_alert_window")?;
            let package = env.new_string(&platform.package)?;
            env.call_method(manager, "startWatchingMode", "(Ljava/lang/String;Ljava/lang/String;Landroid/app/AppOpsManager$OnOpChangedListener;)V",
                &[(&operation).into(), (&package).into(), (&listener).into()])?;
            state().overlay_listener = Some(retained);
            Ok(())
        })();
        if let Err(error) = watch_overlay {
            let message = bridge::describe_failure(env, "Watch overlay access", &error);
            crate::report_unexpected(&message); // Protected window broadcasts still recheck the grant.
        }
        Ok(())
    })
}
fn unwatch() -> Result<()> {
    let (receiver, listener) = { let mut s = state(); (s.receiver.take(), s.overlay_listener.take()) };
    let platform = Platform::get()?;
    let mut failure = None;
    if let Some(listener) = listener {
        if let Err(error) = platform.with_env(|env| {
            let manager = platform.service(env, "appops")?;
            env.call_method(manager, "stopWatchingMode", "(Landroid/app/AppOpsManager$OnOpChangedListener;)V", &[listener.as_obj().into()])?; Ok(())
        }) { failure = Some(error); }
    }
    if let Some(receiver) = receiver {
        if let Err(error) = platform.with_env(|env| {
            env.call_method(platform.context.as_obj(), "unregisterReceiver", "(Landroid/content/BroadcastReceiver;)V", &[receiver.as_obj().into()])?; Ok(())
        }) { if failure.is_none() { failure = Some(error); } else { report(error); } }
    }
    failure.map_or(Ok(()), Err)
}
fn availability_changed(screen_off: bool) -> Result<()> {
    let session = state().session.as_ref().map(|s| s.id);
    if let Some(id) = session { enqueue(move || {
        let result = (|| -> Result<()> {
            if !current(id) { return Ok(()); }
            let platform = Platform::get()?;
            let (ready, failure) = platform.with_env(|env| Ok((unlocked_interactive(&platform, env)?, permission_failure(&platform, env)?)))?;
            if let Some(failure) = failure { return end_session(id, Some(failure), false); }
            let retry = {
                let mut s = state();
                let Some(session) = s.session.as_mut().filter(|s| s.id == id && !s.terminal) else { return Ok(()); };
                // Preserve the broadcast edge: SCREEN_OFF and USER_PRESENT may both be
                // processed after unlock, when a level-only read would miss the window.
                let retry = !screen_off && ready && session.waiting_for_window;
                if screen_off || !ready { session.waiting_for_window = true; }
                retry
            };
            if retry { attempt(id)?; }
            Ok(())
        })();
        if result.is_err() {
            // Before the first unlock there is deliberately no retry timer. A failed
            // availability read must settle the session, not leave its watch stranded.
            return combine(result, end_session(id, Some(Failure::Unexpected), false));
        }
        result
    })?; }
    Ok(())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBootAvailabilityReceiver_onReceive(
    mut env: JNIEnv<'_>, _object: JObject<'_>, _context: JObject<'_>, intent: JObject<'_>,
) { crate::entry(&mut env, "boot window availability", |env| {
    if intent.is_null() { return Ok(()); }
    let action = env.call_method(intent, "getAction", "()Ljava/lang/String;", &[])?.l()?;
    if action.is_null() { return Ok(()); }
    match bridge::string(env, action)?.as_str() {
        "android.intent.action.SCREEN_OFF" => availability_changed(true),
        "android.intent.action.USER_PRESENT" | "android.intent.action.USER_UNLOCKED" | "android.intent.action.SCREEN_ON" => availability_changed(false),
        _ => Ok(()),
    }
}); }
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBootOverlayListener_onOpChanged(
    mut env: JNIEnv<'_>, _object: JObject<'_>, _operation: JObject<'_>, _package: JObject<'_>,
) { crate::entry(&mut env, "boot overlay availability", |_| availability_changed(false)); }

struct PendingBoot { platform: Arc<Platform>, pending: GlobalRef }
impl Drop for PendingBoot {
    fn drop(&mut self) {
        if let Err(error) = self.platform.with_env(|env| {
            env.call_method(self.pending.as_obj(), "finish", "()V", &[])?; Ok(())
        }) { report(error); }
    }
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_BootCompletedReceiver_onReceive(
    mut env: JNIEnv<'_>, receiver: JObject<'_>, context: JObject<'_>, intent: JObject<'_>,
) {
    crate::entry(&mut env, "boot completed", |env| {
        if intent.is_null() { return Ok(()); }
        let action = env.call_method(&intent, "getAction", "()Ljava/lang/String;", &[])?.l()?;
        if action.is_null() || bridge::string(env, action)? != "android.intent.action.BOOT_COMPLETED" { return Ok(()); }
        let platform = Platform::initialize(env, &context)?;
        let pending = env.call_method(&receiver, "goAsync", "()Landroid/content/BroadcastReceiver$PendingResult;", &[])?.l()?;
        let retained = match bridge::global(env, &pending) {
            Ok(pending) => pending,
            Err(error) => {
                let message = bridge::describe_failure(env, "Retain boot pending result", &error);
                env.call_method(&pending, "finish", "()V", &[])?;
                return Err(Error::Unavailable(message));
            }
        };
        let finish = PendingBoot { platform, pending: retained };
        state().boot_pending = true;
        // If Application's durable owner isn't ready, initialize() resumes this pending intent.
        // The Android broadcast itself is always finished without waiting for that startup.
        enqueue(move || { let _finish = finish; on_boot() })
    });
}

fn launch(env: &mut JNIEnv<'_>, session: u64, capture_revision: u64, deadline: u64, theme: Theme) -> Result<()> {
    let platform = Platform::get()?;
    let now = elapsed(env)?;
    if now >= deadline || !current(session) || !unlocked_interactive(&platform, env)? || permission_failure(&platform, env)?.is_some() { return Ok(()); }
    let id = {
        let mut s = state();
        if s.launch.is_some() || s.helper.is_some() { return Ok(()); }
        let id = next(&mut s)?;
        s.launch = Some(Launch { id, session, created: now, deadline, capture_revision, theme }); id
    };
    let mut timeout = None;
    let result = (|| -> Result<bool> {
        let intent = platform.intent(env, "app.smallthingz.reverb.BootResumeActivity", None)?;
        let key = env.new_string(EXTRA)?;
        env.call_method(&intent, "putExtra", "(Ljava/lang/String;J)Landroid/content/Intent;", &[(&key).into(), (id as i64).into()])?;
        env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[0x10000000.into()])?;
        // Intent construction may cross the pending window while main cannot deliver its
        // expiry callback. Never grant another full pending interval after that setup.
        let expires = now.saturating_add(PENDING_MS).min(deadline);
        let remaining = expires.saturating_sub(elapsed(env)?);
        if remaining == 0 || !current(session) { return Ok(false); }
        timeout = Some(dispatch::post(&platform, env, remaining, move |_| {
            let mut s = state();
            if s.launch.as_ref().is_some_and(|l| l.id == id) { s.launch = None; }
            Ok(())
        })?);
        match env.call_method(platform.context.as_obj(), "startActivity", "(Landroid/content/Intent;)V", &[(&intent).into()]) {
            Ok(_) => Ok(true), Err(_) if permissions::expected_platform_error(env) => Ok(false), Err(error) => Err(error.into()),
        }
    })();
    let result = bridge::normalize_pending(env, result);
    if !matches!(result, Ok(true)) {
        { let mut s = state(); if s.launch.as_ref().is_some_and(|l| l.id == id) { s.launch = None; } }
        if let Some(timeout) = timeout { dispatch::cancel(timeout); }
    }
    result.map(|_| ())
}
fn helper_for(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<Option<u64>> {
    let candidate = state().helper.as_ref().map(|h| (h.id, h.object.clone()));
    match candidate { Some((id, object)) if env.is_same_object(object.as_obj(), activity)? => Ok(Some(id)), _ => Ok(None) }
}
fn visible(env: &mut JNIEnv<'_>, id: u64) -> Result<bool> {
    let candidate = state().helper.as_ref().filter(|h| h.id == id && !h.closed && h.resumed && h.drawn)
        .map(|h| (h.object.clone(), h.root.clone()));
    let Some((activity, root)) = candidate else { return Ok(false); };
    let platform = Platform::get()?;
    Ok(!env.call_method(activity.as_obj(), "isFinishing", "()Z", &[])?.z()?
        && !env.call_method(activity.as_obj(), "isDestroyed", "()Z", &[])?.z()?
        && env.call_method(root.as_obj(), "isAttachedToWindow", "()Z", &[])?.z()?
        && env.call_method(root.as_obj(), "isShown", "()Z", &[])?.z()?
        && env.call_method(root.as_obj(), "hasWindowFocus", "()Z", &[])?.z()?
        && unlocked_interactive(&platform, env)?)
}
fn maybe_admit(env: &mut JNIEnv<'_>, id: u64) -> Result<()> {
    let now = elapsed(env)?;
    let (session, deadline, occupied) = {
        let s = state();
        let Some(helper) = s.helper.as_ref().filter(|h| h.id == id && !h.closed) else { return Ok(()); };
        (helper.session, helper.deadline, helper.checking || helper.ticket.is_some())
    };
    if now >= deadline || !current(session) { return close_helper(env, id); }
    if occupied || !visible(env, id)? { return Ok(()); }
    let prefs = {
        let mut s = state();
        let Some(helper) = s.helper.as_mut().filter(|h| h.id == id && !h.closed) else { return Ok(()); };
        helper.observed = true; helper.checking = true;
        s.prefs.clone().ok_or_else(|| Error::Unavailable("boot preferences not initialized".into()))?
    };
    let accepted = enqueue(move || {
        let intent = prefs.capture_intent();
        let config = prefs.configuration();
        post(0, move |env| {
            if let Some(helper) = state().helper.as_mut().filter(|h| h.id == id) { helper.checking = false; } else { return Ok(()); }
            let read = intent.and_then(|intent| config.map(|config| (intent, config)));
            let ((revision, intent), config) = match read {
                Ok(value) => value,
                Err(error) => { report(error.into()); return close_helper(env, id); }
            };
            let platform = Platform::get()?;
            if !intent.enabled || !config.auto_start_after_restart || !current(session) || elapsed(env)? >= deadline
                || permission_failure(&platform, env)?.is_some() { return close_helper(env, id); }
            if !visible(env, id)? { return Ok(()); }
            let (gate, start) = {
                let s = state();
                let Some(helper) = s.helper.as_ref().filter(|h| h.id == id && !h.closed && h.ticket.is_none()) else { return Ok(()); };
                (helper.gate.clone(), s.start)
            };
            let admission = Admission { owner: id, session, capture_revision: revision,
                after_nanos: monotonic(env)?, deadline_elapsed_ms: deadline, gate };
            let Some(start) = start else { return close_helper(env, id); };
            // The hook checks current() before start, then accepts only a non-null receipt
            // before releasing its parked payload. Carry this exact expected revision to
            // the actor; a failed/retired handoff must never become an unchecked Reconcile.
            match start(admission) {
                Ok(Some(ticket)) => {
                    let mut s = state();
                    if let Some(helper) = s.helper.as_mut().filter(|h| h.id == id && !h.closed) { helper.ticket = Some(ticket); }
                    if let Some(session) = s.session.as_mut().filter(|s| s.id == session) { session.accepted_ticket = Some(ticket); }
                }
                Ok(None) => close_helper(env, id)?,
                Err(error) => {
                    let expected = modeled(&error);
                    let message = bridge::describe_failure(env, "Admit boot capture", &error);
                    bridge::log(env, 5, &message);
                    if !expected { crate::report_unexpected(&message); }
                    close_helper(env, id)?;
                }
            }
            Ok(())
        })?;
        Ok(())
    });
    if accepted.is_err() {
        if let Some(helper) = state().helper.as_mut().filter(|h| h.id == id) { helper.checking = false; }
    }
    accepted
}
fn modeled(error: &Error) -> bool {
    match error {
        Error::PendingJava { primary, exception } if matches!(primary.as_ref(), Error::Java(jni::errors::Error::JavaException)) =>
            matches!(exception.class.as_deref(), Some("java.lang.SecurityException" | "android.app.ForegroundServiceStartNotAllowedException" |
                "android.app.BackgroundServiceStartNotAllowedException" | "android.content.ActivityNotFoundException")),
        Error::Unavailable(message) => matches!(message.as_str(), "service lifetime handoff rejected" | "Boot runtime start rejected"),
        _ => false,
    }
}
fn add_child(env: &mut JNIEnv<'_>, parent: &JObject<'_>, child: &JObject<'_>, width: i32, height: i32) -> Result<()> {
    let layout = env.new_object("android/widget/LinearLayout$LayoutParams", "(II)V", &[width.into(), height.into()])?;
    env.call_method(parent, "addView", "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V", &[child.into(), (&layout).into()])?; Ok(())
}
fn content<'a>(platform: &Platform, env: &mut JNIEnv<'a>, activity: &JObject<'_>, dark: bool) -> Result<JObject<'a>> {
    use crate::canvas::AndroidCanvas;
    env.with_local_frame_returning_local(96, |env| {
        let appearance = appearance::read(env, platform, activity)?;
        let palette = if dark { appearance.dark } else { appearance.light };
        let resources = env.call_method(activity, "getResources", "()Landroid/content/res/Resources;", &[])?.l()?;
        let metrics = env.call_method(&resources, "getDisplayMetrics", "()Landroid/util/DisplayMetrics;", &[])?.l()?;
        let density = env.get_field(&metrics, "density", "F")?.f()?;
        let scaled = env.get_field(&metrics, "scaledDensity", "F")?.f()?;
        let config = env.call_method(&resources, "getConfiguration", "()Landroid/content/res/Configuration;", &[])?.l()?;
        let font_scale = env.get_field(&config, "fontScale", "F")?.f()?;
        if !density.is_finite() || density <= 0. || !scaled.is_finite() || scaled <= 0.
            || !font_scale.is_finite() || font_scale <= 0. { return Err(Error::Invalid("boot display density unavailable".into())); }
        let padding = (32. * density) as i32;
        let root = env.new_object("android/widget/LinearLayout", "(Landroid/content/Context;)V", &[activity.into()])?;
        env.call_method(&root, "setOrientation", "(I)V", &[1.into()])?;
        env.call_method(&root, "setBackgroundColor", "(I)V", &[(palette.background as i32).into()])?;
        // Match NativeCenteredStatusContent's root-owned bars/cutout padding. The helper
        // does not apply Main's edge-to-edge override, including on target-35 devices.
        let class = platform.class(env, "app.smallthingz.reverb.NativeBootInsetsListener")?;
        let insets = env.new_object(class, "()V", &[])?;
        env.call_method(&root, "setOnApplyWindowInsetsListener", "(Landroid/view/View$OnApplyWindowInsetsListener;)V", &[(&insets).into()])?;
        let window = env.call_method(activity, "getWindow", "()Landroid/view/Window;", &[])?.l()?;
        let background = env.new_object("android/graphics/drawable/ColorDrawable", "(I)V", &[(palette.background as i32).into()])?;
        env.call_method(window, "setBackgroundDrawable", "(Landroid/graphics/drawable/Drawable;)V", &[(&background).into()])?;
        let column = env.new_object("android/widget/LinearLayout", "(Landroid/content/Context;)V", &[activity.into()])?;
        env.call_method(&column, "setOrientation", "(I)V", &[1.into()])?;
        env.call_method(&column, "setGravity", "(I)V", &[17.into()])?;
        env.call_method(&column, "setPadding", "(IIII)V", &[padding.into(), padding.into(), padding.into(), padding.into()])?;
        let mark = env.new_object("android/widget/ImageView", "(Landroid/content/Context;)V", &[activity.into()])?;
        let pixels = (padding * 2).max(1);
        let bitmap_config = env.get_static_field("android/graphics/Bitmap$Config", "ARGB_8888", "Landroid/graphics/Bitmap$Config;")?.l()?;
        let bitmap = env.call_static_method("android/graphics/Bitmap", "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;", &[pixels.into(), pixels.into(), (&bitmap_config).into()])?.l()?;
        let canvas = env.new_object("android/graphics/Canvas", "(Landroid/graphics/Bitmap;)V", &[(&bitmap).into()])?;
        let mut renderer = AndroidCanvas::new_with_context(env, canvas, platform, activity, density, scaled)?;
        renderer.brand_mark(Rect::xywh(0., 0., pixels as f32 / density, pixels as f32 / density), false);
        renderer.finish()?;
        env.call_method(&mark, "setImageBitmap", "(Landroid/graphics/Bitmap;)V", &[(&bitmap).into()])?;
        let app_name = platform.text(env, "app_name")?;
        let app_name = env.new_string(app_name)?;
        env.call_method(&mark, "setContentDescription", "(Ljava/lang/CharSequence;)V", &[(&app_name).into()])?;
        add_child(env, &column, &mark, pixels, pixels)?;
        let text = env.new_object("android/widget/TextView", "(Landroid/content/Context;)V", &[activity.into()])?;
        let detail = platform.text(env, "boot_resume_in_progress")?;
        let detail = env.new_string(detail)?;
        env.call_method(&text, "setText", "(Ljava/lang/CharSequence;)V", &[(&detail).into()])?;
        env.call_method(&text, "setGravity", "(I)V", &[17.into()])?;
        // Share the pinned library font converter rather than Android's version-dependent
        // SP curves. The baseline 20sp/28sp style has no font padding or letter spacing.
        let font_px = crate::canvas::font_sp_to_dp(20., font_scale) * density;
        let line_px = if font_scale > 1.05 { 28. / 20. * font_px }
            else { crate::canvas::font_sp_to_dp(28., font_scale) * density };
        env.call_method(&text, "setTextSize", "(IF)V", &[0.into(), font_px.into()])?;
        env.call_method(&text, "setIncludeFontPadding", "(Z)V", &[false.into()])?;
        let family = env.new_string("sans-serif")?;
        let face = env.call_static_method("android/graphics/Typeface", "create", "(Ljava/lang/String;I)Landroid/graphics/Typeface;", &[(&family).into(), 0.into()])?.l()?;
        let face = if platform.sdk >= 28 {
            env.call_static_method("android/graphics/Typeface", "create", "(Landroid/graphics/Typeface;IZ)Landroid/graphics/Typeface;", &[(&face).into(), 400.into(), false.into()])?.l()?
        } else { face };
        env.call_method(&text, "setTypeface", "(Landroid/graphics/Typeface;)V", &[(&face).into()])?;
        env.call_method(&text, "setLetterSpacing", "(F)V", &[0f32.into()])?;
        let paint = env.call_method(&text, "getPaint", "()Landroid/text/TextPaint;", &[])?.l()?;
        let height = env.call_method(paint, "getFontMetricsInt", "(Landroid/graphics/Paint$FontMetricsInt;)I", &[(&JObject::null()).into()])?.i()?;
        env.call_method(&text, "setLineSpacing", "(FF)V", &[(line_px.ceil() - height as f32).into(), 1f32.into()])?;
        env.call_method(&text, "setTextColor", "(I)V", &[(palette.ink as i32).into()])?;
        env.call_method(&text, "setPadding", "(IIII)V", &[0.into(), (padding / 2).into(), 0.into(), (padding / 2).into()])?;
        env.call_method(&text, "setAccessibilityLiveRegion", "(I)V", &[1.into()])?;
        if platform.sdk >= 28 { env.call_method(&text, "setAccessibilityHeading", "(Z)V", &[true.into()])?; }
        add_child(env, &column, &text, -1, -2)?;
        let progress = env.new_object("android/widget/ProgressBar", "(Landroid/content/Context;)V", &[activity.into()])?;
        let tint = env.call_static_method("android/content/res/ColorStateList", "valueOf", "(I)Landroid/content/res/ColorStateList;", &[(palette.primary as i32).into()])?.l()?;
        env.call_method(&progress, "setIndeterminateTintList", "(Landroid/content/res/ColorStateList;)V", &[(&tint).into()])?;
        add_child(env, &column, &progress, -2, -2)?;
        let scroll = env.new_object("android/widget/ScrollView", "(Landroid/content/Context;)V", &[activity.into()])?;
        env.call_method(&scroll, "setFillViewport", "(Z)V", &[true.into()])?;
        let layout = env.new_object("android/widget/FrameLayout$LayoutParams", "(II)V", &[(-1).into(), (-2).into()])?;
        env.call_method(&scroll, "addView", "(Landroid/view/View;Landroid/view/ViewGroup$LayoutParams;)V", &[(&column).into(), (&layout).into()])?;
        add_child(env, &root, &scroll, -1, -1)?;
        Ok(root)
    })
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBootInsetsListener_onApplyWindowInsets(
    mut env: JNIEnv<'_>, _listener: JObject<'_>, root: JObject<'_>, insets: JObject<'_>,
) -> jni::sys::jobject {
    crate::entry(&mut env, "boot status insets", |env| {
        let platform = Platform::get()?;
        let edges = bridge::rust_frame(env, 12, |env| {
            if platform.sdk >= 30 {
                let bars = env.call_static_method("android/view/WindowInsets$Type", "systemBars", "()I", &[])?.i()?;
                let cutout = env.call_static_method("android/view/WindowInsets$Type", "displayCutout", "()I", &[])?.i()?;
                let value = env.call_method(&insets, "getInsets", "(I)Landroid/graphics/Insets;", &[(bars | cutout).into()])?.l()?;
                Ok([env.get_field(&value, "left", "I")?.i()?, env.get_field(&value, "top", "I")?.i()?,
                    env.get_field(&value, "right", "I")?.i()?, env.get_field(&value, "bottom", "I")?.i()?])
            } else {
                let mut edges = [0; 4];
                for (edge, method) in edges.iter_mut().zip(["getSystemWindowInsetLeft", "getSystemWindowInsetTop", "getSystemWindowInsetRight", "getSystemWindowInsetBottom"]) {
                    *edge = env.call_method(&insets, method, "()I", &[])?.i()?;
                }
                if platform.sdk >= 28 {
                    let cutout = env.call_method(&insets, "getDisplayCutout", "()Landroid/view/DisplayCutout;", &[])?.l()?;
                    if !cutout.is_null() {
                        for (edge, method) in edges.iter_mut().zip(["getSafeInsetLeft", "getSafeInsetTop", "getSafeInsetRight", "getSafeInsetBottom"]) {
                            *edge = (*edge).max(env.call_method(&cutout, method, "()I", &[])?.i()?);
                        }
                    }
                }
                Ok(edges)
            }
        })?;
        env.call_method(root, "setPadding", "(IIII)V", &[edges[0].into(), edges[1].into(), edges[2].into(), edges[3].into()])?;
        Ok(())
    });
    insets.into_raw()
}
fn create_helper(env: &mut JNIEnv<'_>, activity: &JObject<'_>, saved: &JObject<'_>) -> Result<()> {
    let platform = Platform::get()?;
    let intent = env.call_method(activity, "getIntent", "()Landroid/content/Intent;", &[])?.l()?;
    let key = env.new_string(EXTRA)?;
    let id = env.call_method(&intent, "getLongExtra", "(Ljava/lang/String;J)J", &[(&key).into(), 0i64.into()])?.j()? as u64;
    let now = elapsed(env)?;
    let candidate = {
        let s = state();
        s.launch.as_ref().filter(|l| l.id == id && now >= l.created && now - l.created < PENDING_MS && now < l.deadline)
            .map(|l| (l.session, l.created, l.deadline, l.capture_revision, l.theme))
    };
    let theme = candidate.map(|c| c.4).unwrap_or_else(crate::application::committed_theme);
    let dark = appearance::is_dark(theme, appearance::system_dark(env, activity)?);
    appearance::bind_platform_theme(env, &platform, activity, dark)?;
    unsafe { bridge::super_void(env, activity, "android/app/Activity", "onCreate", "(Landroid/os/Bundle;)V", &[jvalue { l: saved.as_raw() }])?; }
    let Some((session, created, overall_deadline, _, _)) = candidate else { return finish_activity(env, activity); };
    if !saved.is_null() || !current(session) || !unlocked_interactive(&platform, env)? { return finish_activity(env, activity); }
    let claimed = {
        let mut s = state();
        // Theme/super and readiness JNI may have blocked main beyond pending expiry.
        // Sample BOOTTIME at the actual claim, with no JNI while the owner lock is held.
        let now = boot_now();
        if s.helper.is_some() || s.main_visible || s.dismissed || s.automatic_dismissed
            || !s.session.as_ref().is_some_and(|o| o.id == session && !o.terminal && o.policy == s.policy && o.main == s.main_revision)
            || !s.launch.as_ref().is_some_and(|l| l.id == id && l.session == session && l.created == created
                && l.deadline == overall_deadline && now.is_some_and(|now| now >= l.created
                    && now - l.created < PENDING_MS && now < l.deadline)) { false }
        else { s.launch = None; true }
    };
    if !claimed { return finish_activity(env, activity); }
    let root = content(&platform, env, activity, dark)?;
    let object = bridge::global(env, activity)?;
    let root_ref = bridge::global(env, &root)?;
    let class = platform.class(env, "app.smallthingz.reverb.NativeBootDrawListener")?;
    let draw = env.new_object(class, "(J)V", &[(id as i64).into()])?;
    let draw_ref = bridge::global(env, &draw)?;
    let deadline = created.saturating_add(HELPER_MS).min(overall_deadline);
    state().helper = Some(Helper { id, session, object, root: root_ref, draw: Some(draw_ref), back: None,
        resumed: false, drawn: false, observed: false, closed: false, checking: false, deadline,
        gate: Arc::new(AtomicU8::new(0)), ticket: None, timeout: None });
    let result = (|| -> Result<()> {
        env.call_method(activity, "setContentView", "(Landroid/view/View;)V", &[(&root).into()])?;
        let observer = env.call_method(&root, "getViewTreeObserver", "()Landroid/view/ViewTreeObserver;", &[])?.l()?;
        env.call_method(observer, "addOnDrawListener", "(Landroid/view/ViewTreeObserver$OnDrawListener;)V", &[(&draw).into()])?;
        if platform.sdk >= 33 {
            let class = platform.class(env, "app.smallthingz.reverb.NativeBootBackCallback")?;
            let back = env.new_object(class, "(J)V", &[(id as i64).into()])?;
            let retained = bridge::global(env, &back)?;
            let dispatcher = env.call_method(activity, "getOnBackInvokedDispatcher", "()Landroid/window/OnBackInvokedDispatcher;", &[])?.l()?;
            env.call_method(dispatcher, "registerOnBackInvokedCallback", "(ILandroid/window/OnBackInvokedCallback;)V", &[0.into(), (&back).into()])?;
            if let Some(helper) = state().helper.as_mut().filter(|h| h.id == id) { helper.back = Some(retained); }
        }
        // Account for all content/bitmap/listener setup against the original deadline.
        let remaining = deadline.saturating_sub(elapsed(env)?);
        if remaining == 0 { return close_helper(env, id); }
        let timeout = dispatch::post(&platform, env, remaining, move |env| close_helper(env, id))?;
        if let Some(helper) = state().helper.as_mut().filter(|h| h.id == id) { helper.timeout = Some(timeout); } else { dispatch::cancel(timeout); }
        Ok(())
    })();
    if let Err(error) = result {
        let message = bridge::describe_failure(env, "Create boot helper", &error);
        if let Err(cleanup) = close_helper(env, id) { report(Error::Unavailable(bridge::describe_failure(env, "Close failed boot helper", &cleanup))); }
        return Err(Error::Unavailable(message));
    }
    Ok(())
}
fn finish_activity(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<()> {
    env.call_method(object, "finish", "()V", &[])?; Ok(())
}
fn close_helper(env: &mut JNIEnv<'_>, id: u64) -> Result<()> {
    let helper = {
        let mut s = state();
        if !s.helper.as_ref().is_some_and(|h| h.id == id) { return Ok(()); }
        let mut helper = s.helper.take().unwrap(); helper.closed = true;
        let _ = helper.gate.compare_exchange(0, 2, Ordering::AcqRel, Ordering::Acquire);
        helper
    };
    if let Some(timeout) = helper.timeout { dispatch::cancel(timeout); }
    let mut errors = Vec::new();
    if let Some(draw) = helper.draw {
        let result = (|| -> Result<()> {
            let observer = env.call_method(helper.root.as_obj(), "getViewTreeObserver", "()Landroid/view/ViewTreeObserver;", &[])?.l()?;
            if env.call_method(&observer, "isAlive", "()Z", &[])?.z()? {
                env.call_method(observer, "removeOnDrawListener", "(Landroid/view/ViewTreeObserver$OnDrawListener;)V", &[draw.as_obj().into()])?;
            }
            Ok(())
        })();
        if let Err(e) = result { errors.push(bridge::describe_failure(env, "Remove boot draw observer", &e)); }
    }
    if let Some(back) = helper.back {
        let result = (|| -> Result<()> {
            let dispatcher = env.call_method(helper.object.as_obj(), "getOnBackInvokedDispatcher", "()Landroid/window/OnBackInvokedDispatcher;", &[])?.l()?;
            env.call_method(dispatcher, "unregisterOnBackInvokedCallback", "(Landroid/window/OnBackInvokedCallback;)V", &[back.as_obj().into()])?; Ok(())
        })();
        if let Err(e) = result { errors.push(bridge::describe_failure(env, "Remove boot Back callback", &e)); }
    }
    if let Err(e) = finish_activity(env, helper.object.as_obj()) { errors.push(bridge::describe_failure(env, "Finish boot window", &e)); }
    if errors.is_empty() { Ok(()) } else { Err(Error::Unavailable(errors.join("; "))) }
}
fn finish_session(env: &mut JNIEnv<'_>, id: u64) -> Result<()> {
    if !state().helper.as_ref().is_some_and(|h| h.id == id) { return Ok(()); }
    cancel_automatic();
    close_helper(env, id)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBootDrawListener_onDraw(mut env: JNIEnv<'_>, object: JObject<'_>) {
    crate::entry(&mut env, "boot window drawn", |env| {
        let id = env.get_field(&object, "token", "J")?.j()? as u64;
        let platform = Platform::get()?;
        // onDraw is not pre-draw; post beyond traversal before establishing visible authority.
        dispatch::post(&platform, env, 0, move |env| {
            let draw = {
                let mut s = state();
                let Some(helper) = s.helper.as_mut().filter(|h| h.id == id && !h.closed && !h.drawn) else { return Ok(()); };
                helper.drawn = true; helper.draw.take().map(|draw| (helper.root.clone(), draw))
            };
            if let Some((root, draw)) = draw {
                let observer = env.call_method(root.as_obj(), "getViewTreeObserver", "()Landroid/view/ViewTreeObserver;", &[])?.l()?;
                if env.call_method(&observer, "isAlive", "()Z", &[])?.z()? {
                    env.call_method(observer, "removeOnDrawListener", "(Landroid/view/ViewTreeObserver$OnDrawListener;)V", &[draw.as_obj().into()])?;
                }
            }
            maybe_admit(env, id)
        })?;
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBootBackCallback_onBackInvoked(mut env: JNIEnv<'_>, object: JObject<'_>) {
    crate::entry(&mut env, "boot window Back", |env| { let id = env.get_field(&object, "token", "J")?.j()? as u64; finish_session(env, id) });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_BootResumeActivity_onCreate(mut env: JNIEnv<'_>, activity: JObject<'_>, saved: JObject<'_>) {
    crate::entry(&mut env, "boot helper create", |env| {
        let result = create_helper(env, &activity, &saved);
        let result = bridge::normalize_pending(env, result);
        if result.is_err() {
            // Includes failures before Helper publication (content/global/draw construction).
            let cleanup = match helper_for(env, &activity) {
                Ok(Some(id)) => close_helper(env, id),
                Ok(None) => finish_activity(env, &activity),
                Err(error) => { report(error); finish_activity(env, &activity) },
            };
            return combine(result, bridge::normalize_pending(env, cleanup));
        }
        result
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_BootResumeActivity_onResume(mut env: JNIEnv<'_>, activity: JObject<'_>) {
    crate::entry(&mut env, "boot helper resume", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onResume", "()V", &[])?; }
        if let Some(id) = helper_for(env, &activity)? {
            if let Some(helper) = state().helper.as_mut().filter(|h| h.id == id) { helper.resumed = true; }
            maybe_admit(env, id)?;
        }
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_BootResumeActivity_onWindowFocusChanged(mut env: JNIEnv<'_>, activity: JObject<'_>, focused: jboolean) {
    crate::entry(&mut env, "boot helper focus", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onWindowFocusChanged", "(Z)V", &[jvalue { z: focused }])?; }
        if let Some(id) = helper_for(env, &activity)? {
            if focused != 0 { maybe_admit(env, id)?; }
            else if state().helper.as_ref().is_some_and(|h| h.id == id && h.observed) { close_helper(env, id)?; }
        }
        Ok(())
    });
}
fn departing(env: &mut JNIEnv<'_>, activity: &JObject<'_>, method: &str) -> Result<()> {
    let result = (|| -> Result<()> {
        let Some(id) = helper_for(env, activity)? else { return Ok(()); };
        match method {
            "onUserLeaveHint" => finish_session(env, id),
            "onDestroy" => close_helper(env, id),
            _ => {
                let closing = env.call_method(activity, "isFinishing", "()Z", &[])?.z()?;
                let observed = {
                    let mut s = state();
                    if let Some(helper) = s.helper.as_mut().filter(|h| h.id == id) { helper.resumed = false; helper.observed } else { false }
                };
                if closing || observed { close_helper(env, id)?; }
                Ok(())
            }
        }
    })();
    let failure = result.err().map(|e| bridge::describe_failure(env, "Retire boot window", &e));
    let super_result = unsafe { bridge::super_void(env, activity, "android/app/Activity", method, "()V", &[]) };
    match (failure, super_result) {
        (None, result) => result,
        (Some(message), Ok(())) => Err(Error::Unavailable(message)),
        (Some(message), Err(error)) => Err(Error::Unavailable(format!("{message}; {}", bridge::describe_failure(env, "Boot lifecycle super", &error)))),
    }
}
macro_rules! departure {
    ($name:ident, $method:literal) => {
        #[no_mangle]
        pub extern "system" fn $name(mut env: JNIEnv<'_>, activity: JObject<'_>) {
            crate::entry(&mut env, concat!("boot helper ", $method), |env| departing(env, &activity, $method));
        }
    };
}
departure!(Java_app_smallthingz_reverb_BootResumeActivity_onPause, "onPause");
departure!(Java_app_smallthingz_reverb_BootResumeActivity_onUserLeaveHint, "onUserLeaveHint");
departure!(Java_app_smallthingz_reverb_BootResumeActivity_onDestroy, "onDestroy");
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_BootResumeActivity_onBackPressed(mut env: JNIEnv<'_>, activity: JObject<'_>) {
    crate::entry(&mut env, "boot helper legacy Back", |env| {
        if let Some(id) = helper_for(env, &activity)? { finish_session(env, id) } else { finish_activity(env, &activity) }
    });
}

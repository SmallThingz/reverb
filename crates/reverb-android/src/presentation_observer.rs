//! Process-only date presentation observation. No Activity, catalog scan, or storage authority.
use crate::{bridge::{self, Error, Result}, dispatch, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::jboolean};
use std::sync::{Arc, Mutex, OnceLock, atomic::{AtomicBool, Ordering}};

const ZONE: &str = "android.intent.action.TIMEZONE_CHANGED";
const LOCALE: &str = "android.intent.action.LOCALE_CHANGED";
#[derive(Clone, Copy)]
enum Kind { Receiver, Clock }
struct Watch { object: GlobalRef, target: GlobalRef, active: AtomicBool, registered: AtomicBool }
struct State { receiver: Option<Arc<Watch>>, clock: Option<Arc<Watch>>, busy: bool, retry: Option<i64>, delay: u64 }
static STATE: OnceLock<Mutex<State>> = OnceLock::new();
static DIRTY: AtomicBool = AtomicBool::new(true);
fn state() -> std::sync::MutexGuard<'static, State> {
    STATE.get_or_init(|| Mutex::new(State { receiver: None, clock: None, busy: false, retry: None, delay: 250 }))
        .lock().unwrap_or_else(|error| error.into_inner())
}
fn slot(state: &mut State, kind: Kind) -> &mut Option<Arc<Watch>> {
    match kind { Kind::Receiver => &mut state.receiver, Kind::Clock => &mut state.clock }
}
fn unavailable(message: &str) -> Error { Error::Unavailable(message.into()) }
fn combine(first: Result<()>, second: Result<()>) -> Result<()> {
    match (first, second) {
        (Err(primary), Err(secondary)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error), _ => Ok(()),
    }
}
fn on_main(env: &mut JNIEnv<'_>) -> Result<bool> {
    bridge::rust_frame(env, 4, |env| {
        let main = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
        if main.is_null() { return Err(unavailable("presentation main looper unavailable")); }
        let current = env.call_static_method("android/os/Looper", "myLooper", "()Landroid/os/Looper;", &[])?.l()?;
        Ok(!current.is_null() && env.is_same_object(&main, &current)?)
    })
}

fn create(env: &mut JNIEnv<'_>, platform: &Platform, kind: Kind) -> Result<Arc<Watch>> {
    bridge::rust_frame(env, 12, |env| {
        let (object, target) = match kind {
            Kind::Receiver => {
                let class = platform.class(env, "app.smallthingz.reverb.NativePresentationReceiver")?;
                (env.new_object(class, "()V", &[])?, platform.context.clone())
            }
            Kind::Clock => {
                let looper = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
                if looper.is_null() { return Err(unavailable("presentation main looper unavailable")); }
                let handler = env.new_object("android/os/Handler", "(Landroid/os/Looper;)V", &[(&looper).into()])?;
                let class = platform.class(env, "app.smallthingz.reverb.NativeTimeFormatObserver")?;
                let object = env.new_object(class, "(Landroid/os/Handler;)V", &[(&handler).into()])?;
                let resolver = env.call_method(platform.context.as_obj(), "getContentResolver", "()Landroid/content/ContentResolver;", &[])?.l()?;
                (object, bridge::global(env, &resolver)?)
            }
        };
        Ok(Arc::new(Watch { object: bridge::global(env, &object)?, target,
            active: AtomicBool::new(false), registered: AtomicBool::new(false) }))
    })
}

fn register(env: &mut JNIEnv<'_>, platform: &Platform, kind: Kind, watch: &Watch) -> Result<()> {
    bridge::rust_frame(env, 12, |env| {
        match kind {
            Kind::Receiver => {
                let filter = env.new_object("android/content/IntentFilter", "()V", &[])?;
                for action in [ZONE, LOCALE] {
                    let action = env.new_string(action)?;
                    env.call_method(&filter, "addAction", "(Ljava/lang/String;)V", &[(&action).into()])?;
                }
                if platform.sdk >= 33 {
                    let flags = env.get_static_field("android/content/Context", "RECEIVER_NOT_EXPORTED", "I")?.i()?;
                    env.call_method(watch.target.as_obj(), "registerReceiver",
                        "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;I)Landroid/content/Intent;",
                        &[watch.object.as_obj().into(), (&filter).into(), flags.into()])?;
                } else {
                    // API28–32: this filter contains only protected system broadcasts.
                    env.call_method(watch.target.as_obj(), "registerReceiver",
                        "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;)Landroid/content/Intent;",
                        &[watch.object.as_obj().into(), (&filter).into()])?;
                }
                // A null sticky Intent is normal; registration itself returns no acceptance object.
            }
            Kind::Clock => {
                let key = env.get_static_field("android/provider/Settings$System", "TIME_12_24", "Ljava/lang/String;")?.l()?;
                let uri = env.call_static_method("android/provider/Settings$System", "getUriFor",
                    "(Ljava/lang/String;)Landroid/net/Uri;", &[(&key).into()])?.l()?;
                if uri.is_null() { return Err(unavailable("time-format setting URI unavailable")); }
                env.call_method(watch.target.as_obj(), "registerContentObserver",
                    "(Landroid/net/Uri;ZLandroid/database/ContentObserver;)V",
                    &[(&uri).into(), false.into(), watch.object.as_obj().into()])?;
            }
        }
        Ok(())
    })
}

fn retire(env: &mut JNIEnv<'_>, kind: Kind, watch: &Arc<Watch>) -> Result<()> {
    watch.active.store(false, Ordering::Release);
    let result = match kind {
        Kind::Receiver => env.call_method(watch.target.as_obj(), "unregisterReceiver",
            "(Landroid/content/BroadcastReceiver;)V", &[watch.object.as_obj().into()]),
        Kind::Clock => env.call_method(watch.target.as_obj(), "unregisterContentObserver",
            "(Landroid/database/ContentObserver;)V", &[watch.object.as_obj().into()]),
    }.map(|_| ()).map_err(Error::from);
    let result = bridge::normalize_pending(env, result);
    // A failed registerReceiver may have rejected before admission. Only that
    // exact receiver's documented not-registered outcome proves cleanup complete.
    let absent = matches!(kind, Kind::Receiver) && matches!(&result,
        Err(Error::PendingJava { primary, exception })
            if matches!(primary.as_ref(), Error::Java(jni::errors::Error::JavaException))
                && exception.class.as_deref() == Some("java.lang.IllegalArgumentException"));
    if !absent { result?; }
    let removed = {
        let mut state = state();
        let slot = slot(&mut state, kind);
        if slot.as_ref().is_some_and(|value| Arc::ptr_eq(value, watch)) { slot.take() } else { None }
    };
    drop(removed);
    Ok(())
}

struct Registering<'a>(&'a Watch);
impl Drop for Registering<'_> {
    fn drop(&mut self) {
        if !self.0.registered.load(Ordering::Acquire) { self.0.active.store(false, Ordering::Release); }
    }
}
fn install(env: &mut JNIEnv<'_>, platform: &Platform, kind: Kind) -> Result<()> {
    let previous = { slot(&mut state(), kind).clone() };
    if let Some(previous) = previous {
        if previous.registered.load(Ordering::Acquire) { return Ok(()); }
        // Never duplicate an uncertain registration: first retire its exact owner.
        retire(env, kind, &previous)?;
    }
    let watch = create(env, platform, kind)?;
    *slot(&mut state(), kind) = Some(watch.clone());
    watch.active.store(true, Ordering::Release);
    let _registering = Registering(&watch);
    let result = register(env, platform, kind, &watch);
    let result = bridge::normalize_pending(env, result);
    if result.is_ok() {
        watch.registered.store(true, Ordering::Release);
        DIRTY.store(true, Ordering::Release); // Resample changes missed before successful registration.
        Ok(())
    } else {
        combine(result, retire(env, kind, &watch))
    }
}

struct Presenting(bool);
impl Drop for Presenting {
    fn drop(&mut self) { if !self.0 { DIRTY.store(true, Ordering::Release); } }
}
fn flush() -> Result<()> {
    if !DIRTY.swap(false, Ordering::AcqRel) { return Ok(()); }
    let mut presenting = Presenting(false);
    let result = crate::application::presentation_changed();
    presenting.0 = result.is_ok();
    result
}
fn retry(env: &mut JNIEnv<'_>, platform: &Platform) -> Result<()> {
    let delay = { let mut state = state(); if state.retry.is_some() { return Ok(()); }
        let delay = state.delay; state.delay = (delay * 2).min(30_000); delay };
    let token = dispatch::post(platform, env, delay, |env| {
        state().retry = None;
        let platform = Platform::get()?;
        initialize(env, &platform)
    })?;
    state().retry = Some(token);
    Ok(())
}
struct Initializing;
impl Drop for Initializing { fn drop(&mut self) { state().busy = false; } }

/// Call after application::initialize on MAIN. Idempotent process registration;
/// partial failures retain healthy registrations and retry on the main looper.
pub(crate) fn initialize(env: &mut JNIEnv<'_>, platform: &Platform) -> Result<()> {
    bridge::normalize_pending(env, Ok(()))?;
    if !on_main(env)? { return Err(unavailable("presentation observers must initialize on main")); }
    { let mut state = state(); if state.busy { return Ok(()); } state.busy = true; }
    let _initializing = Initializing;
    // Keep the next attempt armed through JNI and presentation, including unwind.
    // Drop guards only revoke/reset Rust state; they never call JNI.
    retry(env, platform)?;
    let receiver = install(env, platform, Kind::Receiver);
    let receiver = bridge::normalize_pending(env, receiver);
    let clock = install(env, platform, Kind::Clock);
    let clock = bridge::normalize_pending(env, clock);
    let result = combine(combine(receiver, clock), flush());
    let result = bridge::normalize_pending(env, result);
    if result.is_ok() {
        let pending = { let mut state = state(); state.delay = 250; state.retry.take() };
        if let Some(token) = pending { dispatch::cancel(token); }
    }
    result
}

fn current(env: &mut JNIEnv<'_>, kind: Kind, object: &JObject<'_>) -> Result<bool> {
    let watch = { slot(&mut state(), kind).clone() };
    match watch {
        Some(watch) if watch.active.load(Ordering::Acquire) => Ok(env.is_same_object(watch.object.as_obj(), object)?),
        _ => Ok(false),
    }
}
fn changed(env: &mut JNIEnv<'_>, kind: Kind, object: &JObject<'_>) -> Result<()> {
    if !current(env, kind, object)? { return Ok(()); }
    let platform = Platform::get()?;
    if !on_main(env)? {
        let object = bridge::global(env, object)?;
        dispatch::post(&platform, env, 0, move |env| changed(env, kind, object.as_obj()))?;
        return Ok(());
    }
    DIRTY.store(true, Ordering::Release);
    initialize(env, &platform)
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePresentationReceiver_onReceive(
    mut env: JNIEnv<'_>, object: JObject<'_>, _context: JObject<'_>, intent: JObject<'_>,
) {
    crate::entry(&mut env, "date presentation broadcast", |env| {
        if intent.is_null() || !current(env, Kind::Receiver, &object)? { return Ok(()); }
        let action = env.call_method(&intent, "getAction", "()Ljava/lang/String;", &[])?.l()?;
        if !action.is_null() && matches!(bridge::string(env, action)?.as_str(), ZONE | LOCALE) {
            changed(env, Kind::Receiver, &object)?;
        }
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeTimeFormatObserver_onChange(
    mut env: JNIEnv<'_>, object: JObject<'_>, _self_change: jboolean,
) {
    crate::entry(&mut env, "time-format presentation change", |env| changed(env, Kind::Clock, &object));
}

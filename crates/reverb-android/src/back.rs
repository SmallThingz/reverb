//! Main-looper adapter for Android Back. AppUi owns target priority and the
//! visual continuation; the framework owns Back whenever the scene has no target.
use crate::{
    bridge::{self, Error, Result},
    platform::Platform,
    window::{self, Window},
};
use jni::{objects::{GlobalRef, JObject}, JNIEnv};
use reverb_ui::Input;
use std::sync::Mutex;

const CALLBACK: &str = "(Landroid/window/OnBackInvokedCallback;)V";
const PRIORITY_DEFAULT: i32 = 0;

#[derive(Default)]
pub(crate) struct Back(Mutex<Slot>);

#[derive(Default)]
enum Slot {
    #[default]
    Idle,
    Installing,
    Registered(Registration),
    // Blocks an install during unregister/BackCancelled, and invalidates
    // any installation that was reentered before the JVM call returned.
    Withdrawing,
    Closed,
}

impl Back {
    fn slot(&self) -> std::sync::MutexGuard<'_, Slot> {
        self.0.lock().unwrap_or_else(|error| error.into_inner())
    }

    fn finish_withdrawal(&self) {
        let mut slot = self.slot();
        if matches!(*slot, Slot::Withdrawing) { *slot = Slot::Idle; }
    }
}

struct Registration {
    dispatcher: GlobalRef,
    callback: GlobalRef,
    phase: Phase,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Phase {
    Idle,
    Tracking,
    // No scene gesture was admitted. Keep a tombstone until terminal; it
    // authorizes neither a discrete press nor cancellation of another gesture.
    Rejected,
}

fn retain(env: &JNIEnv<'_>, object: &JObject<'_>) -> Result<GlobalRef> {
    let reference = env.new_global_ref(object)?;
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if reference.as_obj().is_null() {
        return Err(Error::Unavailable("cannot retain Android Back registration".into()));
    }
    Ok(reference)
}

impl Registration {
    fn unregister(&self, env: &mut JNIEnv<'_>) -> Result<()> {
        env.call_method(self.dispatcher.as_obj(), "unregisterOnBackInvokedCallback",
            CALLBACK, &[self.callback.as_obj().into()])?;
        Ok(())
    }
}

/// Called after scene dispatch and host changes, without holding the window/UI
/// locks. Keep root Home unregistered so Android can preview the launcher.
pub(crate) fn sync(env: &mut JNIEnv<'_>, window: &Window, host_active: bool) -> Result<()> {
    if !host_active { return withdraw(env, window); }
    let platform = Platform::get()?;
    if platform.sdk < 33 { return Ok(()); }
    let available = window.ui.lock().unwrap_or_else(|e| e.into_inner()).back_available();
    if !available { return withdraw(env, window); }
    {
        let mut slot = window.back.slot();
        if !matches!(*slot, Slot::Idle) { return Ok(()); }
        *slot = Slot::Installing;
    }
    let installed = env.with_local_frame(16, |env| -> Result<Option<Registration>> {
        let dispatcher = env.call_method(window.activity.as_obj(), "getOnBackInvokedDispatcher",
            "()Landroid/window/OnBackInvokedDispatcher;", &[])?.l()?;
        let class = platform.class(env, if platform.sdk >= 34 {
            "app.smallthingz.reverb.NativeBackAnimationCallback"
        } else {
            "app.smallthingz.reverb.NativeBackInvokedCallback"
        })?;
        // The window token identifies the host; this new Java object's identity
        // identifies this registration, including pause/resume of the same window.
        let callback = env.new_object(class, "(J)V", &[window.token.into()])?;
        let registration = Registration {
            dispatcher: retain(env, &dispatcher)?,
            callback: retain(env, &callback)?,
            phase: Phase::Idle,
        };
        if !matches!(*window.back.slot(), Slot::Installing) { return Ok(None); }
        if let Err(error) = env.call_method(&dispatcher, "registerOnBackInvokedCallback",
            "(ILandroid/window/OnBackInvokedCallback;)V", &[PRIORITY_DEFAULT.into(), (&callback).into()])
        {
            let mut message = bridge::describe_failure(env, "register Android Back", &error.into());
            // The framework might have retained the callback before throwing.
            if let Err(cleanup) = registration.unregister(env) {
                message.push_str("; ");
                message.push_str(&bridge::describe_failure(env, "roll back Android Back registration", &cleanup));
            }
            return Err(Error::Unavailable(message));
        }
        Ok(Some(registration))
    });
    {
        let mut slot = window.back.slot();
        if matches!(*slot, Slot::Installing) {
            return match installed {
                Ok(Some(registration)) => { *slot = Slot::Registered(registration); Ok(()) }
                other => { *slot = Slot::Idle; other.map(|_| ()) }
            };
        }
    }
    // Host withdrawal/retirement reentered installation. Never publish this
    // callback as current; undo any registration completed on the Java side.
    let rollback = installed.and_then(|registration| {
        registration.map_or(Ok(()), |registration| registration.unregister(env))
    });
    window.back.finish_withdrawal();
    rollback
}

/// Terminal window retirement, after the Window marks itself closing. Detach
/// owns scene cleanup; don't dispatch a cancellation back into a closing host.
pub(crate) fn retire(env: &mut JNIEnv<'_>, window: &Window) -> Result<()> {
    let previous = std::mem::replace(&mut *window.back.slot(), Slot::Closed);
    match previous {
        Slot::Registered(registration) => registration.unregister(env),
        _ => Ok(()),
    }
}

fn withdraw(env: &mut JNIEnv<'_>, window: &Window) -> Result<()> {
    let registration = {
        let mut slot = window.back.slot();
        match *slot {
            Slot::Idle | Slot::Withdrawing | Slot::Closed => return Ok(()),
            Slot::Installing => { *slot = Slot::Withdrawing; return Ok(()); }
            Slot::Registered(_) => std::mem::replace(&mut *slot, Slot::Withdrawing),
        }
    };
    let Slot::Registered(registration) = registration else { unreachable!() };
    // Revoke native authority before calling Android. Keep the withdrawal
    // marked through cancellation, which itself can dispatch another sync.
    let unregistered = registration.unregister(env).map_err(|error| {
        Error::Unavailable(bridge::describe_failure(env, "unregister Android Back", &error))
    });
    let cancelled = if registration.phase == Phase::Tracking && window::get(window.token).is_some() {
        window.input(env, Input::BackCancelled).map(|_| ())
    } else { Ok(()) };
    window.back.finish_withdrawal();
    match (unregistered, cancelled) {
        (Err(unregister), Err(cancel)) => Err(Error::Unavailable(format!(
            "{unregister}; {}", bridge::describe_failure(env, "cancel retired Back gesture", &cancel)
        ))),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}

/// Activity.onBackPressed on older Android (or when supplied as a discrete
/// fallback). If unconsumed, its caller delegates to Activity's superclass.
pub(crate) fn legacy_press(env: &mut JNIEnv<'_>, window: &Window) -> Result<bool> {
    window.input(env, Input::BackCommitted)
}

enum Event<'object, 'local> {
    Started,
    Progress(&'object JObject<'local>),
    Cancelled,
    Invoked,
}

fn event(env: &mut JNIEnv<'_>, callback: &JObject<'_>, event: Event<'_, '_>) -> Result<()> {
    let token = env.get_field(callback, "token", "J")?.j()?;
    let Some(window) = window::get(token) else { return Ok(()); };
    let (phase, start_owner) = {
        let mut slot = window.back.slot();
        let Slot::Registered(registration) = &mut *slot else { return Ok(()); };
        if !env.is_same_object(registration.callback.as_obj(), callback)? { return Ok(()); }
        let previous = registration.phase;
        // Android has one stream per registered callback. Duplicate Started
        // must not replace an admitted stream or resurrect a rejected one.
        if matches!(&event, Event::Started) && previous != Phase::Idle { return Ok(()); }
        let start_owner = match &event {
            Event::Started => {
                registration.phase = Phase::Tracking;
                Some(registration.callback.clone())
            }
            Event::Cancelled | Event::Invoked => {
                registration.phase = Phase::Idle;
                None
            }
            Event::Progress(_) => None,
        };
        (previous, start_owner)
    };
    match event {
        Event::Started => {
            let started = window.input(env, Input::BackStarted);
            if !matches!(&started, Ok(true)) {
                let mut slot = window.back.slot();
                if let Slot::Registered(registration) = &mut *slot {
                    // Compare clones of the retained handle, not object references.
                    // Failed delivery can leave an exception pending, so no JNI here.
                    if registration.phase == Phase::Tracking && start_owner.as_ref().is_some_and(|owner|
                        owner.as_obj().as_raw() == registration.callback.as_obj().as_raw())
                    {
                        registration.phase = Phase::Rejected;
                    }
                }
            }
            started?;
        }
        Event::Progress(back_event) if phase == Phase::Tracking => {
            let progress = env.call_method(back_event, "getProgress", "()F", &[])?.f()?;
            if progress.is_finite() {
                window.input(env, Input::BackProgress(progress.clamp(0., 1.)))?;
            }
        }
        Event::Cancelled if phase == Phase::Tracking => {
            window.input(env, Input::BackCancelled)?;
        }
        Event::Invoked if phase == Phase::Rejected => {}
        Event::Invoked => {
            // No synthetic progress update. The UI settles from the last sample
            // on API 34, or takes its ordinary press path on API 33/buttons.
            window.input(env, Input::BackCommitted)?;
        }
        _ => {}
    }
    Ok(())
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBackInvokedCallback_onBackInvoked(
    mut env: JNIEnv<'_>, callback: JObject<'_>,
) {
    crate::entry(&mut env, "Back invoked", |env| event(env, &callback, Event::Invoked));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBackAnimationCallback_onBackInvoked(
    mut env: JNIEnv<'_>, callback: JObject<'_>,
) {
    crate::entry(&mut env, "Back committed", |env| event(env, &callback, Event::Invoked));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBackAnimationCallback_onBackStarted(
    mut env: JNIEnv<'_>, callback: JObject<'_>, _back_event: JObject<'_>,
) {
    crate::entry(&mut env, "Back started", |env| event(env, &callback, Event::Started));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBackAnimationCallback_onBackProgressed(
    mut env: JNIEnv<'_>, callback: JObject<'_>, back_event: JObject<'_>,
) {
    crate::entry(&mut env, "Back progressed", |env| event(env, &callback, Event::Progress(&back_event)));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeBackAnimationCallback_onBackCancelled(
    mut env: JNIEnv<'_>, callback: JObject<'_>,
) {
    crate::entry(&mut env, "Back cancelled", |env| event(env, &callback, Event::Cancelled));
}

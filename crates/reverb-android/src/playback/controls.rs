//! Platform handles only. The parent admits exact callback cookies synchronously;
//! it must retire their authority before dropping any of these handles.
use super::Control;
use crate::{bridge::{self, Error, Result}, platform::Platform};
use jni::{JNIEnv, objects::{AutoLocal, GlobalRef, JObject, JThrowable}, sys::{jint, jlong}};
use std::sync::Arc;

const NOISY: &str = "android.media.AUDIO_BECOMING_NOISY";

fn valid_cookie(cookie: i64) -> Result<()> {
    if cookie > 0 { Ok(()) } else { Err(Error::Invalid("Invalid playback callback cookie".into())) }
}
fn secondary(primary: Error, secondary: Error) -> Error {
    Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }
}
fn combine(primary: Result<()>, cleanup: Result<()>) -> Result<()> {
    match (primary, cleanup) {
        (Err(primary), Err(cleanup)) => Err(secondary(primary, cleanup)),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}
fn report(operation: &str, result: Result<()>) {
    if let Err(error) = result { crate::report_unexpected(&format!("playback {operation}: {error}")); }
}
fn rollback(primary: Error, cleanup: Result<()>, operation: &str) -> Error {
    match cleanup {
        Ok(()) => primary,
        Err(cleanup) => {
            crate::report_unexpected(&format!("playback {operation}: {cleanup}"));
            secondary(primary, cleanup)
        }
    }
}

type SavedThrowable<'j> = Result<Option<AutoLocal<'j, JThrowable<'j>>>>;
fn cleanup_ready(env: &JNIEnv<'_>, saved: &SavedThrowable<'_>) -> Result<()> {
    if saved.is_ok() { return Ok(()); } // take_exception positively cleared it.
    // Capture can fail after ExceptionClear succeeded (including a null throwable).
    // Probe only JNI exception state, never Java methods, before terminal work.
    match env.exception_check() {
        Ok(false) => Ok(()),
        Ok(true) => Err(Error::Unavailable("Terminal owner lost: JNI exception remains pending".into())),
        Err(error) => Err(secondary(Error::Unavailable("Terminal owner lost: JNI exception state is uncertain".into()), error.into())),
    }
}

/// Cleanup must run even on a JNI exception path. Do not enter with_env's ordinary
/// admission frame: preserve the original throwable, release once, then restore it.
fn terminal(platform: &Platform, operation: impl FnOnce(&mut JNIEnv<'_>) -> Result<()>) -> Result<()> {
    let mut env = platform.vm.attach_current_thread()?;
    let original = bridge::take_exception(&mut env);
    let result = match cleanup_ready(&env, &original) {
        Ok(()) => {
            let result = operation(&mut env);
            bridge::normalize_pending(&mut env, result)
        }
        Err(uncertain) => Err(uncertain), // Already retired: report once, never retry.
    };
    let restored = match original {
        Ok(Some(throwable)) => env.throw(&*throwable).map_err(Error::from),
        Ok(None) => Ok(()),
        Err(capture) => Err(capture),
    };
    combine(result, restored)
}

fn handler<'a>(env: &mut JNIEnv<'a>) -> Result<JObject<'a>> {
    let looper = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
    Ok(env.new_object("android/os/Handler", "(Landroid/os/Looper;)V", &[(&looper).into()])?)
}
fn listener<'a>(platform: &Platform, env: &mut JNIEnv<'a>, name: &str, cookie: i64) -> Result<JObject<'a>> {
    let class = platform.class(env, name)?;
    Ok(env.new_object(class, "(J)V", &[cookie.into()])?)
}

/// A constructed MediaSession already owns framework resources, including when
/// promotion to a GlobalRef fails. Release before formatting the setup exception.
fn retain_session(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<GlobalRef> {
    match bridge::global(env, object) {
        Ok(object) => Ok(object),
        Err(error) => {
            let original = bridge::take_exception(env);
            let cleanup = match cleanup_ready(env, &original) {
                Ok(()) => {
                    let cleanup = env.call_method(object, "release", "()V", &[]).map(|_| ()).map_err(Error::from);
                    bridge::normalize_pending(env, cleanup)
                }
                Err(uncertain) => Err(uncertain),
            };
            let primary = match original {
                Ok(Some(throwable)) => Error::PendingJava {
                    primary: Box::new(error), exception: bridge::inspect_throwable(env, &throwable),
                },
                Ok(None) => error,
                Err(capture) => secondary(error, capture),
            };
            Err(rollback(primary, cleanup, "partial session release"))
        }
    }
}

pub(super) struct Session {
    platform: Arc<Platform>, object: GlobalRef,
    title: Option<String>, duration_ms: i64, live: bool,
}
impl Session {
    pub fn open(platform: Arc<Platform>, service: &GlobalRef, generation: i64) -> Result<Self> {
        valid_cookie(generation)?;
        let object = platform.with_env(|env| {
            let tag = env.new_string("Reverb saved recording")?;
            let session = env.new_object("android/media/session/MediaSession", "(Landroid/content/Context;Ljava/lang/String;)V",
                &[service.as_obj().into(), (&tag).into()])?;
            retain_session(env, &session)
        })?;
        // Own release before the first configuration call can fail.
        let mut owned = Self { platform, object, title: None, duration_ms: -1, live: true };
        let setup = owned.platform.with_env(|env| {
            let callback = listener(&owned.platform, env, "app.smallthingz.reverb.NativePlaybackMediaCallback", generation)?;
            let main = handler(env)?;
            env.call_method(owned.object.as_obj(), "setCallback", "(Landroid/media/session/MediaSession$Callback;Landroid/os/Handler;)V",
                &[(&callback).into(), (&main).into()])?;
            env.call_method(owned.object.as_obj(), "setActive", "(Z)V", &[true.into()])?;
            Ok(())
        });
        if let Err(primary) = setup { return Err(rollback(primary, owned.release(), "session setup rollback")); }
        Ok(owned)
    }
    pub fn object(&self) -> &GlobalRef { &self.object }

    pub fn publish(&mut self, title: &str, duration: f64, position: f64, playing: bool, wants: bool) -> Result<()> {
        let milliseconds = |seconds: f64| -> i64 {
            if seconds.is_finite() && seconds > 0. { (seconds * 1000.).min(i64::MAX as f64) as i64 } else { 0 }
        };
        let duration_ms = milliseconds(duration);
        let position_ms = milliseconds(position).min(duration_ms);
        if self.title.as_deref() != Some(title) || self.duration_ms != duration_ms {
            self.platform.with_env(|env| {
                let builder = env.new_object("android/media/MediaMetadata$Builder", "()V", &[])?;
                let title_key = env.new_string("android.media.metadata.TITLE")?;
                let duration_key = env.new_string("android.media.metadata.DURATION")?;
                let text = env.new_string(title)?;
                env.call_method(&builder, "putString", "(Ljava/lang/String;Ljava/lang/String;)Landroid/media/MediaMetadata$Builder;",
                    &[(&title_key).into(), (&text).into()])?;
                env.call_method(&builder, "putLong", "(Ljava/lang/String;J)Landroid/media/MediaMetadata$Builder;",
                    &[(&duration_key).into(), duration_ms.into()])?;
                let metadata = env.call_method(builder, "build", "()Landroid/media/MediaMetadata;", &[])?.l()?;
                env.call_method(self.object.as_obj(), "setMetadata", "(Landroid/media/MediaMetadata;)V", &[(&metadata).into()])?;
                Ok(())
            })?;
            self.title = Some(title.to_owned());
            self.duration_ms = duration_ms;
        }
        self.platform.with_env(|env| {
            let builder = env.new_object("android/media/session/PlaybackState$Builder", "()V", &[])?;
            // STOP | PAUSE | PLAY | SEEK_TO; no unsupported next/previous actions.
            env.call_method(&builder, "setActions", "(J)Landroid/media/session/PlaybackState$Builder;", &[263i64.into()])?;
            let state: i32 = if playing { 3 } else if wants { 6 } else { 2 };
            let speed: f32 = if playing { 1. } else { 0. };
            env.call_method(&builder, "setState", "(IJF)Landroid/media/session/PlaybackState$Builder;",
                &[state.into(), position_ms.into(), speed.into()])?;
            let state = env.call_method(builder, "build", "()Landroid/media/session/PlaybackState;", &[])?.l()?;
            env.call_method(self.object.as_obj(), "setPlaybackState", "(Landroid/media/session/PlaybackState;)V", &[(&state).into()])?;
            Ok(())
        })
    }
    fn release(&mut self) -> Result<()> {
        if !std::mem::replace(&mut self.live, false) { return Ok(()); }
        terminal(&self.platform, |env| {
            env.call_method(self.object.as_obj(), "release", "()V", &[])?;
            Ok(())
        })
    }
}
impl Drop for Session {
    fn drop(&mut self) { report("session release", self.release()); }
}

pub(super) struct Noisy { platform: Arc<Platform>, receiver: GlobalRef, registered: bool }
impl Noisy {
    pub fn register(platform: Arc<Platform>, token: i64) -> Result<Self> {
        valid_cookie(token)?;
        let receiver = platform.with_env(|env| {
            let receiver = listener(&platform, env, "app.smallthingz.reverb.NativePlaybackNoisyReceiver", token)?;
            bridge::global(env, &receiver)
        })?;
        let mut owned = Self { platform, receiver, registered: false };
        let result = owned.platform.with_env(|env| {
            let action = env.new_string(NOISY)?;
            let filter = env.new_object("android/content/IntentFilter", "(Ljava/lang/String;)V", &[(&action).into()])?;
            let main = handler(env)?;
            let permission = JObject::null();
            owned.registered = true; // A partially accepted register also gets rollback.
            if owned.platform.sdk >= 33 {
                env.call_method(owned.platform.context.as_obj(), "registerReceiver",
                    "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;Ljava/lang/String;Landroid/os/Handler;I)Landroid/content/Intent;",
                    &[owned.receiver.as_obj().into(), (&filter).into(), (&permission).into(), (&main).into(), 4i32.into()])?;
            } else {
                env.call_method(owned.platform.context.as_obj(), "registerReceiver",
                    "(Landroid/content/BroadcastReceiver;Landroid/content/IntentFilter;Ljava/lang/String;Landroid/os/Handler;)Landroid/content/Intent;",
                    &[owned.receiver.as_obj().into(), (&filter).into(), (&permission).into(), (&main).into()])?;
            }
            // A null sticky Intent is a normal successful registration.
            Ok(())
        });
        if let Err(primary) = result {
            return Err(rollback(primary, owned.unregister(true), "noisy registration rollback"));
        }
        Ok(owned)
    }
    fn unregister(&mut self, failed_registration: bool) -> Result<()> {
        if !std::mem::replace(&mut self.registered, false) { return Ok(()); }
        terminal(&self.platform, |env| {
            let result = env.call_method(self.platform.context.as_obj(), "unregisterReceiver",
                "(Landroid/content/BroadcastReceiver;)V", &[self.receiver.as_obj().into()]).map(|_| ()).map_err(Error::from);
            let throwable = match bridge::take_exception(env) {
                Ok(throwable) => throwable,
                Err(capture) => return combine(result, Err(capture)),
            };
            if let Some(throwable) = throwable {
                // A failed register may never have installed the receiver. This
                // expected absence is tolerated only on its rollback, not Drop.
                if failed_registration && env.is_instance_of(&*throwable, "java/lang/IllegalArgumentException")? { return Ok(()); }
                return Err(Error::PendingJava { primary: Box::new(result.err().unwrap_or_else(|| jni::errors::Error::JavaException.into())),
                    exception: bridge::inspect_throwable(env, &throwable) });
            }
            result
        })
    }
}
impl Drop for Noisy {
    fn drop(&mut self) { report("noisy receiver release", self.unregister(false)); }
}

pub(super) struct Focus { platform: Arc<Platform>, manager: GlobalRef, request: GlobalRef, live: bool }
impl Focus {
    /// Parent publishes the cookie before this call, after foreground promotion;
    /// requestAudioFocus can deliver a callback before the request returns.
    pub fn request(platform: Arc<Platform>, cookie: i64) -> Result<Option<Self>> {
        valid_cookie(cookie)?;
        let (manager, request) = platform.with_env(|env| {
            let manager = platform.service(env, "audio")?;
            let manager = bridge::global(env, &manager)?;
            let callback = listener(&platform, env, "app.smallthingz.reverb.NativeAudioFocusListener", cookie)?;
            let main = handler(env)?;
            let attributes = env.new_object("android/media/AudioAttributes$Builder", "()V", &[])?;
            env.call_method(&attributes, "setUsage", "(I)Landroid/media/AudioAttributes$Builder;", &[1i32.into()])?;
            env.call_method(&attributes, "setContentType", "(I)Landroid/media/AudioAttributes$Builder;", &[2i32.into()])?;
            let attributes = env.call_method(attributes, "build", "()Landroid/media/AudioAttributes;", &[])?.l()?;
            let builder = env.new_object("android/media/AudioFocusRequest$Builder", "(I)V", &[1i32.into()])?;
            env.call_method(&builder, "setAudioAttributes", "(Landroid/media/AudioAttributes;)Landroid/media/AudioFocusRequest$Builder;", &[(&attributes).into()])?;
            env.call_method(&builder, "setWillPauseWhenDucked", "(Z)Landroid/media/AudioFocusRequest$Builder;", &[true.into()])?;
            env.call_method(&builder, "setAcceptsDelayedFocusGain", "(Z)Landroid/media/AudioFocusRequest$Builder;", &[false.into()])?;
            env.call_method(&builder, "setOnAudioFocusChangeListener",
                "(Landroid/media/AudioManager$OnAudioFocusChangeListener;Landroid/os/Handler;)Landroid/media/AudioFocusRequest$Builder;",
                &[(&callback).into(), (&main).into()])?;
            let request = env.call_method(builder, "build", "()Landroid/media/AudioFocusRequest;", &[])?.l()?;
            Ok((manager, bridge::global(env, &request)?))
        })?;
        let mut owned = Self { platform, manager, request, live: true };
        let granted = owned.platform.with_env(|env| {
            Ok(env.call_method(owned.manager.as_obj(), "requestAudioFocus", "(Landroid/media/AudioFocusRequest;)I",
                &[owned.request.as_obj().into()])?.i()? == 1)
        });
        match granted {
            Ok(true) => Ok(Some(owned)),
            Ok(false) => { report("denied audio focus release", owned.abandon()); Ok(None) }
            Err(primary) => Err(rollback(primary, owned.abandon(), "audio focus request rollback")),
        }
    }
    fn abandon(&mut self) -> Result<()> {
        if !std::mem::replace(&mut self.live, false) { return Ok(()); }
        terminal(&self.platform, |env| {
            env.call_method(self.manager.as_obj(), "abandonAudioFocusRequest", "(Landroid/media/AudioFocusRequest;)I",
                &[self.request.as_obj().into()])?;
            Ok(())
        })
    }
}
impl Drop for Focus {
    fn drop(&mut self) { report("audio focus release", self.abandon()); }
}

fn callback(env: &mut JNIEnv<'_>, receiver: &JObject<'_>, command: Control) -> Result<()> {
    let cookie = env.get_field(receiver, "token", "J")?.j()?;
    if cookie > 0 { super::control(cookie, command); }
    Ok(())
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePlaybackMediaCallback_onPlay(mut env: JNIEnv<'_>, receiver: JObject<'_>) {
    crate::entry(&mut env, "media play", |env| callback(env, &receiver, Control::Play));
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePlaybackMediaCallback_onPause(mut env: JNIEnv<'_>, receiver: JObject<'_>) {
    crate::entry(&mut env, "media pause", |env| callback(env, &receiver, Control::Pause));
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePlaybackMediaCallback_onStop(mut env: JNIEnv<'_>, receiver: JObject<'_>) {
    crate::entry(&mut env, "media stop", |env| callback(env, &receiver, Control::Stop));
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePlaybackMediaCallback_onSeekTo(mut env: JNIEnv<'_>, receiver: JObject<'_>, position: jlong) {
    crate::entry(&mut env, "media seek", |env| callback(env, &receiver, Control::SeekMillis(position.max(0))));
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativePlaybackNoisyReceiver_onReceive(mut env: JNIEnv<'_>, receiver: JObject<'_>, _context: JObject<'_>, intent: JObject<'_>) {
    crate::entry(&mut env, "noisy output", |env| {
        if intent.is_null() { return Ok(()); }
        let action = env.call_method(intent, "getAction", "()Ljava/lang/String;", &[])?.l()?;
        if !action.is_null() && bridge::string(env, action)? == NOISY { callback(env, &receiver, Control::Noisy)?; }
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeAudioFocusListener_onAudioFocusChange(mut env: JNIEnv<'_>, receiver: JObject<'_>, change: jint) {
    crate::entry(&mut env, "audio focus change", |env| {
        // Baseline pauses on duck, transient loss and permanent loss. A gain
        // never manufactures new resume authority after any of those boundaries.
        if matches!(change, -1 | -2 | -3) { callback(env, &receiver, Control::FocusLoss)?; }
        Ok(())
    });
}

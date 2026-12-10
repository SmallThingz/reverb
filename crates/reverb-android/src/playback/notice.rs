//! Service bootstrap and generation-bound notification identity. JNI lifecycle
//! admission runs on main; PCM and native quiet never run here.
use super::{lock, runtime, token, Control, Event, PreviewSource};
use crate::{bridge::{self, Error, Result}, dispatch, notification_request::SavedRecordingRequest,
    notifications::{self, Channel}, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject}, sys::{jint, jobject}};
use reverb_core::storage::Recording;
use reverb_ui::RecordingId;
use std::sync::{Arc, Mutex, mpsc};

const ID: i32 = 7391;
const COMPONENT: &str = "app.smallthingz.reverb.RecordingPlaybackService";
const START: &str = "app.smallthingz.reverb.playback.START";
const REQUEST: &str = "playback_request";
const INSTANCE: &str = "playback_instance";
const GENERATION: &str = "playback_generation";

#[derive(Clone)]
pub(super) struct Bootstrap {
    pub request: i64, pub serial: i64, pub window: i64, pub view: i64,
    pub input: PreviewSource, pub position: Option<f64>,
}
pub(super) struct Delivery {
    pub instance: i64, pub service: GlobalRef, pub start_id: i32, pub request: Option<Bootstrap>,
}
struct Service {
    instance: i64, object: GlobalRef, latest_start: i32,
    generation: i64, notice: Option<(i64, GlobalRef)>, retiring: Option<i64>,
}
static SERVICE: Mutex<Option<Service>> = Mutex::new(None);

/// Foreground promotion must complete before the actor requests focus. Lifecycle
/// callbacks already on main execute directly; only the off-main actor waits.
fn main_call<T: Send + 'static>(platform: &Platform,
    work: impl FnOnce(&mut JNIEnv<'_>) -> Result<T> + Send + 'static) -> Result<T> {
    platform.with_env(|env| {
        let main = env.call_static_method("android/os/Looper", "getMainLooper", "()Landroid/os/Looper;", &[])?.l()?;
        let caller = env.call_static_method("android/os/Looper", "myLooper", "()Landroid/os/Looper;", &[])?.l()?;
        if !caller.is_null() && env.is_same_object(&main, &caller)? { return work(env); }
        let (send, receive) = mpsc::sync_channel(1);
        dispatch::post(platform, env, 0, move |env| {
            let outcome = work(env);
            let _ = send.send(bridge::normalize_pending(env, outcome));
            Ok(())
        })?;
        receive.recv().map_err(|_| Error::Unavailable("Playback main delivery was retired".into()))?
    })
}

fn publication(instance: i64, generation: i64, wants: bool) -> Option<bool> {
    let shared = runtime()?;
    let gate = lock(&shared.gate);
    if gate.service.is_none_or(|s| s.0 != instance) { return None; }
    if generation == 0 {
        if gate.pending.is_none() && gate.authority.is_none() { return None; }
    } else if gate.authority.as_ref().is_none_or(|a|
        a.instance != instance || a.generation != generation || a.wants != wants) { return None; }
    Some(gate.pending.is_some())
}

fn long(env: &mut JNIEnv<'_>, intent: &JObject<'_>, name: &str) -> Result<i64> {
    let name = env.new_string(name)?;
    Ok(env.call_method(intent, "getLongExtra", "(Ljava/lang/String;J)J", &[(&name).into(), (-1i64).into()])?.j()?)
}
fn put_long(env: &mut JNIEnv<'_>, intent: &JObject<'_>, name: &str, value: i64) -> Result<()> {
    let name = env.new_string(name)?;
    env.call_method(intent, "putExtra", "(Ljava/lang/String;J)Landroid/content/Intent;", &[(&name).into(), value.into()])?;
    Ok(())
}
fn data(env: &mut JNIEnv<'_>, intent: &JObject<'_>, value: &str) -> Result<()> {
    let value = env.new_string(value)?;
    let uri = env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;", &[(&value).into()])?.l()?;
    env.call_method(intent, "setData", "(Landroid/net/Uri;)Landroid/content/Intent;", &[(&uri).into()])?;
    Ok(())
}
pub fn open_pending_intent<'a>(platform: &Platform, env: &mut JNIEnv<'a>, selected: &Recording) -> Result<JObject<'a>> {
    let pending = env.with_local_frame_returning_local(24, |env| -> Result<JObject<'_>> {
        let intent = SavedRecordingRequest::intent_for(platform, env, selected)?;
        Ok(env.call_static_method("android/app/PendingIntent", "getActivity",
            "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",
            &[platform.context.as_obj().into(), ID.into(), (&intent).into(), 0x0c000000i32.into()])?.l()?)
    })?;
    if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
    if pending.is_null() { return Err(Error::Unavailable("Saved recording content intent unavailable".into())); }
    Ok(pending)
}
pub fn consume_open(env: &mut JNIEnv<'_>, intent: &JObject<'_>) -> Result<Option<RecordingId>> {
    // Compatibility projection only. Activity routing consumes the full canonical
    // request itself; callers must never consume the same Intent twice.
    Ok(SavedRecordingRequest::consume(env, intent)?.map(|request|
        RecordingId { id: request.recording_id, revision: request.identity }))
}

pub(super) fn launch(platform: &Arc<Platform>, start: Bootstrap) -> Result<()> {
    let platform = platform.clone();
    let posting = platform.clone();
    posting.with_env(|env| {
        dispatch::post(&posting, env, 0, move |env| {
            let Some(shared) = runtime() else { return Ok(()); };
            if lock(&shared.gate).serial != start.serial { return Ok(()); }
            let accepted = (|| -> Result<()> {
                let intent = platform.intent(env, COMPONENT, Some(START))?;
                put_long(env, &intent, REQUEST, start.request)?;
                platform.start_service(env, &intent, true)
            })();
            match accepted {
                Ok(()) => {
                    let mut gate = lock(&shared.gate);
                    // Main callback serialization means service onStart cannot run
                    // before this accepted lifetime is stored.
                    if gate.serial == start.serial {
                        gate.revoke_preview();
                        gate.pending = Some(start);
                        shared.send(Event::Window);
                    }
                }
                Err(error) => {
                    let message = bridge::describe_failure(env, "Start saved playback", &error);
                    let _ = crate::application::feedback(None, message, true);
                }
            }
            Ok(())
        })?;
        Ok(())
    })
}
fn command_intent<'a>(platform: &Platform, env: &mut JNIEnv<'a>, instance: i64, generation: i64, command: &str) -> Result<JObject<'a>> {
    let action = format!("app.smallthingz.reverb.playback.{command}");
    let intent = platform.intent(env, COMPONENT, Some(&action))?;
    put_long(env, &intent, INSTANCE, instance)?;
    put_long(env, &intent, GENERATION, generation)?;
    data(env, &intent, &format!("reverb-playback://control/{instance}/{generation}/{command}"))?;
    let pending = env.call_static_method("android/app/PendingIntent", "getService", "(Landroid/content/Context;ILandroid/content/Intent;I)Landroid/app/PendingIntent;",
        &[platform.context.as_obj().into(), 0.into(), (&intent).into(), 0x0c000000i32.into()])?.l()?;
    if pending.is_null() { return Err(Error::Unavailable("Playback control intent unavailable".into())); }
    Ok(pending)
}

pub(super) fn publish(platform: &Platform, service: &GlobalRef, instance: i64, generation: i64,
    selected: Option<&Recording>, session: Option<&GlobalRef>, playing: bool, wants: bool,
    foreground: bool) -> Result<()> {
    let owner = Platform::get()?;
    let service = service.clone();
    let selected = selected.cloned();
    let session = session.cloned();
    main_call(platform, move |env| publish_main(&owner, env, &service, instance, generation,
        selected.as_ref(), session.as_ref(), playing, wants, foreground))
}
fn publish_main(platform: &Platform, env: &mut JNIEnv<'_>, service: &GlobalRef, instance: i64, generation: i64,
    selected: Option<&Recording>, session: Option<&GlobalRef>, playing: bool, wants: bool,
    foreground: bool) -> Result<()> {
        if publication(instance, generation, wants).is_none() ||
            lock(&SERVICE).as_ref().is_none_or(|s| s.instance != instance || s.retiring.is_some()) { return Ok(()); }
        notifications::channel(platform, env, Channel::Playback, true)?;
        let channel = env.new_string(Channel::Playback.id())?;
        let builder = env.new_object("android/app/Notification$Builder", "(Landroid/content/Context;Ljava/lang/String;)V",
            &[platform.context.as_obj().into(), (&channel).into()])?;
        let title = if let Some(r) = selected { r.display_name.clone() } else { platform.text(env, "app_name")? };
        let status = platform.text(env, if playing { "recording_playback_playing" } else if wants { "recording_playback_preparing" } else { "recording_playback_paused" })?;
        let title = env.new_string(title)?;
        let status = env.new_string(status)?;
        env.call_method(&builder, "setContentTitle", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&title).into()])?;
        env.call_method(&builder, "setContentText", "(Ljava/lang/CharSequence;)Landroid/app/Notification$Builder;", &[(&status).into()])?;
        let icon = platform.resource(env, "drawable", "ic_notification_saved")?;
        env.call_method(&builder, "setSmallIcon", "(I)Landroid/app/Notification$Builder;", &[icon.into()])?;
        env.call_method(&builder, "setOnlyAlertOnce", "(Z)Landroid/app/Notification$Builder;", &[true.into()])?;
        env.call_method(&builder, "setOngoing", "(Z)Landroid/app/Notification$Builder;", &[wants.into()])?;
        env.call_method(&builder, "setVisibility", "(I)Landroid/app/Notification$Builder;", &[1.into()])?;
        let category = env.new_string("transport")?;
        env.call_method(&builder, "setCategory", "(Ljava/lang/String;)Landroid/app/Notification$Builder;", &[(&category).into()])?;
        if let Some(r) = selected {
            let pending = open_pending_intent(platform, env, r)?;
            env.call_method(&builder, "setContentIntent", "(Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;", &[(&pending).into()])?;
        }
        if generation > 0 {
            let toggle = command_intent(platform, env, instance, generation, if wants { "PAUSE" } else { "PLAY" })?;
            let stop = command_intent(platform, env, instance, generation, "STOP")?;
            let label = platform.text(env, if wants { "player_pause" } else { "player_play" })?;
            let label = env.new_string(label)?;
            env.call_method(&builder, "addAction", "(ILjava/lang/CharSequence;Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;",
                &[if wants { 17301539 } else { 17301540 }.into(), (&label).into(), (&toggle).into()])?;
            let label = platform.text(env, "recording_playback_stop")?;
            let label = env.new_string(label)?;
            env.call_method(&builder, "addAction", "(ILjava/lang/CharSequence;Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;",
                &[17301560.into(), (&label).into(), (&stop).into()])?;
            env.call_method(&builder, "setDeleteIntent", "(Landroid/app/PendingIntent;)Landroid/app/Notification$Builder;", &[(&stop).into()])?;
        }
        if let Some(session) = session {
            let token = env.call_method(session.as_obj(), "getSessionToken", "()Landroid/media/session/MediaSession$Token;", &[])?.l()?;
            let style = env.new_object("android/app/Notification$MediaStyle", "()V", &[])?;
            env.call_method(&style, "setMediaSession", "(Landroid/media/session/MediaSession$Token;)Landroid/app/Notification$MediaStyle;", &[(&token).into()])?;
            let actions = env.new_int_array(2)?;
            env.set_int_array_region(&actions, 0, &[0, 1])?;
            env.call_method(&style, "setShowActionsInCompactView", "([I)Landroid/app/Notification$MediaStyle;", &[(&actions).into()])?;
            env.call_method(&builder, "setStyle", "(Landroid/app/Notification$Style;)Landroid/app/Notification$Builder;", &[(&style).into()])?;
        }
        let notification = env.call_method(builder, "build", "()Landroid/app/Notification;", &[])?.l()?;
        let notification = bridge::global(env, &notification)?;
        let Some(pending) = publication(instance, generation, wants) else { return Ok(()); };
        if lock(&SERVICE).as_ref().is_none_or(|s| s.instance != instance || s.retiring.is_some()) { return Ok(()); }
        if foreground || pending {
            if platform.sdk >= 29 {
                env.call_method(service.as_obj(), "startForeground", "(ILandroid/app/Notification;I)V", &[ID.into(), notification.as_obj().into(), 2.into()])?;
            } else {
                env.call_method(service.as_obj(), "startForeground", "(ILandroid/app/Notification;)V", &[ID.into(), notification.as_obj().into()])?;
            }
        } else {
            let manager = platform.service(env, "notification")?;
            env.call_method(manager, "notify", "(ILandroid/app/Notification;)V", &[ID.into(), notification.as_obj().into()])?;
            // A reentrant accepted start owns foreground even while this owner is paused.
            if publication(instance, generation, wants) == Some(false) {
                env.call_method(service.as_obj(), "stopForeground", "(I)V", &[2.into()])?;
            }
        }
        if publication(instance, generation, wants).is_none() { return Ok(()); }
        let replaced = {
            let mut state = lock(&SERVICE);
            let Some(current) = state.as_mut().filter(|s| s.instance == instance && s.retiring.is_none()) else { return Ok(()); };
            current.generation = current.generation.max(generation);
            current.notice.replace((generation, notification))
        };
        drop(replaced);
        Ok(())
}
/// Retired generation, NOT an Android startId. Zero is a no-owner stale START.
/// A queued cleanup claims only an idle exact Service, and uses its latest callback.
pub(super) fn finish(platform: &Platform, service: &GlobalRef, instance: i64, generation: i64) {
    let service = service.clone();
    let result = platform.with_env(|env| {
        let platform = Platform::get()?;
        let owner = platform.clone();
        dispatch::post(&platform, env, 0, move |env| {
            let Some(shared) = runtime() else { return Ok(()); };
            let claim = {
                let mut gate = lock(&shared.gate);
                if gate.authority.is_some() || gate.pending.is_some() ||
                    gate.service.is_none_or(|s| s.0 != instance) { return Ok(()); }
                let mut state = lock(&SERVICE);
                let Some(current) = state.as_mut().filter(|s| s.instance == instance && s.retiring.is_none() &&
                    (generation == 0 || s.generation <= generation)) else { return Ok(()); };
                let claim = (token(), current.latest_start);
                current.retiring = Some(claim.0);
                // An actor cannot adopt between this claim and the native calls.
                // A reentrant accepted start remains in pending and revokes cleanup.
                gate.service = None;
                claim
            };
            for step in 0..3 {
                let idle = {
                    let gate = lock(&shared.gate);
                    gate.authority.is_none() && gate.pending.is_none() && gate.service.is_none()
                };
                let current = lock(&SERVICE).as_ref().is_some_and(|s| s.instance == instance &&
                    s.retiring == Some(claim.0) && s.latest_start == claim.1);
                if !idle || !current { break; }
                let result = match step {
                    0 => env.call_method(service.as_obj(), "stopForeground", "(I)V", &[1.into()]).map(|_| ()).map_err(Error::from),
                    1 => notifications::cancel(&owner, env, ID),
                    _ => env.call_method(service.as_obj(), "stopSelfResult", "(I)Z", &[claim.1.into()]).map(|_| ()).map_err(Error::from),
                };
                if let Err(error) = result {
                    // Each terminal action runs independently with clean JNI state.
                    crate::report_unexpected(&bridge::describe_failure(env, "playback service cleanup", &error));
                }
            }
            Ok(())
        })?;
        Ok(())
    });
    if let Err(error) = result { crate::report_unexpected(&format!("playback service cleanup dispatch: {error}")); }
}

fn promote_start(platform: &Platform, env: &mut JNIEnv<'_>, service: &GlobalRef,
    instance: i64, selected: Option<&Recording>) -> Result<()> {
    let generation = runtime().and_then(|shared| {
        let gate = lock(&shared.gate);
        gate.authority.as_ref().filter(|a| a.instance == instance).map(|a| a.generation)
    });
    let cached = lock(&SERVICE).as_ref().filter(|s| s.instance == instance).and_then(|s|
        s.notice.as_ref().filter(|(g, _)| Some(*g) == generation).map(|(_, notice)| notice.clone()));
    if let Some(notice) = cached {
        // A stale START still fulfills its foreground deadline without replacing
        // an active generation's controls with an unowned preparing notification.
        if platform.sdk >= 29 {
            env.call_method(service.as_obj(), "startForeground", "(ILandroid/app/Notification;I)V",
                &[ID.into(), notice.as_obj().into(), 2.into()])?;
        } else {
            env.call_method(service.as_obj(), "startForeground", "(ILandroid/app/Notification;)V",
                &[ID.into(), notice.as_obj().into()])?;
        }
        Ok(())
    } else {
        publish(platform, service, instance, 0, selected, None, false, true, true)
    }
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingPlaybackService_onCreate(mut env: JNIEnv<'_>, service: JObject<'_>) {
    crate::entry(&mut env, "create playback service", |env| {
        unsafe { bridge::super_void(env, &service, "android/app/Service", "onCreate", "()V", &[])?; }
        let object = bridge::global(env, &service)?;
        let replaced = lock(&SERVICE).replace(Service { instance: token(), object, latest_start: 0,
            generation: 0, notice: None, retiring: None });
        drop(replaced);
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingPlaybackService_onBind(_: JNIEnv<'_>, _: JObject<'_>, _: JObject<'_>) -> jobject {
    std::ptr::null_mut()
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingPlaybackService_onStartCommand(mut env: JNIEnv<'_>, service: JObject<'_>,
    intent: JObject<'_>, _: jint, start_id: jint) -> jint {
    crate::entry(&mut env, "start playback service", |env| {
        let owned = {
            let state = lock(&SERVICE);
            let Some(current) = state.as_ref() else { return Ok(()); };
            (current.instance, current.object.clone())
        };
        if !env.is_same_object(&service, owned.1.as_obj())? { return Ok(()); }
        {
            let mut state = lock(&SERVICE);
            let Some(current) = state.as_mut().filter(|s| s.instance == owned.0) else { return Ok(()); };
            // Every delivery advances Android's started lifetime, including ignored
            // controls and null Intents. Never retain an earlier owner's startId.
            current.latest_start = start_id;
            current.retiring = None;
        }
        let Some(shared) = runtime() else {
            env.call_method(&service, "stopSelfResult", "(I)Z", &[start_id.into()])?; return Ok(());
        };
        lock(&shared.gate).service = Some((owned.0, start_id));
        if !intent.is_null() && long(env, &intent, REQUEST)? > 0 {
            let request_id = long(env, &intent, REQUEST)?;
            let (request, active) = {
                let gate = lock(&shared.gate);
                // Keep the exact request in the synchronous admission registry
                // until actor adoption; Pause/Stop can revoke a delivered start.
                let request = gate.pending.as_ref().filter(|p| p.request == request_id).cloned();
                let active = request.is_some() || gate.pending.is_some() || gate.authority.is_some();
                (request, active)
            };
            if active {
                if let Err(error) = promote_start(&shared.platform, env, &owned.1, owned.0, request.as_ref().and_then(|p| p.input.saved())) {
                    let message = bridge::describe_failure(env, "Promote saved playback", &error);
                    {
                        let mut gate = lock(&shared.gate);
                        if request.as_ref().is_some_and(|failed|
                            gate.pending.as_ref().is_some_and(|pending| pending.request == failed.request)) {
                            gate.pending = None;
                        }
                    }
                    let _ = crate::application::feedback(None, message, true);
                    // Restore an existing owner or conditionally retire this failed
                    // bootstrap. The actor never sees it as an admitted recording.
                    shared.send(Event::ServiceStart(Delivery { instance: owned.0, service: owned.1, start_id, request: None }));
                    return Ok(());
                }
                shared.send(Event::ServiceStart(Delivery { instance: owned.0, service: owned.1, start_id, request }));
            } else { finish(&shared.platform, &owned.1, owned.0, 0); }
        } else if !intent.is_null() {
            let instance = long(env, &intent, INSTANCE)?;
            let generation = long(env, &intent, GENERATION)?;
            let action = env.call_method(&intent, "getAction", "()Ljava/lang/String;", &[])?.l()?;
            if !action.is_null() && instance == owned.0 &&
                lock(&shared.gate).authority.as_ref().is_some_and(|a| a.instance == instance && a.generation == generation) {
                let action = bridge::string(env, action)?;
                let command = match action.as_str() {
                    "app.smallthingz.reverb.playback.PLAY" => Some(Control::Play),
                    "app.smallthingz.reverb.playback.PAUSE" => Some(Control::Pause),
                    "app.smallthingz.reverb.playback.STOP" => Some(Control::Stop),
                    _ => None,
                };
                if let Some(command) = command { super::control(generation, command); }
            } else {
                finish(&shared.platform, &owned.1, owned.0, 0);
            }
        } else {
            finish(&shared.platform, &owned.1, owned.0, 0);
        }
        Ok(())
    });
    2 // START_NOT_STICKY
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingPlaybackService_onDestroy(mut env: JNIEnv<'_>, service: JObject<'_>) {
    crate::entry(&mut env, "destroy playback service", |env| {
        let owned = lock(&SERVICE).as_ref().map(|s| (s.instance, s.object.clone()));
        let mut failures = Vec::new();
        let matching = match owned.as_ref() {
            Some((_, object)) => match env.is_same_object(&service, object.as_obj()) {
                Ok(value) => value,
                Err(error) => {
                    failures.push(bridge::describe_failure(env, "Identify playback Service teardown", &error.into()));
                    false
                }
            },
            None => false,
        };
        let retired = if matching {
            let mut slot = lock(&SERVICE);
            if slot.as_ref().map(|s| s.instance) == owned.as_ref().map(|s| s.0) { slot.take() } else { None }
        } else { None };
        let instance = retired.as_ref().map(|s| s.instance);
        drop(retired);
        if let (Some(instance), Some(shared)) = (instance, runtime()) {
            let idle = {
                let mut gate = lock(&shared.gate);
                if gate.authority.as_ref().is_some_and(|a| a.instance == instance) {
                    if let Some(a) = gate.authority.take() { a.permit.revoke(); }
                    gate.revoke_preview();
                }
                if gate.service.is_some_and(|s| s.0 == instance) { gate.service = None; }
                shared.send(Event::ServiceGone(instance));
                gate.authority.is_none() && gate.pending.is_none() && gate.service.is_none()
            };
            if idle && lock(&SERVICE).is_none() {
                if let Err(error) = notifications::cancel(&shared.platform, env, ID) {
                    failures.push(bridge::describe_failure(env, "Cancel destroyed playback notice", &error));
                }
            }
        }
        if let Err(error) = unsafe { bridge::super_void(env, &service, "android/app/Service", "onDestroy", "()V", &[]) } {
            failures.push(bridge::describe_failure(env, "Destroy playback Service superclass", &error));
        }
        if failures.is_empty() { Ok(()) } else { Err(Error::Unavailable(failures.join("; "))) }
    });
}

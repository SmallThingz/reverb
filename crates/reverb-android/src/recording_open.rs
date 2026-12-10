//! External-viewer trampoline. Verification owns no Activity; only the original
//! resumed/focused request may navigate. A pause permanently retires that request.
use crate::{bridge::{self, Error, Result}, dispatch, platform::Platform};
use jni::{JNIEnv, objects::{GlobalRef, JObject, JValue}, sys::{jboolean, jvalue}};
use reverb_core::storage::{storage_key, Recording, StorageType};
use std::{collections::BTreeMap, sync::{Arc, Condvar, Mutex, OnceLock, mpsc}, thread};

struct VerifiedOpen { uri: String, mime: String }
struct Request {
    activity: GlobalRef, resumed: bool, focused: bool, retired: bool,
    result: Option<std::result::Result<VerifiedOpen, String>>,
}
struct Registry { next: u64, requests: BTreeMap<u64, Request> }
static REQUESTS: OnceLock<Mutex<Registry>> = OnceLock::new();
static WORKER: OnceLock<Mutex<Option<mpsc::SyncSender<(u64, Recording)>>>> = OnceLock::new();
static LIBRARY_READY: (Mutex<bool>, Condvar) = (Mutex::new(false), Condvar::new());
/// Called after the same process Library's legacy import and provider installation.
/// No JNI, disk access or worker creation occurs at this handoff.
pub(crate) fn library_installed() {
    let mut ready = LIBRARY_READY.0.lock().unwrap_or_else(|e| e.into_inner());
    *ready = true;
    LIBRARY_READY.1.notify_all();
}
/// Wake verification on a failed startup attempt too. The latch is permission to
/// ask the identity-bound provider, never storage authority: that provider retains
/// and returns the initialization error until the exact owner installs successfully.
pub(crate) fn library_attempt_failed() { library_installed(); }
fn wake_retired() {
    // Pair the cancellation notification with the wait lock so retirement cannot
    // be lost between the worker's exact-request check and Condvar::wait.
    let _ready = LIBRARY_READY.0.lock().unwrap_or_else(|e| e.into_inner());
    LIBRARY_READY.1.notify_all();
}
fn await_library(id: u64) -> bool {
    let mut ready = LIBRARY_READY.0.lock().unwrap_or_else(|e| e.into_inner());
    loop {
        let current = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.contains_key(&id);
        if !current { return false; }
        if *ready { return true; }
        ready = LIBRARY_READY.1.wait(ready).unwrap_or_else(|e| e.into_inner());
    }
}
fn registry() -> &'static Mutex<Registry> {
    REQUESTS.get_or_init(|| Mutex::new(Registry { next: 0, requests: BTreeMap::new() }))
}
fn invalid(message: &str) -> Error { Error::Invalid(message.into()) }
/// Only the exact current failed-row request may launch this external fallback.
/// Saved-success notifications use the separate MainActivity playback envelope.
pub(crate) fn intent_for<'j>(platform: &Platform, env: &mut JNIEnv<'j>, selected: &Recording) -> Result<JObject<'j>> {
    if selected.identity.trim().is_empty() { return Err(invalid("Recording revision is missing")); }
    env.with_local_frame_returning_local(24, |env| {
        let intent = platform.intent(env, "app.smallthingz.reverb.RecordingOpenActivity", None)?;
        for (key, value) in [("recording_id", selected.key.id.as_str()),
            ("recording_file_identity", selected.identity.as_str()), ("recording_mime_type", selected.mime_type.as_str()),
            ("recording_display_name", selected.display_name.as_str())] {
            let key = env.new_string(key)?;
            let value = env.new_string(value)?;
            env.call_method(&intent, "putExtra", "(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;", &[(&key).into(), (&value).into()])?;
        }
        let key = env.new_string("recording_storage_type")?;
        env.call_method(&intent, "putExtra", "(Ljava/lang/String;B)Landroid/content/Intent;", &[(&key).into(), JValue::Byte(selected.key.storage as i8)])?;
        let key = env.new_string("recording_size_bytes")?;
        let size = i64::try_from(selected.size_bytes).map_err(|_| invalid("Recording size is invalid"))?;
        env.call_method(&intent, "putExtra", "(Ljava/lang/String;J)Landroid/content/Intent;", &[(&key).into(), size.into()])?;
        Ok(intent)
    })
}
fn optional_text(env: &mut JNIEnv<'_>, intent: &JObject<'_>, name: &str) -> Result<String> {
    let key = env.new_string(name)?;
    let value = env.call_method(intent, "getStringExtra", "(Ljava/lang/String;)Ljava/lang/String;", &[(&key).into()])?.l()?;
    if value.is_null() { Ok(String::new()) } else { bridge::string(env, value) }
}
fn selected(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<Recording> {
    let intent = env.call_method(activity, "getIntent", "()Landroid/content/Intent;", &[])?.l()?;
    if intent.is_null() { return Err(invalid("Recording request is missing")); }
    let id = optional_text(env, &intent, "recording_id")?;
    let identity = optional_text(env, &intent, "recording_file_identity")?;
    if id.trim().is_empty() || identity.trim().is_empty() {
        return Err(invalid("Recording request has no exact revision"));
    }
    let key = env.new_string("recording_storage_type")?;
    let code = env.call_method(&intent, "getByteExtra", "(Ljava/lang/String;B)B", &[(&key).into(), (-128i8).into()])?.b()?;
    let storage = if code != -128 { StorageType::from_code(code as u32) } else {
        match optional_text(env, &intent, "recording_storage_type")?.as_str() {
            "FILE" => Some(StorageType::File), "DOCUMENT" => Some(StorageType::Document),
            "MEDIASTORE" => Some(StorageType::MediaStore), _ => None,
        }
    }.ok_or_else(|| invalid("Recording storage type is invalid"))?;
    let mime = optional_text(env, &intent, "recording_mime_type")?;
    let display = optional_text(env, &intent, "recording_display_name")?;
    let size_key = env.new_string("recording_size_bytes")?;
    let size = env.call_method(&intent, "getLongExtra", "(Ljava/lang/String;J)J", &[(&size_key).into(), 0i64.into()])?.j()?.max(0) as u64;
    Ok(Recording { key: storage_key(storage, id)?, identity,
        mime_type: if mime.trim().is_empty() { "audio/*".into() } else { mime },
        display_name: if display.trim().is_empty() { "recording".into() } else { display },
        size_bytes: size, started_at_ms: 0, duration_ms: 0, codec_summary: String::new(),
        waveform_data: String::new(), waveform_revision: String::new(), created_at_ms: 0,
        last_seen_at_ms: 0, missing_since_ms: None })
}
fn feedback(message: String) {
    if let Err(error) = crate::application::feedback(None, message, true) {
        crate::report_unexpected(&format!("Recording viewer feedback delivery: {error}"));
    }
}
fn message(platform: &Platform, env: &mut JNIEnv<'_>, key: &str, detail: Option<&str>) -> String {
    let text = platform.text(env, key).unwrap_or_else(|error| {
        let _ = bridge::describe_failure(env, "Recording viewer message", &error);
        "Unable to open the selected recording".into()
    });
    // Provider exceptions can contain paths/tokens. Keep diagnostics out of user
    // feedback until the shared error presenter has redacted them.
    if let Some(detail) = detail { bridge::log(env, 5, detail); }
    text
}
fn enqueue(platform: Arc<Platform>, id: u64, selected: Recording) -> Result<()> {
    let mut worker = WORKER.get_or_init(|| Mutex::new(None)).lock().unwrap_or_else(|e| e.into_inner());
    if worker.is_none() {
        // Bound blocking provider opens; repeated taps cannot spawn unlimited IO owners.
        let (send, receive) = mpsc::sync_channel::<(u64, Recording)>(4);
        let platform = platform.clone();
        thread::Builder::new().name("reverb-recording-open".into()).spawn(move || {
            while let Ok((id, selected)) = receive.recv() {
                // A native verifier panic must settle this accepted request, not
                // silently kill the bounded lane and strand its Activity/queue.
                let result = crate::process_errors::guard("Recording viewer verification", || {
                    if !await_library(id) { return None; }
                    Some(crate::content_provider::verified_uri(&selected)
                        .map(|uri| Some(VerifiedOpen { uri, mime: selected.mime_type }))
                        .map_err(|error| error.to_string()))
                });
                match result {
                    Some(Some(result)) => complete(&platform, id, result),
                    Some(None) => {}, // Retired before verification was admitted.
                    None => complete(&platform, id, Err("Recording verification was interrupted".into())),
                }
            }
        })?;
        *worker = Some(send);
    }
    match worker.as_ref().ok_or_else(|| invalid("Recording verification worker unavailable"))?.try_send((id, selected)) {
        Ok(()) => Ok(()),
        Err(mpsc::TrySendError::Full(_)) => Err(Error::Unavailable("Recording verification is busy".into())),
        Err(mpsc::TrySendError::Disconnected(_)) => {
            *worker = None; // Next distinct request may recreate it; never replay this work.
            Err(Error::Unavailable("Recording verification worker stopped".into()))
        }
    }
}
fn complete(platform: &Arc<Platform>, id: u64, result: std::result::Result<Option<VerifiedOpen>, String>) {
    let fallback = result.as_ref().err().cloned();
    let result = platform.with_env(|env| {
        let callback_platform = platform.clone();
        dispatch::post(platform.as_ref(), env, 0, move |env| {
            let platform = callback_platform;
            let Some(result) = result.transpose() else {
                retire_and_finish(env, id)?;
                return Ok(());
            };
            let missing = {
                let mut registry = registry().lock().unwrap_or_else(|e| e.into_inner());
                if let Some(request) = registry.requests.get_mut(&id) { request.result = Some(result); None }
                else { result.err() }
            };
            if let Some(error) = missing { feedback(message(&platform, env, "recording_open_unverified", Some(&error))); }
            drain(&platform, env, id)
        })?;
        Ok(())
    });
    if let Err(error) = result {
        // Never strand a GlobalRef if Android has rejected the process main queue.
        let removed = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.remove(&id);
        let was_live = removed.is_some();
        drop(removed);
        wake_retired();
        if let Some(error) = fallback {
            let text = platform.with_env(|env| Ok(message(platform, env, "recording_open_unverified", Some(&error))))
                .unwrap_or_else(|_| "Unable to open the selected recording".into());
            feedback(text);
        } else if was_live {
            let text = platform.with_env(|env| Ok(message(platform, env, "recording_open_failed", None)))
                .unwrap_or_else(|_| "Unable to open the selected recording".into());
            feedback(text);
        }
        crate::report_unexpected(&format!("Recording viewer terminal dispatch: {error}"));
    }
}
fn find(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<Option<u64>> {
    let entries: Vec<_> = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.iter()
        .map(|(&id, request)| (id, request.activity.clone())).collect();
    for (id, owner) in entries { if env.is_same_object(owner.as_obj(), activity)? { return Ok(Some(id)); } }
    Ok(None)
}
fn allowed(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<bool> {
    if env.call_method(activity, "isFinishing", "()Z", &[])?.z()?
        || env.call_method(activity, "isDestroyed", "()Z", &[])?.z()? { return Ok(false); }
    let window = env.call_method(activity, "getWindow", "()Landroid/view/Window;", &[])?.l()?;
    if window.is_null() { return Ok(false); }
    let decor = env.call_method(window, "getDecorView", "()Landroid/view/View;", &[])?.l()?;
    Ok(!decor.is_null() && env.call_method(decor, "hasWindowFocus", "()Z", &[])?.z()?)
}
fn finish(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<()> {
    env.call_method(activity, "finish", "()V", &[])?; Ok(())
}
fn retire_and_finish(env: &mut JNIEnv<'_>, id: u64) -> Result<()> {
    let request = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.remove(&id);
    wake_retired();
    if let Some(request) = request { finish(env, request.activity.as_obj())?; }
    Ok(())
}
fn fallback(platform: &Platform, env: &mut JNIEnv<'_>, activity: &JObject<'_>, text: String) {
    feedback(text);
    let result = (|| -> Result<()> {
        let intent = platform.intent(env, "app.smallthingz.reverb.MainActivity", None)?;
        env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[0x34000000i32.into()])?;
        if allowed(env, activity)? { env.call_method(activity, "startActivity", "(Landroid/content/Intent;)V", &[(&intent).into()])?; }
        Ok(())
    })();
    if let Err(error) = result {
        let detail = bridge::describe_failure(env, "Return to Reverb", &error);
        bridge::log(env, 5, &detail);
    }
}
fn drain(platform: &Platform, env: &mut JNIEnv<'_>, id: u64) -> Result<()> {
    let candidate = {
        let registry = registry().lock().unwrap_or_else(|e| e.into_inner());
        registry.requests.get(&id).filter(|r| r.result.is_some() && (r.retired || (r.resumed && r.focused)))
            .map(|r| (r.activity.clone(), r.retired))
    };
    let Some((activity, retired)) = candidate else { return Ok(()); };
    if !retired {
        let eligible = (|| -> Result<Option<bool>> {
            if env.call_method(activity.as_obj(), "isFinishing", "()Z", &[])?.z()?
                || env.call_method(activity.as_obj(), "isDestroyed", "()Z", &[])?.z()? { return Ok(None); }
            Ok(Some(allowed(env, activity.as_obj())?))
        })();
        match eligible {
            Ok(None) => {
                let request = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.remove(&id);
                wake_retired();
                if let Some(Err(error)) = request.and_then(|mut r| r.result.take()) {
                    feedback(message(platform, env, "recording_open_unverified", Some(&error)));
                }
                return Ok(());
            }
            Ok(Some(false)) => return Ok(()),
            Ok(Some(true)) => {},
            Err(error) => {
                let detail = bridge::describe_failure(env, "Recording viewer eligibility", &error);
                feedback(message(platform, env, "recording_open_failed", Some(&detail)));
                return retire_and_finish(env, id);
            }
        }
    }
    let Some(mut request) = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.remove(&id) else { return Ok(()); };
    wake_retired();
    let Some(result) = request.result.take() else { return Ok(()); };
    // Terminal ownership is removed before startActivity/finish can reenter lifecycle.
    let delivery = (|| -> Result<()> {
        match result {
            Err(error) => {
                let text = message(platform, env, "recording_open_unverified", Some(&error));
                if retired { feedback(text); } else { fallback(platform, env, activity.as_obj(), text); }
            }
            Ok(_) if retired => {}
            Ok(open) => {
                let action = env.new_string("android.intent.action.VIEW")?;
                let intent = env.new_object("android/content/Intent", "(Ljava/lang/String;)V", &[(&action).into()])?;
                let uri = env.new_string(open.uri)?;
                let uri = env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;", &[(&uri).into()])?.l()?;
                let mime = env.new_string(open.mime)?;
                env.call_method(&intent, "setDataAndType", "(Landroid/net/Uri;Ljava/lang/String;)Landroid/content/Intent;", &[(&uri).into(), (&mime).into()])?;
                env.call_method(&intent, "addFlags", "(I)Landroid/content/Intent;", &[1i32.into()])?;
                if let Err(error) = env.call_method(activity.as_obj(), "startActivity", "(Landroid/content/Intent;)V", &[(&intent).into()]) {
                    let missing = if env.exception_check()? {
                        let exception = env.exception_occurred()?;
                        env.exception_clear()?;
                        let missing = env.is_instance_of(&exception, "android/content/ActivityNotFoundException")?;
                        env.throw(exception)?;
                        missing
                    } else { false };
                    let detail = bridge::describe_failure(env, "Open recording viewer", &error.into());
                    let key = if missing { "recording_open_no_handler" } else { "recording_open_failed" };
                    let text = message(platform, env, key, if missing { None } else { Some(&detail) });
                    fallback(platform, env, activity.as_obj(), text);
                }
            }
        }
        Ok(())
    })();
    let primary = delivery.err().map(|error| bridge::describe_failure(env, "Recording viewer delivery", &error));
    let cleanup = finish(env, activity.as_obj());
    if let Some(primary) = primary {
        feedback(message(platform, env, "recording_open_failed", Some(&primary)));
        if let Err(error) = cleanup { crate::report_unexpected(&bridge::describe_failure(env, "Finish recording viewer", &error)); }
        Ok(())
    } else { cleanup }
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingOpenActivity_onCreate(mut env: JNIEnv<'_>, activity: JObject<'_>, bundle: JObject<'_>) {
    let initialized = crate::entry(&mut env, "Create recording viewer", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onCreate", "(Landroid/os/Bundle;)V", &[jvalue { l: bundle.as_raw() }])?; }
        let platform = Platform::get()?;
        let owner = env.new_global_ref(&activity)?;
        if env.exception_check()? || owner.as_obj().is_null() { return Err(invalid("Cannot retain recording viewer")); }
        let id = {
            let mut registry = registry().lock().unwrap_or_else(|e| e.into_inner());
            registry.next = registry.next.checked_add(1).ok_or_else(|| invalid("Recording viewer identity exhausted"))?;
            let id = registry.next;
            registry.requests.insert(id, Request { activity: owner, resumed: false, focused: false, retired: false, result: None }); id
        };
        if let Err(error) = selected(env, &activity).and_then(|selected| enqueue(platform, id, selected)) {
            let error = bridge::describe_failure(env, "Verify recording request", &error);
            if let Some(request) = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.get_mut(&id) { request.result = Some(Err(error)); }
        }
        Ok(())
    });
    if initialized.is_none() {
        if let Ok(platform) = Platform::get() {
            feedback(message(&platform, &mut env, "recording_open_unverified", None));
        }
        if let Err(error) = finish(&mut env, &activity) {
            let detail = bridge::describe_failure(&mut env, "Finish failed recording viewer setup", &error);
            crate::report_unexpected(&detail);
        }
    }
}
fn lifecycle(env: &mut JNIEnv<'_>, activity: &JObject<'_>, name: &str) -> Result<()> {
    let mut failures = Vec::new();
    let id = match find(env, activity) { Ok(id) => id, Err(error) => {
        failures.push(bridge::describe_failure(env, "Find recording viewer lifecycle", &error)); None
    }};
    // Remove the Activity before super: pending verification must not retain an
    // empty retired trampoline, and late completion owns only process feedback.
    let retired = if name != "onResume" {
        id.and_then(|id| registry().lock().unwrap_or_else(|e| e.into_inner()).requests.remove(&id))
    } else { None };
    if retired.is_some() { wake_retired(); }
    let super_result = unsafe { bridge::super_void(env, activity, "android/app/Activity", name, "()V", &[]) };
    let resumed = super_result.is_ok() && failures.is_empty();
    if let Err(error) = super_result { failures.push(bridge::describe_failure(env, "Recording viewer lifecycle", &error)); }
    let had_request = retired.is_some();
    if let Some(Err(error)) = retired.and_then(|mut request| request.result.take()) {
        if let Ok(platform) = Platform::get() { feedback(message(&platform, env, "recording_open_unverified", Some(&error))); }
    }
    let cleanup = if name == "onResume" {
        if let Some(id) = id {
            if resumed {
                if let Some(request) = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.get_mut(&id) { request.resumed = true; }
                Platform::get().and_then(|platform| drain(platform.as_ref(), env, id))
            } else { retire_and_finish(env, id) }
        } else { Ok(()) }
    } else if name == "onPause" && had_request { finish(env, activity) } else { Ok(()) };
    if let Err(error) = cleanup { failures.push(bridge::describe_failure(env, "Recording viewer lifecycle cleanup", &error)); }
    if failures.is_empty() { Ok(()) } else { Err(Error::Unavailable(failures.join("; "))) }
}
macro_rules! lifecycle_entry {
    ($export:ident, $method:literal) => {
        #[no_mangle]
        pub extern "system" fn $export(mut env: JNIEnv<'_>, activity: JObject<'_>) {
            crate::entry(&mut env, concat!("Recording viewer ", $method), |env| lifecycle(env, &activity, $method));
        }
    };
}
lifecycle_entry!(Java_app_smallthingz_reverb_RecordingOpenActivity_onResume, "onResume");
lifecycle_entry!(Java_app_smallthingz_reverb_RecordingOpenActivity_onPause, "onPause");
lifecycle_entry!(Java_app_smallthingz_reverb_RecordingOpenActivity_onDestroy, "onDestroy");
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_RecordingOpenActivity_onWindowFocusChanged(mut env: JNIEnv<'_>, activity: JObject<'_>, focused: jboolean) {
    crate::entry(&mut env, "Recording viewer focus", |env| {
        let found = find(env, &activity);
        let lookup_error = found.as_ref().err().map(|error| bridge::describe_failure(env, "Find recording viewer focus", error));
        if focused == 0 {
            if let Ok(Some(id)) = &found {
                if let Some(request) = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.get_mut(id) { request.focused = false; }
            }
        }
        // A failed lookup must not skip the framework callback. Focus gain is
        // admitted only after both framework and exact-owner lookup succeeded.
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onWindowFocusChanged", "(Z)V", &[jvalue { z: focused }])?; }
        if let Some(error) = lookup_error { return Err(Error::Unavailable(error)); }
        if let Some(id) = found? {
            if let Some(request) = registry().lock().unwrap_or_else(|e| e.into_inner()).requests.get_mut(&id) { request.focused = focused != 0; }
            let platform = Platform::get()?;
            drain(platform.as_ref(), env, id)?;
        }
        Ok(())
    });
}

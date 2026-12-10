//! MainActivity's runtime and special-access permissions. SAF results go to the one Settings
//! controller that launched the picker; this module never accepts or persists a tree grant.
use crate::{bridge::{self, Error, Result}, dispatch, notifications::Channel, platform::Platform, window};
use jni::{JNIEnv, objects::{JIntArray, JObject, JObjectArray}, sys::{jint, jvalue}};
use reverb_ui::{Access, Permission, Permissions, Screen, Update};
use std::{collections::BTreeMap, sync::{Mutex, OnceLock, atomic::{AtomicBool, AtomicI32, Ordering}}};

pub const MICROPHONE: &str = "android.permission.RECORD_AUDIO";
const NOTIFICATIONS: &str = "android.permission.POST_NOTIFICATIONS";
const APP_DETAILS: &str = "android.settings.APPLICATION_DETAILS_SETTINGS";
const RUNTIME_FIRST: jint = 0x5300;
const RUNTIME_LAST: jint = 0x5fff; // Library consent owns 0x6000..=0x7fff.
const RUNTIME_CODE: &str = "reverb_runtime_permission_code";
const ORDER: [Permission; 7] = [Permission::Microphone, Permission::LegacyStorage, Permission::AllFiles,
    Permission::Recovery, Permission::Notifications, Permission::Battery, Permission::Overlay];
const WIRE: [Permission; 7] = [Permission::Microphone, Permission::LegacyStorage, Permission::Recovery,
    Permission::Notifications, Permission::Battery, Permission::AllFiles, Permission::Overlay];
const FLAGS: [&str; 4] = ["microphone_permission_requested", "storage_permission_requested",
    "recovery_permission_requested", "notification_permission_requested"];
const INVITATION: &str = "RESTART_ACCESS_INVITATION_HANDLED";

static HANDLED: AtomicBool = AtomicBool::new(false);
static INVITATION_RESERVED: AtomicBool = AtomicBool::new(false);
static INVITATION_LOADED: AtomicBool = AtomicBool::new(false);
static INVITATION_READING: AtomicBool = AtomicBool::new(false);

pub(crate) fn feedback(message: String, error: bool) {
    if let Err(error) = crate::application::feedback(None, message, error) {
        crate::report_unexpected(&format!("Deliver permission feedback: {error}"));
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Pending { Runtime(Permission, jint), Review(Permission, bool), AutoStartReview(u64, bool) }
#[derive(Default)]
struct Owner {
    attempted: i32, requested: i32, pending: Option<Pending>, resumed: bool,
    notification_result: Option<bool>,
    auto_start_rejected: Option<u64>,
}
static WINDOWS: OnceLock<Mutex<BTreeMap<i64, Owner>>> = OnceLock::new();
static NEXT_RUNTIME: AtomicI32 = AtomicI32::new(RUNTIME_FIRST);
fn owners() -> std::sync::MutexGuard<'static, BTreeMap<i64, Owner>> {
    WINDOWS.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner())
}
fn index(p: Permission) -> usize { WIRE.iter().position(|&candidate| candidate == p).unwrap() }

fn recovery_permission(sdk: i32) -> Option<&'static str> {
    if sdk >= 33 { Some("android.permission.READ_MEDIA_AUDIO") }
    else if sdk >= 29 { Some("android.permission.READ_EXTERNAL_STORAGE") } else { None }
}
fn runtime_name(sdk: i32, p: Permission) -> Option<&'static str> {
    match p {
        Permission::Microphone => Some(MICROPHONE),
        Permission::LegacyStorage if sdk < 29 => Some("android.permission.WRITE_EXTERNAL_STORAGE"),
        Permission::Recovery => recovery_permission(sdk),
        Permission::Notifications if sdk >= 33 => Some(NOTIFICATIONS),
        _ => None,
    }
}
fn access(value: bool) -> Access { if value { Access::Allowed } else { Access::Needed } }
pub(crate) fn overlay_available(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<bool> {
    Ok(env.call_static_method("android/provider/Settings", "canDrawOverlays", "(Landroid/content/Context;)Z",
        &[platform.context.as_obj().into()])?.z()?)
}
fn battery_available(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<bool> {
    let manager = platform.service(env, "power")?;
    let package = env.new_string(&platform.package)?;
    Ok(env.call_method(manager, "isIgnoringBatteryOptimizations", "(Ljava/lang/String;)Z", &[(&package).into()])?.z()?)
}
pub fn snapshot(platform: &Platform, env: &mut JNIEnv<'_>) -> Result<Permissions> {
    snapshot_with_notification(platform, env, None)
}
fn snapshot_with_notification(platform: &Platform, env: &mut JNIEnv<'_>, notification_result: Option<bool>) -> Result<Permissions> {
    env.with_local_frame(16, |env| {
        let grant = |env: &mut JNIEnv<'_>, p| -> Result<Access> {
            runtime_name(platform.sdk, p).map_or(Ok(Access::NotApplicable),
                |name| platform.permission(env, name).map(access))
        };
        let all_files = if platform.sdk >= 30 {
            access(env.call_static_method("android/os/Environment", "isExternalStorageManager", "()Z", &[])?.z()?)
        } else { Access::NotApplicable };
        Ok(Permissions {
            microphone: grant(env, Permission::Microphone)?,
            legacy_storage: grant(env, Permission::LegacyStorage)?,
            recovery: if all_files == Access::Allowed { Access::Allowed } else { grant(env, Permission::Recovery)? },
            notifications: match notification_result {
                Some(granted) => access(granted), None => grant(env, Permission::Notifications)?,
            },
            battery: access(battery_available(platform, env)?),
            all_files, overlay: access(overlay_available(platform, env)?),
            ..Permissions::default()
        })
    })
}
pub(crate) fn notification_availability(platform: &Platform, env: &mut JNIEnv<'_>, channel: Channel) -> Result<(bool, bool)> {
    env.with_local_frame(8, |env| {
        let manager = platform.service(env, "notification")?;
        let app = env.call_method(&manager, "areNotificationsEnabled", "()Z", &[])?.z()?
            && (platform.sdk < 33 || platform.permission(env, NOTIFICATIONS)?);
        let id = env.new_string(channel.id())?;
        let current = env.call_method(manager, "getNotificationChannel", "(Ljava/lang/String;)Landroid/app/NotificationChannel;",
            &[(&id).into()])?.l()?;
        let channel = current.is_null() || env.call_method(current, "getImportance", "()I", &[])?.i()? != 0;
        Ok((app, channel))
    })
}
fn feedback_key(platform: &Platform, env: &mut JNIEnv<'_>, key: &str, error: bool) -> Result<()> {
    feedback(platform.text(env, key)?, error);
    Ok(())
}
fn onboarding(window: &window::Window) -> (bool, bool) {
    let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
    (ui.screen() == Screen::Onboarding, ui.onboarding_permission_prompt_ready())
}
fn publish(window: &window::Window, platform: &Platform, env: &mut JNIEnv<'_>) -> Result<Permissions> {
    flush_auto_start_rejection(window, env)?;
    let (requested, pending, resumed, notification_result) = {
        let owners = owners();
        owners.get(&window.token).map_or((0, None, false, None), |o|
            (o.requested, o.pending, o.resumed, o.notification_result))
    };
    let mut current = snapshot_with_notification(platform, env, notification_result)?;
    let (screen, ordinary_ready) = {
        let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
        (ui.screen(), ui.permission_flow() == Some(false))
    };
    if screen == Screen::Settings {
        let (app, channel) = notification_availability(platform, env, Channel::Restart)?;
        current.notifications = access(app && channel && current.notifications != Access::Needed);
    }
    current.denied = ordinary_ready && pending.is_none() && [Permission::Microphone, Permission::LegacyStorage]
        .into_iter().any(|p| current.access(p) == Access::Needed && requested & (1 << index(p)) != 0);
    let focus = env.call_method(window.activity.as_obj(), "getCurrentFocus", "()Landroid/view/View;", &[])?.l()?;
    let editing = !focus.is_null() && env.call_method(focus, "onCheckIsTextEditor", "()Z", &[])?.z()?;
    current.restart_offer = ordinary_ready && resumed && current.required() && !current.denied && pending.is_none() && !editing
        && current.overlay == Access::Needed && INVITATION_LOADED.load(Ordering::Acquire)
        && !HANDLED.load(Ordering::Acquire) && !INVITATION_RESERVED.load(Ordering::Acquire);
    window.update(env, Update::Permissions(current))?;
    Ok(current)
}

fn intent<'a>(platform: &Platform, env: &mut JNIEnv<'a>, action: &str, package_uri: bool) -> Result<JObject<'a>> {
    let value = env.new_string(action)?;
    let intent = env.new_object("android/content/Intent", "(Ljava/lang/String;)V", &[(&value).into()])?;
    if package_uri {
        // Settings expects a package: URI, not a SAF content: URI.
        let package = env.new_string(format!("package:{}", platform.package))?;
        let uri = env.call_static_method("android/net/Uri", "parse", "(Ljava/lang/String;)Landroid/net/Uri;",
            &[(&package).into()])?.l()?;
        env.call_method(&intent, "setData", "(Landroid/net/Uri;)Landroid/content/Intent;", &[(&uri).into()])?;
    }
    Ok(intent)
}
pub(crate) fn put_string(env: &mut JNIEnv<'_>, intent: &JObject<'_>, key: &str, value: &str) -> Result<()> {
    let key = env.new_string(key)?;
    let value = env.new_string(value)?;
    env.call_method(intent, "putExtra", "(Ljava/lang/String;Ljava/lang/String;)Landroid/content/Intent;",
        &[(&key).into(), (&value).into()])?;
    Ok(())
}
pub(crate) fn expected_platform_error(env: &mut JNIEnv<'_>) -> bool {
    if !env.exception_check().unwrap_or(false) { return false; }
    let error = env.exception_occurred();
    let _ = env.exception_clear();
    let Ok(error) = error else { return false; };
    if error.is_null() { return false; }
    let error = env.auto_local(error);
    let expected = ["java/lang/SecurityException", "android/content/ActivityNotFoundException",
        "android/app/ForegroundServiceStartNotAllowedException", "android/app/BackgroundServiceStartNotAllowedException"]
        .into_iter().take(if Platform::get().is_ok_and(|p| p.sdk >= 31) { 4 } else { 2 })
        .any(|class| env.is_instance_of(&*error, class).unwrap_or_else(|_| { let _ = env.exception_clear(); false }));
    if !expected { let _ = env.throw(&*error); }
    expected
}
fn open_choices(platform: &Platform, env: &mut JNIEnv<'_>, activity: &JObject<'_>, choices: &[(&str, bool)]) -> Result<bool> {
    for &(action, package) in choices {
        let opened = env.with_local_frame(12, |env| -> Result<bool> {
            let candidate = intent(platform, env, action, package)?;
            if action == "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL" {
                put_string(env, &candidate, "package_name", &platform.package)?;
                put_string(env, &candidate, "packageName", &platform.package)?;
            }
            match env.call_method(activity, "startActivity", "(Landroid/content/Intent;)V", &[(&candidate).into()]) {
                Ok(_) => Ok(true),
                Err(_) if expected_platform_error(env) => Ok(false),
                Err(error) => Err(error.into()),
            }
        })?;
        if opened { return Ok(true); }
    }
    Ok(false)
}
fn open_notification_settings(window: &window::Window, platform: &Platform, env: &mut JNIEnv<'_>,
    channel: Channel) -> Result<bool> {
    let (app, enabled) = notification_availability(platform, env, channel)?;
    let channel_page = app && !enabled;
    let candidate = intent(platform, env, if channel_page { "android.settings.CHANNEL_NOTIFICATION_SETTINGS" }
        else { "android.settings.APP_NOTIFICATION_SETTINGS" }, false)?;
    put_string(env, &candidate, "android.provider.extra.APP_PACKAGE", &platform.package)?;
    if channel_page { put_string(env, &candidate, "android.provider.extra.CHANNEL_ID", channel.id())?; }
    env.call_method(window.activity.as_obj(), "startActivity", "(Landroid/content/Intent;)V", &[(&candidate).into()])?;
    Ok(true)
}

fn launch(window: &window::Window, platform: &Platform, env: &mut JNIEnv<'_>, p: Permission, manual: bool) -> Result<()> {
    let activity = window.activity.as_obj();
    if env.call_method(activity, "isFinishing", "()Z", &[])?.z()?
        || env.call_method(activity, "isDestroyed", "()Z", &[])?.z()? { return Ok(()); }
    let name = runtime_name(platform.sdk, p);
    let bit = 1 << index(p);
    let previously = {
        let mut all = owners();
        let owner = all.entry(window.token).or_default();
        if !owner.resumed || owner.pending.is_some() { return Ok(()); }
        let previously = owner.requested & bit != 0;
        owner.attempted |= bit;
        owner.pending = Some(Pending::Review(p, false));
        previously
    };
    let result = (|| -> Result<bool> {
        let screen = window.ui.lock().unwrap_or_else(|e| e.into_inner()).screen();
        if manual && p == Permission::Notifications && screen == Screen::Settings {
            return open_notification_settings(window, platform, env, Channel::Restart);
        }
        if manual && p == Permission::Recovery && screen == Screen::Settings {
            return open_choices(platform, env, activity, &[(APP_DETAILS, true)]);
        }
        if let Some(name) = name {
            let permission = env.new_string(name)?;
            let review = manual && previously && !env.call_method(activity, "shouldShowRequestPermissionRationale",
                "(Ljava/lang/String;)Z", &[(&permission).into()])?.z()?;
            if review { return open_choices(platform, env, activity, &[(APP_DETAILS, true)]); }
            let code = NEXT_RUNTIME.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
                |next| (next <= RUNTIME_LAST).then_some(next + 1))
                .map_err(|_| Error::Unavailable("Runtime permission request codes exhausted".into()))?;
            {
                let mut all = owners();
                let owner = all.entry(window.token).or_default();
                owner.requested |= bit;
                owner.pending = Some(Pending::Runtime(p, code));
            }
            let permissions = env.new_object_array(1, "java/lang/String", &permission)?;
            env.call_method(activity, "requestPermissions", "([Ljava/lang/String;I)V",
                &[(&permissions).into(), code.into()])?;
            return Ok(true);
        }
        match p {
            Permission::Battery => {
                let choices = [("android.settings.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", true),
                    ("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", true), (APP_DETAILS, true),
                    ("android.settings.IGNORE_BATTERY_OPTIMIZATION_SETTINGS", false),
                    ("android.settings.BATTERY_SAVER_SETTINGS", false)];
                let first = usize::from(battery_available(platform, env)?);
                open_choices(platform, env, activity, &choices[first..])
            }
            Permission::AllFiles if platform.sdk >= 30 => open_choices(platform, env, activity,
                &[("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", true),
                    ("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION", false)]),
            Permission::Overlay => open_choices(platform, env, activity, &[("android.settings.action.MANAGE_OVERLAY_PERMISSION", true)]),
            _ => Ok(false),
        }
    })();
    let result = match result {
        Err(_) if expected_platform_error(env) => Ok(false),
        other => other,
    };
    if !matches!(result, Ok(true)) {
        if let Some(owner) = owners().get_mut(&window.token) {
            if !previously && matches!(owner.pending, Some(Pending::Runtime(permission, _)) if permission == p) {
                owner.requested &= !bit;
            }
            owner.pending = None;
        }
        if matches!(result, Ok(false)) {
            feedback_key(platform, env, if p == Permission::Overlay { "settings_restart_access_failed" } else { "no_app_available" }, true)?;
            schedule(window.token)?;
        }
    }
    result.map(|_| ())
}
fn advance(window: &window::Window, platform: &Platform, env: &mut JNIEnv<'_>) -> Result<()> {
    let grants = publish(window, platform, env)?;
    let flow = window.ui.lock().unwrap_or_else(|e| e.into_inner()).permission_flow();
    let Some(onboard) = flow else { return Ok(()); };
    let attempted = {
        let all = owners();
        let Some(owner) = all.get(&window.token).filter(|o| o.resumed && o.pending.is_none()) else { return Ok(()); };
        owner.attempted
    };
    let next = if onboard {
        ORDER.into_iter().find(|&p| grants.access(p) == Access::Needed && attempted & (1 << index(p)) == 0
            && (p != Permission::AllFiles || grants.recovery != Access::Allowed))
    } else {
        let required = [Permission::Microphone, Permission::LegacyStorage].into_iter()
            .find(|&p| grants.access(p) == Access::Needed);
        // A blocked channel or app notification switch is Settings review, not a
        // missing runtime grant. Don't auto-request an already-granted permission.
        let missing = if required.is_some() { required }
            else if platform.sdk >= 33 && !platform.permission(env, NOTIFICATIONS)? {
                Some(Permission::Notifications)
            } else { None };
        missing.filter(|&p| attempted & (1 << index(p)) == 0)
    };
    if let Some(p) = next { launch(window, platform, env, p, false)?; }
    if onboard && grants.overlay == Access::Needed { reserve_offer(window.token, false)?; }
    Ok(())
}
fn on_window_main(token: i64, work: impl FnOnce(&window::Window, &Platform, &mut JNIEnv<'_>) -> Result<()> + Send + 'static)
    -> Result<()> {
    let platform = Platform::get()?;
    platform.with_env(|env| {
        dispatch::post(&platform, env, 0, move |env| {
            let Some(window) = window::get(token) else { return Ok(()); };
            let platform = Platform::get()?;
            work(&window, &platform, env)
        })?;
        Ok(())
    })
}
fn schedule(token: i64) -> Result<()> { on_window_main(token, advance) }
/// Re-evaluate the automatic flow after startup hydration without changing lifecycle ownership.
pub fn advance_flow(token: i64) -> Result<()> { schedule(token) }
pub fn refresh(token: i64) -> Result<()> {
    on_window_main(token, |window, platform, env| publish(window, platform, env).map(|_| ()))
}
pub fn request_all(token: i64) -> Result<()> {
    on_window_main(token, |window, platform, env| {
        let (screen, flow) = {
            let ui = window.ui.lock().unwrap_or_else(|e| e.into_inner());
            (ui.screen(), ui.permission_flow())
        };
        if flow.is_none() { return Ok(()); }
        if screen == Screen::Home {
            // This is the explicit Allow button, not the resume-time automatic chain.
            let grants = snapshot(platform, env)?;
            if let Some(permission) = [Permission::Microphone, Permission::LegacyStorage]
                .into_iter().find(|&p| grants.access(p) == Access::Needed) {
                return launch(window, platform, env, permission, true);
            }
        }
        advance(window, platform, env)
    })
}
pub fn request(token: i64, p: Permission) -> Result<()> {
    on_window_main(token, move |window, platform, env| {
        if window.ui.lock().unwrap_or_else(|e| e.into_inner()).permission_flow().is_none() { return Ok(()); }
        let (onboard, ready) = onboarding(window);
        if onboard && !ready { return Ok(()); }
        let current = publish(window, platform, env)?;
        if current.access(p) == Access::Needed { launch(window, platform, env, p, true)?; }
        Ok(())
    })
}
fn combine(primary: Result<()>, secondary: Result<()>) -> Result<()> {
    match (primary, secondary) {
        (Err(primary), Err(secondary)) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        (Err(error), _) | (_, Err(error)) => Err(error),
        _ => Ok(()),
    }
}
fn complete_auto_start_review(window: &window::Window, env: &mut JNIEnv<'_>, request: u64, allowed: Result<bool>) -> Result<()> {
    let allowed = bridge::normalize_pending(env, allowed);
    let updated = window.update(env, Update::AutoStartReview { request, allowed: allowed.as_ref().is_ok_and(|value| *value) });
    let updated = bridge::normalize_pending(env, updated);
    if updated.is_err() { remember_auto_start_rejection(window, request); }
    combine(allowed.map(|_| ()), updated)
}
fn remember_auto_start_rejection(window: &window::Window, request: u64) -> bool {
    if !window.ui.lock().unwrap_or_else(|e| e.into_inner()).auto_start_review_current(request) { return false; }
    let mut all = owners();
    let Some(owner) = all.get_mut(&window.token) else { return false; };
    // An ambiguous dispatch error cannot revoke a callback which already launched.
    if matches!(owner.pending, Some(Pending::AutoStartReview(id, _)) if id == request) { return false; }
    owner.auto_start_rejected = Some(request);
    true
}
fn flush_auto_start_rejection(window: &window::Window, env: &mut JNIEnv<'_>) -> Result<()> {
    let request = {
        let mut all = owners();
        let Some(owner) = all.get_mut(&window.token) else { return Ok(()); };
        owner.auto_start_rejected.take().filter(|request|
            !matches!(owner.pending, Some(Pending::AutoStartReview(id, _)) if id == *request))
    };
    request.map_or(Ok(()), |request| complete_auto_start_review(window, env, request, Ok(false)))
}
/// Only the Settings toggle supplies this receipt. Ordinary Overlay review never arms it.
pub fn review_auto_start(token: i64, request: u64) -> Result<()> {
    let dispatched = on_window_main(token, move |window, platform, env| {
        let current = window.ui.lock().unwrap_or_else(|e| e.into_inner()).auto_start_review_current(request);
        if !current { return complete_auto_start_review(window, env, request, Ok(false)); }
        let admitted = {
            let mut all = owners();
            let owner = all.entry(token).or_default();
            if matches!(owner.pending, Some(Pending::AutoStartReview(id, _)) if id == request) { return Ok(()); }
            if !owner.resumed || owner.pending.is_some() { false } else {
                owner.attempted |= 1 << index(Permission::Overlay);
                owner.pending = Some(Pending::AutoStartReview(request, false));
                true
            }
        };
        if !admitted { return complete_auto_start_review(window, env, request, Ok(false)); }
        // None is an accepted external review; Some is an immediate terminal result.
        let result = (|| -> Result<Option<bool>> {
            let activity = window.activity.as_obj();
            if env.call_method(activity, "isFinishing", "()Z", &[])?.z()?
                || env.call_method(activity, "isDestroyed", "()Z", &[])?.z()? { return Ok(Some(false)); }
            if overlay_available(platform, env)? { return Ok(Some(true)); }
            if open_choices(platform, env, activity, &[("android.settings.action.MANAGE_OVERLAY_PERMISSION", true)])? {
                Ok(None)
            } else {
                feedback_key(platform, env, "settings_restart_access_failed", true)?;
                Ok(Some(false))
            }
        })();
        let result = bridge::normalize_pending(env, result);
        if matches!(result, Ok(None)) { return Ok(()); }
        {
            let mut all = owners();
            if let Some(owner) = all.get_mut(&token) {
                if matches!(owner.pending, Some(Pending::AutoStartReview(id, _)) if id == request) { owner.pending = None; }
            }
        }
        let completed = complete_auto_start_review(window, env, request, result.map(|allowed| allowed.unwrap_or(false)));
        combine(completed, schedule(token))
    });
    if dispatched.is_err() {
        if let Some(window) = window::get(token).filter(|window| remember_auto_start_rejection(window, request)) {
            // One immediate retry; if admission still fails, ordinary refresh/resume
            // retains and retries this exact false terminal, not a new platform launch.
            let retry = on_window_main(window.token, |window, _, env| flush_auto_start_rejection(window, env));
            return combine(dispatched, retry);
        }
    }
    dispatched
}
fn invitation_prefs<'a>(platform: &Platform, env: &mut JNIEnv<'a>) -> Result<JObject<'a>> {
    let name = env.new_string(&platform.package)?;
    Ok(env.call_method(platform.context.as_obj(), "getSharedPreferences",
        "(Ljava/lang/String;I)Landroid/content/SharedPreferences;", &[(&name).into(), 0.into()])?.l()?)
}
fn read_invitation() -> Result<()> {
    let platform = Platform::get()?;
    if INVITATION_LOADED.load(Ordering::Acquire)
        || INVITATION_READING.swap(true, Ordering::AcqRel) { return Ok(()); }
    if let Err(error) = std::thread::Builder::new().name("reverb-restart-invitation".into()).spawn(move || {
        let result = platform.with_env(|env| {
            let prefs = invitation_prefs(&platform, env)?;
            let key = env.new_string(INVITATION)?;
            Ok(env.call_method(prefs, "getBoolean", "(Ljava/lang/String;Z)Z", &[(&key).into(), false.into()])?.z()?)
        });
        match result {
            Ok(handled) => {
                if handled { HANDLED.store(true, Ordering::Release); }
                INVITATION_LOADED.store(true, Ordering::Release);
                for window in window::all() { let _ = schedule(window.token); }
            }
            Err(_) => { let _ = platform.with_env(|env| feedback_key(&platform, env, "restart_invitation_read_failed", true)); }
        }
        INVITATION_READING.store(false, Ordering::Release);
    }) {
        INVITATION_READING.store(false, Ordering::Release);
        return Err(error.into());
    }
    Ok(())
}
fn reserve_offer(token: i64, review: bool) -> Result<()> {
    let platform = Platform::get()?;
    if HANDLED.load(Ordering::Acquire) || INVITATION_RESERVED.swap(true, Ordering::AcqRel) { return Ok(()); }
    if HANDLED.load(Ordering::Acquire) {
        INVITATION_RESERVED.store(false, Ordering::Release);
        return Ok(());
    }
    let result = std::thread::Builder::new().name("reverb-restart-decision".into()).spawn(move || {
        let result = platform.with_env(|env| {
            let prefs = invitation_prefs(&platform, env)?;
            let key = env.new_string(INVITATION)?;
            let editor = env.call_method(prefs, "edit", "()Landroid/content/SharedPreferences$Editor;", &[])?.l()?;
            env.call_method(&editor, "putBoolean", "(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;",
                &[(&key).into(), true.into()])?;
            if !env.call_method(editor, "commit", "()Z", &[])?.z()? { return Err(Error::Unavailable("restart invitation commit rejected".into())); }
            HANDLED.store(true, Ordering::Release);
            if review {
                dispatch::post(&platform, env, 0, move |_| {
                    let resumed = owners().get(&token).is_some_and(|o| o.resumed);
                    if resumed && window::get(token).is_some_and(|w|
                        w.ui.lock().unwrap_or_else(|e| e.into_inner()).screen() == Screen::Home) {
                        request(token, Permission::Overlay)?;
                    }
                    Ok(())
                })?;
            }
            Ok(())
        });
        if result.is_err() { let _ = platform.with_env(|env| feedback_key(&platform, env, "restart_invitation_save_failed", true)); }
    });
    if let Err(error) = result {
        INVITATION_RESERVED.store(false, Ordering::Release);
        return Err(error.into());
    }
    for window in window::all() { refresh(window.token)?; }
    Ok(())
}
pub fn restart_offer(token: i64, review: bool) -> Result<()> {
    on_window_main(token, move |window, platform, env| {
        if publish(window, platform, env)?.restart_offer { reserve_offer(token, review)?; }
        Ok(())
    })
}

/// Call after the Window is registered, before its first resumed permission flow.
pub fn restore(token: i64, env: &mut JNIEnv<'_>, saved: &JObject<'_>) -> Result<()> {
    let mut owner = Owner::default();
    if !saved.is_null() {
        for (i, key) in FLAGS.into_iter().enumerate() {
            if bundle_bool(env, saved, key)? || (i == 3 && bundle_bool(env, saved, "notifications_permission_requested")?) {
                owner.requested |= 1 << i;
            }
        }
        let key = env.new_string("native_onboarding_permission_attempts")?;
        owner.attempted = env.call_method(saved, "getInt", "(Ljava/lang/String;)I", &[(&key).into()])?.i()? | owner.requested;
        let key = env.new_string("native_onboarding_permission_pending")?;
        let raw = env.call_method(saved, "getString", "(Ljava/lang/String;)Ljava/lang/String;", &[(&key).into()])?.l()?;
        let pending = if raw.is_null() { None } else { match bridge::string(env, raw)?.as_str() {
            "MICROPHONE" => Some(Permission::Microphone), "STORAGE" => Some(Permission::LegacyStorage),
            "RECOVERY" => Some(Permission::Recovery), "NOTIFICATIONS" => Some(Permission::Notifications),
            "BATTERY" => Some(Permission::Battery), "ALL_FILES" => Some(Permission::AllFiles), "OVERLAY" => Some(Permission::Overlay), _ => None,
        }};
        owner.pending = if let Some(p) = pending {
            owner.attempted |= 1 << index(p);
            let battery = p == Permission::Battery;
            if battery || bundle_bool(env, saved, "native_onboarding_permission_settings_review")? {
                Some(Pending::Review(p, bundle_bool(env, saved, if battery { "native_onboarding_battery_left_foreground" }
                    else { "native_onboarding_permission_settings_left_foreground" })?))
            } else {
                let key = env.new_string(RUNTIME_CODE)?;
                let code = env.call_method(saved, "getInt", "(Ljava/lang/String;)I", &[(&key).into()])?.i()?;
                // Legacy ActivityResultRegistry callbacks cannot satisfy this Rust admission.
                if (RUNTIME_FIRST..=RUNTIME_LAST).contains(&code) && runtime_name(Platform::get()?.sdk, p).is_some() {
                    NEXT_RUNTIME.fetch_max(code + 1, Ordering::Relaxed);
                    Some(Pending::Runtime(p, code))
                } else { None }
            }
        } else { None };
    }
    owners().insert(token, owner);
    Ok(())
}
fn bundle_bool(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, key: &str) -> Result<bool> {
    let key = env.new_string(key)?;
    Ok(env.call_method(bundle, "getBoolean", "(Ljava/lang/String;)Z", &[(&key).into()])?.z()?)
}
fn put_bool(env: &mut JNIEnv<'_>, bundle: &JObject<'_>, key: &str, value: bool) -> Result<()> {
    let key = env.new_string(key)?;
    env.call_method(bundle, "putBoolean", "(Ljava/lang/String;Z)V", &[(&key).into(), value.into()])?;
    Ok(())
}
pub fn save(token: i64, env: &mut JNIEnv<'_>, out: &JObject<'_>) -> Result<()> {
    let (attempted, requested, pending) = owners().get(&token).map_or((0, 0, None), |o| (o.attempted, o.requested, o.pending));
    for (i, key) in FLAGS.into_iter().enumerate() { put_bool(env, out, key, requested & (1 << i) != 0)?; }
    let key = env.new_string("native_onboarding_permission_attempts")?;
    env.call_method(out, "putInt", "(Ljava/lang/String;I)V", &[(&key).into(), attempted.into()])?;
    let code = match pending { Some(Pending::Runtime(_, code)) => code, _ => 0 };
    let key = env.new_string(RUNTIME_CODE)?;
    env.call_method(out, "putInt", "(Ljava/lang/String;I)V", &[(&key).into(), code.into()])?;
    if let Some(pending) = pending {
        let (p, review, left) = match pending {
            Pending::Runtime(p, _) => (p, false, false), Pending::Review(p, left) => (p, true, left),
            // Recreated UI has no toggle receipt: retain only ordinary review ownership.
            Pending::AutoStartReview(_, left) => (Permission::Overlay, true, left),
        };
        let name = ["MICROPHONE", "STORAGE", "RECOVERY", "NOTIFICATIONS", "BATTERY", "ALL_FILES", "OVERLAY"][index(p)];
        let key = env.new_string("native_onboarding_permission_pending")?;
        let name = env.new_string(name)?;
        env.call_method(out, "putString", "(Ljava/lang/String;Ljava/lang/String;)V", &[(&key).into(), (&name).into()])?;
        put_bool(env, out, "native_onboarding_permission_settings_review", review && p != Permission::Battery)?;
        put_bool(env, out, "native_onboarding_permission_settings_left_foreground", left && p != Permission::Battery)?;
        put_bool(env, out, "native_onboarding_battery_left_foreground", left && p == Permission::Battery)?;
    }
    Ok(())
}
pub fn resumed(token: i64) -> Result<()> {
    let completed = {
        let mut all = owners();
        let owner = all.entry(token).or_default();
        owner.resumed = true;
        match owner.pending {
            Some(Pending::AutoStartReview(request, true)) => Some(request),
            Some(Pending::Review(_, true)) => { owner.pending = None; None }
            _ => None,
        }
    };
    // Window refreshes the real scene lifecycle after this callback. Deliver on main
    // afterward; the UI consumes only its matching receipt, including denied/error.
    let completion = completed.map_or(Ok(()), |request| on_window_main(token, move |window, platform, env| {
        {
            let mut all = owners();
            let Some(owner) = all.get_mut(&token) else { return Ok(()); };
            if owner.pending != Some(Pending::AutoStartReview(request, true)) { return Ok(()); }
            owner.pending = None;
        }
        let allowed = overlay_available(platform, env);
        complete_auto_start_review(window, env, request, allowed)
    }));
    combine(combine(completion, read_invitation()), schedule(token))
}
pub fn paused(token: i64) {
    if let Some(owner) = owners().get_mut(&token) {
        owner.resumed = false;
        // Resample after external changes, but retain a result delivered while paused
        // through its ensuing resume and automatic permission progression.
        owner.notification_result = None;
        owner.pending = match owner.pending {
            Some(Pending::Review(p, _)) => Some(Pending::Review(p, true)),
            Some(Pending::AutoStartReview(request, _)) => Some(Pending::AutoStartReview(request, true)),
            pending => pending,
        };
    }
}
pub fn destroyed(token: i64) { owners().remove(&token); }

fn for_activity(env: &mut JNIEnv<'_>, activity: &JObject<'_>) -> Result<Option<i64>> {
    for window in window::all() {
        if env.is_same_object(window.activity.as_obj(), activity)? { return Ok(Some(window.token)); }
    }
    Ok(None)
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onActivityResult(
    mut env: JNIEnv<'_>, activity: JObject<'_>, code: jint, status: jint, data: JObject<'_>,
) {
    crate::entry(&mut env, "activity result", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onActivityResult", "(IILandroid/content/Intent;)V",
            &[jvalue { i: code }, jvalue { i: status }, jvalue { l: data.as_raw() }])?; }
        // Accepted consent belongs to the process prompt, not a surviving Window.
        // Activity.RESULT_OK is -1; PackageManager.PERMISSION_GRANTED (0) is unrelated.
        if crate::library::consent_result(code, status == -1)? { return Ok(()); }
        if code != crate::settings::DIRECTORY_REQUEST_CODE { return Ok(()); }
        let Some(token) = for_activity(env, &activity)? else { return Ok(()); };
        if let Some(settings) = crate::application::settings_controller() {
            settings.on_activity_result(token, env, code, status, &data)?;
        }
        Ok(())
    });
}
#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_MainActivity_onRequestPermissionsResult(
    mut env: JNIEnv<'_>, activity: JObject<'_>, code: jint, names: JObject<'_>, grants: JObject<'_>,
) {
    crate::entry(&mut env, "permission result", |env| {
        unsafe { bridge::super_void(env, &activity, "android/app/Activity", "onRequestPermissionsResult", "(I[Ljava/lang/String;[I)V",
            &[jvalue { i: code }, jvalue { l: names.as_raw() }, jvalue { l: grants.as_raw() }])?; }
        if !(RUNTIME_FIRST..=RUNTIME_LAST).contains(&code) { return Ok(()); }
        let Some(token) = for_activity(env, &activity)? else { return Ok(()); };
        let p = {
            let all = owners();
            let Some(owner) = all.get(&token) else { return Ok(()); };
            let Some(Pending::Runtime(p, expected)) = owner.pending else { return Ok(()); };
            if code != expected { return Ok(()); }
            p
        };
        let platform = Platform::get()?;
        let Some(expected_name) = runtime_name(platform.sdk, p) else { return Ok(()); };
        if names.is_null() || grants.is_null() { return Ok(()); }
        let names = JObjectArray::from(names);
        let grants = JIntArray::from(grants);
        let name_count = env.get_array_length(&names)?;
        let grant_count = env.get_array_length(&grants)?;
        let granted = if name_count == 0 && grant_count == 0 {
            false // Android cancellation/interruption is terminal for this exact request.
        } else {
            if name_count != 1 || grant_count > 1 { return Ok(()); }
            let name = env.get_object_array_element(&names, 0)?;
            if name.is_null() || bridge::string(env, name)? != expected_name { return Ok(()); }
            let mut result = [-1];
            if grant_count == 1 { env.get_int_array_region(&grants, 0, &mut result)?; }
            result[0] == 0 // PackageManager.PERMISSION_GRANTED, not Activity.RESULT_OK.
        };
        {
            let mut all = owners();
            let Some(owner) = all.get_mut(&token) else { return Ok(()); };
            if owner.pending != Some(Pending::Runtime(p, code)) { return Ok(()); }
            owner.pending = None;
            if p == Permission::Notifications { owner.notification_result = Some(granted); }
        }
        let next = schedule(token);
        let published = window::get(token).map_or(Ok(()), |window| publish(&window, &platform, env).map(|_| ()));
        if p == Permission::Recovery {
            if granted || snapshot(&platform, env)?.recovery == Access::Allowed {
                feedback_key(&platform, env, "recording_recovery_enabled", false)?;
            }
        }
        published.and(next)
    });
}

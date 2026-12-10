//! Activity-owned saved-recording requests. A claim identifies one delivery
//! generation; it is never catalog, descriptor, consent or playback authority.
use crate::{bridge::{self, Error, Result}, notification_request::SavedRecordingRequest, window};
use jni::{JNIEnv, objects::JObject};
use std::{collections::{btree_map::Entry, BTreeMap}, sync::{Arc, Mutex, OnceLock}, thread::{self, ThreadId}};

const SAVED: &str = "native_saved_recording_playback_request";

#[derive(Clone, Copy, PartialEq, Eq)]
struct Host { resumed: bool, foreground: bool, main_ready: bool }
impl Host {
    fn sample(window: &window::Window) -> Self {
        Self {
            resumed: window.is_resumed(),
            foreground: window.accepts_input(),
            main_ready: window.ui.lock().unwrap_or_else(|e| e.into_inner()).saved_recording_route_ready(),
        }
    }
    // Forwarding to Library follows Activity RESUMED, not input focus. Library
    // independently requires an actually visible/focused host before playing.
    fn can_forward(self) -> bool { self.resumed && self.main_ready }
}

struct Route {
    main_thread: ThreadId,
    request: Option<Arc<SavedRecordingRequest>>,
    epoch: u64,
    exhausted: bool,
    submitted: bool,
    host: Option<Host>,
}
impl Route {
    fn advance(&mut self) -> Result<()> {
        self.submitted = false;
        let Some(next) = self.epoch.checked_add(1).filter(|_| !self.exhausted) else {
            self.exhausted = true;
            return Err(Error::Unavailable("Saved-recording route generations exhausted".into()));
        };
        self.epoch = next;
        Ok(())
    }
    fn matches(&self, claim: &Claim) -> bool {
        !self.exhausted && self.epoch == claim.epoch && self.request.as_ref()
            .is_some_and(|request| request.token == claim.request.token && Arc::ptr_eq(request, &claim.request))
    }
}
static ROUTES: OnceLock<Mutex<BTreeMap<i64, Route>>> = OnceLock::new();
fn routes() -> &'static Mutex<BTreeMap<i64, Route>> {
    ROUTES.get_or_init(|| Mutex::new(BTreeMap::new()))
}

/// Opaque, cloneable worker envelope. Neither a caller nor saved state can mint
/// an epoch. Retaining this value does not retain an Activity or a JNI reference.
#[derive(Clone)]
pub(crate) struct Claim {
    window: i64,
    request: Arc<SavedRecordingRequest>,
    epoch: u64,
}
impl Claim {
    pub(crate) fn window(&self) -> i64 { self.window }
    pub(crate) fn request(&self) -> &SavedRecordingRequest { &self.request }

    /// Recheck on both worker admission and main-thread receipt. A claim admitted
    /// without focus can navigate, but never authorizes playback; a later focus
    /// edge requires a new generation and a new Library scan.
    pub(crate) fn current(&self) -> bool {
        let Some(window) = window::get(self.window) else { return false; };
        let host = Host::sample(&window);
        if !host.can_forward() { return false; }
        routes().lock().unwrap_or_else(|e| e.into_inner()).get(&self.window)
            .is_some_and(|route| route.submitted && route.host == Some(host) && route.matches(self))
    }

    /// Only the exact main-thread terminal receipt clears the envelope, in the
    /// same callback as final host/proof checks and playback admission. Worker
    /// current() is advisory; a worker may never acknowledge a route. Queue
    /// admission, temporary unavailability and stale completions do not finish.
    pub(crate) fn finish(&self) -> bool {
        let thread = thread::current().id();
        if !routes().lock().unwrap_or_else(|e| e.into_inner()).get(&self.window)
            .is_some_and(|route| route.main_thread == thread) { return false; }
        if !window::get(self.window).is_some_and(|window| window.accepts_input()) || !self.current() { return false; }
        let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
        let Some(route) = owners.get_mut(&self.window)
            .filter(|route| route.main_thread == thread && route.submitted && route.matches(self)) else {
            return false;
        };
        route.request = None;
        route.submitted = false;
        true
    }

    /// A matching mutation revokes this scan envelope, not a newer request.
    /// The Library owner delivers its normal main-thread scene/refresh update
    /// after settlement; scene_changed then forwards a fresh claim.
    pub(crate) fn invalidate(&self) -> Result<bool> {
        let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
        let Some(route) = owners.get_mut(&self.window).filter(|route| route.matches(self)) else {
            return Ok(false);
        };
        route.advance()?;
        Ok(true)
    }
}

// A corrupt saved envelope is treated as present-but-empty. It must never
// resurrect an already consumed launch Intent. Unexpected VM failures propagate.
fn saved_request(env: &mut JNIEnv<'_>, saved: &JObject<'_>) -> Result<Option<Option<SavedRecordingRequest>>> {
    if saved.is_null() { return Ok(None); }
    let result = bridge::rust_frame(env, 12, |env| {
        let key = env.new_string(SAVED)?;
        if !env.call_method(saved, "containsKey", "(Ljava/lang/String;)Z", &[(&key).into()])?.z()? {
            return Ok(None);
        }
        let value = env.call_method(saved, "get", "(Ljava/lang/String;)Ljava/lang/Object;", &[(&key).into()])?.l()?;
        SavedRecordingRequest::from_bundle(env, &value).map(Some)
    });
    let Some(thrown) = bridge::take_exception(env)? else { return result; };
    for class in ["android/os/BadParcelableException", "java/lang/ClassCastException"] {
        match env.is_instance_of(&*thrown, class) {
            Ok(true) => return Ok(Some(None)),
            Ok(false) => {},
            Err(_) => { let _ = env.exception_clear(); break; },
        }
    }
    let primary = result.err().unwrap_or_else(|| jni::errors::Error::JavaException.into());
    match env.throw(&*thrown) {
        Ok(()) => Err(primary),
        Err(secondary) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary.into()) }),
    }
}

/// Called once after window-token registration, before lifecycle delivery.
pub(crate) fn restore(env: &mut JNIEnv<'_>, token: i64, saved: &JObject<'_>, intent: &JObject<'_>) -> Result<()> {
    let request = match saved_request(env, saved)? {
        Some(request) => request,
        None => SavedRecordingRequest::consume(env, intent)?,
    };
    if window::get(token).is_none() { return Ok(()); }
    let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
    match owners.entry(token) {
        Entry::Vacant(entry) => { entry.insert(Route {
            main_thread: thread::current().id(), request: request.map(Arc::new),
            epoch: 1, exhausted: false, submitted: false, host: None,
        }); Ok(()) },
        Entry::Occupied(_) => Err(Error::Invalid("Saved-recording route already restored".into())),
    }
}

/// Window owns nonvirtual super.onNewIntent and setIntent before this call.
/// Invalid/unrelated Intents do not erase an existing valid pending request.
pub(crate) fn accept_new(env: &mut JNIEnv<'_>, token: i64, intent: &JObject<'_>) -> Result<()> {
    let Some(request) = SavedRecordingRequest::consume(env, intent)? else { return Ok(()); };
    {
        let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
        let Some(route) = owners.get_mut(&token) else { return Ok(()); };
        if !route.request.as_ref().is_some_and(|pending| pending.token == request.token) {
            route.advance()?;
            route.request = Some(Arc::new(request));
        }
    }
    scene_changed(env, token)
}

/// Write the key even when empty: explicit null suppresses launch-Intent replay.
/// Serialize only the request, never a claim, foreground state or physical proof.
pub(crate) fn save(env: &mut JNIEnv<'_>, token: i64, out: &JObject<'_>) -> Result<()> {
    let request = routes().lock().unwrap_or_else(|e| e.into_inner()).get(&token)
        .and_then(|route| route.request.clone());
    bridge::rust_frame(env, 12, |env| {
        let key = env.new_string(SAVED)?;
        let value = match request { Some(request) => request.to_bundle(env)?, None => JObject::null() };
        env.call_method(out, "putBundle", "(Ljava/lang/String;Landroid/os/Bundle;)V", &[(&key).into(), (&value).into()])?;
        Ok(())
    })
}

pub(crate) fn resumed(env: &mut JNIEnv<'_>, token: i64) -> Result<()> { scene_changed(env, token) }

/// Call after every effective lifecycle/focus/visibility edge, including pause
/// when no View is available. Losing eligibility keeps the pending envelope.
pub(crate) fn host_changed(env: &mut JNIEnv<'_>, token: i64) -> Result<()> { scene_changed(env, token) }

/// Main-thread hook after scene dispatch, outside the UI mutex. This also retries
/// a rejected queue handoff on the next normal lifecycle/readiness/scene event;
/// Library owns its existing IO, consent and refresh scheduling, not this helper.
pub(crate) fn scene_changed(_env: &mut JNIEnv<'_>, token: i64) -> Result<()> {
    if !routes().lock().unwrap_or_else(|e| e.into_inner()).get(&token)
        .is_some_and(|route| route.request.is_some()) { return Ok(()); }
    let Some(window) = window::get(token) else { detach(token); return Ok(()); };
    let host = Host::sample(&window);
    let claim = {
        let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
        let Some(route) = owners.get_mut(&token) else { return Ok(()); };
        if route.host.is_some_and(|previous| previous != host) {
            // Invalidate on regain too: a scan admitted while unfocused is not
            // fresh foreground proof when that window later becomes focused.
            route.advance()?;
        }
        route.host = Some(host);
        if !host.can_forward() || route.submitted || route.exhausted { return Ok(()); }
        let Some(request) = route.request.clone() else { return Ok(()); };
        route.submitted = true; // Set before dispatch: synchronous reentry dedups.
        Claim { window: token, request, epoch: route.epoch }
    };
    if let Err(error) = crate::library::submit_saved_playback(claim.clone()) {
        let mut owners = routes().lock().unwrap_or_else(|e| e.into_inner());
        if let Some(route) = owners.get_mut(&token).filter(|route| route.matches(&claim)) {
            // Err means no Library ownership was accepted. Retain for the next
            // normal readiness event and revoke any accidentally retained copy.
            if let Err(secondary) = route.advance() {
                return Err(Error::Secondary { primary: Box::new(error), secondary: Box::new(secondary) });
            }
        }
        return Err(error);
    }
    Ok(())
}

/// Window tokens never repeat. Removing only this incarnation cannot revoke an
/// accepted process-owned recording command or a replacement Activity's route.
pub(crate) fn detach(token: i64) { routes().lock().unwrap_or_else(|e| e.into_inner()).remove(&token); }

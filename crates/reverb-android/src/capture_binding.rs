//! STARTED Capture clients. Binding never grants foreground-service or microphone authority.
use crate::{application, bridge::{self, Error, Result}, dispatch, platform::Platform, service};
use jni::{JNIEnv, objects::{GlobalRef, JObject}};
use std::{collections::BTreeMap, sync::{Mutex, MutexGuard, OnceLock}};

const INITIAL_FALLBACK_MS: u64 = 250;
const AUTO_CREATE: i32 = 1;

/// Generation zero means no STARTED client. Otherwise every connection transition
/// gets a fresh generation, including a reconnect of the same Android connection.
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub struct BindingStatus { pub generation: u64, pub instance: Option<u64> }

struct Client {
    started: i64,
    status: BindingStatus,
    connection: Option<(i64, GlobalRef)>,
    fallback: Option<i64>,
    attempted: bool,
    retried: bool,
}

#[derive(Default)]
struct Registry { next: i64, clients: BTreeMap<i64, Client> }

impl Registry {
    fn allocate(&mut self) -> Result<i64> {
        self.next = self.next.checked_add(1).ok_or_else(|| Error::Unavailable("Capture binding identities exhausted".into()))?;
        Ok(self.next)
    }

    fn window(&self, token: i64) -> Option<i64> {
        self.clients.iter().find_map(|(&window, client)| {
            client.connection.as_ref().filter(|(id, _)| *id == token).map(|_| window)
        })
    }
}

fn registry() -> MutexGuard<'static, Registry> {
    static REGISTRY: OnceLock<Mutex<Registry>> = OnceLock::new();
    REGISTRY.get_or_init(Mutex::default).lock().unwrap_or_else(|e| e.into_inner())
}

pub fn status(window: i64) -> BindingStatus {
    registry().clients.get(&window).map(|client| client.status).unwrap_or_default()
}

/// Main looper only. Retire before unbinding so queued Android callbacks cannot
/// restore leases; a successor START owns a different token even on the same window.
pub fn set_enabled(env: &mut JNIEnv<'_>, window: i64, enabled: bool) -> Result<()> {
    if !enabled {
        let client = registry().clients.remove(&window);
        let Some(client) = client else { return Ok(()); };
        if let Some(fallback) = client.fallback { dispatch::cancel(fallback); }
        let notification = application::capture_binding_changed(window, BindingStatus::default());
        if let Some((_, connection)) = client.connection { unbind(env, &connection)?; }
        return notification;
    }
    let started = {
        let mut state = registry();
        if state.clients.contains_key(&window) { return Ok(()); }
        let started = state.allocate()?;
        state.clients.insert(window, Client {
            started, status: BindingStatus { generation: started as u64, instance: None },
            connection: None, fallback: None, attempted: false, retried: false,
        });
        started
    };
    // Usually the first draw wins. An occluded window may never draw, so use an
    // independent main-looper deadline (not a delayed callback owned by its View).
    if let Err(error) = arm_fallback(env, window, started) {
        let message = bridge::describe_failure(env, "schedule capture binding", &error);
        bridge::log(env, 5, &message);
        return bind(env, window, started);
    }
    Ok(())
}

pub fn first_frame(env: &mut JNIEnv<'_>, window: i64) -> Result<()> {
    let started = registry().clients.get(&window).filter(|client| !client.attempted).map(|client| client.started);
    if let Some(started) = started { bind(env, window, started)?; }
    Ok(())
}

fn arm_fallback(env: &mut JNIEnv<'_>, window: i64, started: i64) -> Result<()> {
    let platform = Platform::get()?;
    let timer = dispatch::post(&platform, env, INITIAL_FALLBACK_MS, move |env| bind(env, window, started))?;
    let mut state = registry();
    if let Some(client) = state.clients.get_mut(&window).filter(|c| c.started == started && !c.attempted) {
        client.fallback = Some(timer);
    } else {
        drop(state);
        dispatch::cancel(timer);
    }
    Ok(())
}

fn bind(env: &mut JNIEnv<'_>, window: i64, started: i64) -> Result<()> {
    let (token, timer) = {
        let mut state = registry();
        if !state.clients.get(&window).is_some_and(|c| c.started == started && !c.attempted) { return Ok(()); }
        let token = state.allocate()?;
        let client = state.clients.get_mut(&window).expect("current Capture client");
        client.attempted = true;
        (token, client.fallback.take())
    };
    if let Some(timer) = timer { dispatch::cancel(timer); }
    let prepared = (|| -> Result<_> {
        let platform = Platform::get()?;
        let intent = platform.intent(env, "app.smallthingz.reverb.ReverbService", None)?;
        let class = platform.class(env, "app.smallthingz.reverb.NativeCaptureConnection")?;
        let object = env.new_object(class, "(J)V", &[token.into()])?;
        let connection = bridge::global(env, &object)?;
        Ok((platform, intent, object, connection))
    })();
    let (platform, intent, object, connection) = match prepared {
        Ok(prepared) => prepared,
        Err(error) => {
            let _ = application::capture_binding_changed(window, status(window));
            return Err(error);
        }
    };
    {
        let mut state = registry();
        let Some(client) = state.clients.get_mut(&window).filter(|c| c.started == started) else { return Ok(()); };
        client.connection = Some((token, connection.clone()));
    }
    let result = env.call_method(platform.context.as_obj(), "bindService",
        "(Landroid/content/Intent;Landroid/content/ServiceConnection;I)Z",
        &[(&intent).into(), (&object).into(), AUTO_CREATE.into()]).and_then(|value| value.z());
    if matches!(result, Ok(true)) { return Ok(()); }
    if let Err(error) = result {
        let message = bridge::describe_failure(env, "bind Capture service", &error.into());
        bridge::log(env, 5, &message);
    }
    // bindService can reject after creating a framework dispatcher. Retire the
    // token first, then give Android a chance to release that exact dispatcher.
    terminal(env, token, false, true)
}

fn unbind(env: &mut JNIEnv<'_>, connection: &GlobalRef) -> Result<()> {
    let platform = Platform::get()?;
    env.call_method(platform.context.as_obj(), "unbindService",
        "(Landroid/content/ServiceConnection;)V", &[connection.as_obj().into()])?;
    Ok(())
}

fn change(token: i64, instance: Option<u64>) -> Result<()> {
    let (window, status) = {
        let mut state = registry();
        let Some(window) = state.window(token) else { return Ok(()); };
        if state.clients[&window].status.instance == instance && instance.is_some() { return Ok(()); }
        let generation = state.allocate()? as u64;
        let status = BindingStatus { generation, instance };
        state.clients.get_mut(&window).expect("current Capture client").status = status;
        (window, status)
    };
    application::capture_binding_changed(window, status)
}

fn terminal(env: &mut JNIEnv<'_>, token: i64, rebind: bool, rejected: bool) -> Result<()> {
    let (window, started, status, connection, retry) = {
        let mut state = registry();
        let Some(window) = state.window(token) else { return Ok(()); };
        let generation = state.allocate()? as u64;
        let client = state.clients.get_mut(&window).expect("current Capture client");
        client.status = BindingStatus { generation, instance: None };
        let retry = rebind && !client.retried;
        client.retried |= retry;
        client.attempted = true;
        (window, client.started, client.status, client.connection.take(), retry)
    };
    let notification = application::capture_binding_changed(window, status);
    let cleanup = connection.map_or(Ok(()), |(_, connection)| unbind(env, &connection)).map_err(|error| {
        Error::Unavailable(bridge::describe_failure(env, "release Capture connection", &error))
    });
    let retry = if retry && cleanup.is_ok() {
        if let Some(client) = registry().clients.get_mut(&window).filter(|c| c.started == started) {
            client.attempted = false;
        }
        arm_fallback(env, window, started)
    } else { Ok(()) };
    notification?;
    if rejected {
        if let Err(error) = cleanup { bridge::log(env, 5, &error.to_string()); }
    } else { cleanup?; }
    retry
}

fn callback(env: &mut JNIEnv<'_>, object: &JObject<'_>) -> Result<i64> {
    Ok(env.get_field(object, "token", "J")?.j()?)
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCaptureConnection_onServiceConnected(mut env: JNIEnv<'_>, object: JObject<'_>, _component: JObject<'_>, binder: JObject<'_>) {
    crate::entry(&mut env, "Capture service connected", |env| {
        let token = callback(env, &object)?;
        let was_connected = {
            let state = registry();
            let Some(window) = state.window(token) else { return Ok(()); };
            state.clients[&window].status.instance.is_some()
        };
        let instance = service::instance_for_binder(env, &binder)?;
        // A bad Connected callback cannot revoke an already validated connection.
        // A genuine disconnect/retirement has its own callback and generation.
        if instance.is_some() || !was_connected { change(token, instance)?; }
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCaptureConnection_onServiceDisconnected(mut env: JNIEnv<'_>, object: JObject<'_>, _component: JObject<'_>) {
    crate::entry(&mut env, "Capture service disconnected", |env| change(callback(env, &object)?, None));
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCaptureConnection_onBindingDied(mut env: JNIEnv<'_>, object: JObject<'_>, _component: JObject<'_>) {
    crate::entry(&mut env, "Capture binding died", |env| {
        let token = callback(env, &object)?;
        terminal(env, token, true, false)
    });
}

#[no_mangle]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCaptureConnection_onNullBinding(mut env: JNIEnv<'_>, object: JObject<'_>, _component: JObject<'_>) {
    crate::entry(&mut env, "Capture service has no binder", |env| {
        let token = callback(env, &object)?;
        terminal(env, token, false, false)
    });
}

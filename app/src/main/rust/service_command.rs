//! Android started-service commands. Intent extras, permission checks and
//! foreground calls stay at the platform boundary; all routes are exclusive.
use crate::jni::{Env, Object};

fn command(action: &[u8], debug: bool) -> i32 {
    match action.strip_prefix(b"app.smallthingz.reverb.") {
        Some(b"QUICK_SAVE") => 1,
        Some(b"RECOMPRESS") => 2,
        Some(b"UI_CAPTURE_KEEPALIVE") => 3,
        Some(b"APPLY_SETTINGS") => 4,
        Some(b"SETTINGS_RUNTIME_KEEPALIVE") => 5,
        Some(b"EXPORT_KEEPALIVE") => 6,
        Some(b"BUFFER_CLEAR_KEEPALIVE") => 7,
        Some(b"RETENTION_MAINTENANCE_KEEPALIVE") => 8,
        Some(b"QUICK_TILE_COMMAND") => 9,
        Some(b"debug.ENABLE_LISTENING") if debug => 10,
        Some(s) if debug && s.starts_with(b"debug.") => 11,
        _ => 0, // includes null-intent Android sticky restart
    }
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_start"]
unsafe extern "system" fn start(env: Env, _: Object, action: Object, debug: u8) -> i32 {
    if action.is_null() {
        return 0;
    }
    let j = &**env;
    // Longer than every exact action; preserve debug prefix routing for
    // arbitrarily long unknown actions. Non-ASCII units must never alias ASCII.
    let mut units = [0u16; 64];
    let mut ascii = [0u8; 64];
    let count = (j.get_string_length)(env, action).min(64);
    if count <= 0 {
        return 0;
    }
    (j.get_string_region)(env, action, 0, count, units.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return 0;
    }
    for i in 0..count as usize {
        ascii[i] = units[i].min(255) as u8;
    }
    command(&ascii[..count as usize], debug != 0)
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_timeout"]
extern "system" fn timeout(_: Env, _: Object, listening: u8, enabled: u8, sync: u8) -> i32 {
    // Only an active, durably enabled capture can yield its live epochs.
    // A data-sync timeout also retires save/clear/retention work.
    i32::from(listening != 0 && enabled != 0) | (i32::from(sync != 0) << 1)
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_status"]
extern "system" fn status(
    _: Env,
    _: Object,
    previous: i32,
    supported: u8,
    owner: u8,
    silenced: i32,
) -> i32 {
    let next = match (supported != 0, owner != 0, silenced) {
        (false, _, _) | (true, true, 0) => 1, // pre-Q or confirmed recording
        (true, true, 1) => 2,                 // confirmed unavailable
        _ => 3, // unknown or stale owner: never imply a healthy microphone
    };
    if previous == next {
        0
    } else {
        next
    }
}

// A pending binder read asks for a fresh sample when storage becomes ready.
// A queued sample is valid only in its original capture and export epochs.
// Check those epochs before taking the potentially contended export lock.
#[export_name = "Java_app_smallthingz_reverb_ServiceWire_delivery"]
extern "system" fn delivery(
    _: Env,
    _: Object,
    retiring: u8,
    ready: u8,
    pending: u8,
    sampled_command: i64,
    live_command: i64,
    sampled_export: i64,
    live_export: i64,
) -> i32 {
    match (retiring != 0, ready != 0, pending != 0) {
        (true, _, _) | (_, false, false) => 0, // unavailable
        (false, false, true) => 1,             // awaiting storage
        _ if sampled_command != live_command || sampled_export != live_export => 2,
        _ => 3, // current, subject to the final UI-blocking owner check
    }
}

// Each set bit means the JVM's exact type and nullable message match the
// previous pair. A shorter chain still retires its stale suffix. Return a
// string offset for the first replacement, or -1 for an unchanged episode.
#[export_name = "Java_app_smallthingz_reverb_ServiceWire_failureSuffix"]
extern "system" fn failure_suffix(_: Env, _: Object, previous: i32, depth: i32, equal: u32) -> i32 {
    let shared = previous.min(depth).min(equal.trailing_ones() as i32);
    if shared == previous && shared == depth {
        -1
    } else {
        shared * 2
    }
}

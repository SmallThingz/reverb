//! Android started-service commands. Intent extras, permission checks and
//! foreground calls stay at the platform boundary; all routes are exclusive.
use crate::jni::{Env, Object};

// Row index + 1 is the existing command code. Store names once with no
// per-entry pointer table or duplicate UTF-16/ASCII copy on the JNI stack.
const STARTED_ACTIONS: &[u8] = b"QUICK_SAVE\0RECOMPRESS\0UI_CAPTURE_KEEPALIVE\0APPLY_SETTINGS\0\
    SETTINGS_RUNTIME_KEEPALIVE\0EXPORT_KEEPALIVE\0BUFFER_CLEAR_KEEPALIVE\0\
    RETENTION_MAINTENANCE_KEEPALIVE\0QUICK_TILE_COMMAND";

fn command(action: &[u16], debug: bool) -> i32 {
    use crate::utf16::equal_ascii;
    let prefix = b"app.smallthingz.reverb.";
    let Some((head, action)) = action.split_at_checked(prefix.len()) else { return 0; };
    if !equal_ascii(head, prefix) { return 0; }
    if let Some(row) = STARTED_ACTIONS.split(|&byte| byte == 0).position(|name| equal_ascii(action, name)) {
        return row as i32 + 1;
    }
    if debug {
        if equal_ascii(action, b"debug.ENABLE_LISTENING") {
            return 10;
        }
        if action.get(..6).is_some_and(|prefix| equal_ascii(prefix, b"debug.")) {
            return 11;
        }
    }
    0 // includes null-intent Android sticky restart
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
    let count = (j.get_string_length)(env, action).min(64);
    if count <= 0 {
        return 0;
    }
    (j.get_string_region)(env, action, 0, count, units.as_mut_ptr());
    if (j.exception_check)(env) != 0 {
        return 0;
    }
    command(&units[..count as usize], debug != 0)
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

// Ordinals match ServiceWire. Each invocation owns its transaction on the
// stack. A missing result means an exception is pending: issue no more calls.
#[repr(i32)]
pub(crate) enum Start {
    Save,
    Recompress,
    RememberId,
    ReleaseId,
    Apply,
    SettingsActive,
    ForegroundExport,
    ExportActive,
    ClearActive,
    RetentionActive,
    Tile,
    DebugEnabled,
    Enable,
    Debug,
    AdmitMic,
    PromoteMic,
    PostMic,
    Settle,
    Sticky,
}

pub(crate) fn dispatch_start(command: i32, effect: impl Fn(Start) -> Option<bool>) -> Option<bool> {
    use Start::*;
    match command {
        0 | 10 => {
            if command == 10 && effect(DebugEnabled)? {
                effect(Enable)?;
            }
            effect(RememberId)?;
            if !effect(AdmitMic)? {
                effect(Settle)?;
                return Some(false);
            }
            // Android refusal already posted the failed attempt to the audio
            // owner. Only a refused enqueue of a successful start settles here.
            if !effect(PromoteMic)? {
                return Some(false);
            }
            if !effect(PostMic)? {
                effect(Settle)?;
                return Some(false);
            }
            effect(Debug)?;
            return Some(true);
        }
        1 => {
            effect(Save)?;
        }
        2 => {
            effect(Recompress)?;
        }
        3 | 9 => {
            effect(RememberId)?;
            if command == 3 || !effect(Tile)? {
                effect(ReleaseId)?;
            }
        }
        4..=8 => {
            let owner = match command {
                4 => Apply,
                5 => SettingsActive,
                6 => {
                    effect(ForegroundExport)?;
                    ExportActive
                }
                7 => ClearActive,
                _ => RetentionActive,
            };
            if !effect(owner)? {
                effect(Settle)?;
            }
        }
        11 => {
            effect(Debug)?;
            return Some(false);
        }
        _ => return Some(false),
    }
    // Even a short-lived delivery changes Android's restart policy. Sample
    // the published durable intent after all effects, never the fsync lock.
    effect(Sticky)
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_dispatch"]
unsafe extern "system" fn dispatch(
    env: Env,
    owner: Object,
    action: Object,
    debug: u8,
    effects: Object,
) -> u8 {
    let command = start(env, owner, action, debug);
    if ((**env).exception_check)(env) != 0 {
        return 0;
    }
    crate::recorder::predicate(env, effects)
        .and_then(|call| dispatch_start(command, |op| call(op as i32)))
        .unwrap_or(false) as u8
}

#[repr(i32)]
pub(crate) enum Work {
    Destroying,
    Command,
    Drain,
    Pending,
    Capture,
    Export,
    Clear,
    Sync,
    Recording,
    Mic,
    PublishedClear,
    PromoteExport,
    PromoteClear,
    RefreshClear,
    Idle,
    TimedOut,
    Listening,
    Enabled,
    Blocked,
    Drop,
    MicAfterExport,
    MicAfterClear,
    MicWithExport,
    Cold,
    StartExport,
    StartClear,
    RefreshExport,
    CanRefreshClear,
    ProtectExport,
    ProtectClear,
}

pub(crate) fn work(event: i32, effect: impl Fn(Work) -> Option<bool>) -> Option<()> {
    use Work::*;
    match event {
        0 => (),
        1 | 2 => {
            let export = event == 1;
            if effect(Destroying)? || effect(if export { Export } else { Clear })? {
                return Some(());
            }
            match crate::recorder::restoration(
                export,
                effect(TimedOut)?,
                effect(Listening)?,
                effect(Enabled)?,
                effect(Blocked)?,
            ) {
                1 => return effect(Drop).map(|_| ()),
                2 => {
                    let op = if export {
                        MicAfterExport
                    } else if effect(Export)? {
                        MicWithExport
                    } else {
                        MicAfterClear
                    };
                    return effect(op).map(|_| ());
                }
                _ => (), // re-evaluate live owners below
            }
        }
        3 | 4 => {
            let export = event == 3;
            if effect(Cold)? {
                effect(if export { StartExport } else { StartClear })?;
            }
            // Read the latest type only after Android accepts started lifetime.
            if effect(if export {
                RefreshExport
            } else {
                CanRefreshClear
            })? {
                effect(if export { ProtectExport } else { ProtectClear })?;
            }
            return Some(());
        }
        _ => return None,
    }
    // Stop at the first owner: never contend on a lower priority work lock.
    for guard in [Destroying, Command, Drain, Pending, Capture] {
        if effect(guard)? {
            return Some(());
        }
    }
    // Finishing work can race its replacement. Recheck the selected owner
    // before promotion, but never fall through to idle on a failed recheck.
    if effect(Export)? {
        if !effect(Destroying)? && effect(Export)? && !effect(Sync)? {
            effect(PromoteExport)?;
        }
    } else if effect(Clear)? {
        if effect(Destroying)? || !effect(Clear)? || (effect(Recording)? && effect(Mic)?) {
            return Some(());
        }
        let protected = effect(Sync)?;
        if !effect(PublishedClear)? {
            effect(if protected {
                RefreshClear
            } else {
                PromoteClear
            })?;
        }
    } else {
        effect(Idle)?;
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_work"]
unsafe extern "system" fn work_jni(env: Env, _: Object, event: i32, effects: Object) {
    if let Some(call) = crate::recorder::predicate(env, effects) {
        let _ = work(event, |op| call(op as i32));
    }
}

#[repr(i32)]
pub(crate) enum Expiry {
    Retention,
    Retire,
    SyncFailure,
    CancelExport,
    CancelClear,
    Ui,
    ClearFailed,
    RetentionFailed,
    Drain,
    Drop,
    Stop,
}

pub(crate) fn expire(timeout: i32, effect: impl Fn(Expiry) -> Option<bool>) -> Option<()> {
    use Expiry::*;
    let retention = effect(Retention)?;
    if retention {
        effect(Retire)?;
    }
    if timeout & 2 != 0 {
        effect(SyncFailure)?;
        effect(CancelExport)?;
        if effect(CancelClear)? && !effect(Ui)? {
            effect(ClearFailed)?;
        }
        if retention {
            effect(RetentionFailed)?;
        }
    }
    effect(Drain)?;
    effect(Drop)?;
    effect(Stop)?;
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_expire"]
unsafe extern "system" fn expire_jni(env: Env, _: Object, timeout: i32, effects: Object) {
    if let Some(call) = crate::recorder::predicate(env, effects) {
        let _ = expire(timeout, |op| call(op as i32));
    }
}

#[repr(i32)]
pub(crate) enum Idle {
    Protect,
    Retire,
    Active,
    Drop,
    Settings,
    Stop,
}

// The generation sampled on entry stays local to the Android frame. A new
// generation acquired during a failed promotion must retain its own lease.
pub(crate) fn idle(retention: bool, effect: impl Fn(Idle) -> Option<bool>) -> Option<()> {
    use Idle::*;
    if retention {
        if effect(Protect)? {
            return Some(());
        }
        effect(Retire)?;
        if effect(Active)? {
            return Some(());
        }
    }
    // Settings needs started lifetime, but not a foreground notification.
    effect(Drop)?;
    if !effect(Settings)? {
        effect(Stop)?;
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_ServiceWire_idle"]
unsafe extern "system" fn idle_jni(env: Env, _: Object, retention: u8, effects: Object) {
    if let Some(call) = crate::recorder::predicate(env, effects) {
        let _ = idle(retention != 0, |op| call(op as i32));
    }
}

use crate::jni::{Env, Object};
#[path = "retention_recovery.rs"]
mod retention_recovery;
#[path = "sample_window.rs"]
mod sample_window;
#[path = "input_observation.rs"]
mod input_observation;
#[path = "clear_work.rs"]
mod clear_work;
#[path = "save_publication.rs"]
mod save_publication;

// No hardware queries here. Keep Android's integer arithmetic, including wrapping on
// an implausibly large reported minimum, and apply the same floor for probe and open.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_bufferBytes"]
pub extern "system" fn input_buffer(_: Env, _: Object, minimum: i32) -> i32 {
    if minimum <= 0 {
        return 0;
    }
    minimum.wrapping_mul(2).max(16 * 1024)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_supports"]
pub extern "system" fn input_supported(
    _: Env,
    _: Object,
    flac: u8,
    pcm16: u8,
    rate: i32,
    channels: i32,
) -> u8 {
    (pcm16 != 0 && rate > 0 && (1..=2).contains(&channels) && (flac == 0 || rate <= 655350)) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_readBytes"]
pub extern "system" fn read_bytes(
    _: Env,
    _: Object,
    rate: i32,
    frame: i32,
    capacity: i32,
    visual: u8,
    foreground: u8,
) -> i32 {
    let millis = if visual != 0 {
        8
    } else if foreground != 0 {
        40
    } else {
        1000
    };
    let frame = frame.max(1);
    let frames = (i64::from(rate.max(1)) * millis / 1000).max(1);
    let bytes = (frames * i64::from(frame)).min(i64::from(capacity.max(frame))) as i32;
    bytes - bytes % frame
}

/// Safety: JNI lends an exclusive initialized IntArray for this call.
unsafe fn reverb_order_rates(ptr: *mut i32, len: i32, requested: i32) -> i32 {
    if len <= 0 || len as usize > isize::MAX as usize / 4 || ptr.is_null() {
        return 0;
    }
    let rates = core::slice::from_raw_parts_mut(ptr, len as usize);
    // At most 13 standard rates plus one user preference in the app. Insertion sort
    // avoids two generic sorting kernels. Exact/ascending higher, then descending lower.
    for i in 1..rates.len() {
        let value = rates[i];
        let mut j = i;
        while j > 0 {
            let prev = rates[j - 1];
            let before = if requested <= 0 {
                value > prev
            } else {
                match (value < requested, prev < requested) {
                    (false, false) => value < prev,
                    (true, true) => value > prev,
                    (left, _) => !left,
                }
            };
            if !before {
                break;
            }
            rates[j] = prev;
            j -= 1;
        }
        rates[j] = value;
    }
    // No preference intentionally retains duplicates.
    if requested <= 0 {
        return len;
    }
    let mut count = 1;
    for i in 1..rates.len() {
        if rates[i] != rates[count - 1] {
            rates[count] = rates[i];
            count += 1;
        }
    }
    count as i32
}

// Stable BufferSlot.storageCode values. Never elect a disabled manual target.
// A full *enabled* one-shot may spill into looping for the recorder, but the
// corresponding activation/tap still requires the exact requested destination.
const ONE_SHOT: i32 = 0;
const LOOPING: i32 = 1;
const NONE: i32 = -1;
const MANUAL: i32 = 0;
const AVAILABLE: i32 = 1;
const STARTUP: i32 = 2;

fn reverb_capture_slot(mode: i32, preferred: i32, enabled: u8, full: u8, looping: u8) -> i32 {
    let writable = enabled != 0 && full == 0;
    let automatic = mode == AVAILABLE || mode == STARTUP;
    match preferred {
        ONE_SHOT if writable => ONE_SHOT,
        ONE_SHOT if looping != 0 && (automatic || enabled != 0) => LOOPING,
        LOOPING if looping != 0 => LOOPING,
        LOOPING if automatic && writable => ONE_SHOT,
        // Startup must preserve selection even if neither destination is writable.
        ONE_SHOT | LOOPING if mode == STARTUP => preferred,
        _ => NONE,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_tap"]
pub extern "system" fn capture_tap(
    _: Env,
    _: Object,
    requested: i32,
    listening: u8,
    active: i32,
    enabled: u8,
    full: u8,
    looping: u8,
) -> i32 {
    // CaptureBlobTapAction ordinals. A stop cannot be blocked by fullness or disablement.
    if !matches!(requested, ONE_SHOT | LOOPING) {
        return 3; // NONE
    }
    if listening != 0 && requested == active {
        return 1; // STOP
    }
    if reverb_capture_slot(MANUAL, requested, enabled, full, looping) != requested {
        return 3; // NONE
    }
    if listening != 0 {
        2 /* SWITCH */
    } else {
        0 /* START */
    }
}

// Reconfiguration has two observation points. Input comparison precedes sample
// failure (which can revoke listening); retention resolves later under its own lock.
const FAIL_SAMPLE: i32 = 1;
const RESTART_LIVE: i32 = 2;
const HOLD_INPUT: i32 = 4;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_settingsPlan"]
pub extern "system" fn settings_plan(
    _: Env,
    _: Object,
    known: u8,
    old_rate: i32,
    old_format: i32,
    old_source: i32,
    old_channels: i32,
    old_route: i32,
    rate: i32,
    format: i32,
    source: i32,
    channels: i32,
    route: i32,
) -> i32 {
    // Compare requested input only. Compression and output container changes must
    // never relabel or interrupt an already running hardware fallback.
    if known == 0
        || (old_rate, old_format, old_source, old_channels, old_route)
            != (rate, format, source, channels, route)
    {
        FAIL_SAMPLE | RESTART_LIVE | HOLD_INPUT
    } else {
        0
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_resumeLoop"]
pub extern "system" fn settings_resume(
    _: Env,
    _: Object,
    size: u8,
    loop_seconds: i64,
    loop_bytes: i64,
    one_seconds: i64,
    one_bytes: i64,
    frame_bytes: i32,
    looping_enabled: u8,
    one_enabled: u8,
    hold_input: u8,
    gate_changed: u8,
    recording_loop: u8,
    one_unchanged: u8,
) -> u8 {
    if hold_input != 0
        || gate_changed != 0
        || recording_loop == 0
        || one_unchanged == 0
        || looping_enabled == 0
    {
        return 0;
    }
    // Only positivity matters: SIZE must hold at least one complete frame.
    let enabled = |seconds: i64, bytes: i64| {
        if size != 0 {
            frame_bytes > 0 && bytes >= i64::from(frame_bytes)
        } else {
            seconds > 0
        }
    };
    (enabled(loop_seconds, loop_bytes) && enabled(one_seconds, one_bytes) == (one_enabled != 0))
        as u8
}

// Compile the finite lifetime state space once. Android indexes this table with
// fresh facts at every existing observation point, including after reentrant work.
const fn lifetime_table() -> [u8; 128] {
    let mut decisions = [0; 128];
    let mut i = 0;
    while i < decisions.len() {
        let intent = i & 1 != 0;
        let blocked = i & 2 != 0;
        let timeout = i & 4 != 0;
        let persistence_failed = i & 8 != 0;
        let destroying = i & 16 != 0;
        let foreground = i & 32 != 0;
        let retry_available = i & 64 != 0;
        if intent && !persistence_failed {
            if !blocked && !timeout {
                decisions[i] |= 1; // sticky, pending restore or healthy listening
            }
            if !destroying && !blocked {
                decisions[i] |= 2; // automatic start (timeout intentionally not a veto)
            }
            if !destroying && foreground && (timeout || (blocked && retry_available)) {
                decisions[i] |= 4; // focus-driven retry
            }
        }
        i += 1;
    }
    decisions
}

pub static REVERB_CAPTURE_LIFETIME: [u8; 128] = lifetime_table();

// RecordingTileService observes the cache on both the audio owner and Android
// main thread. Compile all small boolean decisions once; never retain their
// answers between snapshots. Enum order is checked against the Kotlin oracle.
mod tiles {
    // Projection byte: low 3 UI state, next 2 click action, bit 5 show duration.
    // An accepted command can own a destination before hardware adoption, but
    // that authority must never turn the visible projection into "recording".
    const fn projection(i: usize) -> u8 {
        let one = i & 1 != 0;
        let enabled = if one { i & 2 != 0 } else { i & 8 != 0 };
        let full = one && i & 4 != 0;
        let selected = i & 16 != 0;
        let listening = i & 32 != 0;
        let accepted = i & 64 != 0;
        let accepted_here = i & 128 != 0;
        let recording = selected && listening;
        let ui = if !enabled {
            4 // disabled
        } else if full {
            3
        } else if recording {
            0
        } else if selected {
            1 // active, not recording
        } else {
            2 // available
        };
        let click = if !enabled || full {
            3 // none, even if active
        } else if (accepted && accepted_here) || (!accepted && recording) {
            2 // stop
        } else if accepted || listening {
            1 // switch
        } else {
            0 // start
        };
        ui | (click << 3) | ((!recording as u8) << 5)
    }

    const fn handoff(i: usize) -> u8 {
        let published = i & 1 != 0;
        let current = i & 2 != 0;
        let listening = i & 4 != 0;
        let pending = i & 8 != 0;
        let target = i & 16 != 0;
        let source = i & 32 != 0;
        let live = current && listening && target;
        // Only a post-marker publication can retire or trigger a source refresh.
        // An inactive source render may acknowledge a pending generation early.
        let retire =
            published && (!current || !(listening || pending && target) || !(source || target));
        let refresh = published && live;
        let acknowledge = current && target && (listening || pending);
        retire as u8 | ((refresh as u8) << 1) | ((live as u8) << 2) | ((acknowledge as u8) << 3)
    }

    const fn table() -> [u8; 344] {
        let mut out = [0; 344];
        let mut i = 0;
        while i < 256 {
            out[i] = projection(i);
            i += 1;
        }
        i = 0;
        while i < 64 {
            out[256 + i] = handoff(i);
            i += 1;
        }
        i = 0;
        while i < 16 {
            let allowed = i & 1 != 0;
            let native_recording = i & 2 != 0;
            let missing_generation = i & 4 != 0;
            let same_generation = i & 8 != 0;
            out[320 + i] = if !allowed || !native_recording || missing_generation {
                0 // unavailable
            } else if !same_generation {
                1 // generation pending
            } else {
                2 // recording
            };
            i += 1;
        }
        i = 0;
        while i < 8 {
            let intent = i & 1 != 0;
            let active = i & 2 != 0;
            let pending = i & 4 != 0;
            out[336 + i] = (intent && active) as u8 | (((intent && !active && pending) as u8) << 1);
            i += 1;
        }
        out
    }

    pub static REVERB_RECORDING_TILES: [u8; 344] = table();
}

// Shared foreground owner and notification reducer. The first 64 entries plan
// a publication. The next 32 decide whether an existing owner protects work.
const fn foreground_table() -> [u8; 96] {
    let mut table = [0; 96];
    let mut i = 0;
    while i < 64 {
        let export = i & 1 != 0;
        let clear = i & 2 != 0;
        let retain = i & 4 != 0;
        let microphone = i & 8 != 0;
        let sync = i & 16 != 0;
        let only_sync = i & 32 != 0;
        let role = if clear {
            2
        } else if retain {
            3
        } else if export {
            1
        } else {
            0
        };
        // A long-lived microphone service must not also claim time-limited dataSync.
        let owner = if microphone {
            1
        } else if role != 0 {
            2
        } else {
            0
        };
        let microphone_status = role == 0 && microphone;
        let quick_save = role == 0;
        // Proof is valid only after Android accepts this exact transition. Equal
        // localized strings never let another role borrow a retention publication.
        let clear_proof = sync && clear;
        let retention_proof = only_sync && retain && !export && !clear;
        table[i] = role
            | (owner << 2)
            | ((microphone_status as u8) << 4)
            | ((quick_save as u8) << 5)
            | ((clear_proof as u8) << 6)
            | ((retention_proof as u8) << 7);
        i += 1;
    }
    i = 0;
    while i < 32 {
        let idle = i & 1 != 0;
        let microphone = i & 2 != 0;
        let sync = i & 4 != 0;
        let listening = i & 8 != 0;
        let higher = i & 16 != 0;
        let protected = (listening && microphone) || (higher && !idle);
        let refresh_export = idle || sync;
        let refresh_clear = idle || (sync && !higher);
        table[64 + i] =
            protected as u8 | ((refresh_export as u8) << 1) | ((refresh_clear as u8) << 2);
        i += 1;
    }
    table
}

pub static REVERB_FOREGROUND: [u8; 96] = foreground_table();

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_slot"]
pub extern "system" fn slot(
    _: Env,
    _: Object,
    mode: i32,
    preferred: i32,
    enabled: u8,
    full: u8,
    looping: u8,
) -> i32 {
    reverb_capture_slot(mode, preferred, enabled, full, looping)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_order"]
pub unsafe extern "system" fn order(env: Env, _: Object, rates: Object, requested: i32) -> i32 {
    if rates.is_null() {
        return 0;
    }
    let jni = &**env;
    let count = (jni.get_array_length)(env, rates);
    if count <= 0 {
        return 0;
    }
    let values = (jni.get_int_elements)(env, rates, core::ptr::null_mut());
    if values.is_null() {
        return 0;
    }
    let used = reverb_order_rates(values, count, requested);
    (jni.release_int_elements)(env, rates, values, 0);
    used
}

unsafe fn copy_policy(env: Env, data: &[u8]) -> Object {
    let jni = &**env;
    let length = data.len() as i32;
    let table = (jni.new_byte_array)(env, length);
    if !table.is_null() {
        (jni.set_byte_region)(env, table, 0, length, data.as_ptr().cast());
    }
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_lifetimeTable"]
pub unsafe extern "system" fn lifetime(env: Env, _: Object) -> Object {
    copy_policy(env, &REVERB_CAPTURE_LIFETIME)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_foregroundTable"]
pub unsafe extern "system" fn foreground(env: Env, _: Object) -> Object {
    copy_policy(env, &REVERB_FOREGROUND)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recordingTiles"]
pub unsafe extern "system" fn recording_tiles(env: Env, _: Object) -> Object {
    copy_policy(env, &tiles::REVERB_RECORDING_TILES)
}

// Decisions for the shared Save/Export lock. Java owns live receivers,
// generation counters and FutureTasks; lookup never calls JNI in a copy loop.
// The low two bits retain the exact refusal reason. Timeout recovery is a
// separate effect: after clearing it, Android re-samples before admission.
const fn save_states() -> [u8; 276] {
    let mut table = [0; 276];
    let mut i = 0;
    while i < 256 {
        let closed = i & 1 != 0;
        let timeout = i & 2 != 0;
        let superseded = i & 4 != 0;
        let exclusive = i & 8 != 0;
        let durable = i & 16 != 0;
        let recovering = i & 32 != 0;
        let foreground = i & 64 != 0;
        let full = i & 128 != 0;
        let busy = exclusive || durable || recovering;
        let rejection = if closed { 1 } else if timeout { 2 } else if superseded { 3 } else { 0 };
        let retry = timeout && foreground && !closed && !busy;
        let save = !closed && !timeout && !exclusive && !full;
        let recover = !closed && !timeout && !recovering;
        // Recompression can arrange its own foreground retry, but may not
        // preempt a journal scan, pending lease, or materialization.
        let begin_exclusive = !closed && !busy;
        table[i] = rejection | ((retry as u8) << 2) | ((save as u8) << 3)
            | ((recover as u8) << 4) | ((begin_exclusive as u8) << 5);
        i += 1;
    }

    // One export phase, never independent racing publication/cancellation
    // flags. Rows: open, publishing, committed, user Cancel, system failure.
    // Requests are target phases 1..=4. Zero rejects, including repeats.
    table[256] = 1; // open -> publishing
    table[258] = 3; // open -> user Cancel
    table[259] = 4; // open -> failed cancellation
    table[261] = 2; // publishing -> committed
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveStates"]
pub unsafe extern "system" fn save_policy(env: Env, _: Object) -> Object {
    static STATES: [u8; 276] = save_states();
    copy_policy(env, &STATES)
}

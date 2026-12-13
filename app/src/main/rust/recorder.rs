//! Recorder lifecycle. Android retains the input objects, atomics and locks. No JNI
//! references or time sources are retained here, so a stale callback cannot mutate
//! a replacement input. Generation comparisons always use the full 64 bits.
use crate::jni::{Env, Object};

// Ingress is published only at ownership changes. The audio reader consults the
// published result, not JNI, on every read. Generic destruction may complete an
// admitted read; explicit Stop, loss of authority and storage failure revoke it.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_ingress"]
pub extern "system" fn ingress(
    _: Env,
    _: Object,
    destroying: u8,
    listening: u8,
    authority: u8,
    enabled: u8,
    blocked: u8,
) -> i32 {
    if listening == 0 || authority == 0 || enabled == 0 || blocked != 0 {
        0 // revoked
    } else if destroying != 0 {
        1 // drain
    } else {
        2 // live
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_adoptReader"]
pub extern "system" fn adopt_reader(
    _: Env,
    _: Object,
    requested: i64,
    current: i64,
    listening: u8,
    running: u8,
) -> i32 {
    match (requested == current && listening != 0, running != 0) {
        (false, _) => 0,    // Ignore
        (true, true) => 1,  // Adopt
        (true, false) => 2, // Restart
    }
}

// Three consecutive DEAD_OBJECT replacements. Installation, zero-length reads and
// old drained PCM do not count as progress. Return zero to take the fatal path.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_nextRestart"]
pub extern "system" fn next_restart(_: Env, _: Object, attempts: i32) -> i32 {
    if (0..3).contains(&attempts) {
        attempts + 1
    } else {
        0
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_replacementConsumed"]
pub extern "system" fn replacement_consumed(
    _: Env,
    _: Object,
    bytes: i32,
    same_input: u8,
    input_epoch: i64,
    release: i64,
    continuity: i64,
    packet: i64,
    interrupted: i64,
) -> u8 {
    (bytes > 0
        && same_input != 0
        && input_epoch == release
        && continuity == packet
        && packet > interrupted) as u8
}

// Handoff changes durable intent and therefore needs exact ownership. Overflow
// after Stop may still reach the looping store but may never update intent.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_drainCurrent"]
pub extern "system" fn drain_current(
    _: Env,
    _: Object,
    continuity: i64,
    current_continuity: i64,
    command: i64,
    current_command: i64,
    release: i64,
    current_release: i64,
    owned: u8,
    listening: u8,
    enabled: u8,
) -> u8 {
    (continuity == current_continuity
        && command == current_command
        && release == current_release
        && owned != 0
        && listening != 0
        && enabled != 0) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_drainOverflow"]
pub extern "system" fn drain_overflow(
    _: Env,
    _: Object,
    authority: u8,
    owned: u8,
    epoch: i64,
    interrupted: i64,
    command: i64,
    current_command: i64,
    release: i64,
    current_release: i64,
    enabled: u8,
) -> u8 {
    (authority != 0
        && owned != 0
        && epoch > interrupted
        && (command != current_command || release != current_release || enabled == 0)) as u8
}

// Never enqueue more than once per second. The host still owns the in-flight CAS,
// including rollback on dispatch rejection. nanoTime is signed and may wrap.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_syncDue"]
pub extern "system" fn sync_due(
    _: Env,
    _: Object,
    destroying: u8,
    listening: u8,
    attached: u8,
    previous: i64,
    now: i64,
) -> u8 {
    (destroying == 0
        && listening != 0
        && attached != 0
        && (previous == 0 || now.wrapping_sub(previous) >= 1_000_000_000)) as u8
}

// A timed-out export must drop its foreground claim. Clear has no such claim;
// settle through the idle arbiter unless microphone ownership can be restored.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_restoreForeground"]
pub extern "system" fn restore_foreground(
    _: Env,
    _: Object,
    export_ended: u8,
    timed_out: u8,
    listening: u8,
    enabled: u8,
    blocked: u8,
) -> i32 {
    if export_ended != 0 && timed_out != 0 {
        1
    } else if listening != 0 && enabled != 0 && blocked == 0 {
        2
    } else {
        0
    }
}

// One retry after a background-only failure; repeated failures cannot renew it.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retryAfterFailure"]
pub extern "system" fn retry_after_failure(_: Env, _: Object, state: i32, foreground: u8) -> i32 {
    if (0..=1).contains(&state) && foreground == 0 {
        1
    } else {
        2
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_automaticStop"]
pub extern "system" fn automatic_stop(
    _: Env,
    _: Object,
    destroying: u8,
    requested: i64,
    current: i64,
    listening: u8,
) -> u8 {
    (destroying == 0 && requested == current && listening != 0) as u8
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_stopDisposition"]
pub extern "system" fn stop_disposition(_: Env, _: Object, intent: u8, incident: u8) -> i32 {
    match (intent != 0, incident != 0) {
        (false, _) => 1,    // Intent persistence failed; never report known Stop.
        (true, false) => 2, // Stop accepted, incident reservation failed.
        (true, true) => 0,
    }
}

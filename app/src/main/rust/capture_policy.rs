// No hardware queries here. Keep Android's integer arithmetic, including wrapping on
// an implausibly large reported minimum, and apply the same floor for probe and open.
#[no_mangle]
pub extern "C" fn reverb_input_buffer(minimum: i32) -> i32 {
    if minimum <= 0 {
        return 0;
    }
    minimum.wrapping_mul(2).max(16 * 1024)
}

#[no_mangle]
pub extern "C" fn reverb_input_supported(flac: u8, pcm16: u8, rate: i32, channels: i32) -> u8 {
    (pcm16 != 0 && rate > 0 && (1..=2).contains(&channels) && (flac == 0 || rate <= 655350)) as u8
}

#[no_mangle]
pub extern "C" fn reverb_read_bytes(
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
#[no_mangle]
pub unsafe extern "C" fn reverb_order_rates(ptr: *mut i32, len: i32, requested: i32) -> i32 {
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

#[no_mangle]
pub extern "C" fn reverb_capture_slot(
    mode: i32,
    preferred: i32,
    enabled: u8,
    full: u8,
    looping: u8,
) -> i32 {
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

#[no_mangle]
pub extern "C" fn reverb_capture_tap(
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

#[no_mangle]
pub extern "C" fn reverb_settings_plan(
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

#[no_mangle]
pub extern "C" fn reverb_settings_resume(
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

#[no_mangle]
pub static REVERB_CAPTURE_LIFETIME: [u8; 128] = lifetime_table();

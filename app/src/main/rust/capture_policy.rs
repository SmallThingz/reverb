use crate::jni::{Env, Object};
#[path = "retention_recovery.rs"]
mod retention_recovery;
#[path = "sample_window.rs"]
mod sample_window;
#[path = "input_observation.rs"]
mod input_observation;
#[path = "capture_startup.rs"]
mod capture_startup;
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

// Legacy values are exact lower-case wire tokens, not names of Android
// classes or translated labels. A missing match uses the field's normal
// typed fallback. Long or non-ASCII strings cannot alias a valid choice.
fn legacy_choice(field: i32, text: &[u16]) -> i32 {
    use crate::utf16::equal_ascii as is;
    match field {
        0 if is(text, b"wav") => 1,
        0 if is(text, b"flac") => 2,
        1 if is(text, b"pcm_16") => 1,
        2 if is(text, b"pcm_8") => 1,
        2 if is(text, b"pcm_16") => 2,
        2 if is(text, b"pcm_float") => 3,
        3 if is(text, b"auto") => 0,
        3 if is(text, b"builtin_mic") => 1,
        4 if is(text, b"mono") => 1,
        4 if is(text, b"stereo") => 2,
        5 if is(text, b"system") => 0,
        5 if is(text, b"light") => 1,
        5 if is(text, b"dark") => 2,
        _ => -1,
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_legacyChoice"]
pub unsafe extern "system" fn read_legacy_choice(
    env: Env, _: Object, field: i32, value: Object,
) -> i32 {
    crate::utf16::utf16_bounded(env, value, 11, |text| legacy_choice(field, text)).unwrap_or(-1)
}

const RATES: [i32; 13] = [
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
];

unsafe fn rate_array(env: Env, values: &[i32]) -> Object {
    let j = &**env;
    let len = values.len() as i32;
    let rates = (j.new_int_array)(env, len);
    if !rates.is_null() {
        (j.set_int_region)(env, rates, 0, len, values.as_ptr());
    }
    rates
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_standardRates"]
pub unsafe extern "system" fn standard_rates(env: Env, _: Object) -> Object {
    rate_array(env, &RATES)
}

// Settings shows a positive custom rate even if it cannot be probed. The
// first row is also the restored selection. No hardware access on UI edits.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_settingsRates"]
pub unsafe extern "system" fn settings_rates(
    env: Env, _: Object, requested: i32, fallback: i32,
) -> Object {
    let preferred = if requested > 0 { requested } else { fallback };
    if preferred <= 0 { return rate_array(env, &RATES); }
    let mut values = [preferred; RATES.len() + 1];
    values[1..].copy_from_slice(&RATES);
    let count = order_rates(&mut values, preferred) as usize;
    rate_array(env, &values[..count])
}

// Try a nonstandard request too. Don't allocate, sort, or probe alternatives
// on success. Each predicate invokes the real Android capability/cache check.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_resolveRate"]
pub unsafe extern "system" fn resolve_rate(
    env: Env, this: Object, requested: i32, flac: u8, pcm16: u8, channels: i32, probe: Object,
) -> i32 {
    let Some(test) = crate::recorder::predicate(env, probe) else { return 0 };
    // Defer constructing the fallback order until after the first failed probe.
    let mut rates = RATES;
    for index in 0..=rates.len() {
        let rate = if index == 0 {
            requested
        } else {
            if index == 1 { order_rates(&mut rates, requested); }
            let next = rates[index - 1];
            if next == requested { continue; }
            next
        };
        if input_supported(env, this, flac, pcm16, rate, channels) == 0 { continue; }
        match test(rate) {
            Some(true) => return rate,
            Some(false) => (),
            None => break, // Java exception pending
        }
    }
    0
}

// Format 0 queries the file bound. RIFF excludes its own eight-byte prefix.
// Allow for odd-length PCM8 padding; the writer and budget share one layout.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_exportSize"]
pub extern "system" fn export_size(_: Env, _: Object, flac: u8, format: i32) -> i64 {
    let file = if flac != 0 { i64::MAX } else { i64::from(u32::MAX) + 8 };
    if format == 0 { return file; }
    let Some((width, _, header)) = crate::wav::layout(format) else { return 0 };
    crate::wav::payload_limit(file, width, header)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_exportFrames"]
pub extern "system" fn export_frames(
    env: Env, this: Object, flac: u8, pcm16: u8, rate: i32, channels: i32, format: i32,
) -> i64 {
    if input_supported(env, this, flac, pcm16, rate, channels) == 0 { return 0; }
    let Some((width, _, _)) = crate::wav::layout(format) else { return 0 };
    if flac != 0 { return (1 << 36) - 1; }
    export_size(env, this, flac, format) / (i64::from(channels) * i64::from(width))
}

// JVM max propagates NaNs and prefers positive zero. A NaN in a live
// request must reach the store's rejection guard, not select all audio.
fn latest(a: f64, b: f64) -> f64 {
    if a.is_nan() || a > b || (a == b && a.is_sign_positive()) { a } else { b }
}

// A rendered terminal coordinate denotes the exact snapshot endpoint. Interior
// floats, including its immediate predecessor, must never gain a frame.
fn snapshot_edges(duration: f64, first: f32, second: f32) -> Option<(f64, f64)> {
    if !duration.is_finite() || duration <= 0.0 || !first.is_finite() || !second.is_finite() {
        return None;
    }
    let resolve = |v: f32| if v == duration as f32 { duration } else { f64::from(v).clamp(0.0, duration) };
    let start = resolve(first);
    Some((start, latest(start, resolve(second))))
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_exportEdge"]
pub extern "system" fn export_edge(
    _: Env, _: Object, mode: i32, duration: f64, first: f32, second: f32, limit: f64, end: u8,
) -> f64 {
    let clamp = |value: f32, low: f64| {
        let v = f64::from(value);
        if v < low { low } else if v > duration { duration } else { v }
    };
    let (left, right) = match mode {
        0 => match snapshot_edges(duration, first, second) {
            Some(edges) => edges,
            None => return 0.0,
        },
        1 => {
            let start = clamp(first, 0.0);
            (start, clamp(second, start))
        }
        2 | 3 => {
            let stop = if mode == 3 && (!duration.is_finite() || duration < 0.0) { 0.0 } else { duration };
            let seconds = if first < 0.0 { 0.0 } else { f64::from(first) };
            let start = latest(0.0, stop - seconds);
            (start, if stop < start { start } else { stop })
        }
        _ => return f64::NAN,
    };
    if end != 0 { right } else { latest(left, right - limit) }
}

fn selection(snapshot: u8, available: f64, first: f32, second: f32) -> (f64, f64) {
    if snapshot != 0 {
        snapshot_edges(available, first, second).unwrap_or_default()
    } else if first.is_finite() && second.is_finite() && second >= first {
        (f64::from(first), f64::from(second))
    } else {
        (0.0, 0.0)
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_selectionDuration"]
pub extern "system" fn selection_duration(
    _: Env, _: Object, snapshot: u8, available: f64, first: f32, second: f32,
) -> f64 {
    let (start, stop) = selection(snapshot, available, first, second);
    stop - start
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_durationWheelLimit"]
pub extern "system" fn duration_wheel_limit(
    _: Env, _: Object, snapshot: u8, available: f64, first: f32, second: f32, limit: f64, end: u8,
) -> f64 {
    let nonnegative = |v: f64| if v.is_finite() && v >= 0.0 { v } else { 0.0 };
    let duration = nonnegative(available);
    let reach = |(start, stop)| if end != 0 { nonnegative(duration - start) } else { stop };
    let reachable = if snapshot != 0 {
        snapshot_edges(duration, first, second).map_or(0.0, reach)
    } else {
        let start = if first.is_finite() { f64::from(first).clamp(0.0, duration) } else { 0.0 };
        let stop = if second.is_finite() { f64::from(second).clamp(start, duration) } else { start };
        reach((start, stop))
    };
    // Kotlin minOf retains negative zero even when only the second operand is -0.
    -latest(-nonnegative(limit), -reachable)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_durationRequest"]
pub extern "system" fn duration_request(_: Env, _: Object, requested: f64, limit: f64) -> f32 {
    if !requested.is_finite() || !limit.is_finite() || limit <= 0.0 { return f32::NAN; }
    requested.clamp(0.05_f64.min(limit), limit) as f32
}

// NaN means keep the original pair. Correct only the pinned handle and only
// after re-resolving the rounded candidate on the same snapshot as export.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_durationBoundary"]
pub extern "system" fn duration_boundary(
    _: Env, _: Object, snapshot: u8, available: f64, first: f32, second: f32, limit: f64, end: u8,
) -> f32 {
    if !limit.is_finite() || limit <= 0.0 { return f32::NAN; }
    let edges = |a, b| selection(snapshot, available, a, b);
    let (start, stop) = edges(first, second);
    if stop - start <= limit { return f32::NAN; }
    if end != 0 {
        let mut v = (start + limit) as f32;
        let (a, b) = edges(first, v);
        if b - a > limit { v = v.next_down(); }
        if v < first { first } else { v }
    } else {
        let mut v = (stop - limit) as f32;
        let (a, b) = edges(v, second);
        if b - a > limit { v = v.next_up(); }
        if v > second { second } else { v }
    }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_durationSeconds"]
pub extern "system" fn duration(_: Env, _: Object, count: i32, a: i32, b: i32, c: i32) -> i32 {
    duration_from_units(count, a, b, c)
}

pub(crate) fn duration_from_units(count: i32, a: i32, b: i32, c: i32) -> i32 {
    if a < 0 { return -1; }
    let first = i64::from(a);
    let seconds = match count {
        1 => first * 60,
        2 if (0..60).contains(&b) => first * 60 + i64::from(b),
        3 if (0..60).contains(&b) && (0..60).contains(&c) =>
            first * 3600 + i64::from(b * 60 + c),
        _ => return -1,
    };
    i32::try_from(seconds).unwrap_or(-1)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_convertRetention"]
pub extern "system" fn convert_retention(
    _: Env, _: Object, to_bytes: u8, amount: i64, rate: i32, channels: i32, width: i32,
) -> i64 {
    retention_units(to_bytes, amount, rate, channels, width)
}

// A time editor displays whole MiB; a size editor displays minutes from
// integer seconds. Preserve the original conversion to f64 before rounding.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionReadout"]
pub extern "system" fn retention_readout(
    _: Env, _: Object, time: u8, seconds: i32, bytes: i64, rate: i32, channels: i32, width: i32,
) -> i64 {
    let amount = if time != 0 { i64::from(seconds) } else { bytes };
    let converted = retention_units(time, amount, rate, channels, width);
    if time == 0 { return converted; }
    let mib = converted as f64 / 1_048_576.;
    let whole = mib as i64;
    whole + i64::from(mib - whole as f64 >= 0.5)
}

fn retention_units(to_bytes: u8, amount: i64, rate: i32, channels: i32, width: i32) -> i64 {
    if amount <= 0 || rate <= 0 || channels <= 0 || !matches!(width, 1 | 2 | 4) { return 0; }
    let per_second = (i64::from(rate) * i64::from(channels)).wrapping_mul(i64::from(width));
    if per_second <= 0 { return 0; }
    if to_bytes != 0 { amount.saturating_mul(per_second) } else { amount / per_second }
}

fn usable(size: u8, frame: i32, value: i64) -> bool {
    if size != 0 { frame > 0 && value >= i64::from(frame) } else { value > 0 }
}

// Onboarding preserves raw sizes (including sub-frame remainders) if usable.
// Only the runtime store normalizes limits down to complete frames.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_enabledValue"]
pub extern "system" fn enabled_value(
    _: Env, _: Object, size: u8, frame: i32, enabled: u8, current: i64, fallback: i64,
) -> i64 {
    if enabled == 0 { 0 } else if usable(size, frame, current) { current } else { fallback }
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_availableBuffers"]
pub extern "system" fn available_buffers(
    _: Env, _: Object, size: u8, loop_seconds: i64, loop_bytes: i64,
    one_seconds: i64, one_bytes: i64, frame: i32,
) -> i32 {
    let enabled = |s, b| i32::from(usable(size, frame, if size != 0 { b } else { s }));
    enabled(one_seconds, one_bytes) | (enabled(loop_seconds, loop_bytes) << 1)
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
    let frame = frame.max(1);
    let bytes = read_request(rate, frame, capacity.max(frame), visual != 0, foreground != 0);
    bytes - bytes % frame
}

// Both ring capacity and the reservation ceiling are whole frames in production.
pub(crate) fn read_request(rate: i32, frame: i32, capacity: i32, visual: bool, foreground: bool) -> i32 {
    let millis = if visual {
        8
    } else if foreground {
        40
    } else {
        1000
    };
    let frames = (i64::from(rate.max(1)) * millis / 1000).max(1);
    (frames * i64::from(frame)).min(i64::from(capacity)) as i32
}

fn order_rates(rates: &mut [i32], requested: i32) -> i32 {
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
        return rates.len() as i32;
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
    env: Env,
    this: Object,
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
    let available = available_buffers(env, this, size, loop_seconds, loop_bytes,
        one_seconds, one_bytes, frame_bytes);
    (available == (2 | i32::from(one_enabled != 0))) as u8
}

// Compile the finite lifetime state space once. Android indexes this table with
// fresh facts at every existing observation point, including after reentrant work.
const LIFETIME_PREFIX: usize = 128 + 5 * 8;
const LIFETIME_BYTES: usize = LIFETIME_PREFIX + capture_startup::BYTES;
const fn lifetime_table() -> [u8; LIFETIME_BYTES] {
    let mut decisions = [0; LIFETIME_BYTES];
    let mut i = 0;
    while i < 128 {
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
    // Bits 0..1: fresh, eligible, spent. Bit 2: foreground start blocked.
    // A background failure grants at most one retry per explicit intent.
    let mut state = 0;
    while state < 8 {
        let budget = (state & 3) as u8;
        decisions[128 + state] = budget; // activate without renewing the budget
        decisions[136 + state] = (state & 4) as u8; // explicit control resets only the budget
        decisions[144 + state] = if budget <= 1 { 5 } else { 6 }; // background failure
        decisions[152 + state] = 6; // foreground failure
        decisions[160 + state] = 2; // retry adopted
        state += 1;
    }
    capture_startup::append(&mut decisions, LIFETIME_PREFIX);
    decisions
}

pub static REVERB_CAPTURE_LIFETIME: [u8; LIFETIME_BYTES] = lifetime_table();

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

    // A publication owns one read phase. A Stop reserves its read *before*
    // releasing the cache lock, even if the listener reaches the executor first.
    // Low 3 bits are the next phase; higher bits are one-shot effects.
    const fn read_phase(i: usize) -> u8 {
        const COLD: u8 = 0;
        const LIVE: u8 = 1;
        const TERMINAL: u8 = 2;
        const JOINED: u8 = 3;
        const LISTENER: u8 = 4;
        const STOPPED: u8 = 5;
        const REFRESH: u8 = 6;
        const READ: u8 = 8;
        const MERGE: u8 = 16;
        const FORCE: u8 = 32;
        let phase = (i & 7) as u8;
        match (i & !7, phase) {
            (0, COLD) => LISTENER | READ,
            (0, STOPPED) => REFRESH | READ,
            (0, TERMINAL) => JOINED,
            (0, _) => phase,
            // A waiting listener earns one fallback attempt if the Stop read fails.
            (8, JOINED) => TERMINAL | READ,
            // Completion with trusted counters keeps them through later listening
            // sessions. Cold settings never acquire live duration authority.
            (16, TERMINAL | JOINED) => STOPPED | MERGE | FORCE,
            (16, REFRESH) => STOPPED | MERGE,
            (24, TERMINAL | JOINED) => COLD | FORCE,
            (24, REFRESH) => COLD,
            // Failure, Clear or queue rejection releases this generation's claim.
            (_, TERMINAL | JOINED | REFRESH | STOPPED) => STOPPED,
            (_, LIVE) => LIVE,
            _ => COLD,
        }
    }

    // Handoff wake ledger. Events: periodic publication, requested publication,
    // timer, confirmed removal. Low three bits select the effect, bit 3 consumes
    // the exact marker. The signed high nibble advances its packed retry word.
    const fn refresh(i: usize) -> u8 {
        const SCHEDULE: u8 = 1;
        const JOIN: u8 = 2;
        const SOURCE: u8 = 3;
        const TARGET: u8 = 4;
        const FULL: u8 = 5;
        const RETIRE: u8 = 8;
        const RESERVE: u8 = 16;
        const ATTEMPT: u8 = 32;
        let event = i & 3;
        let retire = i & 4 != 0;
        let ready = i & 8 != 0;
        let reserved = i & 16 != 0;
        let exhausted = i & 32 != 0;
        match event {
            _ if retire => RETIRE,
            // A premature wake returns its reservation. A mere publication
            // never does: the outstanding retry can still observe adoption.
            2 | 3 if !ready && reserved => RESERVE.wrapping_neg(),
            _ if !ready => 0,
            1 if reserved => JOIN,
            1 => RESERVE | SCHEDULE,
            3 => RETIRE | TARGET, // removal wins even at the retry limit
            2 if exhausted => ATTEMPT | RETIRE | FULL,
            2 => ATTEMPT | SOURCE,
            _ => 0,
        }
    }

    const SIZE: usize = 413 + 64;
    const fn table() -> [u8; SIZE] {
        let mut out = [0; SIZE];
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
            // Runtime and worker publications share the same lock-local admission rule.
            let blocked = i & 1 != 0;
            let owned = i & 2 != 0;
            let current = i & 4 != 0;
            out[344 + i] = (!blocked && owned && current) as u8;
            i += 1;
        }
        i = 0;
        while i < 4 {
            let stopped = i & 1 != 0;
            let identical = i & 2 != 0;
            out[352 + i] = (stopped || !identical) as u8;
            i += 1;
        }
        out[356] = 49; // 49 source retries, then a single full refresh.

        i = 0;
        while i < 16 {
            // A stale service teardown returns the current snapshot. A failed
            // dispatch carrying an older generation cannot revoke a live owner.
            let stop = i & 1 != 0;
            let owner = i & 2 != 0;
            let live = i & 4 != 0;
            let superseded = i & 8 != 0;
            out[357 + i] = match () {
                _ if stop && !owner => 0, // keep current
                _ if live && superseded => 1, // reject failed dispatch
                _ if stop => 2, // retire owner, persist live counters
                _ => 3, // fail closed, no duration authority
            };
            i += 1;
        }
        i = 0;
        while i < 40 {
            out[373 + i] = read_phase(i);
            i += 1;
        }
        i = 0;
        while i < 64 {
            out[413 + i] = refresh(i);
            i += 1;
        }
        out
    }

    pub static REVERB_RECORDING_TILES: [u8; SIZE] = table();
}

// Shared foreground owner and notification reducer. The first 64 entries plan
// a publication. The next 32 decide whether an existing owner protects work.
const fn foreground_table() -> [u8; 176] {
    let mut table = [0; 176];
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
    // A command ticket cannot release another owner's started lifetime.
    // Ordinary idle settlement instead promotes export before Clear, then
    // rechecks retention and settings across the platform handoff.
    i = 0;
    while i < 64 {
        let hold = i & 7 != 0; // teardown, pending initialization, capture
        let export = i & 8 != 0;
        let clear = i & 16 != 0;
        let other = i & 32 != 0;
        table[96 + i] = if hold { 0 } else if export { 1 } else if clear { 2 }
            else if other { 0 } else { 3 };
        i += 1;
    }
    i = 0;
    while i < 16 {
        let active = i & 3 == 0; // neither destroyed nor timed out
        let idle = i & 4 != 0;
        let microphone = i & 8 != 0;
        table[160 + i] = (active && idle) as u8 | (((active && microphone) as u8) << 1);
        i += 1;
    }
    table
}

pub static REVERB_FOREGROUND: [u8; 176] = foreground_table();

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
    if count <= 0 || count as usize > isize::MAX as usize / 4 {
        return 0;
    }
    let values = (jni.get_int_elements)(env, rates, core::ptr::null_mut());
    if values.is_null() {
        return 0;
    }
    let used = order_rates(
        core::slice::from_raw_parts_mut(values, count as usize),
        requested,
    );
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

// Exact visible Android policy; the legacy 477-byte table stays immutable.
const fn tile_display_table() -> [u8; 64] {
    let mut table = [0; 64];
    let mut i = 0;
    while i < 64 {
        let raw_state = i & 7;
        let state = if raw_state == 0 && i & 32 != 0 { 1 } else { raw_state };
        if i & 16 != 0 {
            let (status, tile) = match state {
                0 => (1, 2),     // recording / active
                1 | 2 => (2, 1), // stopped / inactive
                3 => (3, 0),     // full / unavailable
                _ => (4, 0),     // off / unavailable
            };
            table[i] = status | (tile << 3) | if i & 8 != 0 { 32 } else { 0 };
        }
        i += 1;
    }
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_recordingTileDisplay"]
pub unsafe extern "system" fn recording_tile_display(env: Env, _: Object) -> Object {
    copy_policy(env, &tile_display_table())
}

// Buffered preparation has one producer and one worker. A callback may reject
// before or after acquisition; failure owns delivery, not the prepared lease.
// Leave an unclaimed lease attached until retire (even on a throwing receiver).
// 0..=3: prepared (including empty) | first failure << 1. The worker
// retains exclusive close authority after claim, even across FutureTask.done.
// Only its explicit close or finally may release that reference; detach first
// so reentrant/late close attempts cannot retry a failed cleanup.
const BUFFERED_WIDTH: usize = 6;
const BUFFERED_END: usize = 324 + BUFFERED_WIDTH * BUFFERED_WIDTH;
const SAVE_BYTES: usize = BUFFERED_END + save_publication::PUBLICATION_BYTES;
const fn buffered_step(state: usize, event: usize) -> u8 {
    const PREPARED: usize = 1;
    const FAILED: usize = 2;
    const TERMINAL: usize = 4;
    const CLAIMED: usize = 5;
    const ACCEPT: usize = 1 << 3;
    const TAKE: usize = 2 << 3;
    const THROW_FIRST: usize = 3 << 3;
    const INTERRUPTED: usize = 4 << 3;
    let step = match event {
        5 if state == CLAIMED => TERMINAL | TAKE, // worker close
        3 if state >= TERMINAL => state | INTERRUPTED,
        _ if state >= TERMINAL => state,
        0 => state | ACCEPT, // begin acquisition
        1 => state | PREPARED | ACCEPT, // offer
        2 if state < FAILED => state | FAILED | ACCEPT, // first failure
        3 if state & FAILED != 0 => state | THROW_FIRST,
        3 => CLAIMED | TAKE,
        4 if state & PREPARED != 0 => TERMINAL | TAKE, // release off caller
        4 => TERMINAL,
        _ => state,
    };
    step as u8
}

// Decisions for the shared Save/Export lock. Java owns live receivers,
// generation counters and FutureTasks; lookup never calls JNI in a copy loop.
// The low two bits retain the exact refusal reason. Timeout recovery is a
// separate effect: after clearing it, Android re-samples before admission.
const fn save_states() -> [u8; SAVE_BYTES] {
    let mut table = [0; SAVE_BYTES];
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

    // SavePolicy.Terminal + 1. Cancellation may detach its token before delivery;
    // only an exact live owner after commit can deliver a verified recording.
    i = 0;
    while i < 20 {
        let owner = i & 1 != 0;
        let ready = i & 2 != 0;
        table[276 + i] = match i / 4 {
            3 => 3, // user cancellation
            4 => 4, // timeout
            2 if ready && owner => 2,
            _ if !ready => 1, // including catalog failure after commit
            _ => 0,
        };
        i += 1;
    }
    // User cancel requires open admission; the system can time out a closing service.
    table[296] = 3;
    table[298] = 4;
    table[299] = 4;

    // The presentation gate can hide a retired row only after an exact
    // catalog observation. Failed cleanup always keeps a visible owner.
    i = 0;
    while i < 16 {
        let phase = i & 3; // queued, saving, recovering, failed
        let retired = i & 4 != 0;
        let discovered = i & 8 != 0;
        let handoff = retired && phase != 3;
        let retry = phase == 3 || (phase == 0 && discovered);
        table[300 + i] = handoff as u8 | ((retry as u8) << 1) | (((phase == 3) as u8) << 2);
        i += 1;
    }
    // A failed or incomplete scan needs a new recovery pass. Once loaded,
    // only an explicit refresh can act on a retryable row.
    i = 0;
    while i < 8 {
        table[316 + i] = if i & 3 != 1 { 1 } else if i & 4 != 0 { 2 } else { 0 };
        i += 1;
    }
    i = 0;
    while i < BUFFERED_WIDTH * BUFFERED_WIDTH {
        table[324 + i] = buffered_step(i / BUFFERED_WIDTH, i % BUFFERED_WIDTH);
        i += 1;
    }
    save_publication::publish_policy(&mut table, BUFFERED_END);
    table
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_saveStates"]
pub unsafe extern "system" fn save_policy(env: Env, _: Object) -> Object {
    static STATES: [u8; SAVE_BYTES] = save_states();
    copy_policy(env, &STATES)
}

#[test]
fn legacy_preferences_are_keyed_and_exact() {
    let cases = [
        (0, "wav", 1), (0, "flac", 2), (1, "pcm_16", 1),
        (2, "pcm_8", 1), (2, "pcm_16", 2), (2, "pcm_float", 3),
        (3, "auto", 0), (3, "builtin_mic", 1), (4, "mono", 1),
        (4, "stereo", 2), (5, "system", 0), (5, "light", 1), (5, "dark", 2),
    ];
    for field in -1..=6 {
        for (_, text, _) in cases {
            let expected = cases.iter().find(|&&(f, s, _)| f == field && s == text)
                .map_or(-1, |&(_, _, code)| code);
            let mut units: Vec<_> = text.encode_utf16().collect();
            assert_eq!(legacy_choice(field, &units), expected);
            units.push(0);
            assert_eq!(legacy_choice(field, &units), -1);
        }
        assert_eq!(legacy_choice(field, &[0xd800]), -1);
        assert_eq!(legacy_choice(field, &[]), -1);
    }
}

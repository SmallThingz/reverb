//! Retention v1 wire format and the authority rules that protect existing audio.
//! Android owns SHA-256, AtomicFile, fsync, descriptor identity and preference I/O.
use crate::capture_writer::chunk_crc;
use crate::jni::{Env, Object};

const MAGIC: i32 = 0x5254524e;
const VERSION: i32 = 1;
const PAYLOAD: usize = 44;
const FILE: usize = 48;

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionBytes"]
pub unsafe extern "system" fn encode(
    env: Env,
    _: Object,
    mode: i32,
    one_time: i64,
    one_size: i64,
    loop_time: i64,
    loop_size: i64,
    journal: u8,
) -> Object {
    let fields = [one_time, one_size, loop_time, loop_size];
    if !(0..=1).contains(&mode) || fields.iter().any(|&v| v < 0) {
        return core::ptr::null_mut();
    }
    let mut bytes = [0; FILE];
    bytes[..4].copy_from_slice(&MAGIC.to_le_bytes());
    bytes[4..8].copy_from_slice(&VERSION.to_le_bytes());
    bytes[8..12].copy_from_slice(&mode.to_le_bytes());
    for (slot, value) in bytes[12..PAYLOAD].chunks_exact_mut(8).zip(fields) {
        slot.copy_from_slice(&value.to_le_bytes());
    }
    if journal == 0 {
        return super::copy_policy(env, &bytes[..PAYLOAD]);
    }
    let crc = chunk_crc(&bytes[..PAYLOAD]);
    bytes[PAYLOAD..].copy_from_slice(&crc.to_le_bytes());
    super::copy_policy(env, &bytes)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_readRetention"]
pub unsafe extern "system" fn decode(env: Env, _: Object, input: Object, values: Object) -> i32 {
    let jni = &**env;
    if input.is_null()
        || values.is_null()
        || (jni.get_array_length)(env, input) != FILE as i32
        || (jni.get_array_length)(env, values) != 4
    {
        return -1;
    }
    let mut bytes = [0u8; FILE];
    (jni.get_byte_region)(env, input, 0, FILE as i32, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0
        || bytes[..4] != MAGIC.to_le_bytes()
        || bytes[4..8] != VERSION.to_le_bytes()
        || bytes[PAYLOAD..] != chunk_crc(&bytes[..PAYLOAD]).to_le_bytes()
    {
        return -1;
    }
    let mode = i32::from_le_bytes(bytes[8..12].try_into().unwrap());
    if !(0..=1).contains(&mode) {
        return -1;
    }
    let mut out = [0i64; 4];
    for (value, slot) in out.iter_mut().zip(bytes[12..PAYLOAD].chunks_exact(8)) {
        *value = i64::from_le_bytes(slot.try_into().unwrap());
        if *value < 0 {
            return -1;
        }
    }
    // Corruption never publishes even a valid-looking partial configuration.
    (jni.set_long_region)(env, values, 0, 4, out.as_ptr());
    mode
}

fn preference_fields(flags: u32, code: i32, values: [i64; 4], fallback: [i64; 4]) -> Option<[i64; 5]> {
    const MISSING: i64 = i64::MIN;
    let (explicit, allowed) = (flags & 1 != 0, flags & 6 != 0);
    let (size, time) = (values[1] != MISSING && values[3] != MISSING, values[0] != MISSING && values[2] != MISSING);
    if !allowed || values.iter().any(|&v| v != MISSING && v < 0) {
        return None;
    }
    let mode = match (explicit, code, size, time) {
        (true, 0, true, _) | (false, _, true, false) => 0,
        (true, 1, _, true) | (false, _, false, true) => 1,
        _ => return None,
    };
    let [a, b, c, d] = core::array::from_fn(|i| if values[i] != MISSING { values[i] } else { fallback[i] });
    Some([mode, a, b, c, d])
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionPreferences"]
pub unsafe extern "system" fn preference_frame(
    env: Env, _: Object, flags: i32, code: i32,
    a: i64, b: i64, c: i64, d: i64, fa: i64, fb: i64, fc: i64, fd: i64,
) -> Object {
    let Some(row) = preference_fields(flags as u32, code, [a, b, c, d], [fa, fb, fc, fd]) else {
        return core::ptr::null_mut();
    };
    let jni = &**env;
    let result = (jni.new_long_array)(env, row.len() as i32);
    if !result.is_null() {
        (jni.set_long_region)(env, result, 0, row.len() as i32, row.as_ptr());
    }
    result
}

// A disagreement with surviving history must stop operational configuration.
// Settings may display the journal instead, but cannot authorize data loss.
const fn source(primary: bool, journal: bool, equal: bool, history: bool, display: bool) -> u8 {
    match (primary, journal, history) {
        (true, true, true) if !equal => if display { 2 } else { 0 },
        (true, _, _) => 1,
        (_, true, _) => 2,
        (false, false, false) if !display => 3,
        _ => 0,
    }
}

// journal first, then repair the preferences
const fn publication(preferences: bool, current: bool, equal: bool, complete: bool) -> u8 {
    if !preferences { 3 } else if current && equal && complete { 0 } else { 1 }
}

const fn read_plans() -> [u8; 24] {
    let mut bytes = [0; 24];
    let mut i = 0;
    while i < 16 {
        let first = i & 1 != 0;
        let second = i & 2 != 0;
        let third = i & 4 != 0;
        if i < 8 {
            let disagree = first && second && !third;
            // The settings consumer accepts only preference/journal; an operational
            // default without a history probe falls through just like no source.
            bytes[i] = source(first, second, third, false, false)
                | (source(first, second, third, true, false) << 2)
                | (source(first, second, third, true, true) << 4)
                | ((((!first && !second) || disagree) as u8) << 6)
                | ((disagree as u8) << 7);
        }
        bytes[8 + i] = publication(first, second, third, i & 8 != 0);
        i += 1;
    }
    bytes
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionReadPlans"]
pub unsafe extern "system" fn retention_read_plans(env: Env, _: Object) -> Object {
    const PLANS: [u8; 24] = read_plans();
    super::copy_policy(env, &PLANS)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionValue"]
pub extern "system" fn limit(
    _: Env,
    _: Object,
    size: u8,
    seconds: i64,
    bytes: i64,
    frame: i32,
) -> i64 {
    if size == 0 {
        seconds.max(0)
    } else if frame <= 0 || bytes <= 0 {
        0
    } else {
        bytes - bytes % i64::from(frame)
    }
}

// A failed journal write still needs journal rollback. Once preferences were
// attempted, both rollback effects must run, even if the first one failed.
// Java captures Throwable identities, preserving suppression order.
#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retentionCommit"]
pub unsafe extern "system" fn transaction(env: Env, _: Object, callback: Object) -> u8 {
    let Some(effect) = crate::recorder::predicate(env, callback) else {
        return 0;
    };
    let written = match effect(0) {
        Some(ok) => ok,
        None => return 0,
    };
    if written {
        match effect(1) {
            Some(true) => return 1,
            Some(false) => (),
            None => return 0,
        }
    }
    if effect(2).is_some() && written {
        effect(3);
    }
    0
}

// Released rolling-buffer retirement markers. Only v3 has a path-identity
// proof; Android still verifies the decoded identity against the actual file.
const MARKER_MAX: usize = 256;

fn sample_format(version: &[u16], value: &[u16]) -> Option<i64> {
    use crate::utf16::{equal_ascii as is, number};
    let code = if is(version, b"v1") {
        if is(value, b"PCM_8") { 1 }
        else if is(value, b"PCM_16") { 2 }
        else if is(value, b"PCM_FLOAT") { 3 }
        else { return None; }
    } else if is(version, b"v2") || is(version, b"v3") {
        number(value)?
    } else { return None; };
    (1..=3).contains(&code).then_some(code)
}

fn marker_fields(text: &[u16]) -> Option<([i64; 10], usize)> {
    use crate::utf16::{equal_ascii, number};
    let mut segments = text.split(|&c| c == b'|' as u16);
    let version = segments.next()?;
    let id = segments.next()?;
    // Kotlin's unsigned parser permits a leading plus, but never a minus.
    if id.first() == Some(&(b'-' as u16)) { return None; }
    let id = i64::from(u32::try_from(number(id)?).ok()?);
    let created = number(segments.next()?)?;
    let rate = i32::try_from(number(segments.next()?)?).ok()?;
    let channels = number(segments.next()?)?;
    let format = sample_format(version, segments.next()?)?;
    if rate <= 0 || !(1..=2).contains(&channels) { return None; }
    let mut fields = [id, created, i64::from(rate), channels, format, 0, 0, 0, 0, 0];
    if !equal_ascii(version, b"v3") {
        return segments.next().is_none().then_some((fields, 5));
    }

    let bytes = number(segments.next()?)?;
    let frames = number(segments.next()?)?;
    let crc = i32::try_from(number(segments.next()?)?).ok()?;
    let generation = number(segments.next()?)?;
    let identity = segments.next()?;
    let checksum = segments.next()?;
    if segments.next().is_some() || generation <= 0 || !(0..=1_048_576).contains(&bytes) {
        return None;
    }
    let frame = channels << (format - 1);
    if bytes % frame != 0 || frames != bytes / frame { return None; }
    let end = text.len() - checksum.len() - 1;
    // Match UTF-8 written by Java's String encoder, including its '?' fallback
    // for an isolated surrogate from a direct JVM input. Disk input is decoded
    // by Android before it reaches this boundary.
    let mut body = [0; MARKER_MAX * 3];
    let mut cursor = 0;
    for scalar in char::decode_utf16(text[..end].iter().copied()) {
        let mut encoded = [0; 4];
        let encoded = scalar.unwrap_or('?').encode_utf8(&mut encoded).as_bytes();
        body[cursor..cursor + encoded.len()].copy_from_slice(encoded);
        cursor += encoded.len();
    }
    if number(checksum)? != i64::from(chunk_crc(&body[..cursor])) { return None; }
    let start = end - identity.len();
    fields[5..].copy_from_slice(&[bytes, frames, i64::from(crc), generation,
        ((start as i64) << 32) | end as i64]);
    Some((fields, 10))
}

struct MarkerBytes([u8; MARKER_MAX], usize);

impl MarkerBytes {
    fn push(&mut self, byte: u8) -> Option<()> {
        *self.0.get_mut(self.1)? = byte;
        self.1 += 1;
        Some(())
    }

    fn decimal(&mut self, value: i64) -> Option<()> {
        let digits = crate::utf16::Decimal::of(value);
        let text = digits.units();
        let end = self.1 + text.len();
        for (byte, &unit) in self.0.get_mut(self.1..end)?.iter_mut().zip(text) {
            *byte = unit as u8;
        }
        self.1 = end;
        Some(())
    }
}

fn encode_marker(fields: [i64; 9], identity: &[u16]) -> Option<MarkerBytes> {
    let mut out = MarkerBytes([0; MARKER_MAX], 3);
    out.0[..3].copy_from_slice(b"v3|");
    for value in fields {
        out.decimal(value)?;
        out.push(b'|')?;
    }
    for &c in identity {
        let c = u8::try_from(c).ok()?; // Platform URL Base64 output is ASCII.
        if !c.is_ascii() { return None; }
        out.push(c)?;
    }
    let checksum = chunk_crc(&out.0[..out.1]);
    out.push(b'|')?;
    out.decimal(i64::from(checksum))?;
    Some(out)
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_readRetirementMarker"]
pub unsafe extern "system" fn read_retirement_marker(env: Env, _: Object, input: Object) -> Object {
    let Some((fields, len)) = crate::utf16::utf16_bounded(env, input, MARKER_MAX, marker_fields).flatten()
        else { return core::ptr::null_mut(); };
    let j = &**env;
    let output = (j.new_long_array)(env, len as i32);
    if !output.is_null() {
        (j.set_long_region)(env, output, 0, len as i32, fields.as_ptr());
    }
    output
}

#[export_name = "Java_app_smallthingz_reverb_CapturePolicy_retirementMarkerBytes"]
pub unsafe extern "system" fn retirement_marker_bytes(
    env: Env, _: Object, id: i64, created: i64, rate: i32, channels: i32, format: i32,
    bytes: i64, frames: i64, crc: i32, generation: i64, encoded_identity: Object,
) -> Object {
    let fields = [id, created, i64::from(rate), i64::from(channels), i64::from(format), bytes,
        frames, i64::from(crc), generation];
    let Some(out) = crate::utf16::utf16_bounded(env, encoded_identity, MARKER_MAX, |v| encode_marker(fields, v)).flatten()
        else { return core::ptr::null_mut(); };
    super::copy_policy(env, &out.0[..out.1])
}

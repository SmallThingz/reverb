//! Versioned RIH1 wire fields. Android owns the exact EOF check, the Java
//! modified-UTF description and the AtomicFile commit/parent fsync.
use crate::jni::{Env, Object};

const MAGIC: &[u8; 4] = b"RIH1";
const CURRENT: u8 = 4;
const HEADER: usize = 7;
const PREFIX: usize = 73;
const LEGACY_PREFIX: usize = 9;
const FIELDS: usize = 13;

fn query_version(bytes: &[u8; HEADER], visible: i32, total: i32) -> Result<u8, i32> {
    if bytes[..4] != MAGIC[..] {
        return Err(-1);
    }
    let version = bytes[4];
    let count = i32::from(u16::from_be_bytes([bytes[5], bytes[6]]));
    let limit = match version {
        1 | 2 => visible,
        3 | CURRENT => total,
        _ => return Err(-2),
    };
    if count > limit { Err(-3) } else { Ok(version) }
}

fn record_valid(fields: &[i64; FIELDS], observation_ids: bool) -> bool {
    matches!(fields[0], 1..=3)
        && fields[12] >= 0
        && (fields[0] != 3
            || (observation_ids && fields[12] > 0 && fields[6] > 0 && fields[10] > 0))
}

fn decode(
    bytes: &[u8],
    modern: bool,
    observation: i64,
    has_observation: bool,
) -> Option<[i64; FIELDS]> {
    let mut fields = [0; FIELDS];
    fields[0] = i64::from(*bytes.first()?);
    fields[1] = i64::from_be_bytes(bytes.get(1..9)?.try_into().ok()?);
    if fields[1] <= 0 {
        return None;
    }
    if modern {
        let (times, tail) = bytes.get(9..)?.split_at_checked(16)?;
        for (out, word) in fields[2..4].iter_mut().zip(times.chunks_exact(8)) {
            *out = i64::from_be_bytes(word.try_into().ok()?);
        }
        let (codes, stats) = tail.split_at_checked(16)?;
        if stats.len() != 32 {
            return None;
        }
        for (out, word) in fields[4..8].iter_mut().zip(codes.chunks_exact(4)) {
            *out = i64::from(i32::from_be_bytes(word.try_into().ok()?));
        }
        for (out, word) in fields[8..12].iter_mut().zip(stats.chunks_exact(8)) {
            *out = i64::from_be_bytes(word.try_into().ok()?);
        }
        fields[12] = observation;
    } else {
        if bytes.len() != LEGACY_PREFIX {
            return None;
        }
        fields[2] = -1;
        fields[5] = i64::from(i32::MIN);
        fields[7] = i64::from(i32::MIN);
        fields[8..12].fill(-1);
    }
    record_valid(&fields, has_observation).then_some(fields)
}

fn encode(fields: &[i64; FIELDS]) -> Option<[u8; PREFIX]> {
    // The previous writer did not validate occurrence time. Preserve its wire
    // behavior; a nonpositive occurrence still fails at decode.
    if !record_valid(fields, true) {
        return None;
    }
    let mut bytes = [0; PREFIX];
    bytes[0] = fields[0] as u8;
    for (word, input) in bytes[1..25].chunks_exact_mut(8).zip(&fields[1..4]) {
        word.copy_from_slice(&input.to_be_bytes());
    }
    for (word, &input) in bytes[25..41].chunks_exact_mut(4).zip(&fields[4..8]) {
        word.copy_from_slice(&i32::try_from(input).ok()?.to_be_bytes());
    }
    for (word, input) in bytes[41..].chunks_exact_mut(8).zip(&fields[8..12]) {
        word.copy_from_slice(&input.to_be_bytes());
    }
    Some(bytes)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_header(
    env: Env,
    _: Object,
    buffer: Object,
    visible: i32,
    total: i32,
) -> i32 {
    let jni = &**env;
    if buffer.is_null() || (jni.get_array_length)(env, buffer) < HEADER as i32 {
        return -1;
    }
    let mut bytes = [0u8; HEADER];
    (jni.get_byte_region)(env, buffer, 0, HEADER as i32, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0 {
        return -1;
    }
    let version = match query_version(&bytes, visible, total) {
        Ok(version) => version,
        Err(reason) => return reason,
    };
    i32::from(version) << 16 | i32::from(u16::from_be_bytes([bytes[5], bytes[6]]))
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_writeHeader(
    env: Env,
    _: Object,
    buffer: Object,
    count: i32,
    total: i32,
) -> u8 {
    let jni = &**env;
    if buffer.is_null()
        || (jni.get_array_length)(env, buffer) < HEADER as i32
        || !(0..=total.min(i32::from(u16::MAX))).contains(&count)
    {
        return 0;
    }
    let mut bytes = [0u8; HEADER];
    bytes[..4].copy_from_slice(MAGIC);
    bytes[4] = CURRENT;
    bytes[5..].copy_from_slice(&(count as u16).to_be_bytes());
    (jni.set_byte_region)(env, buffer, 0, HEADER as i32, bytes.as_ptr().cast());
    u8::from((jni.exception_check)(env) == 0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_decode(
    env: Env,
    _: Object,
    buffer: Object,
    version: i32,
    observation: i64,
    output: Object,
) -> u8 {
    let jni = &**env;
    if !(1..=i32::from(CURRENT)).contains(&version)
        || buffer.is_null()
        || output.is_null()
        || (jni.get_array_length)(env, buffer) != PREFIX as i32
        || (jni.get_array_length)(env, output) != FIELDS as i32
    {
        return 0;
    }
    let mut bytes = [0u8; PREFIX];
    let length = if version == 1 { LEGACY_PREFIX } else { PREFIX };
    (jni.get_byte_region)(env, buffer, 0, length as i32, bytes.as_mut_ptr().cast());
    if (jni.exception_check)(env) != 0 {
        return 0;
    }
    let Some(fields) = decode(
        &bytes[..length],
        version != 1,
        observation,
        version == i32::from(CURRENT),
    ) else {
        return 0;
    };
    (jni.set_long_region)(env, output, 0, FIELDS as i32, fields.as_ptr());
    u8::from((jni.exception_check)(env) == 0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_encode(
    env: Env,
    _: Object,
    buffer: Object,
    input: Object,
) -> u8 {
    let jni = &**env;
    if buffer.is_null()
        || input.is_null()
        || (jni.get_array_length)(env, buffer) != PREFIX as i32
        || (jni.get_array_length)(env, input) != FIELDS as i32
    {
        return 0;
    }
    let mut fields = [0i64; FIELDS];
    (jni.get_long_region)(env, input, 0, FIELDS as i32, fields.as_mut_ptr());
    if (jni.exception_check)(env) != 0 {
        return 0;
    }
    let Some(bytes) = encode(&fields) else {
        return 0;
    };
    (jni.set_byte_region)(env, buffer, 0, PREFIX as i32, bytes.as_ptr().cast());
    u8::from((jni.exception_check)(env) == 0)
}

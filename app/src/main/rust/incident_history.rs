//! Versioned RIH1 wire fields. Android owns the exact EOF check, the Java
//! modified-UTF description and the AtomicFile commit/parent fsync.
use crate::jni::{ByteStream, Env, Object, Value};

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

unsafe fn callback_method(env: Env, callback: Object, name: &core::ffi::CStr,
    signature: &core::ffi::CStr) -> Option<Object> {
    let j = &**env;
    if callback.is_null() { return None; }
    let class = (j.get_object_class)(env, callback);
    if class.is_null() { return None; }
    let method = (j.get_method_id)(env, class, name.as_ptr(), signature.as_ptr());
    (!method.is_null()).then_some(method)
}

unsafe fn read_history(env: Env, stream: Object, visible: i32, total: i32,
    fields: Object, receiver: Object) -> Option<i32> {
    let j = &**env;
    if fields.is_null() || (j.get_array_length)(env, fields) != FIELDS as i32 { return None; }
    let stream = ByteStream::new(env, stream, c"readFully")?;
    let callback = callback_method(env, receiver, c"accept", c"(Ljava/lang/Object;)V")?;
    let buffer = (j.new_byte_array)(env, PREFIX as i32);
    if buffer.is_null() { return None; }
    let mut header = [0; HEADER];
    stream.read(buffer, &mut header)?;
    let version = match query_version(&header, visible, total) {
        Err(-2) => return Some(-256 - i32::from(header[4])),
        Err(error) => return Some(error),
        Ok(version) => version,
    };
    let count = u16::from_be_bytes([header[5], header[6]]);
    if count == 0 { return Some(0); }
    let modern = version != 1;
    let has_observation = version == CURRENT;
    let read_utf = if modern { stream.method(c"readUTF", c"()Ljava/lang/String;")? }
        else { core::ptr::null_mut() };
    let mut wire = [0; PREFIX];
    let wire = &mut wire[..if modern { PREFIX } else { LEGACY_PREFIX }];
    for _ in 0..count {
        stream.read(buffer, wire)?;
        let text = if modern {
            let text = (j.call_object_method_a)(env, stream.stream, read_utf, core::ptr::null());
            if (j.exception_check)(env) != 0 || text.is_null() { return None; }
            text
        } else { core::ptr::null_mut() };
        let mut tail = [0; 8];
        if has_observation { stream.read(buffer, &mut tail)?; }
        let row = decode(wire, modern, i64::from_be_bytes(tail), has_observation)?;
        (j.set_long_region)(env, fields, 0, FIELDS as i32, row.as_ptr());
        if (j.exception_check)(env) != 0 { return None; }
        (j.call_void_a)(env, receiver, callback, &Value { object: text });
        if (j.exception_check)(env) != 0 { return None; }
        // Limit live JNI locals independently of history size.
        if !text.is_null() { (j.delete_local_ref)(env, text); }
    }
    Some(0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_read(
    env: Env, _: Object, stream: Object, visible: i32, total: i32,
    fields: Object, receiver: Object,
) -> i32 {
    read_history(env, stream, visible, total, fields, receiver).unwrap_or(-4)
}

unsafe fn write_history(env: Env, stream: Object, count: i32, total: i32, fields: Object, source: Object) -> Option<()> {
    let count = u16::try_from(count).ok()?;
    let j = &**env;
    if i32::from(count) > total || fields.is_null() || (j.get_array_length)(env, fields) != FIELDS as i32 {
        return None;
    }
    let stream = ByteStream::new(env, stream, c"write")?;
    let buffer = (j.new_byte_array)(env, PREFIX as i32);
    if buffer.is_null() { return None; }
    let mut header = *b"RIH1\x04\0\0";
    header[5..].copy_from_slice(&count.to_be_bytes());
    stream.write(buffer, &header)?;
    if count == 0 { return Some(()); }
    let callback = callback_method(env, source, c"apply", c"(I)Ljava/lang/Object;")?;
    let write_utf = stream.method(c"writeUTF", c"(Ljava/lang/String;)V")?;
    let write_long = stream.method(c"writeLong", c"(J)V")?;
    for i in 0..count {
        let text = (j.call_object_method_a)(env, source, callback, &Value { int: i32::from(i) });
        if (j.exception_check)(env) != 0 || text.is_null() { return None; }
        let mut row = [0; FIELDS];
        (j.get_long_region)(env, fields, 0, FIELDS as i32, row.as_mut_ptr());
        if (j.exception_check)(env) != 0 { return None; }
        stream.write(buffer, &encode(&row)?)?;
        (j.call_void_a)(env, stream.stream, write_utf, &Value { object: text });
        if (j.exception_check)(env) != 0 { return None; }
        (j.delete_local_ref)(env, text);
        (j.call_void_a)(env, stream.stream, write_long, &Value { long: row[12] });
        if (j.exception_check)(env) != 0 { return None; }
    }
    Some(())
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_IncidentHistoryWire_write(
    env: Env, _: Object, stream: Object, count: i32, total: i32, fields: Object, source: Object,
) -> u8 {
    u8::from(write_history(env, stream, count, total, fields, source).is_some())
}

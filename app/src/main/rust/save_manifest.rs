//! The RVSave v1/v2 numeric segment tail. Paths are Java modified UTF-8 on disk;
//! the OS adapter still reads them and resolves the pinned file before decoding this tail.
use crate::jni::{Env, Object};

const WIDTHS: [usize; 18] = [8, 8, 8, 4, 4, 1, 4, 8, 8, 8, 8, 8, 8, 4, 8, 8, 1, 8];
const BYTES: usize = 114;
type Fields = [i64; WIDTHS.len()];

fn encode(fields: &Fields) -> [u8; BYTES] {
    let mut out = [0; BYTES];
    let mut offset = 0;
    for (&width, &field) in WIDTHS.iter().zip(fields) {
        out[offset..offset + width].copy_from_slice(&field.to_be_bytes()[8 - width..]);
        offset += width;
    }
    out
}

fn decode(bytes: &[u8; BYTES]) -> Result<Fields, i32> {
    let mut fields = [0; WIDTHS.len()];
    let mut offset = 0;
    for (&width, field) in WIDTHS.iter().zip(&mut fields) {
        let input = &bytes[offset..offset + width];
        *field = match width {
            1 => i64::from(input[0]),
            4 => i64::from(i32::from_be_bytes(input.try_into().unwrap())),
            8 => i64::from_be_bytes(input.try_into().unwrap()),
            _ => unreachable!(),
        };
        offset += width;
    }
    let frame_bytes = match fields[5] {
        1 => 1,
        2 => 2,
        3 => 4,
        _ => return Err(1),
    } * fields[4];
    let [created, payload, frames, rate, channels, _, _, _, payload_offset,
        start, count, acquisition_offset, acquired, _, t0, t1, ..] = fields;
    let t0 = f64::from_bits(t0 as u64);
    let t1 = f64::from_bits(t1 as u64);
    // Bounds on channels must be established before using frame_bytes as a divisor.
    if !(1..=384_000).contains(&rate) || !(1..=2).contains(&channels) ||
        created < 0 || payload_offset < 0 || payload <= 0 || frames <= 0 ||
        payload / frame_bytes != frames || payload % frame_bytes != 0 ||
        acquisition_offset != payload_offset || acquired <= 0 || acquired > payload ||
        acquired % frame_bytes != 0 || start < 0 || count <= 0 ||
        start > acquired / frame_bytes - count || !t0.is_finite() || !t1.is_finite() ||
        t0 < 0.0 || t1 < t0
    {
        return Err(2);
    }
    // DataInputStream.readBoolean accepts any nonzero byte.
    fields[16] = i64::from(fields[16] != 0);
    Ok(fields)
}

unsafe fn sizes_match(env: Env, wire: Object, fields: Object) -> bool {
    let table = &**env;
    !wire.is_null() && !fields.is_null() &&
        (table.get_array_length)(env, wire) == BYTES as i32 &&
        (table.get_array_length)(env, fields) == WIDTHS.len() as i32
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_SaveSegmentWire_encodeTail(
    env: Env, _receiver: Object, wire: Object, fields: Object,
) -> u8 {
    if !sizes_match(env, wire, fields) { return 0; }
    let table = &**env;
    let mut values = [0; WIDTHS.len()];
    (table.get_long_region)(env, fields, 0, values.len() as i32, values.as_mut_ptr());
    if (table.exception_check)(env) != 0 { return 0; }
    let bytes = encode(&values);
    (table.set_byte_region)(env, wire, 0, BYTES as i32, bytes.as_ptr().cast());
    u8::from((table.exception_check)(env) == 0)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_SaveSegmentWire_decodeTail(
    env: Env, _receiver: Object, wire: Object, fields: Object,
) -> i32 {
    if !sizes_match(env, wire, fields) { return -1; }
    let table = &**env;
    let mut bytes = [0u8; BYTES];
    (table.get_byte_region)(env, wire, 0, BYTES as i32, bytes.as_mut_ptr().cast());
    if (table.exception_check)(env) != 0 { return -1; }
    match decode(&bytes) {
        Ok(values) => {
            (table.set_long_region)(env, fields, 0, values.len() as i32, values.as_ptr());
            if (table.exception_check)(env) == 0 { 0 } else { -1 }
        }
        Err(reason) => reason,
    }
}

// Persisted DurableSaveStage codes, never enum ordinals. A failed job can
// retain any decoded evidence; accepting a row never grants permission to
// release pins. A byte count of -1 means no fingerprint, distinct from zero.
#[export_name = "Java_app_smallthingz_reverb_SaveSegmentWire_output"]
pub extern "system" fn output(
    _: Env, _: Object, stage: i32, target: u8, staged: u8, published: u8, bytes: i64,
) -> i32 {
    match stage {
        _ if bytes < -1 => -1,
        1 | 2 | 9 => i32::from(target != 0 || bytes != -1),
        3 if target == 0 || staged != 0 => 0,
        3 => 2,
        4 | 5 if target != 0 && staged != 0 && bytes > 0 => 0,
        4 | 5 => 3,
        6 | 7 if target != 0 && staged == 0 && published != 0 && bytes > 0 => 0,
        6 | 7 => 4,
        8 => 0,
        _ => -1,
    }
}

// Admission is independent of the eventual fresh read and live object proof.
// Never replace either with facts from the caller's possibly stale record.
#[export_name = "Java_app_smallthingz_reverb_SaveSegmentWire_access"]
pub extern "system" fn access(
    _: Env, _: Object, stage: i32, action: i32, creation: u8, target: u8, proof: u8,
) -> u8 {
    match (action, stage) {
        (0, 1 | 9) => u8::from(creation == 0), // read interrupted pin plan
        (1, 3) => u8::from(target != 0 && proof == 0), // preserve WRITING evidence
        (2, 7 | 9) => 1, // terminal reread, not permission to unlink
        _ => 0,
    }
}

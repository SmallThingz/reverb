//! RVSave v1/v2 segment wire. A bounded slab decodes the exact original
//! modified-UTF path and numeric tail. Platform path/descriptor authority
//! remains separate from this lexical and wire validation.
use crate::jni::{Env, Object};
#[path = "save_manifest_write.rs"]
mod write;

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

const SLAB_ROWS: usize = 16;
const ROW_WORDS: usize = WIDTHS.len() + 2; // id, packed admitted name, then numeric tail
const SLAB_WORDS: usize = 1 + ROW_WORDS * SLAB_ROWS;
const MAX_MANIFEST: usize = 8 * 1024 * 1024;
const MAX_OBJECTS: usize = 16_384;
const MAX_UTF_UNITS: usize = 8192;
const PIN_UNITS: usize = 9;
const WINDOW: usize = 4 + SLAB_ROWS * (8 + 2 + PIN_UNITS * 3 + BYTES);

#[repr(u8)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum Status {
    Good,
    Eof,
    MalformedUtf,
    Oversized,
    Count,
    Id,
    Pin,
    Format,
    Geometry,
    Bridge,
}

struct SlabInput<F> {
    fetch: F,
    bytes: [u8; WINDOW],
    base: usize,
    size: usize,
    pos: usize,
    limit: usize,
    name_offset: usize,
}

impl<F: FnMut(usize, &mut [u8]) -> bool> SlabInput<F> {
    fn new(start: usize, limit: usize, fetch: F) -> Self {
        Self { fetch, bytes: [0; WINDOW], base: 0, size: 0, pos: start, limit, name_offset: 0 }
    }

    fn take<const N: usize>(&mut self) -> Result<[u8; N], Status> {
        let end = self.pos + N;
        if end > self.limit {
            // JVM readFully consumes the remainder before reporting EOF.
            self.pos = self.limit;
            return Err(Status::Eof);
        }
        if self.pos < self.base || end > self.base + self.size {
            self.base = self.pos;
            self.size = WINDOW.min(self.limit - self.pos);
            if !(self.fetch)(self.base, &mut self.bytes[..self.size]) {
                return Err(Status::Bridge);
            }
        }
        let at = self.pos - self.base;
        self.pos = end;
        self.bytes[at..at + N].try_into().map_err(|_| Status::Bridge)
    }

    fn unit(&mut self, end: usize) -> Result<u16, Status> {
        let first = self.take::<1>()?[0];
        let (mut code, extra) = match first {
            0x00..=0x7f => return Ok(u16::from(first)),
            0xc0..=0xdf => (u16::from(first & 31), 1),
            0xe0..=0xef => (u16::from(first & 15), 2),
            _ => return Err(Status::MalformedUtf),
        };
        if self.pos + extra > end {
            return Err(Status::MalformedUtf);
        }
        for _ in 0..extra {
            let byte = self.take::<1>()?[0];
            if byte & 0xc0 != 0x80 {
                return Err(Status::MalformedUtf);
            }
            code = (code << 6) | u16::from(byte & 63);
        }
        // Java's modified UTF permits overlong code units, raw ASCII NUL, and
        // lone surrogates. The pin syntax (not UTF decoding) excludes them.
        Ok(code)
    }

    fn name(&mut self, prefix: &mut [u16; PIN_UNITS]) -> Result<usize, Status> {
        self.name_offset = self.pos;
        let n = u16::from_be_bytes(self.take::<2>()?) as usize;
        let end = self.pos + n;
        if end > self.limit {
            // readUTF reads ALL declared bytes before checking any encoding.
            self.pos = self.limit;
            return Err(Status::Eof);
        }
        let mut units = 0;
        while self.pos < end {
            match self.unit(end) {
                Ok(code) => {
                    if units < prefix.len() { prefix[units] = code; }
                    units += 1;
                }
                Err(Status::MalformedUtf) => {
                    self.pos = end;
                    return Err(Status::MalformedUtf);
                }
                Err(status) => return Err(status),
            }
        }
        if units > MAX_UTF_UNITS { Err(Status::Oversized) } else { Ok(units) }
    }

    fn row(&mut self, out: &mut [i64]) -> Result<(), Status> {
        let id = i64::from_be_bytes(self.take::<8>()?);
        let mut prefix = [0u16; PIN_UNITS];
        let units = self.name(&mut prefix)?;
        // These checks follow Java text(), including its length and UTF errors.
        if u32::try_from(id).is_err() { return Err(Status::Id); }
        let name = prefix.get(..units).filter(|chars| crate::pcm_reference::pin(chars)).ok_or(Status::Pin)?;
        let tail = self.take::<BYTES>()?;
        let fields = decode(&tail).map_err(|reason| if reason == 1 { Status::Format } else { Status::Geometry })?;
        // Keep the exact digits including leading zeros; the lowercase prefix
        // is guaranteed by the shared pin grammar. No JNI String per row.
        let mut packed = (units as i64) << 40;
        for (i, &digit) in name[4..].iter().enumerate() {
            packed |= i64::from(digit) << (8 * i);
        }
        out[0] = id;
        out[1] = packed;
        out[2..].copy_from_slice(&fields);
        Ok(())
    }

    fn slab(&mut self, remaining: i32, fields: &mut [i64; SLAB_WORDS]) -> Result<usize, Status> {
        let remaining = if remaining == -1 {
            i32::from_be_bytes(self.take::<4>()?)
        } else { remaining };
        if !(0..=MAX_OBJECTS as i32).contains(&remaining) { return Err(Status::Count); }
        fields[0] = i64::from(remaining);
        let rows = (remaining as usize).min(SLAB_ROWS);
        for row in fields[1..].chunks_exact_mut(ROW_WORDS).take(rows) {
            self.row(row)?;
        }
        Ok(1 + rows * ROW_WORDS)
    }

    fn result(&self, status: Status) -> i64 {
        ((status as i64) << 56) | ((self.name_offset as i64) << 32) | self.pos as i64
    }
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_SaveSegmentWire_decodeSegments(
    env: Env, _: Object, input: Object, start: i32, limit: i32, remaining: i32, output: Object,
) -> i64 {
    let j = &**env;
    if input.is_null() || output.is_null() || start < 0 || limit < start
        || limit > MAX_MANIFEST as i32 || limit > (j.get_array_length)(env, input)
        || (j.get_array_length)(env, output) != SLAB_WORDS as i32
        || !(-1..=MAX_OBJECTS as i32).contains(&remaining)
    {
        return (Status::Bridge as i64) << 56;
    }

    let mut slab = SlabInput::new(start as usize, limit as usize, |offset, bytes: &mut [u8]| {
        (j.get_byte_region)(env, input, offset as i32, bytes.len() as i32, bytes.as_mut_ptr().cast());
        (j.exception_check)(env) == 0
    });
    let mut values = [0; SLAB_WORDS];
    let used = match slab.slab(remaining, &mut values) {
        Ok(used) => used,
        Err(status) => return slab.result(status),
    };
    (j.set_long_region)(env, output, 0, used as i32, values.as_ptr());
    slab.result(if (j.exception_check)(env) == 0 { Status::Good } else { Status::Bridge })
}

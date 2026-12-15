//! Released RVIX v2 input. The platform owns the open descriptor, exact
//! stream reads, CRC32 throughput and closing error. Validation does not
//! authorize PCM membership before reconciliation with opened RVCH records.
#[path = "timeline.rs"]
mod timeline;
use crate::capture_writer::{index_span, reverb_writer_order, INDEX_CRC, INDEX_HEADER, INDEX_ROW};
use crate::jni::{ByteStream, Env, Object, Value};
use core::ptr;

const MAX_INDEX_BYTES: i32 = 64 * 1024 * 1024;
const BLOCK: usize = 64 * 1024;
const BODY: usize = (BLOCK - INDEX_HEADER - INDEX_CRC) / INDEX_ROW * INDEX_ROW;
const HEADER: usize = 12; // generation:i64, next id:u32
const ROW: usize = 20; // id:u32, created:i64, rate:i32, channel/format:u32

fn u32le(data: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(data[offset..offset + 4].try_into().unwrap())
}

fn project(block: &mut [u8], header: usize, body: usize) -> &[u8] {
    let rows = body / INDEX_ROW;
    for slot in 0..rows {
        let source = header + slot * INDEX_ROW;
        let dest = slot * ROW;
        let id = u32le(block, source);
        let created: [u8; 8] = block[source + 8..source + 16].try_into().unwrap();
        let rate = u32le(block, source + 32);
        let codes = u32le(block, source + 36) | (u32le(block, source + 40) << 8);
        block[dest..dest + 4].copy_from_slice(&id.to_le_bytes());
        block[dest + 4..dest + 12].copy_from_slice(&created);
        block[dest + 12..dest + 16].copy_from_slice(&rate.to_le_bytes());
        block[dest + 16..dest + ROW].copy_from_slice(&codes.to_le_bytes());
    }
    &block[..rows * ROW]
}

extern "C" {
    fn malloc(size: usize) -> Object;
    fn free(data: Object);
}

struct Ids(*mut u32);
impl Drop for Ids {
    fn drop(&mut self) {
        unsafe { free(self.0.cast()) }
    }
}

unsafe fn failure(env: Env, class: &core::ffi::CStr, message: &core::ffi::CStr) {
    let j = &**env;
    if (j.exception_check)(env) != 0 { return; }
    let kind = (j.find_class)(env, class.as_ptr());
    if !kind.is_null() { (j.throw_new)(env, kind, message.as_ptr()); }
}

// The fast ordered span proof rules out duplicate IDs below a complete
// lap. A sparse multi-lap stream uses the existing cold duplicate checker.
unsafe fn unique(env: Env, packed: Object, count: usize, work: &mut [u8]) -> Option<bool> {
    let j = &**env;
    let ids = Ids(malloc(count * 4).cast());
    if ids.0.is_null() {
        failure(env, c"java/lang/OutOfMemoryError", c"Unable to check chunk index IDs");
        return None;
    }
    let tile = work.len() / ROW;
    for first in (0..count).step_by(tile) {
        let n = tile.min(count - first);
        (j.get_byte_region)(env, packed, (HEADER + first * ROW) as i32, (n * ROW) as i32, work.as_mut_ptr().cast());
        if (j.exception_check)(env) != 0 { return None; }
        for i in 0..n {
            ids.0.add(first + i).write(u32le(work, i * ROW));
        }
    }
    match reverb_writer_order(ids.0, count as i32, -1) {
        -2 => Some(false),
        n if n == count as i32 => Some(true),
        _ => {
            failure(env, c"java/io/IOException", c"Unable to check chunk index IDs");
            None
        }
    }
}

#[inline(never)]
unsafe fn decode(env: Env, input: Object, len: usize, supersede: i64, work: &mut [u8]) -> Option<Object> {
    let bytes = len as i32;
    let body = len - INDEX_HEADER - INDEX_CRC;
    let count = body / INDEX_ROW;
    let j = &**env;
    let stream = ByteStream::new(env, input, c"readFully")?;
    let checksum = stream.method(c"checksum", c"([BI)I")?;
    let read = (j.new_byte_array)(env, len.min(BLOCK) as i32);
    if read.is_null() { return None; }

    let mut projected = ptr::null_mut();
    let mut consumed = 0;
    let mut prior = -1;
    let mut span = 0;
    let mut next = 0;
    let mut good = body % INDEX_ROW == 0;
    loop {
        let header = if consumed == 0 { INDEX_HEADER } else { 0 };
        let payload = BODY.min(body - consumed);
        let last = consumed + payload == body;
        let physical = header + payload + if last { INDEX_CRC } else { 0 };
        // Even an invalid candidate or an older B must finish the observed
        // read. I/O failure and truncation are not a harmless corrupt slot.
        stream.run(read, physical)?;
        if good && header != 0 {
            (j.get_byte_region)(env, read, 0, header as i32, work.as_mut_ptr().cast());
            if (j.exception_check)(env) != 0 { return None; }
            let generation = i64::from_le_bytes(work[8..16].try_into().unwrap());
            // Compare BEFORE decoding magic, as the old B skip did. Losing B
            // can drain the Java buffer without copying its wire bytes to Rust.
            if supersede > 0 && generation <= supersede {
                good = false;
            }
            next = i64::from(u32le(work, 16));
        }
        if good {
            (j.get_byte_region)(env, read, header as i32, (physical - header) as i32,
                work.as_mut_ptr().add(header).cast());
            if (j.exception_check)(env) != 0 { return None; }
            match index_span(&work[..physical], bytes, prior, if last { next } else { -1 }) {
                None => good = false,
                Some(block) => {
                    span += block;
                    if !last { prior = i64::from(u32le(work, physical - INDEX_ROW)); }
                    let covered = header + payload;
                    let args = [Value { object: read }, Value { int: covered as i32 }];
                    let crc = (j.call_int_a)(env, input, checksum, args.as_ptr()) as u32;
                    if (j.exception_check)(env) != 0 { return None; }
                    if last && crc != u32le(work, covered) {
                        good = false;
                    }
                }
            }
        }

        if good {
            if header != 0 {
                projected = (j.new_byte_array)(env, (HEADER + count * ROW) as i32);
                if projected.is_null() { return None; }
                (j.set_byte_region)(env, projected, 0, HEADER as i32, work[8..20].as_ptr().cast());
                if (j.exception_check)(env) != 0 { return None; }
            }
            let out = project(work, header, payload);
            if !out.is_empty() {
                (j.set_byte_region)(env, projected, (HEADER + consumed / INDEX_ROW * ROW) as i32,
                    out.len() as i32, out.as_ptr().cast());
                if (j.exception_check)(env) != 0 { return None; }
            }
        }
        if last { break; }
        consumed += payload;
    }
    if !good { return None; }
    if span >= 0x1_0000_0000 && !unique(env, projected, count, work)? { return None; }
    Some(projected)
}

// Keep size-specific page probes/zeroing out of the shared decoder and the
// JNI dispatch. The backing address changes, never the stream read grouping.
#[inline(never)]
unsafe fn decode_with_work<const N: usize>(
    env: Env, input: Object, len: usize, supersede: i64,
) -> Option<Object> {
    decode(env, input, len, supersede, &mut [0; N])
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_CaptureWriter_readIndex(
    env: Env, _: Object, input: Object, bytes: i32, supersede: i64,
) -> Object {
    const SMALL: usize = 4096;
    const MEDIUM: usize = BLOCK / 2;
    if bytes < (INDEX_HEADER + INDEX_CRC) as i32 || bytes > MAX_INDEX_BYTES {
        return ptr::null_mut();
    }
    let len = bytes as usize;
    (if len <= SMALL {
        decode_with_work::<SMALL>(env, input, len, supersede)
    } else if len <= MEDIUM {
        decode_with_work::<MEDIUM>(env, input, len, supersede)
    } else {
        decode_with_work::<BLOCK>(env, input, len, supersede)
    }).unwrap_or(ptr::null_mut())
}

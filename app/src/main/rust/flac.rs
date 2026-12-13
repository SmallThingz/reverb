//! Metadata only. Android MediaCodec remains the PCM encoder and decoder.
//! Short reads refill one bounded window; never retain a VM pointer across I/O.
use crate::jni::{Env, Object};
use core::ptr::null_mut;

const WINDOW: usize = 192;
const KEY: &[u8] = b"REVERB_COMPRESSION_LEVEL";
const MAGIC: &[u8] = b"fLaC";
type Result<T> = core::result::Result<T, i32>;

struct Block<'a> {
    read: &'a mut dyn FnMut(&mut [u8], usize) -> bool,
    left: usize,
    data: [u8; WINDOW],
    pos: usize,
    end: usize,
}

impl Block<'_> {
    // Consume n bytes, retaining at most N. Limit reads to this block so the
    // outer fingerprint stream ends precisely at the first encoded frame.
    fn take<const N: usize>(&mut self, mut n: usize) -> Result<[u8; N]> {
        if n > self.left { return Err(-1); }
        let mut out = [0; N];
        let mut copied = 0;
        while n != 0 {
            if self.pos == self.end {
                // Consume opaque payload on the Java side in bulk. It must
                // still pass through digesting streams; never seek past it.
                if copied == N && n > WINDOW {
                    if !(self.read)(&mut [], n) { return Err(-1); }
                    self.left -= n;
                    break;
                }
                self.pos = 0;
                self.end = self.left.min(WINDOW);
                if !(self.read)(&mut self.data[..self.end], 0) { return Err(-1); }
            }
            let step = n.min(self.end - self.pos);
            let keep = step.min(N - copied);
            out[copied..copied + keep].copy_from_slice(&self.data[self.pos..self.pos + keep]);
            copied += keep;
            self.pos += step;
            self.left -= step;
            n -= step;
        }
        Ok(out)
    }

    fn length(&mut self, missing: i32, invalid: i32, unit: usize) -> Result<usize> {
        if self.left < 4 { return Err(missing); }
        let word = if self.end - self.pos >= 4 {
            self.left -= 4;
            self.pos += 4;
            self.data[self.pos - 4..self.pos].try_into().unwrap()
        } else { self.take(4)? };
        let n = u32::from_le_bytes(word) as usize;
        if n > self.left / unit { return Err(invalid); }
        Ok(n)
    }

    fn comments(&mut self) -> Result<i32> {
        let vendor = self.length(-9, -10, 1)?;
        self.take::<0>(vendor)?;
        let count = self.length(-11, -12, 4)?;
        let (mut matched, mut level) = (false, 0);
        for _ in 0..count {
            let len = self.length(-9, -10, 1)?;
            if len < KEY.len() + 1 {
                if len != 0 { self.take::<0>(len)?; }
                continue;
            }
            // Even a malformed value counts toward ambiguity. The full key,
            // delimiter and valid single digit fit regardless of case folding.
            let head = self.take::<50>(len)?;
            let Some(at) = head[..len.min(head.len())].iter().position(|&b| b == b'=') else { continue };
            if !compression_key(&head[..at]) { continue; }
            level = if !matched && len == at + 2 && matches!(head.get(at + 1), Some(b'0'..=b'8')) {
                i32::from(head[at + 1] - b'0') + 1
            } else { 0 };
            matched = true;
        }
        if self.left != 0 { return Err(-13); }
        Ok(level)
    }

    fn scan(&mut self, info: &mut [i64; 4], md5: &mut [u8; 16]) -> Result<i32> {
        self.left = 4;
        if self.take::<4>(4)? != MAGIC { return Err(-2); }
        let mut total = 4;
        let mut comments = None;
        for index in 0..64 {
            self.left = 4;
            let [flags, a, b, c] = self.take::<4>(4)?;
            let kind = flags & 127;
            let size = u32::from_be_bytes([0,a,b,c]) as usize;
            total += 4 + size;
            if size > 1_048_576 || total > 4_194_304 { return Err(-4); }
            self.left = size;
            if kind == 4 && index != 0 && comments.is_none() {
                let parsed = self.comments();
                // Preserve read failure precedence over malformed metadata,
                // without a second read if the first threw an I/O exception.
                if parsed != Err(-1) { self.take::<0>(self.left)?; }
                comments = Some(parsed?);
            } else {
                let data = self.take::<34>(size)?;
                if index == 0 && (kind != 0 || size != 34) { return Err(-5); }
                match kind {
                    0 if index != 0 => return Err(-6),
                    0 => {
                        let min = u16::from_be_bytes([data[0],data[1]]);
                        let max = u16::from_be_bytes([data[2],data[3]]);
                        let packed = u64::from_be_bytes(data[10..18].try_into().unwrap());
                        let rate = (packed >> 44) as i64;
                        let channels = ((packed >> 41) & 7) as i64 + 1;
                        let bits = ((packed >> 36) & 31) + 1;
                        let frames = (packed & 0xf_ffff_ffff) as i64;
                        if !(1..=655350).contains(&rate) || channels > 2 || bits != 16 ||
                            frames == 0 || min < 16 || max < min { return Err(-7); }
                        md5.copy_from_slice(&data[18..]);
                        *info = [rate, channels, frames, 0];
                    }
                    4 => return Err(-8),
                    127 => return Err(-14),
                    _ => (),
                }
            }
            if flags & 128 != 0 {
                info[3] = total as i64;
                return Ok(comments.unwrap_or(0));
            }
        }
        Err(-3)
    }
}

// Kotlin equals(ignoreCase = true) also recognizes long s and both
// dotted/dotless I. Invalid UTF-8 cannot equal an ASCII key.
fn compression_key(name: &[u8]) -> bool {
    if name.len() == KEY.len() { return name.eq_ignore_ascii_case(KEY); }
    if name.len() < KEY.len() { return false; }
    let Ok(text) = core::str::from_utf8(name) else { return false };
    text.chars().map(|c| match c {
        'ı' | 'İ' => 'I',
        'ſ' => 'S',
        c => c.to_ascii_uppercase(),
    }).eq(KEY.iter().copied().map(char::from))
}

#[export_name = "Java_app_smallthingz_reverb_FlacWire_scan"]
unsafe extern "system" fn scan(env: Env, _: Object, source: Object, bytes: Object, fields: Object) -> i32 {
    let j = &**env;
    if bytes.is_null() { return -1; }
    let len = (j.get_array_length)(env, bytes);
    let reader = if source.is_null() { None } else {
        if len < WINDOW as i32 || fields.is_null() || (j.get_array_length)(env, fields) < 4 { return -1; }
        let Some(test) = crate::recorder::predicate(env, source) else { return -1 };
        Some(test)
    };
    let mut offset = 0;
    let mut read = |dst: &mut [u8], discard: usize| {
        if discard > 0 {
            if let Some(test) = &reader { return test(-(discard as i32)) == Some(true); }
            offset += discard as i32;
            return true;
        }
        let n = dst.len() as i32;
        if let Some(test) = &reader {
            if test(n) != Some(true) { return false; }
        }
        (j.get_byte_region)(env, bytes, offset, n, dst.as_mut_ptr().cast());
        if reader.is_none() { offset += n; }
        (j.exception_check)(env) == 0
    };
    let mut block = Block { read: &mut read, left: len as usize, data: [0; WINDOW], pos: 0, end: 0 };
    if source.is_null() { return block.comments().unwrap_or_else(|e| e); }
    let mut info = [0; 4];
    let mut md5 = [0; 16];
    match block.scan(&mut info, &mut md5) {
        Err(error) => error,
        Ok(level) => {
            (j.set_long_region)(env, fields, 0, 4, info.as_ptr());
            if (j.exception_check)(env) == 0 { (j.set_byte_region)(env, bytes, 0, 16, md5.as_ptr().cast()); }
            level
        }
    }
}

#[export_name = "Java_app_smallthingz_reverb_FlacWire_header"]
unsafe extern "system" fn header(env: Env, _: Object, config: Object, level: i32) -> Object {
    if config.is_null() || !(0..=8).contains(&level) { return null_mut(); }
    let j = &**env;
    let n = (j.get_array_length)(env, config);
    if n != 34 && n < 42 { return null_mut(); }
    let mut out = [0u8; 90];
    let offset = if n == 34 { 8 } else { 0 };
    (j.get_byte_region)(env, config, 0, 42-offset, out[offset as usize..].as_mut_ptr().cast());
    if (j.exception_check)(env) != 0 || n != 34 && &out[..4] != MAGIC { return null_mut(); }
    out[..8].copy_from_slice(b"fLaC\0\0\0\x22");
    out[42..64].copy_from_slice(b"\x84\0\0\x2c\x06\0\0\0Reverb\x01\0\0\0\x1a\0\0\0");
    out[64..88].copy_from_slice(KEY);
    out[88..].copy_from_slice(&[b'=', b'0' + level as u8]);
    let result = (j.new_byte_array)(env, 90);
    if !result.is_null() { (j.set_byte_region)(env, result, 0, 90, out.as_ptr().cast()); }
    result
}

#[export_name = "Java_app_smallthingz_reverb_FlacWire_finish"]
unsafe extern "system" fn finish(env: Env, _: Object, out: Object, rate: i32, channels: i32, frames: i64, md5: Object) -> u8 {
    let j = &**env;
    if !(1..=655350).contains(&rate) || !(1..=2).contains(&channels) || !(1..=0xf_ffff_ffff).contains(&frames)
        || out.is_null() || md5.is_null() || (j.get_array_length)(env, out) != 90 || (j.get_array_length)(env, md5) != 16 { return 0; }
    let mut data = [0u8;24];
    let packed = (i64::from(rate) << 44) | (i64::from(channels - 1) << 41) | (15 << 36) | frames;
    data[..8].copy_from_slice(&packed.to_be_bytes());
    (j.get_byte_region)(env, md5, 0, 16, data[8..].as_mut_ptr().cast());
    if (j.exception_check)(env) != 0 { return 0; }
    (j.set_byte_region)(env, out, 18, 24, data.as_ptr().cast());
    1
}

/// One plan per decoded block, not per PCM frame. Raw extractors retain
/// their entire block for later reads, whereas codec buffers expire on return.
#[export_name = "Java_app_smallthingz_reverb_FlacWire_slice"]
extern "system" fn slice(
    _: Env, _: Object, rate: i32, frames: i64, width: i32, stamp_us: i64, bytes: i32,
    target: i64, remaining: i64, raw: u8,
) -> i64 {
    if !matches!(width, 2 | 4) || bytes < 0 || bytes % width != 0
        || raw != 0 && (bytes == 0 || bytes > 65536 * width) {
        return -1;
    }
    let available = i64::from(bytes / width);
    if !(1..=655350).contains(&rate) || !(1..=0xf_ffff_ffff).contains(&frames)
        || !(0..=frames).contains(&target) || !(0..=frames - target).contains(&remaining) {
        return -2;
    }
    // JVM Math.round: nearest, ties toward +infinity. Don't add .5 before
    // truncating: rounding the sum can incorrectly promote a preceding float.
    let scaled = stamp_us as f64 * f64::from(rate) / 1_000_000.0;
    let base = scaled as i64;
    let first = base + i64::from(scaled - base as f64 >= 0.5);
    if scaled < -0.5 || first > frames - available { return -2; }
    if first > target && available > 0 { return -3; }
    let skip = (target - first).clamp(0, available);
    let take = remaining.min(available - skip);
    // Raw: 36-bit absolute block start + up to 65536 frames. Codec:
    // relative skip and count (both bounded by Int.MAX_VALUE / width).
    if raw != 0 { (first << 17) | take } else { (skip << 32) | take }
}

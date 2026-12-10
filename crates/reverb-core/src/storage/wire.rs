//! Android wire primitives: little-endian PCM metadata and Java Data{Input,Output}Stream.
use super::invalid;
use crate::audio::{PcmFormat, SampleEncoding};
use std::io::{self, Read};

pub(super) const MAX_STATE: usize = 8 * 1024 * 1024;
pub(super) const MAX_OBJECTS: usize = 16_384;
pub(super) const MAX_SIGNED: u64 = i64::MAX as u64;
pub(super) fn le32(bytes: &[u8], at: usize) -> u32 {
    u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
}
pub(super) fn le64(bytes: &[u8], at: usize) -> u64 {
    u64::from_le_bytes(bytes[at..at + 8].try_into().unwrap())
}
pub(super) fn put32(bytes: &mut [u8], at: usize, value: u32) {
    bytes[at..at + 4].copy_from_slice(&value.to_le_bytes());
}
pub(super) fn put64(bytes: &mut [u8], at: usize, value: u64) {
    bytes[at..at + 8].copy_from_slice(&value.to_le_bytes());
}
pub(super) fn encoding(value: u32) -> io::Result<SampleEncoding> {
    match value {
        1 => Ok(SampleEncoding::U8), 2 => Ok(SampleEncoding::I16), 3 => Ok(SampleEncoding::F32),
        _ => Err(invalid("unknown PCM encoding")),
    }
}
pub(super) fn code(value: SampleEncoding) -> u32 {
    match value { SampleEncoding::U8 => 1, SampleEncoding::I16 => 2, SampleEncoding::F32 => 3 }
}
pub(super) fn width(format: &PcmFormat) -> u64 {
    u64::from(format.channels) * (1 << (code(format.encoding) - 1))
}
pub(super) fn format(rate: u32, channels: u32, sample: u32) -> io::Result<PcmFormat> {
    if !(1..=i32::MAX as u32).contains(&rate) || !(1..=2).contains(&channels) {
        return Err(invalid("invalid PCM format"));
    }
    Ok(PcmFormat { sample_rate: rate, channels: channels as u16, encoding: encoding(sample)? })
}
pub(super) fn same_format(a: &PcmFormat, b: &PcmFormat) -> bool {
    a.sample_rate == b.sample_rate && a.channels == b.channels && code(a.encoding) == code(b.encoding)
}

#[derive(Clone, Copy)]
pub(super) struct Crc(u32);
const CRC_TABLE: [u32; 256] = {
    let mut table = [0; 256];
    let mut i = 0;
    while i < 256 {
        let mut n = i as u32;
        let mut bit = 0;
        while bit < 8 {
            n = (n >> 1) ^ if n & 1 != 0 { 0xedb8_8320 } else { 0 };
            bit += 1;
        }
        table[i] = n;
        i += 1;
    }
    table
};
impl Crc {
    pub(super) fn new() -> Self { Self(!0) }
    pub(super) fn update(&mut self, bytes: &[u8]) {
        for &b in bytes { self.0 = (self.0 >> 8) ^ CRC_TABLE[((self.0 as u8) ^ b) as usize]; }
    }
    pub(super) fn value(self) -> u32 { !self.0 }
}
pub(super) fn crc(bytes: &[u8]) -> u32 {
    let mut state = Crc::new();
    state.update(bytes);
    state.value()
}

pub(super) struct Decoder<'a>(&'a [u8]);
impl<'a> Decoder<'a> {
    pub(super) fn checked(bytes: &'a [u8]) -> io::Result<Self> {
        if !(8..=MAX_STATE).contains(&bytes.len()) { return Err(invalid("journal size")); }
        let (body, checksum) = bytes.split_at(bytes.len() - 8);
        if u64::from(crc(body)) != u64::from_be_bytes(checksum.try_into().unwrap()) {
            return Err(invalid("journal checksum"));
        }
        Ok(Self(body))
    }
    pub(super) fn take(&mut self, size: usize) -> io::Result<&'a [u8]> {
        if size > self.0.len() { return Err(invalid("truncated journal")); }
        let (head, tail) = self.0.split_at(size);
        self.0 = tail;
        Ok(head)
    }
    pub(super) fn byte(&mut self) -> io::Result<u8> { Ok(self.take(1)?[0]) }
    pub(super) fn boolean(&mut self) -> io::Result<bool> {
        match self.byte()? { 0 => Ok(false), 1 => Ok(true), _ => Err(invalid("journal boolean")) }
    }
    pub(super) fn int(&mut self) -> io::Result<u32> {
        Ok(u32::from_be_bytes(self.take(4)?.try_into().unwrap()))
    }
    pub(super) fn long(&mut self) -> io::Result<u64> {
        Ok(u64::from_be_bytes(self.take(8)?.try_into().unwrap()))
    }
    pub(super) fn number(&mut self) -> io::Result<u64> {
        let value = self.long()?;
        if value > MAX_SIGNED { return Err(invalid("negative journal number")); }
        Ok(value)
    }
    pub(super) fn double(&mut self) -> io::Result<f64> {
        let value = f64::from_bits(self.long()?);
        if !value.is_finite() { return Err(invalid("nonfinite journal time")); }
        Ok(value)
    }
    pub(super) fn count(&mut self, max: usize) -> io::Result<usize> {
        let n = self.int()? as usize;
        if n > max { return Err(invalid("journal entry count")); }
        Ok(n)
    }
    pub(super) fn text(&mut self) -> io::Result<String> {
        self.text_bounded(8192)
    }
    pub(super) fn text_bounded(&mut self, max_units: usize) -> io::Result<String> {
        let length = u16::from_be_bytes(self.take(2)?.try_into().unwrap()) as usize;
        if length > max_units.saturating_mul(3) { return Err(invalid("journal string length")); }
        let mut input = self.take(length)?;
        let mut units = Vec::with_capacity(length.min(max_units));
        while !input.is_empty() {
            let a = input[0];
            let (n, mut value) = match a {
                1..=127 => (1, u16::from(a)),
                0xc0..=0xdf => (2, u16::from(a & 31)),
                0xe0..=0xef => (3, u16::from(a & 15)),
                _ => return Err(invalid("invalid modified UTF-8")),
            };
            if input.len() < n || units.len() >= max_units { return Err(invalid("journal string length")); }
            for &b in &input[1..n] {
                if b & 0xc0 != 0x80 { return Err(invalid("invalid modified UTF-8 continuation")); }
                value = (value << 6) | u16::from(b & 63);
            }
            if (n == 2 && value != 0 && value < 128) || (n == 3 && value < 2048) {
                return Err(invalid("noncanonical modified UTF-8"));
            }
            units.push(value);
            input = &input[n..];
        }
        String::from_utf16(&units).map_err(|_| invalid("invalid UTF-16 journal string"))
    }
    pub(super) fn eof(self) -> io::Result<()> {
        if self.0.is_empty() { Ok(()) } else { Err(invalid("trailing journal data")) }
    }
}

pub(super) struct Encoder(Vec<u8>);
impl Encoder {
    pub(super) fn new() -> Self { Self(Vec::new()) }
    pub(super) fn put(&mut self, bytes: &[u8]) -> io::Result<()> {
        if bytes.len() > MAX_STATE - 8 - self.0.len() { return Err(invalid("journal overflow")); }
        self.0.extend_from_slice(bytes);
        Ok(())
    }
    pub(super) fn byte(&mut self, b: u8) -> io::Result<()> { self.put(&[b]) }
    pub(super) fn int(&mut self, v: u32) -> io::Result<()> { self.put(&v.to_be_bytes()) }
    pub(super) fn long(&mut self, v: u64) -> io::Result<()> { self.put(&v.to_be_bytes()) }
    pub(super) fn text(&mut self, value: &str) -> io::Result<()> {
        self.text_bounded(value, 8192)
    }
    pub(super) fn text_bounded(&mut self, value: &str, max_units: usize) -> io::Result<()> {
        let start = self.0.len();
        self.put(&[0, 0])?;
        for (i, c) in value.encode_utf16().enumerate() {
            if i >= max_units { return Err(invalid("journal string length")); }
            match c {
                1..=127 => self.byte(c as u8)?,
                0..=2047 => self.put(&[0xc0 | (c >> 6) as u8, 0x80 | (c & 63) as u8])?,
                _ => self.put(&[0xe0 | (c >> 12) as u8, 0x80 | ((c >> 6) & 63) as u8, 0x80 | (c & 63) as u8])?,
            }
        }
        let length = u16::try_from(self.0.len() - start - 2).map_err(|_| invalid("journal UTF byte length"))?;
        self.0[start..start + 2].copy_from_slice(&length.to_be_bytes());
        Ok(())
    }
    pub(super) fn finish(mut self) -> Vec<u8> {
        let checksum = u64::from(crc(&self.0));
        self.0.extend_from_slice(&checksum.to_be_bytes());
        self.0
    }
}

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
pub(super) fn b64(bytes: &[u8]) -> String {
    let mut output = String::new();
    let (mut value, mut bits) = (0u32, 0);
    for &b in bytes {
        value = (value << 8) | u32::from(b);
        bits += 8;
        while bits >= 6 {
            bits -= 6;
            output.push(B64[((value >> bits) & 63) as usize] as char);
        }
    }
    if bits != 0 { output.push(B64[((value << (6 - bits)) & 63) as usize] as char); }
    output
}
pub(super) fn unb64(text: &str) -> io::Result<String> {
    let (mut value, mut bits) = (0u32, 0);
    let mut bytes = Vec::with_capacity(text.len() * 3 / 4);
    for b in text.bytes() {
        let n = B64.iter().position(|&v| v == b).ok_or_else(|| invalid("invalid base64 field"))?;
        value = (value << 6) | n as u32;
        bits += 6;
        if bits >= 8 { bits -= 8; bytes.push((value >> bits) as u8); }
    }
    if bits >= 6 || value & ((1 << bits) - 1) != 0 { return Err(invalid("noncanonical base64 field")); }
    String::from_utf8(bytes).map_err(|_| invalid("invalid journal UTF-8"))
}
pub(super) fn uuid_valid(value: &str) -> bool {
    value.len() == 36 && value.bytes().enumerate().all(|(n, b)| {
        if matches!(n, 8 | 13 | 18 | 23) { b == b'-' }
        else { b.is_ascii_digit() || (b'a'..=b'f').contains(&b) }
    })
}
pub(super) fn uuid() -> io::Result<String> {
    let mut bytes = [0; 16];
    std::fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    let hex = super::filesystem::hex(&bytes);
    Ok(format!("{}-{}-{}-{}-{}", &hex[..8], &hex[8..12], &hex[12..16], &hex[16..20], &hex[20..]))
}

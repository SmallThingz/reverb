//! Native FLAC for Reverb's supported mono/stereo, 16-bit PCM export and playback.
use super::{
    digest::{Md5, Sha256}, invalid_data, invalid_input, require_eof_checked, verify_container,
    AudioFingerprint, AudioOutput, FrameSource, PcmFormat, SampleEncoding,
};
use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom, Write};

pub const DEFAULT_FLAC_COMPRESSION: u8 = 5;
pub const MAX_SAMPLE_FRAMES: u64 = (1 << 36) - 1;
const MAX_ENCODED_FRAME: usize = 0xff_ffff;
const MAX_CHECKPOINTS: usize = 2048;

pub fn validate_format(format: PcmFormat) -> io::Result<()> {
    format.validate()?;
    if format.encoding != SampleEncoding::I16 || format.sample_rate > 655_350 {
        return Err(invalid_input("FLAC requires 16-bit PCM and a valid FLAC sample rate"));
    }
    Ok(())
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct FlacInfo {
    pub format: PcmFormat,
    pub frame_count: u64,
    pub pcm_md5: [u8; 16],
    pub header_bytes: u64,
    pub compression_level: Option<u8>,
    pub min_block_frames: u16,
    pub max_block_frames: u16,
}

impl FlacInfo {
    pub fn duration_millis(self) -> u64 { self.frame_count * 1000 / self.format.sample_rate as u64 }
}

fn truncated(error: io::Error) -> io::Error {
    if error.kind() == io::ErrorKind::UnexpectedEof { invalid_data("Truncated FLAC stream") } else { error }
}

fn exact(input: &mut impl Read, bytes: &mut [u8]) -> io::Result<()> {
    input.read_exact(bytes).map_err(truncated)
}

fn skip(input: &mut impl Read, mut len: usize, scratch: &mut [u8]) -> io::Result<()> {
    while len != 0 {
        let n = len.min(scratch.len());
        exact(input, &mut scratch[..n])?;
        len -= n;
    }
    Ok(())
}

fn comments(input: &mut impl Read, len: usize, scratch: &mut [u8]) -> io::Result<Option<u8>> {
    fn word(input: &mut impl Read) -> io::Result<usize> {
        let mut value = [0; 4];
        exact(input, &mut value)?;
        Ok(u32::from_le_bytes(value) as usize)
    }
    fn field(input: &mut io::Take<impl Read>) -> io::Result<usize> {
        let n = word(input)?;
        if n as u64 > input.limit() { return Err(invalid_data("Invalid FLAC comment length")); }
        Ok(n)
    }
    const KEY: &[u8] = b"REVERB_COMPRESSION_LEVEL=";
    let mut block = input.take(len as u64);
    let vendor = field(&mut block)?;
    skip(&mut block, vendor, scratch)?;
    let n = word(&mut block)?;
    if n as u64 > block.limit() / 4 { return Err(invalid_data("Invalid FLAC comment count")); }
    let mut result = None;
    let mut seen = 0;
    let mut prefix = [0; KEY.len() + 1];
    for _ in 0..n {
        let len = field(&mut block)?;
        let take = len.min(prefix.len());
        exact(&mut block, &mut prefix[..take])?;
        if len >= KEY.len() && prefix[..KEY.len()].eq_ignore_ascii_case(KEY) {
            seen += 1;
            let value = prefix[KEY.len()];
            if len == prefix.len() && matches!(value, b'0'..=b'8') { result = Some(value - b'0'); }
        }
        skip(&mut block, len - take, scratch)?;
    }
    if block.limit() != 0 { return Err(invalid_data("Trailing FLAC comment data")); }
    Ok(if seen == 1 { result } else { None })
}

fn metadata(input: &mut impl Read) -> io::Result<(FlacInfo, Vec<Checkpoint>)> {
    let mut magic = [0; 4];
    exact(input, &mut magic)?;
    if &magic != b"fLaC" { return Err(invalid_data("Missing FLAC marker")); }
    let mut total = 4;
    let mut info = None;
    let mut compression = None;
    let mut saw_comments = false;
    let mut saw_seektable = false;
    let mut table = Vec::new();
    let mut scratch = [0; 4096];
    for i in 0..64 {
        let mut header = [0; 4];
        exact(input, &mut header)?;
        let kind = header[0] & 127;
        let len = u32::from_be_bytes([0, header[1], header[2], header[3]]) as usize;
        total += 4 + len;
        if len > 1_048_576 || total > 4_194_304 {
            return Err(invalid_data("FLAC metadata exceeds supported bounds"));
        }
        if i == 0 && (kind != 0 || len != 34) { return Err(invalid_data("Missing FLAC STREAMINFO")); }
        match kind {
            0 => {
                if i != 0 { return Err(invalid_data("Duplicate FLAC STREAMINFO")); }
                let mut bytes = [0; 34];
                exact(input, &mut bytes)?;
                let packed = u64::from_be_bytes(bytes[10..18].try_into().unwrap());
                let format = PcmFormat {
                    sample_rate: (packed >> 44) as u32,
                    channels: (((packed >> 41) & 7) + 1) as u16,
                    encoding: SampleEncoding::I16,
                };
                let frames = packed & MAX_SAMPLE_FRAMES;
                let min = u16::from_be_bytes(bytes[..2].try_into().unwrap());
                let max = u16::from_be_bytes(bytes[2..4].try_into().unwrap());
                if ((packed >> 36) & 31) != 15 || frames == 0 || min < 16 || max < min || validate_format(format).is_err() {
                    return Err(invalid_data("Unsupported or incomplete FLAC stream"));
                }
                info = Some(FlacInfo {
                    format, frame_count: frames, pcm_md5: bytes[18..].try_into().unwrap(),
                    header_bytes: 0, compression_level: None, min_block_frames: min, max_block_frames: max,
                });
            }
            3 => {
                if saw_seektable || len % 18 != 0 { return Err(invalid_data("Invalid FLAC seek table")); }
                saw_seektable = true;
                let stride = (len / 18).div_ceil(MAX_CHECKPOINTS).max(1);
                let mut last: Option<Checkpoint> = None;
                for i in 0..len/18 {
                    let mut point = [0; 18];
                    exact(input, &mut point)?;
                    let frame = u64::from_be_bytes(point[..8].try_into().unwrap());
                    if frame == u64::MAX { continue; }
                    let offset = u64::from_be_bytes(point[8..16].try_into().unwrap());
                    if last.is_some_and(|p| frame <= p.frame || offset <= p.offset) {
                        return Err(invalid_data("Nonmonotonic FLAC seek points"));
                    }
                    let p = Checkpoint { frame, offset };
                    last = Some(p);
                    if i % stride == 0 { table.push(p); }
                }
            }
            4 => {
                if saw_comments { return Err(invalid_data("Duplicate FLAC comment block")); }
                saw_comments = true;
                compression = comments(input, len, &mut scratch)?;
            }
            127 => return Err(invalid_data("Invalid FLAC metadata type")),
            _ => skip(input, len, &mut scratch)?,
        }
        if header[0] & 128 != 0 {
            let mut info = info.ok_or_else(|| invalid_data("Missing FLAC metadata"))?;
            info.header_bytes = total as u64;
            info.compression_level = compression;
            table.retain(|p| p.frame > 0 && p.frame < info.frame_count && p.offset > 0);
            return Ok((info, table));
        }
    }
    Err(invalid_data("Too many FLAC metadata blocks"))
}

pub fn read_info(input: &mut impl Read) -> io::Result<FlacInfo> {
    metadata(input).map(|(info, _)| info)
}

fn crc8_byte(crc: u8, byte: u8) -> u8 {
    let mut result = crc ^ byte;
    for _ in 0..8 { result = (result << 1) ^ if result & 0x80 != 0 { 0x07 } else { 0 }; }
    result
}

fn crc16_table() -> [u16; 256] {
    std::array::from_fn(|i| {
        let mut n = (i as u16) << 8;
        for _ in 0..8 { n = (n << 1) ^ if n & 0x8000 != 0 { 0x8005 } else { 0 }; }
        n
    })
}

fn crc16_byte(crc: u16, byte: u8) -> u16 {
    static TABLE: std::sync::OnceLock<[u16; 256]> = std::sync::OnceLock::new();
    (crc << 8) ^ TABLE.get_or_init(crc16_table)[((crc >> 8) as u8 ^ byte) as usize]
}

// A speculative seek may discard a malformed candidate, never an error from
// the descriptor or the operation's admission callback.
enum FrameError { Malformed(&'static str), External(io::Error) }
type FrameResult<T> = Result<T, FrameError>;

impl From<FrameError> for io::Error {
    fn from(error: FrameError) -> Self {
        match error {
            FrameError::Malformed(message) => invalid_data(message),
            FrameError::External(error) => error,
        }
    }
}

struct BitsIn<'a, R> {
    input: &'a mut R,
    check: &'a mut dyn FnMut() -> io::Result<()>,
    bytes: usize,
    byte: u8,
    left: u8,
    crc8: u8,
    crc16: u16,
}

impl<R: Read> BitsIn<'_, R> {
    fn load(&mut self) -> FrameResult<()> {
        if self.bytes == MAX_ENCODED_FRAME { return Err(FrameError::Malformed("FLAC frame exceeds encoded size limit")); }
        if self.bytes & 4095 == 0 { (self.check)().map_err(FrameError::External)?; }
        let mut b = [0; 1];
        self.input.read_exact(&mut b).map_err(|e| {
            if e.kind() == io::ErrorKind::UnexpectedEof { FrameError::Malformed("Truncated FLAC frame") }
            else { FrameError::External(e) }
        })?;
        self.byte = b[0];
        self.left = 8;
        if self.bytes < 16 { self.crc8 = crc8_byte(self.crc8, self.byte); }
        self.crc16 = crc16_byte(self.crc16, self.byte);
        self.bytes += 1;
        Ok(())
    }

    fn bits(&mut self, mut n: u8) -> FrameResult<u32> {
        let mut result = 0;
        while n > 0 {
            if self.left == 0 { self.load()?; }
            let take = n.min(self.left);
            self.left -= take;
            n -= take;
            result = (result << take) | ((self.byte as u32 >> self.left) & ((1 << take) - 1));
        }
        Ok(result)
    }

    fn signed(&mut self, n: u8) -> FrameResult<i64> {
        if n == 0 { return Ok(0); }
        let value = self.bits(n)? as i64;
        Ok((value << (64-n)) >> (64-n))
    }

    fn unary(&mut self, maximum: u32) -> FrameResult<u32> {
        let mut count = 0u32;
        loop {
            if self.left == 0 { self.load()?; }
            let remaining = ((self.byte as u16) << (8 - self.left)) as u8;
            let zeros = (remaining.leading_zeros() as u8).min(self.left);
            count = count.checked_add(zeros as u32).filter(|v| *v <= maximum)
                .ok_or(FrameError::Malformed("Invalid FLAC unary code length"))?;
            self.left -= zeros;
            if self.left != 0 { self.left -= 1; return Ok(count); }
        }
    }

    fn number(&mut self, variable: bool) -> FrameResult<u64> {
        let first = self.bits(8)? as u8;
        let length = first.leading_ones();
        if length == 0 { return Ok(first as u64); }
        if length == 1 || length > (if variable { 7 } else { 6 }) {
            return Err(FrameError::Malformed("Invalid FLAC coded number"));
        }
        let mut value = (first & ((1 << (7 - length)) - 1)) as u64;
        for _ in 1..length {
            let byte = self.bits(8)?;
            if byte & 0xc0 != 0x80 { return Err(FrameError::Malformed("Invalid FLAC coded number continuation")); }
            value = (value << 6) | (byte & 63) as u64;
        }
        if value < [0, 0, 1<<7, 1<<11, 1<<16, 1<<21, 1<<26, 1<<31][length as usize] {
            return Err(FrameError::Malformed("Overlong FLAC coded number"));
        }
        Ok(value)
    }
}

const FIXED: [[i64; 4]; 5] = [[0,0,0,0], [1,0,0,0], [2,-1,0,0], [3,-3,1,0], [4,-6,4,-1]];

fn fits(value: i64, width: u8) -> bool {
    let bound = 1i64 << (width - 1);
    (-bound..bound).contains(&value)
}

fn reserve_frame<T>(data: &mut Vec<T>, len: usize) -> FrameResult<()> {
    data.clear();
    data.try_reserve(len).map_err(|_| FrameError::External(io::ErrorKind::OutOfMemory.into()))
}

fn read_subframe<R: Read>(bits: &mut BitsIn<'_, R>, n: usize, width: u8, data: &mut Vec<i32>) -> FrameResult<()> {
    let header = bits.bits(8)?;
    if header & 128 != 0 { return Err(FrameError::Malformed("Reserved FLAC subframe bit")); }
    let kind = header >> 1;
    let wasted = if header & 1 != 0 { bits.unary(width as u32 - 2)? as u8 + 1 } else { 0 };
    let width = width - wasted;
    match kind {
        0 => {
            let sample = bits.signed(width)? as i32;
            reserve_frame(data, n)?;
            data.resize(n, sample);
        }
        1 => {
            reserve_frame(data, n)?;
            for _ in 0..n { data.push(bits.signed(width)? as i32); }
        }
        8..=12 | 32..=63 => {
            let order = if kind >= 32 { (kind - 31) as usize } else { (kind - 8) as usize };
            if order >= n { return Err(FrameError::Malformed("FLAC predictor exceeds block")); }
            let mut warmup = [0; 32];
            for sample in &mut warmup[..order] { *sample = bits.signed(width)? as i32; }
            let mut coeffs = [0; 32];
            let shift = if kind >= 32 {
                let precision = bits.bits(4)? as u8 + 1;
                if precision == 16 { return Err(FrameError::Malformed("Reserved FLAC LPC precision")); }
                let shift = bits.signed(5)?;
                if shift < 0 { return Err(FrameError::Malformed("Negative FLAC LPC shift")); }
                for c in &mut coeffs[..order] { *c = bits.signed(precision)?; }
                shift as u8
            } else {
                coeffs[..4].copy_from_slice(&FIXED[order]);
                0
            };
            let rice_bits = match bits.bits(2)? {
                0 => 4,
                1 => 5,
                _ => return Err(FrameError::Malformed("Reserved FLAC residual method")),
            };
            let partitions = 1usize << bits.bits(4)?;
            let per = n / partitions;
            if n % partitions != 0 || per <= order {
                return Err(FrameError::Malformed("Invalid FLAC residual partition size"));
            }
            reserve_frame(data, n)?;
            data.extend_from_slice(&warmup[..order]);
            for partition in 0..partitions {
                let k = bits.bits(rice_bits)? as u8;
                let escape = k == (1 << rice_bits) - 1;
                let raw = if escape { bits.bits(5)? as u8 } else { 0 };
                let end = (partition + 1) * per;
                while data.len() < end {
                    let res = if escape { bits.signed(raw)? } else {
                        let q = bits.unary(u32::MAX >> k)?;
                        let code = (q << k) | bits.bits(k)?;
                        // RFC 9639 §9.2.7.3 excludes i32::MIN.
                        if code == u32::MAX { return Err(FrameError::Malformed("FLAC residual is out of range")); }
                        (code >> 1) as i64 ^ -(code as i64 & 1)
                    };
                    let predicted = coeffs[..order].iter().zip(data.iter().rev())
                        .map(|(&c, &a)| c * i64::from(a)).sum::<i64>() >> shift;
                    let sample = predicted + res;
                    if !fits(sample, width) { return Err(FrameError::Malformed("FLAC predictor produced out-of-range PCM")); }
                    data.push(sample as i32);
                }
            }
        }
        _ => return Err(FrameError::Malformed("Reserved FLAC subframe type")),
    }
    if wasted != 0 { for v in data { *v <<= wasted; } }
    Ok(())
}

fn frame_header(
    bits: &mut BitsIn<'_, impl Read>, info: FlacInfo, strategy: Option<bool>,
) -> FrameResult<(u64, usize, bool, u32)> {
    let sync = bits.bits(16)?;
    let variable = sync & 1 != 0;
    if sync & !1 != 0xfff8 || strategy.is_some_and(|s| s != variable) {
        return Err(FrameError::Malformed("Invalid FLAC frame sync or blocking strategy"));
    }
    let size_code = bits.bits(4)?;
    let rate_code = bits.bits(4)? as usize;
    let channel = bits.bits(4)?;
    let depth_code = bits.bits(3)?;
    let reserved = bits.bits(1)?;
    if !matches!(depth_code, 0 | 4) || reserved != 0
        || (info.format.channels == 1 && channel != 0)
        || (info.format.channels == 2 && !matches!(channel, 1 | 8..=10)) {
        return Err(FrameError::Malformed("FLAC frame format differs from STREAMINFO"));
    }
    let number = bits.number(variable)?;
    let n = match size_code {
        0 => return Err(FrameError::Malformed("Reserved FLAC block size")),
        1 => 192,
        2..=5 => 576 << (size_code - 2),
        6 => bits.bits(8)? + 1,
        7 => bits.bits(16)? + 1,
        _ => 256 << (size_code - 8),
    } as usize;
    let rate = match rate_code {
        0 => info.format.sample_rate,
        1..=11 => [0,88200,176400,192000,8000,16000,22050,24000,32000,44100,48000,96000][rate_code],
        12 => bits.bits(8)? * 1000,
        13 => bits.bits(16)?,
        14 => bits.bits(16)? * 10,
        _ => return Err(FrameError::Malformed("Reserved FLAC sample rate")),
    };
    let crc8 = bits.crc8;
    if bits.bits(8)? != crc8 as u32 { return Err(FrameError::Malformed("FLAC frame header CRC mismatch")); }
    let max = info.max_block_frames as usize;
    let first = if variable { number } else { number * max as u64 };
    let end = first + n as u64;
    if n > max || end > info.frame_count || rate != info.format.sample_rate
        || (end < info.frame_count && n < info.min_block_frames as usize)
        || (!variable && end < info.frame_count && n != max) {
        return Err(FrameError::Malformed("Inconsistent FLAC frame range or geometry"));
    }
    Ok((first, n, variable, channel))
}

fn read_frame(
    input: &mut impl Read, info: FlacInfo, first: u64, strategy: Option<bool>,
    a: &mut Vec<i32>, b: &mut Vec<i32>, pcm: &mut Vec<u8>,
    check: &mut dyn FnMut() -> io::Result<()>,
) -> FrameResult<(u64, bool, usize)> {
    let mut bits = BitsIn { input, check, bytes: 0, byte: 0, left: 0, crc8: 0, crc16: 0 };
    let (observed, n, variable, channel) = frame_header(&mut bits, info, strategy)?;
    if observed != first { return Err(FrameError::Malformed("Noncontiguous FLAC frame number")); }
    read_subframe(&mut bits, n, if channel == 9 { 17 } else { 16 }, a)?;
    if info.format.channels == 2 {
        read_subframe(&mut bits, n, if matches!(channel, 8 | 10) { 17 } else { 16 }, b)?;
    }
    if bits.bits(bits.left)? != 0 { return Err(FrameError::Malformed("Nonzero FLAC frame padding")); }
    let crc16 = bits.crc16;
    if bits.bits(16)? != crc16 as u32 { return Err(FrameError::Malformed("FLAC frame CRC mismatch")); }
    reserve_frame(pcm, n * info.format.frame_bytes())?;
    for i in 0..n {
        let left = i64::from(a[i]);
        if info.format.channels == 1 {
            pcm.extend_from_slice(&(left as i16).to_le_bytes());
        } else {
            let right = i64::from(b[i]);
            let (l, r) = match channel {
                8 => (left, left - right),
                9 => (left + right, right),
                10 => {
                    let mid = (left << 1) | (right & 1);
                    ((mid + right) >> 1, (mid - right) >> 1)
                }
                _ => (left, right),
            };
            if !fits(l, 16) || !fits(r, 16) { return Err(FrameError::Malformed("Invalid FLAC stereo reconstruction")); }
            pcm.extend_from_slice(&(l as i16).to_le_bytes());
            pcm.extend_from_slice(&(r as i16).to_le_bytes());
        }
    }
    Ok((first + n as u64, variable, bits.bytes))
}

#[derive(Clone, Copy)]
struct Checkpoint { frame: u64, offset: u64 }

pub struct FlacReader<R> {
    input: BufReader<R>,
    info: FlacInfo,
    seektable: Vec<Checkpoint>,
    index: Vec<Checkpoint>,
    spacing: u64,
    file_size: u64,
    cached_start: u64,
    next: Checkpoint,
    strategy: Option<bool>,
    a: Vec<i32>,
    b: Vec<i32>,
    pcm: Vec<u8>,
}

impl<R: Read + Seek> FlacReader<R> {
    pub fn new(input: R) -> io::Result<Self> {
        let mut input = BufReader::with_capacity(64 * 1024, input);
        let file_size = input.seek(SeekFrom::End(0))?;
        input.seek(SeekFrom::Start(0))?;
        let (info, mut seektable) = metadata(&mut input)?;
        if info.header_bytes >= file_size { return Err(invalid_data("Missing FLAC frames")); }
        seektable.retain(|p| p.offset < file_size - info.header_bytes);
        let max = info.max_block_frames as usize;
        Ok(Self {
            input, info, seektable, index: vec![Checkpoint { frame: 0, offset: 0 }],
            spacing: max as u64 * 8, file_size, cached_start: 0, next: Checkpoint { frame: 0, offset: 0 },
            strategy: None, a: Vec::new(), b: Vec::new(), pcm: Vec::new(),
        })
    }

    pub fn info(&self) -> FlacInfo { self.info }

    /// Inspect metadata on the underlying reader without disturbing buffered input.
    /// Do not read or seek through this reference, even if the reader allows it.
    pub fn get_ref(&self) -> &R { self.input.get_ref() }

    pub fn into_inner(self) -> R { self.input.into_inner() }

    fn seek(&mut self, p: Checkpoint) -> io::Result<()> {
        self.pcm.clear();
        self.next = Checkpoint { frame: u64::MAX, offset: 0 };
        self.input.seek(SeekFrom::Start(self.info.header_bytes.checked_add(p.offset)
            .ok_or_else(|| invalid_data("FLAC seek offset overflow"))?))?;
        self.next = p;
        Ok(())
    }

    /// Find a header at/after a byte probe, without decoding the intervening
    /// stream. A candidate is only a hint until full frame CRC and geometry pass.
    fn find_header(
        &mut self, mut at: u64, end: u64, check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<Option<Checkpoint>> {
        let start = self.info.header_bytes;
        self.input.seek(SeekFrom::Start(start + at))?;
        let end = end.min(at.saturating_add(MAX_ENCODED_FRAME as u64));
        while at < end {
            check()?;
            let avail = self.input.fill_buf()?;
            if avail.is_empty() { return Ok(None); }
            let n = (end - at).min(avail.len() as u64) as usize;
            // Inspect the last byte too; its second sync byte may cross a buffer boundary.
            let probe = avail[..n].iter().enumerate().find(|(i, b)| {
                **b == 0xff && avail.get(*i + 1).is_none_or(|byte| matches!(*byte, 0xf8 | 0xf9))
            }).map(|(i, _)| i);
            if let Some(i) = probe {
                let candidate = at + i as u64;
                self.input.consume(i);
                // The scanning loop already checked admission. Do not reinterpret an
                // admission error as invalid data when rejecting a candidate header.
                let mut admitted = || Ok(());
                let mut bits = BitsIn {
                    input: &mut self.input, check: &mut admitted, bytes: 0, byte: 0, left: 0, crc8: 0, crc16: 0,
                };
                match frame_header(&mut bits, self.info, self.strategy) {
                    Ok((frame, _, _, _)) => return Ok(Some(Checkpoint { frame, offset: candidate })),
                    Err(FrameError::Malformed(_)) => {
                        // Stay in the read buffer when a sync-shaped byte sequence is not a header.
                        let rewind = 1 - bits.bytes as i64;
                        self.input.seek_relative(rewind)?;
                    }
                    Err(FrameError::External(e)) => return Err(e),
                }
                at = candidate + 1;
            } else {
                self.input.consume(n);
                at += n as u64;
            }
        }
        Ok(None)
    }

    fn seek_near(
        &mut self, initial: Checkpoint, target: u64, check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        let mut floor = initial;
        let mut ceiling = self.file_size - self.info.header_bytes;
        let local = self.info.max_block_frames as u64 * 4;
        let limit_frame = self.info.frame_count;
        let mut interpolation = true;
        while target - floor.frame > local && ceiling > floor.offset + 1 {
            let span = ceiling - floor.offset;
            let guess = floor.offset + if interpolation {
                let by_time = (span as u128 * (target - floor.frame) as u128
                    / (limit_frame - floor.frame) as u128) as u64;
                by_time.clamp(1, span - 1)
            } else { span / 2 };
            // One estimate uses stream position; bisection then guarantees progress.
            interpolation = false;
            match self.find_header(guess, ceiling, check)? {
                Some(candidate) if candidate.frame > floor.frame && candidate.frame <= target => {
                    floor = candidate;
                }
                Some(_) | None => { ceiling = guess; }
            }
        }
        if floor.offset != initial.offset {
            self.seek(floor)?;
            match self.advance(check) {
                Ok(()) => return Ok(()),
                Err(FrameError::Malformed(_)) => {}
                Err(FrameError::External(e)) => return Err(e),
            }
        }
        self.seek(initial)
    }

    fn advance(&mut self, check: &mut dyn FnMut() -> io::Result<()>) -> FrameResult<()> {
        let at = self.next;
        // If frame decoding fails after consuming bytes, leave no stale cache
        // and make any subsequent operation seek again from the last exact boundary.
        self.pcm.clear();
        self.next = Checkpoint { frame: u64::MAX, offset: 0 };
        let stream_size = self.file_size - self.info.header_bytes;
        let result = read_frame(&mut self.input, self.info, at.frame, self.strategy,
            &mut self.a, &mut self.b, &mut self.pcm, check).and_then(|(end, strategy, size)| {
            let offset = at.offset.checked_add(size as u64)
                .ok_or(FrameError::Malformed("FLAC frame offset overflow"))?;
            if offset > stream_size || (end == self.info.frame_count) != (offset == stream_size) {
                return Err(FrameError::Malformed("FLAC frame count differs from physical stream"));
            }
            Ok((end, strategy, offset))
        });
        let (end, strategy, offset) = match result {
            Ok(value) => value,
            Err(error) => {
                self.pcm.clear();
                return Err(error);
            }
        };
        self.strategy = Some(strategy);
        self.cached_start = at.frame;
        self.next = Checkpoint { frame: end, offset };
        if at.frame >= self.index.last().unwrap().frame + self.spacing {
            if self.index.len() == MAX_CHECKPOINTS {
                let mut i = 0;
                self.index.retain(|_| { i += 1; i % 2 == 1 });
                self.spacing *= 2;
            }
            self.index.push(at);
        }
        Ok(())
    }

    pub fn read_frames(
        &mut self, first: u64, count: u64, mut check: impl FnMut() -> io::Result<()>,
        mut consume: impl FnMut(&[u8]) -> io::Result<()>,
    ) -> io::Result<()> {
        self.read_frames_impl(first, count, &mut check, &mut consume).map(|_| ())
    }

    fn read_frames_impl(
        &mut self, first: u64, count: u64, check: &mut dyn FnMut() -> io::Result<()>,
        consume: &mut dyn FnMut(&[u8]) -> io::Result<()>,
    ) -> io::Result<Option<[u8; 16]>> {
        if first > self.info.frame_count || count > self.info.frame_count - first {
            return Err(invalid_input("FLAC read exceeds declared frame count"));
        }
        check()?;
        if count == 0 { return Ok(None); }
        let end = first + count;
        let full = first == 0 && end == self.info.frame_count;
        let width = self.info.format.frame_bytes();
        let mut at = first;
        if full {
            self.strategy = None;
            self.seek(Checkpoint { frame: 0, offset: 0 })?;
        } else if first != 0 && self.strategy.is_none() {
            // Establish the blocking strategy from the actual first frame before seeking by hints.
            self.seek(Checkpoint { frame: 0, offset: 0 })?;
            self.advance(check)?;
        }
        if !full && (self.pcm.is_empty() || first < self.cached_start || first >= self.next.frame) {
            let proven = self.index[self.index.partition_point(|p| p.frame <= first) - 1];
            let hint = self.seektable.partition_point(|p| p.frame <= first);
            let present = self.next.frame <= first && self.next.frame >= proven.frame;
            let best = if present { self.next } else { proven };
            if hint > 0 && self.seektable[hint - 1].frame > best.frame && self.seektable[hint - 1].offset >= best.offset {
                let hint = self.seektable[hint - 1];
                self.seek(hint)?;
                match self.advance(check) {
                    Ok(()) => {}
                    Err(FrameError::Malformed(_)) => {
                        // A seek-table hint does not confer audio identity.
                        self.seektable.clear();
                        self.seek_near(best, first, check)?;
                    }
                    Err(FrameError::External(error)) => return Err(error),
                }
            } else if first - best.frame > self.info.max_block_frames as u64 * 8 {
                self.seek_near(best, first, check)?;
            } else if !present {
                self.seek(best)?;
            }
        }
        let mut md5 = full.then(Md5::new);
        while at < end {
            check()?;
            while self.pcm.is_empty() || at >= self.next.frame { self.advance(check)?; }
            let n = end.min(self.next.frame);
            let bytes = &self.pcm[(at - self.cached_start) as usize * width..(n - self.cached_start) as usize * width];
            if let Some(digest) = &mut md5 { digest.update(bytes); }
            check()?;
            consume(bytes)?;
            at = n;
        }
        let actual = if let Some(md5) = md5 {
            require_eof_checked(&mut self.input, check)?;
            let actual = md5.finish();
            if self.info.pcm_md5 != [0; 16] && self.info.pcm_md5 != actual {
                return Err(invalid_data("FLAC PCM MD5 mismatch"));
            }
            Some(actual)
        } else { None };
        check()?;
        Ok(actual)
    }

    pub fn verify_pcm(&mut self, expected: Option<[u8; 16]>, mut check: impl FnMut() -> io::Result<()>) -> io::Result<[u8; 16]> {
        let actual = self.read_frames_impl(0, self.info.frame_count, &mut check, &mut |_: &[u8]| Ok(()))?
            .ok_or_else(|| invalid_data("Missing FLAC verification PCM"))?;
        if expected.is_some_and(|v| v != actual) { return Err(invalid_data("FLAC PCM does not match expected checksum")); }
        Ok(actual)
    }
}

impl<R: Read + Seek> FrameSource for FlacReader<R> {
    fn format(&self) -> PcmFormat { self.info.format }
    fn frame_count(&self) -> u64 { self.info.frame_count }
    fn read_frames_exact(&mut self, first: u64, bytes: &mut [u8]) -> io::Result<()> {
        self.read_frames_checked(first, bytes, &mut || Ok(()))
    }
    fn read_frames_checked(
        &mut self, first: u64, bytes: &mut [u8], check: &mut dyn FnMut() -> io::Result<()>,
    ) -> io::Result<()> {
        let count = self.info.format.frames_in(bytes.len())?;
        let mut cursor = 0;
        self.read_frames(first, count as u64, check, |block| {
            let end = cursor + block.len();
            bytes[cursor..end].copy_from_slice(block);
            cursor = end;
            Ok(())
        })
    }
}

struct BitsOut<'a> { bytes: &'a mut Vec<u8>, used: u8 }

impl BitsOut<'_> {
    fn bits(&mut self, mut n: u8, value: u32) {
        while n != 0 {
            if self.used == 0 { self.bytes.push(0); }
            let take = n.min(8 - self.used);
            n -= take;
            self.used += take;
            *self.bytes.last_mut().unwrap() |= (((value >> n) & ((1 << take) - 1)) << (8 - self.used)) as u8;
            self.used &= 7;
        }
    }
    fn unary(&mut self, mut count: u32) {
        if self.used != 0 {
            let tail = count.min((8 - self.used) as u32) as u8;
            self.bits(tail, 0);
            count -= tail as u32;
        }
        if count >= 8 {
            self.bytes.resize(self.bytes.len() + (count / 8) as usize, 0);
            count %= 8;
        }
        self.bits(count as u8 + 1, 1);
    }
}

fn write_number(bytes: &mut Vec<u8>, value: u64) {
    if value < 128 { bytes.push(value as u8); return; }
    let n = [7, 11, 16, 21, 26, 31, 36].iter().position(|&bits| value < (1 << bits)).unwrap() + 1;
    let remaining = (n - 1) * 6;
    bytes.push((0xffu8 << (8 - n)) | (value >> remaining) as u8);
    for shift in (0..n-1).rev() { bytes.push(0x80 | ((value >> (shift * 6)) & 63) as u8); }
}

#[derive(Clone, Copy)]
enum Model { Constant, Verbatim, Fixed { order: usize, partition: u8 } }

#[derive(Clone, Copy)]
struct Plan {
    model: Model,
    wasted: u8,
    bits: u64,
}

fn shifted(sample: i32, wasted: u8) -> i64 { (sample >> wasted) as i64 }

fn residual(sample: &[i32], i: usize, order: usize, wasted: u8) -> u32 {
    let prediction = FIXED[order][..order].iter().zip(sample[..i].iter().rev())
        .map(|(&c, &s)| c * shifted(s, wasted)).sum::<i64>();
    let error = (shifted(sample[i], wasted) - prediction) as i32;
    ((error << 1) ^ (error >> 31)) as u32
}

fn choose_k(values: &[u32]) -> (u8, u64) {
    let mean = values.iter().map(|&r| r as u64).sum::<u64>() / values.len() as u64;
    let center = (64 - (mean + 1).leading_zeros()).saturating_sub(1).min(14) as u8;
    (center.saturating_sub(1)..=(center + 1).min(14)).map(|k| {
        (k, 4 + (k as u64 + 1) * values.len() as u64 + values.iter().map(|v| (v >> k) as u64).sum::<u64>())
    }).min_by_key(|&(_, cost)| cost).unwrap()
}

fn choose_model(samples: &[i32], width: u8, level: u8, scratch: &mut Vec<u32>) -> Plan {
    let n = samples.len();
    let common = samples.iter().fold(0, |a, b| a | b);
    let wasted = if level == 0 { 0 } else { (common.trailing_zeros() as u8).min(width - 1) };
    let depth = (width - wasted) as u64;
    let base = 8 + wasted as u64;
    if samples.iter().all(|&s| s == samples[0]) {
        return Plan { model: Model::Constant, wasted, bits: base + depth };
    }
    let mut best = Plan { model: Model::Verbatim, wasted, bits: base + n as u64 * depth };
    let max_order = match level { 0 => 0, 1 => 1, 2 => 2, _ => 4 };
    let max_partition = (level.saturating_sub(2)).min(6).min(n.trailing_zeros() as u8);
    for order in 0..=max_order.min(n - 1) {
        scratch.clear();
        scratch.extend((order..n).map(|i| residual(samples, i, order, wasted)));
        for partition in 0..=max_partition {
            let per = n >> partition;
            if per <= order { break; }
            let mut bits = base + order as u64 * depth + 6;
            let mut start = 0;
            for p in 1..=(1usize << partition) {
                let end = p * per - order;
                bits += choose_k(&scratch[start..end]).1;
                start = end;
            }
            if bits < best.bits { best = Plan { model: Model::Fixed { order, partition }, wasted, bits }; }
        }
    }
    best
}

fn write_subframe(out: &mut BitsOut<'_>, samples: &[i32], width: u8, plan: Plan, scratch: &mut Vec<u32>) {
    let kind = match plan.model { Model::Constant => 0, Model::Verbatim => 1, Model::Fixed { order, .. } => 8 + order };
    out.bits(8, (kind as u32) * 2 + (plan.wasted != 0) as u32);
    if plan.wasted != 0 { out.unary(plan.wasted as u32 - 1); }
    let depth = width - plan.wasted;
    let sample = |s: i32| shifted(s, plan.wasted) as u32;
    match plan.model {
        Model::Constant => out.bits(depth, sample(samples[0])),
        Model::Verbatim => for &s in samples { out.bits(depth, sample(s)); },
        Model::Fixed { order, partition } => {
            for &s in &samples[..order] { out.bits(depth, sample(s)); }
            out.bits(2, 0);
            out.bits(4, partition as u32);
            scratch.clear();
            scratch.extend((order..samples.len()).map(|i| residual(samples, i, order, plan.wasted)));
            let per = samples.len() >> partition;
            let mut start = 0;
            for p in 1..=(1usize << partition) {
                let end = p * per - order;
                let (k, _) = choose_k(&scratch[start..end]);
                out.bits(4, k as u32);
                for &value in &scratch[start..end] {
                    out.unary(value >> k);
                    out.bits(k, value);
                }
                start = end;
            }
        }
    }
}

fn write_header(info: FlacInfo, min_size: u32, max_size: u32) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(96);
    bytes.extend_from_slice(b"fLaC\0\0\0\x22");
    bytes.extend_from_slice(&info.min_block_frames.to_be_bytes());
    bytes.extend_from_slice(&info.max_block_frames.to_be_bytes());
    bytes.extend_from_slice(&min_size.to_be_bytes()[1..]);
    bytes.extend_from_slice(&max_size.to_be_bytes()[1..]);
    let packed = (info.format.sample_rate as u64) << 44 | ((info.format.channels as u64 - 1) << 41)
        | (15 << 36) | info.frame_count;
    bytes.extend_from_slice(&packed.to_be_bytes());
    bytes.extend_from_slice(&info.pcm_md5);
    let mut comment = *b"REVERB_COMPRESSION_LEVEL=0";
    *comment.last_mut().unwrap() = b'0' + info.compression_level.unwrap();
    bytes.extend_from_slice(&[0x84, 0, 0, (12 + 6 + comment.len()) as u8]);
    bytes.extend_from_slice(&6u32.to_le_bytes());
    bytes.extend_from_slice(b"Reverb");
    bytes.extend_from_slice(&1u32.to_le_bytes());
    bytes.extend_from_slice(&(comment.len() as u32).to_le_bytes());
    bytes.extend_from_slice(&comment);
    bytes
}

pub struct FlacWriter<W> {
    output: W,
    info: FlacInfo,
    pcm: Vec<u8>,
    planes: [Vec<i32>; 4],
    residuals: Vec<u32>,
    encoded: Vec<u8>,
    encoded_bytes: u64,
    pcm_md5: Md5,
    encoded_sha: Sha256,
    min: u32,
    max: u32,
    poisoned: bool,
}

#[derive(Clone, Debug)]
pub struct FlacProof {
    pub info: FlacInfo,
    header: Vec<u8>,
    encoded_bytes: u64,
    encoded_sha256: [u8; 32],
}

impl FlacProof {
    pub fn verify(
        &self, input: &mut (impl Read + Seek), mut check: impl FnMut() -> io::Result<()>,
    ) -> io::Result<AudioFingerprint> {
        let proof = verify_container(input, &self.header, self.encoded_bytes, self.encoded_sha256, false, &mut check)?;
        let mut reader = FlacReader::new(input)?;
        if reader.info() != self.info { return Err(invalid_data("FLAC proof metadata mismatch")); }
        reader.verify_pcm(Some(self.info.pcm_md5), &mut check)?;
        Ok(proof)
    }
}

fn write_checked(
    output: &mut impl Write, mut bytes: &[u8], check: &mut dyn FnMut() -> io::Result<()>,
) -> io::Result<()> {
    while !bytes.is_empty() {
        check()?;
        match output.write(bytes) {
            Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
            Ok(n) => bytes = &bytes[n..],
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    check()
}

impl<W: AudioOutput> FlacWriter<W> {
    pub fn open(format: PcmFormat, level: u8, open: impl FnOnce() -> io::Result<W>) -> io::Result<Self> {
        validate_format(format)?;
        if level > 8 { return Err(invalid_input("FLAC compression level must be 0..=8")); }
        let block: u16 = if level <= 2 { 1152 } else { 4096 };
        let mut info = FlacInfo {
            format, frame_count: 0, pcm_md5: [0; 16], header_bytes: 0, compression_level: Some(level),
            min_block_frames: block, max_block_frames: block,
        };
        let header = write_header(info, 0, 0);
        info.header_bytes = header.len() as u64;
        let mut output = open()?;
        output.seek(SeekFrom::Start(0))?;
        output.write_all(&header)?;
        let planes = if format.channels == 1 { 1 } else if level == 0 { 2 } else { 4 };
        Ok(Self {
            output, info, pcm: Vec::with_capacity(block as usize * format.frame_bytes()),
            planes: std::array::from_fn(|i| Vec::with_capacity(if i < planes { block as usize } else { 0 })),
            residuals: Vec::with_capacity(block as usize),
            encoded: Vec::with_capacity(block as usize * format.frame_bytes() + 32),
            encoded_bytes: 0, pcm_md5: Md5::new(), encoded_sha: Sha256::new(),
            min: u32::MAX, max: 0, poisoned: false,
        })
    }

    pub fn new(output: W, format: PcmFormat, level: u8) -> io::Result<Self> {
        Self::open(format, level, || Ok(output))
    }

    pub fn sample_bytes_written(&self) -> u64 {
        self.info.frame_count * self.info.format.frame_bytes() as u64 + self.pcm.len() as u64
    }

    /// Does not include the unencoded PCM still held for the next FLAC block.
    pub fn file_bytes_written(&self) -> u64 { self.info.header_bytes + self.encoded_bytes }

    fn block(&mut self, check: &mut dyn FnMut() -> io::Result<()>) -> io::Result<()> {
        let channels = self.info.format.channels as usize;
        let level = self.info.compression_level.unwrap();
        let n = self.pcm.len() / (channels * 2);
        for plane in &mut self.planes { plane.clear(); }
        for bytes in self.pcm.chunks_exact(channels * 2) {
            let l = i16::from_le_bytes([bytes[0], bytes[1]]) as i32;
            self.planes[0].push(l);
            if channels == 2 {
                let r = i16::from_le_bytes([bytes[2], bytes[3]]) as i32;
                self.planes[1].push(r);
                if level >= 1 {
                    self.planes[2].push(l - r);
                    self.planes[3].push((l + r) >> 1);
                }
            }
        }
        let p = &self.planes;
        let r = &mut self.residuals;
        let a = choose_model(&p[0], 16, level, r);
        let mut stereo = None;
        let mut assignment = 0;
        let mut first = (0, 16, a);
        if channels == 2 {
            let b = choose_model(&p[1], 16, level, r);
            stereo = Some((1, 16, b));
            assignment = 1;
            if level >= 1 {
                let side = choose_model(&p[2], 17, level, r);
                let mid = choose_model(&p[3], 16, level, r);
                let mut best = a.bits + b.bits;
                for (code, x, y) in [
                    (8, (0,16,a), (2,17,side)),
                    (9, (2,17,side), (1,16,b)),
                    (10, (3,16,mid), (2,17,side)),
                ] {
                    let cost = x.2.bits + y.2.bits;
                    if cost < best { best = cost; first = x; stereo = Some(y); assignment = code; }
                }
            }
        }
        let bytes = &mut self.encoded;
        bytes.clear();
        // Fixed blocking; the final block alone may be shorter.
        let rate = self.info.format.sample_rate;
        let rate_code = match rate {
            88_200 => 1, 176_400 => 2, 192_000 => 3, 8_000 => 4, 16_000 => 5,
            22_050 => 6, 24_000 => 7, 32_000 => 8, 44_100 => 9, 48_000 => 10, 96_000 => 11,
            r if r % 1000 == 0 && r / 1000 <= u8::MAX as u32 => 12,
            r if r <= u16::MAX as u32 => 13,
            r if r % 10 == 0 => 14,
            _ => 0, // Full FLAC rate is in STREAMINFO.
        };
        let block_code = match n { 1152 => 3, 4096 => 12, 1..=256 => 6, _ => 7 };
        bytes.extend_from_slice(&[0xff, 0xf8, (block_code << 4) | rate_code, (assignment << 4) | 8]);
        write_number(bytes, self.info.frame_count / self.info.max_block_frames as u64);
        match block_code {
            6 => bytes.push((n - 1) as u8),
            7 => bytes.extend_from_slice(&((n - 1) as u16).to_be_bytes()),
            _ => {}
        }
        match rate_code {
            12 => bytes.push((rate / 1000) as u8),
            13 => bytes.extend_from_slice(&(rate as u16).to_be_bytes()),
            14 => bytes.extend_from_slice(&((rate / 10) as u16).to_be_bytes()),
            _ => {}
        }
        let crc = bytes.iter().copied().fold(0, crc8_byte);
        bytes.push(crc);
        let mut out = BitsOut { bytes, used: 0 };
        write_subframe(&mut out, &p[first.0], first.1, first.2, r);
        if let Some((plane, width, plan)) = stereo { write_subframe(&mut out, &p[plane], width, plan, r); }
        let crc = bytes.iter().copied().fold(0, crc16_byte);
        bytes.extend_from_slice(&crc.to_be_bytes());
        write_checked(&mut self.output, bytes, check)?;
        self.encoded_sha.update(bytes);
        self.pcm_md5.update(&self.pcm);
        self.info.frame_count += n as u64;
        self.encoded_bytes += bytes.len() as u64;
        self.min = self.min.min(bytes.len() as u32);
        self.max = self.max.max(bytes.len() as u32);
        self.pcm.clear();
        Ok(())
    }

    pub fn write_frames(&mut self, bytes: &[u8]) -> io::Result<()> {
        self.write_frames_checked(bytes, || Ok(()))
    }

    pub fn write_frames_checked(&mut self, mut bytes: &[u8], mut check: impl FnMut() -> io::Result<()>) -> io::Result<()> {
        if self.poisoned { return Err(invalid_data("FLAC output failed earlier")); }
        let format = self.info.format;
        let count = format.frames_in(bytes.len())? as u64;
        let pending = self.pcm.len() as u64 / format.frame_bytes() as u64;
        if count > MAX_SAMPLE_FRAMES - self.info.frame_count - pending {
            return Err(invalid_input("FLAC file exceeds its sample count limit"));
        }
        let block = self.info.max_block_frames as usize * format.frame_bytes();
        while !bytes.is_empty() {
            if let Err(e) = check() { self.poisoned = true; return Err(e); }
            let n = (block - self.pcm.len()).min(bytes.len());
            self.pcm.extend_from_slice(&bytes[..n]);
            bytes = &bytes[n..];
            if self.pcm.len() == block {
                if let Err(e) = self.block(&mut check) { self.poisoned = true; return Err(e); }
            }
        }
        Ok(())
    }

    /// Finalizes and syncs the bytes, returning the still-open output and its proof.
    /// The caller still owns terminal close, readback, and output identity checks.
    pub fn finish(self) -> io::Result<(W, FlacProof)> {
        self.finish_checked(|| Ok(()))
    }

    /// Like [Self::finish], with cancellation checks during finalization.
    pub fn finish_checked(mut self, mut check: impl FnMut() -> io::Result<()>) -> io::Result<(W, FlacProof)> {
        if self.poisoned { return Err(invalid_data("Cannot finalize failed FLAC output")); }
        check()?;
        if !self.pcm.is_empty() { self.block(&mut check)?; }
        if self.info.frame_count == 0 { return Err(invalid_input("Cannot finalize empty FLAC output")); }
        self.info.pcm_md5 = self.pcm_md5.finish();
        let header = write_header(self.info, self.min, self.max);
        check()?;
        self.output.seek(SeekFrom::Start(0))?;
        write_checked(&mut self.output, &header, &mut check)?;
        self.output.flush()?;
        check()?;
        self.output.truncate(self.encoded_bytes + self.info.header_bytes)?;
        check()?;
        self.output.sync_all()?;
        check()?;
        Ok((self.output, FlacProof {
            info: self.info, header, encoded_bytes: self.encoded_bytes, encoded_sha256: self.encoded_sha.finish(),
        }))
    }
}

//! Canonical RIFF bytes for initial writes, finalization and interrupted-save proofs.
//! Input format is PcmSampleFormat.storageCode (not the enum ordinal).
#[no_mangle]
pub extern "C" fn reverb_wav_header(
    rate: i32,
    channels: i32,
    format: i32,
    bytes: i64,
    out: &mut [u8; 58],
) -> i32 {
    let (width, tag, size): (u16, u16, usize) = match format {
        1 => (1, 1, 44),
        2 => (2, 1, 44),
        3 => (4, 3, 58),
        _ => return 0,
    };
    if rate <= 0 || !(1..=2).contains(&channels) {
        return 0;
    }
    let align = channels as u16 * width;
    let Some(byte_rate) = (rate as u32).checked_mul(align.into()) else {
        return 0;
    };
    let Ok(data) = u32::try_from(bytes) else {
        return 0;
    };
    // RIFF counts the pad byte; the data and fact chunks do not.
    let Some(riff) = data.checked_add(size as u32 - 8 + (data & 1)) else {
        return 0;
    };
    out[..4].copy_from_slice(b"RIFF");
    out[4..8].copy_from_slice(&riff.to_le_bytes());
    out[8..16].copy_from_slice(b"WAVEfmt ");
    out[16..20].copy_from_slice(&(if tag == 3 { 18u32 } else { 16 }).to_le_bytes());
    out[20..22].copy_from_slice(&tag.to_le_bytes());
    out[22..24].copy_from_slice(&(channels as u16).to_le_bytes());
    out[24..28].copy_from_slice(&rate.to_le_bytes());
    out[28..32].copy_from_slice(&byte_rate.to_le_bytes());
    out[32..34].copy_from_slice(&align.to_le_bytes());
    out[34..36].copy_from_slice(&(width * 8).to_le_bytes());
    if tag == 3 {
        out[36..46].copy_from_slice(b"\0\0fact\x04\0\0\0");
        out[46..50].copy_from_slice(&(data / u32::from(align)).to_le_bytes());
    }
    out[size - 8..size - 4].copy_from_slice(b"data");
    out[size - 4..size].copy_from_slice(&data.to_le_bytes());
    size as i32
}

// One scanner for random access and digesting provider streams. Seekable
// scans touch only headers; stream scans consume every byte and prove EOF.
const READ: i32 = 0;
const SKIP: i32 = 1;
const SKIP_PAD: i32 = 2;
const EOF: i32 = 3;

#[repr(i32)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ScanError {
    Read = 1,
    Short,
    NotWave,
    Size,
    ChunkHeader,
    Chunk,
    Fmt,
    SampleRate,
    Pcm,
    DuplicateData,
    MissingFmt,
    Format,
    Alignment,
    ByteRate,
    MissingData,
    FrameAlignment,
}

fn u16_at(b: &[u8], n: usize) -> u16 {
    u16::from_le_bytes([b[n], b[n + 1]])
}
fn u32_at(b: &[u8], n: usize) -> u64 {
    u64::from(u32::from_le_bytes([b[n], b[n + 1], b[n + 2], b[n + 3]]))
}

fn scan(
    file_size: Option<u64>, io: impl FnMut(i32, u64, u64, &mut [u8; 16]) -> bool,
) -> Result<[i64; 7], ScanError> {
    use ScanError::*;
    let streaming = file_size.is_none();
    let mut io = io;
    let mut buf = [0; 16];
    if file_size.is_some_and(|size| size < 44) { return Err(Short); }
    if !io(READ, 0, 12, &mut buf) { return Err(Read); }
    if &buf[..4] != b"RIFF" || &buf[8..12] != b"WAVE" { return Err(NotWave); }
    let size = u32_at(&buf, 4) + 8;
    if size < 44 || file_size.is_some_and(|n| n != size) { return Err(Size); }

    let mut cursor = 12;
    let mut format = None;
    let mut data = None;
    while cursor < size {
        if size - cursor < 8 { return Err(ChunkHeader); }
        if !io(READ, cursor, 8, &mut buf) { return Err(Read); }
        let n = u32_at(&buf, 4);
        let pad = n & 1;
        let payload = cursor + 8;
        if n + pad > size - payload { return Err(Chunk); }
        let mut skip = n;
        match &buf[..4] {
            b"fmt " => {
                if format.is_some() || n < 16 { return Err(Fmt); }
                if !io(READ, payload, 16, &mut buf) { return Err(Read); }
                skip -= 16;
                let rate = u32_at(&buf, 4);
                if !(1..=i32::MAX as u64).contains(&rate) { return Err(SampleRate); }
                let (code, width): (u64, u64) = match (u16_at(&buf, 0), u16_at(&buf, 14)) {
                    (1, 8) => (1, 1),
                    (1, 16) => (2, 2),
                    (3, 32) => (3, 4),
                    _ => return Err(Pcm),
                };
                let channels = u64::from(u16_at(&buf, 2));
                let stride = u64::from(u16_at(&buf, 12));
                let byte_rate = u32_at(&buf, 8);
                // Streaming rejects a malformed fmt before consuming its
                // remaining bytes. Random access retains its historical
                // end-of-file format validation and error precedence.
                if streaming {
                    validate_format(rate, channels, width, stride, byte_rate)?;
                }
                format = Some((rate, channels, width, stride, byte_rate, code));
            }
            b"data" => {
                if data.is_some() { return Err(DuplicateData); }
                data = Some((payload, n));
            }
            _ => {}
        }
        if streaming && skip + pad != 0
            && !io(if pad == 0 { SKIP } else { SKIP_PAD }, 0, skip, &mut buf)
        {
            return Err(Read);
        }
        cursor = payload + n + pad;
    }
    if streaming && !io(EOF, 0, 0, &mut buf) { return Err(Read); }
    let (rate, channels, width, stride, byte_rate, code) = format.ok_or(MissingFmt)?;
    // Seekable reports invalid format when data or channel count is absent.
    let (offset, n) = data.ok_or(Format)?;
    validate_format(rate, channels, width, stride, byte_rate)?;
    if n < stride { return Err(MissingData); }
    if n % stride != 0 { return Err(FrameAlignment); }
    let millis = n * 1000 / byte_rate;
    if streaming && millis == 0 { return Err(MissingData); }
    Ok([rate as i64, channels as i64, code as i64, offset as i64, n as i64, millis as i64, size as i64])
}

fn validate_format(rate: u64, channels: u64, width: u64, stride: u64, byte_rate: u64) -> Result<(), ScanError> {
    if !(1..=2).contains(&channels) { return Err(ScanError::Format); }
    if stride != channels * width { return Err(ScanError::Alignment); }
    if rate * stride != byte_rate { return Err(ScanError::ByteRate); }
    Ok(())
}

type Source = extern "C" fn(*mut core::ffi::c_void, i32, i64, i64, *mut u8) -> bool;

#[no_mangle]
pub extern "C" fn reverb_wav_scan(
    size: i64, source: Source, context: *mut core::ffi::c_void, out: &mut [i64; 7],
) -> i32 {
    match scan(u64::try_from(size).ok(), |mode, offset, count, bytes| {
        source(context, mode, offset as i64, count as i64, bytes.as_mut_ptr())
    }) {
        Ok(layout) => { *out = layout; 0 }
        Err(error) => error as i32,
    }
}

//! Bounded audio primitives. Capture device, provider identity and publication
//! ownership belong to the callers, not the codecs.
mod digest;
pub(crate) use digest::Sha256;
mod fft;
pub mod flac;
pub mod pcm;
pub mod ring;
pub mod silence;
pub mod visualization;
pub mod wav;

pub use flac::{FlacInfo, FlacReader, FlacWriter};
pub use pcm::{
    decode, decode_sample, encode, encode_sample, filter_shuttle_pcm16, normalize, FrameSource,
    FrameWindow, OutputGrid, PcmFormat, PcmRateConverter, SampleEncoding,
};
pub use wav::{AudioOutput, WavLayout, WavReader, WavWriter};

use std::io::{self, Read};

/// Legacy name UUID input only; this digest never grants storage authority.
pub(crate) fn md5_compat(bytes: &[u8]) -> [u8; 16] {
    let mut digest = digest::Md5::new();
    digest.update(bytes);
    digest.finish()
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum OutputFormat {
    Wav = 1,
    Flac = 2,
}

impl OutputFormat {
    pub fn extension(self) -> &'static str {
        match self {
            Self::Wav => "wav",
            Self::Flac => "flac",
        }
    }

    pub fn mime_type(self) -> &'static str {
        match self {
            Self::Wav => "audio/wav",
            Self::Flac => "audio/flac",
        }
    }

    pub fn from_code(code: u8) -> io::Result<Self> {
        match code {
            1 => Ok(Self::Wav),
            2 => Ok(Self::Flac),
            _ => Err(invalid_data("Unknown recording container")),
        }
    }

    pub fn max_frames(self, pcm: PcmFormat) -> io::Result<u64> {
        match self {
            Self::Wav => wav::max_frames(pcm),
            Self::Flac => { flac::validate_format(pcm)?; Ok(flac::MAX_SAMPLE_FRAMES) }
        }
    }

    pub fn validate(self, pcm: PcmFormat) -> io::Result<()> {
        self.max_frames(pcm).map(|_| ())
    }
}

pub(super) fn invalid_input(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

pub(super) fn invalid_data(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn checked_read(
    input: &mut impl Read, bytes: &mut [u8], check: &mut (impl FnMut() -> io::Result<()> + ?Sized),
) -> io::Result<usize> {
    loop {
        check()?;
        match input.read(bytes) {
            Ok(n) => { check()?; return Ok(n); }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
}

fn checked_read_exact(
    input: &mut impl Read, mut bytes: &mut [u8], check: &mut (impl FnMut() -> io::Result<()> + ?Sized),
) -> io::Result<()> {
    while !bytes.is_empty() {
        let n = checked_read(input, bytes, check)?;
        if n == 0 {
            return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "Unexpected end of audio input"));
        }
        bytes = &mut bytes[n..];
    }
    Ok(())
}

fn require_eof_checked(input: &mut impl Read, check: &mut (impl FnMut() -> io::Result<()> + ?Sized)) -> io::Result<()> {
    if checked_read(input, &mut [0], check)? == 0 { Ok(()) }
    else { Err(invalid_data("Undeclared trailing audio bytes")) }
}

/// Digest of the bytes observed during verification, not provider identity or
/// deletion authority. Callers must still bind the object and observe terminal IO.
#[derive(Clone, Debug, Eq, PartialEq)]
pub struct AudioFingerprint {
    pub byte_count: u64,
    pub sha256: [u8; 32],
}

/// Verification binds the finalized header, expected payload, padding and EOF.
fn verify_container(
    input: &mut (impl Read + std::io::Seek),
    header: &[u8],
    payload_bytes: u64,
    payload_sha256: [u8; 32],
    pad: bool,
    mut check: impl FnMut() -> io::Result<()>,
) -> io::Result<AudioFingerprint> {
    use std::io::SeekFrom;
    let byte_count = (header.len() as u64).checked_add(payload_bytes)
        .and_then(|n| n.checked_add(pad as u64))
        .ok_or_else(|| invalid_input("Invalid audio proof length"))?;
    if header.is_empty() || header.len() > pcm::BATCH_BYTES {
        return Err(invalid_input("Invalid audio proof header"));
    }
    check()?;
    input.seek(SeekFrom::Start(0))?;
    let mut scratch = vec![0; pcm::BATCH_BYTES];
    checked_read_exact(input, &mut scratch[..header.len()], &mut check)?;
    if header != &scratch[..header.len()] { return Err(invalid_data("Audio output header mismatch")); }
    let (mut payload, mut full) = (digest::Sha256::new(), digest::Sha256::new());
    full.update(header);
    let mut remaining = payload_bytes;
    while remaining != 0 {
        let count = remaining.min(scratch.len() as u64) as usize;
        let bytes = &mut scratch[..count];
        checked_read_exact(input, bytes, &mut check)?;
        payload.update(bytes);
        full.update(bytes);
        remaining -= count as u64;
    }
    if payload.finish() != payload_sha256 { return Err(invalid_data("Audio output payload SHA-256 mismatch")); }
    if pad {
        let mut padding = [0];
        checked_read_exact(input, &mut padding, &mut check)?;
        if padding[0] != 0 { return Err(invalid_data("Nonzero WAV output padding")); }
        full.update(&padding);
    }
    require_eof_checked(input, &mut check)?;
    check()?;
    Ok(AudioFingerprint { byte_count, sha256: full.finish() })
}

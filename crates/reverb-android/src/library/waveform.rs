//! Saved-audio waveform work uses verified seekable WAV/FLAC descriptors and the
//! shared bounded sampler. Cache format matches the released 512-bucket v2 format.
use reverb_core::{audio::{wav::{self, PeakPass}, FlacReader, WavReader}, storage::{Library, Recording}};
use reverb_ui as ui;
use std::{io::{self, Read, Seek, SeekFrom}, sync::Arc};

const DETAIL: usize = 512;
const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const DATA_LEN: usize = (DETAIL * 4 + 2) / 3;

pub(super) fn revision(recording: &Recording) -> String {
    if recording.identity.trim().is_empty() || recording.missing_since_ms.is_some() { return String::new(); }
    format!("2|{}|{}|{}|{}", recording.key.storage as u8, recording.identity,
        recording.size_bytes, recording.duration_ms)
}

pub(super) fn cached(recording: &Recording) -> Option<Arc<[f32]>> {
    if recording.identity.trim().is_empty() || recording.missing_since_ms.is_some()
        || recording.waveform_data.len() != DATA_LEN || recording.waveform_revision != revision(recording) {
        return None;
    }
    let mut samples = Vec::with_capacity(DETAIL);
    let mut bits = 0u16;
    let mut width = 0;
    for c in recording.waveform_data.bytes() {
        let code = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' => 62, b'/' => 63,
            _ => return None,
        };
        bits = (bits << 6) | u16::from(code);
        width += 6;
        if width >= 8 {
            width -= 8;
            samples.push(f32::from((bits >> width) as u8) / 255.);
        }
    }
    (samples.len() == DETAIL).then(|| samples.into())
}

fn encode(samples: &[f32]) -> io::Result<String> {
    if samples.len() != DETAIL { return Err(io::Error::other("Unexpected waveform detail geometry")); }
    let mut data = String::with_capacity(DATA_LEN);
    let mut bits = 0u16;
    let mut width = 0;
    for &sample in samples {
        bits = (bits << 8) | u16::from((sample.clamp(0., 1.) * 255.).round() as u8);
        width += 8;
        while width >= 6 {
            width -= 6;
            data.push(B64[((bits >> width) & 63) as usize] as char);
        }
    }
    if width != 0 { data.push(B64[((bits << (6 - width)) & 63) as usize] as char); }
    Ok(data)
}

fn geometry(recording: &Recording, bytes: u64, source: &impl reverb_core::audio::FrameSource) -> io::Result<()> {
    let format = source.format();
    format.validate()?;
    if source.frame_count() == 0 || bytes != recording.size_bytes ||
        u128::from(source.frame_count()) * 1000 / u128::from(format.sample_rate) != u128::from(recording.duration_ms) {
        return Err(io::Error::other("Recording content revision needs reconciliation"));
    }
    Ok(())
}

pub(super) fn load(library: &Arc<Library>, recording: &Recording, trusted_session: bool,
    check: &mut dyn FnMut() -> io::Result<()>, mut deliver: impl FnMut(ui::Waveform)) -> io::Result<Option<(String, String)>> {
    check()?;
    if revision(recording).is_empty() {
        return Err(io::Error::other("No stable waveform revision for the selected recording"));
    }
    let source = library.open_recording_read_checked(recording, check)?;
    let result = (|| -> io::Result<(Option<Vec<f32>>, Option<(String, String)>)> {
        if trusted_session {
            if let Some(samples) = cached(recording) {
                // Current-session reconciliation verified cache geometry. The same
                // newly bound descriptor still must retain exact selected size.
                if source.file().metadata()?.len() != recording.size_bytes { return Err(io::Error::other("Waveform content size changed")); }
                return Ok((Some(samples.to_vec()), None));
            }
        }
        let bytes = source.file().metadata()?.len();
        let mut file = source.file();
        for pass in [PeakPass::Coarse, PeakPass::Detail] {
            check()?; source.check_current()?;
            let mut magic = [0; 4];
            file.seek(SeekFrom::Start(0))?; file.read_exact(&mut magic)?; file.seek(SeekFrom::Start(0))?;
            let buckets = if pass == PeakPass::Coarse { 96 } else { DETAIL };
            let mut progressive = vec![0.; buckets];
            let mut on_bucket = |index: usize, peak: f32| {
                progressive[index] = peak;
                // Samples may be shown as provisional materialization, never as a
                // complete/cacheable result until final same-open proof/close.
                if index + 1 < buckets && (index + 1) % 16 == 0 {
                    deliver(ui::Waveform { samples: progressive.clone().into(), visible_fraction: (index + 1) as f32 / buckets as f32 });
                }
                true
            };
            let peaks = match &magic {
                b"RIFF" => {
                    let mut decoder = WavReader::new_checked(&mut file, &mut *check)?;
                    geometry(recording, bytes, &decoder)?;
                    wav::read_peaks_checked(&mut decoder, pass, &mut *check, &mut on_bucket)?
                }
                b"fLaC" => {
                    let mut decoder = FlacReader::new(&mut file)?;
                    geometry(recording, bytes, &decoder)?;
                    wav::read_peaks_checked(&mut decoder, pass, &mut *check, &mut on_bucket)?
                }
                _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "Unsupported saved audio container")),
            };
            check()?; source.check_current()?;
            if pass == PeakPass::Detail { let encoded = encode(&peaks)?; return Ok((Some(peaks), Some((encoded, revision(recording))))); }
            deliver(ui::Waveform { samples: peaks.into(), visible_fraction: 1. });
        }
        Err(io::Error::other("Waveform detail pass did not complete"))
    })();
    let terminal = source.finish();
    let (samples, cache) = match (result, terminal) {
        (Ok(result), Ok(())) => result,
        (Err(error), Ok(())) | (Ok(_), Err(error)) => return Err(error),
        (Err(primary), Err(cleanup)) => return Err(io::Error::new(primary.kind(), crate::bridge::Error::Secondary {
            primary: Box::new(primary.into()), secondary: Box::new(cleanup.into()),
        })),
    };
    check()?;
    if let Some(samples) = samples { deliver(ui::Waveform { samples: samples.into(), visible_fraction: 1. }); }
    Ok(cache)
}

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

//! Shared foreground resource recipe ported from the UI-owned Reverb paint inputs.
//! No build step evaluates Kotlin or invokes a JVM image writer.
use crate::{fail, write, Result};
use flate2::{write::ZlibEncoder, Compression, Decompress, FlushDecompress, Status};
use std::io::Write;
use std::path::Path;

pub const TILE_PERIOD: usize = 1024;
pub const BRAND_TILE: usize = 64;
pub const FOREGROUND_GRAIN: f32 = 0.5;
pub const AMOLED_BACKGROUND: u8 = 0;
pub const AMOLED_RAISED: u8 = (42.0_f32 * (0.25 * 72.0 / 54.0) + 0.5) as u8;
pub const AMOLED_OUTLINE: u8 = (0.15_f32 * 255.0 + 0.5) as u8;
pub const THIN_OUTLINE_DP: u8 = 1;
pub const DARK_INK: &str = "#E6E0E9";
pub const DARK_PRIMARY: &str = "#D0BCFF";
pub const ANDROID: &str = "http://schemas.android.com/apk/res/android";
pub(crate) const BRAND_INKS: [(&str, &str, &str); 3] = [
    ("", DARK_INK, DARK_PRIMARY),
    ("-v31", "@android:color/system_neutral2_100", "@android:color/system_accent1_200"),
    ("-v34", "@android:color/system_on_surface_dark", "@android:color/system_primary_dark"),
];

fn grain(size: usize) -> Vec<u8> {
    let mut result = Vec::with_capacity(size * (size * 2 + 1));
    let mut state = 0x5245_5642_u32;
    for _ in 0..size {
        result.push(0); // PNG filter: none
        for x in 0..TILE_PERIOD {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            if x < size {
                let sample = (state >> 1) % 26;
                result.extend([if sample < 13 { 0 } else { 255 }, (5 + sample % 13) as u8]);
            }
        }
    }
    result
}

const PNG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";

fn ihdr(size: usize) -> [u8; 13] {
    let mut header = [0; 13];
    let size = (size as u32).to_be_bytes();
    header[..4].copy_from_slice(&size);
    header[4..8].copy_from_slice(&size);
    header[8] = 8; // bits per sample
    header[9] = 4; // grayscale + alpha
    header
}

pub(crate) fn png(size: usize) -> Result<Vec<u8>> {
    if !(1..=TILE_PERIOD).contains(&size) {
        return Err(fail("grain crop must fit the shared tile"));
    }
    fn chunk(dst: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
        dst.extend((data.len() as u32).to_be_bytes());
        let start = dst.len();
        dst.extend(kind);
        dst.extend(data);
        dst.extend(crc32fast::hash(&dst[start..]).to_be_bytes());
    }
    let mut compressor = ZlibEncoder::new(Vec::new(), Compression::best());
    compressor.write_all(&grain(size))?;
    let mut bytes = PNG.to_vec();
    chunk(&mut bytes, b"IHDR", &ihdr(size));
    chunk(&mut bytes, b"IDAT", &compressor.finish()?);
    chunk(&mut bytes, b"IEND", &[]);
    Ok(bytes)
}

// The checked-in Python/zlib PNG may encode the same rows differently from
// pure-Rust DEFLATE. Validate the actual grayscale/alpha samples and CRCs,
// not compression-library details. Both exporters use no scanline filter.
pub(crate) fn brand_png_matches(data: &[u8]) -> bool {
    let Some(mut data) = data.strip_prefix(PNG) else { return false };
    let mut compressed = Vec::new();
    let mut header = false;
    loop {
        let Some(raw_len) = data.get(..4).and_then(|n| n.try_into().ok()) else { return false };
        let len = u32::from_be_bytes(raw_len) as usize;
        let Some(end) = len.checked_add(12).filter(|&n| n <= data.len()) else { return false };
        let checksum = u32::from_be_bytes(data[end - 4..end].try_into().expect("fixed CRC length"));
        if crc32fast::hash(&data[4..end - 4]) != checksum {
            return false;
        }
        let body = &data[8..end - 4];
        match &data[4..8] {
            b"IHDR" if !header && body == ihdr(BRAND_TILE) => header = true,
            b"IDAT" if header => compressed.extend_from_slice(body),
            b"IEND" if header && !compressed.is_empty() && body.is_empty() && end == data.len() => break,
            _ => return false,
        }
        data = &data[end..];
    }
    let expected = grain(BRAND_TILE);
    let mut decoded = vec![0; expected.len() + 1];
    let mut reader = Decompress::new(true);
    matches!(reader.decompress(&compressed, &mut decoded, FlushDecompress::Finish), Ok(Status::StreamEnd))
        && reader.total_out() == expected.len() as u64
        && decoded[..expected.len()] == expected
        && reader.total_in() == compressed.len() as u64
}

pub(crate) fn foreground_resources(res: &Path) -> Result<()> {
    fn grey(n: u8) -> String { format!("#{n:02X}{n:02X}{n:02X}") }
    write(&res.join("values/xtask_amoled.xml"), format!(
        r#"<resources>
    <color name="native_default_amoled_background">{}</color>
    <color name="native_amoled_foreground_fill">#FF{fill:02X}{fill:02X}{fill:02X}</color>
    <color name="native_amoled_outline">{}</color>
    <dimen name="native_thin_outline_width">{THIN_OUTLINE_DP}dp</dimen>
</resources>
"#,
        grey(AMOLED_BACKGROUND), grey(AMOLED_OUTLINE), fill = AMOLED_RAISED,
    ))?;
    write(&res.join("drawable/native_amoled_foreground_background.xml"), format!(
        r#"<layer-list xmlns:android="{ANDROID}">
    <item><shape android:shape="rectangle"><solid android:color="@color/native_amoled_foreground_fill" /></shape></item>
    <item><bitmap android:src="@drawable/native_foreground_noise" android:tileMode="repeat"
        android:alpha="{FOREGROUND_GRAIN}" android:gravity="fill" android:antialias="true"
        android:filter="true" android:dither="true" android:mipMap="false" /></item>
</layer-list>
"#,
    ))?;
    write(&res.join("drawable-nodpi/native_foreground_noise.png"), png(TILE_PERIOD)?)
}

pub(crate) fn parse_xml(text: &str) -> Result<roxmltree::Document<'_>> {
    roxmltree::Document::parse(text).map_err(|err| fail(format!("invalid XML: {err}")))
}

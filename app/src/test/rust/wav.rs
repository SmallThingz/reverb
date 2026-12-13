//! Run with rustc --edition 2021 --test app/src/test/rust/wav.rs -o /tmp/wav-test && /tmp/wav-test
#[path = "../../main/rust/wav.rs"]
mod wav;
use wav::reverb_wav_header as encode;

#[test]
fn canonical_bytes_match_legacy_headers() {
    let mut buf = [0xff; 58];
    assert_eq!(encode(8_000, 1, 1, 3, &mut buf), 44);
    assert_eq!(&buf[..44], b"RIFF\x28\0\0\0WAVEfmt \x10\0\0\0\x01\0\x01\0\x40\x1f\0\0\x40\x1f\0\0\x01\0\x08\0data\x03\0\0\0");
    assert_eq!(encode(48_000, 2, 2, 0, &mut buf), 44);
    assert_eq!(&buf[..44], b"RIFF\x24\0\0\0WAVEfmt \x10\0\0\0\x01\0\x02\0\x80\xbb\0\0\0\xee\x02\0\x04\0\x10\0data\0\0\0\0");
    // Recovery can inspect an incomplete frame. Only the fact count rounds down.
    assert_eq!(encode(48_000, 2, 3, 15, &mut buf), 58);
    assert_eq!(&buf, b"RIFF\x42\0\0\0WAVEfmt \x12\0\0\0\x03\0\x02\0\x80\xbb\0\0\0\xdc\x05\0\x08\0\x20\0\0\0fact\x04\0\0\0\x01\0\0\0data\x0f\0\0\0");
}

#[test]
fn limits_are_checked_before_narrowing() {
    let out = &mut [0; 58];
    for (format, size) in [(1, 44), (2, 44), (3, 58)] {
        let last = i64::from(u32::MAX) - (i64::from(size) - 8) - 1;
        for channels in [1, 2] {
            assert_eq!(encode(1, channels, format, last, out), size);
            for invalid in [-1, last + 1, last + 2, i64::MAX - 1, i64::MAX] {
                assert_eq!(encode(1, channels, format, invalid, out), 0);
            }
        }
    }
    for (rate, channels, format) in [(0, 1, 1), (-1, 1, 2), (1, 0, 1), (1, 3, 1), (1, 1, 4)] {
        assert_eq!(encode(rate, channels, format, 0, out), 0);
    }
    assert_eq!(encode(i32::MAX, 2, 1, 0, out), 44);
    assert_eq!(encode(536_870_911, 2, 3, 0, out), 58);
    assert_eq!(encode(536_870_912, 2, 3, 0, out), 0);
}

#[test]
fn admission_separates_wav_trim_from_literal_and_displayed_conversion() {
    // At 44117 Hz, 20ms is displayed EOF, but the literal cut omits a frame.
    let select = |mode, end, cap| wav::admit(44_117, 883, mode, 7, end, cap);
    assert_eq!(select(0, 19, 19), Ok([7, 19])); // exact first and count
    assert_eq!(select(1, 0, 575), Ok([308, 575])); // open tail
    assert_eq!(select(2, 20, 574), Ok([308, 574])); // literal milliseconds
    assert_eq!(select(3, 20, 574), Err(2)); // one frame over capacity
    assert_eq!(select(3, 20, 575), Ok([308, 575])); // floor, displayed
    assert_eq!(select(4, 20, 574), Ok([309, 574])); // nearest, displayed
    assert_eq!(select(4, 19, 574), Ok([309, 529])); // nearest, interior
    assert_eq!(wav::cut(-1, 500, 0, true, false), 0);
    assert_eq!(wav::cut(1, 500, 0, true, false), 1);
}

#[test]
fn admission_rejects_invalid_geometry_before_budget_without_overflow() {
    let top = i64::MAX;
    assert_eq!(wav::admit(48_000, top, 0, top - 1, 1, 1), Ok([top - 1, 1]));
    assert_eq!(wav::admit(48_000, top, 0, top, 1, 0), Err(1));
    assert_eq!(wav::admit(48_000, top, 1, top, 0, 1), Ok([top - 1, 1]));
    assert_eq!(wav::admit(48_000, 1, 4, 0, 1, 1), Ok([0, 1]));
    assert_eq!(wav::admit(48_000, 1, 4, 0, 1, 0), Err(2));
    for mode in -1..=5 {
        assert_eq!(wav::admit(0, 100, mode, 0, 1, 1), Err(1));
        assert_eq!(wav::admit(48_000, 0, mode, 0, 1, 1), Err(1));
        assert_eq!(wav::admit(48_000, 100, mode, -1, 1, 1), Err(1));
        assert_eq!(wav::admit(48_000, 100, mode, 0, 1, -1), Err(1));
        if mode != 1 { assert_eq!(wav::admit(48_000, 100, mode, 0, 0, 0), Err(1)); }
    }
}

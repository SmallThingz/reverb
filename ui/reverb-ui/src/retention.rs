//! Settings form projection only. Platform parsing keeps its locale and
//! duration syntax. No settings writes, audio configuration or codec queries.

/// Round the represented number, not the result of adding 0.5: the previous
/// representable value below a half must still round down. Float casts
/// saturate for enormous size inputs (the released MiB limit).
pub fn amount(size: bool, value: f64) -> i64 {
    let scaled = if size {
        value.max(0.0) * 1_048_576.0
    } else {
        let seconds = value * 60.0;
        if !seconds.is_finite() || value < 0.0 || seconds > i32::MAX as f64 {
            return -1;
        }
        seconds
    };
    let integer = scaled as i64;
    integer.saturating_add(i64::from(scaled - integer as f64 >= 0.5))
}

const SIZE: i32 = 1;
const NEW_FLAC: i32 = 2;
const PCM_16: i32 = 4;
const INVALID_FIRST: i32 = 8;
const INVALID_LOOP: i32 = 16;
const CHECK_CODEC: i32 = 16; // result only

/// The displayed sizes are rounded. Their validity is a separate fact; only
/// exact accepted byte counts decide frame and disabled-buffer errors.
/// CHECK_CODEC means the host must perform its existing check *before*
/// exposing the result, including the final two size checks.
pub fn form(facts: i32, rate: i32, frame: i32, times: [i32; 2], bytes: [i64; 2]) -> i32 {
    let size = facts & SIZE != 0;
    if facts & (NEW_FLAC | PCM_16) == NEW_FLAC {
        return 1;
    }
    for (i, time) in times.iter().enumerate() {
        if *time < 0 {
            return 2 + i as i32;
        }
    }
    if size && facts & INVALID_FIRST != 0 {
        return 4;
    }
    if size && facts & INVALID_LOOP != 0 {
        return 5;
    }
    if rate <= 0 {
        return 0;
    }
    if size {
        for (i, count) in bytes.iter().enumerate() {
            if *count != 0 && *count < i64::from(frame) {
                return CHECK_CODEC | (4 + i as i32);
            }
        }
    }
    CHECK_CODEC
        | if size && bytes == [0; 2] {
            7
        } else if !size && times == [0; 2] {
            6
        } else {
            8
        }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numeric_boundaries_match_positive_half_up() {
        let half: f64 = 0.5 / 1_048_576.0;
        assert_eq!(amount(true, f64::from_bits(half.to_bits() - 1)), 0);
        assert_eq!(amount(true, half), 1);
        assert_eq!(amount(true, f64::MAX), i64::MAX);
        assert_eq!(amount(false, 1.5), 90);
        assert_eq!(amount(false, f64::NAN), -1);
        assert_eq!(amount(false, -0.1), -1);
        assert_eq!(amount(false, 35_791_395.0), -1);
    }

    #[test]
    fn only_valid_fields_reach_platform_codec_check() {
        let check = |facts, times, bytes| form(facts, 48000, 4, times, bytes);
        assert_eq!(check(NEW_FLAC, [-1, -1], [0, 0]), 1);
        assert_eq!(check(SIZE | INVALID_FIRST, [0, -1], [0, 0]), 3);
        assert_eq!(check(SIZE | INVALID_FIRST, [0, 0], [4097, 0]), 4);
        assert_eq!(check(SIZE, [0, 0], [4097, 0]), CHECK_CODEC | 8);
        assert_eq!(check(SIZE, [0, 0], [2, 0]), CHECK_CODEC | 4);
        assert_eq!(check(SIZE, [9, 0], [0, 0]), CHECK_CODEC | 7);
        assert_eq!(check(0, [0, 0], [4097, 0]), CHECK_CODEC | 6);
    }
}

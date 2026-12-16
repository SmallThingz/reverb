//! Settings retention input and form policy. No settings writes, audio configuration or codec queries.

/// Delegate extended/long literals to the platform's exact Double parser.
/// Ordinary bounded decimals and clock input need no second crossing.
pub const PLATFORM_DECIMAL: i64 = -2;

pub fn input(
    size: bool,
    mut raw: &[u16],
    blank: impl Fn(u16) -> bool,
    int: impl Fn(&[u16]) -> Option<i64>,
    duration: impl Fn(i32, i32, i32, i32) -> i32,
) -> i64 {
    // Kotlin trim runs before deciding whether the TIME value is a clock.
    while raw.first().copied().is_some_and(&blank) { raw = &raw[1..]; }
    while raw.last().copied().is_some_and(&blank) { raw = &raw[..raw.len()-1]; }
    if !size && raw.contains(&58) {
        let mut parts = raw.splitn(4, |&c| c == 58);
        let mut unit = || parts.next().map(|s| int(s).and_then(|n| i32::try_from(n).ok()).unwrap_or(-1));
        let a = unit().unwrap_or(-1);
        let b = unit().unwrap_or(-1);
        let c = unit();
        let count = if parts.next().is_some() { 4 } else if c.is_some() { 3 } else { 2 };
        return i64::from(duration(count, a, b, c.unwrap_or(-1)));
    }
    // The JVM floating lexer additionally ignores ASCII controls at both edges.
    while raw.first().is_some_and(|&c| c <= 32) { raw = &raw[1..]; }
    while raw.last().is_some_and(|&c| c <= 32) { raw = &raw[..raw.len()-1]; }
    // The bounded grammar uses exact integer-to-f64 conversions and a single
    // correctly rounded division. Both operands are < 2^53 (10^15 maximum);
    // multiplying by a rounded reciprocal would not preserve Java's Double.
    if raw.len() > 96 { return PLATFORM_DECIMAL; }
    let negative = raw.first() == Some(&45);
    let unsigned = if matches!(raw.first(), Some(43 | 45)) { &raw[1..] } else { raw };
    let mut coefficient = 0u64;
    let mut divisor = 1u64;
    let mut significant = 0;
    let mut fraction = 0;
    let mut saw_digit = false;
    let mut after_point = false;
    for &unit in unsigned {
        match unit {
            48..=57 => {
                let digit = u64::from(unit - 48);
                if coefficient != 0 || digit != 0 {
                    if significant == 15 { return PLATFORM_DECIMAL; }
                    significant += 1;
                }
                if after_point {
                    if fraction == 15 { return PLATFORM_DECIMAL; }
                    fraction += 1;
                    divisor *= 10;
                }
                coefficient = coefficient * 10 + digit;
                saw_digit = true;
            }
            44 | 46 if !after_point => after_point = true,
            // Exponents, hex, suffixes and ambiguous/non-ASCII syntax retain
            // the JVM's legacy grammar, including its exact underflow behavior.
            _ => return PLATFORM_DECIMAL,
        }
    }
    if !saw_digit { return -1; }
    let magnitude = coefficient as f64 / divisor as f64;
    let number = if negative { -magnitude } else { magnitude };
    if number < 0.0 { -1 } else { amount(size, number) }
}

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
    extern crate std;
    use super::*;

    #[test]
    fn input_clock_and_decimal_default_to_the_same_form_units() {
        let parse = |size, raw: &str| {
            let chars: std::vec::Vec<u16> = raw.encode_utf16().collect();
            input(size, &chars, |c| c == 32 || c == 0xa0, |s| {
                let chars: std::string::String = std::string::String::from_utf16(s).ok()?;
                chars.parse().ok()
            }, |count, a, b, c| match (count, a, b, c) {
                (2, 1, 5, -1) => 65,
                (3, 0, 0, 59) => 59,
                (3, 596523, 14, 7) => i32::MAX,
                _ => -1,
            })
        };
        assert_eq!(parse(false, " 1:05 "), 65);
        assert_eq!(parse(false, "1:05:0:0"), -1);
        assert_eq!(parse(false, "00:-0:59"), 59);
        assert_eq!(parse(false, "596523:14:07"), i64::from(i32::MAX));
        assert_eq!(parse(false, "596523:14:08"), -1);
        assert_eq!(parse(false, "\0 1,5\u{1b}"), 90);
        assert_eq!(parse(false, "\0\u{a0}1,5"), PLATFORM_DECIMAL);
        assert_eq!(parse(false, ".5"), 30);
        assert_eq!(parse(false, ".5D"), PLATFORM_DECIMAL);
        assert_eq!(parse(true, "1e500"), PLATFORM_DECIMAL);
        assert_eq!(parse(true, "-1e-400"), PLATFORM_DECIMAL); // JVM decides negative zero
        assert_eq!(parse(true, "-0.000000000000000"), 0);
        assert_eq!(parse(true, "-0.0000000000000000"), PLATFORM_DECIMAL);
        assert_eq!(parse(true, "-0.000000000000001"), -1);
        assert_eq!(parse(true, "1,5"), 1_572_864);
        assert_eq!(parse(true, "1,5F"), PLATFORM_DECIMAL);
        assert_eq!(parse(true, "0x1p2"), PLATFORM_DECIMAL);
        assert_eq!(parse(true, "0.000000476837158"), 0);
        assert_eq!(parse(true, "0.000000476837159"), 1);
        assert_eq!(parse(true, "999999999999999"), i64::MAX);
        assert_eq!(parse(true, "9999999999999999"), PLATFORM_DECIMAL);
        assert_eq!(parse(false, &"1".repeat(97)), PLATFORM_DECIMAL);
    }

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

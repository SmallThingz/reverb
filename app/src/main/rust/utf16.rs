//! Native Android text borrowed for synchronous reads; decimal syntax matches Kotlin.
use crate::jni::{Env, Object};
use core::mem::MaybeUninit;

pub(crate) fn blank(unit: u16) -> bool {
    // Kotlin Char.isWhitespace combines the JVM whitespace and space categories.
    matches!(unit, 0x0009..=0x000d | 0x001c..=0x0020 | 0x00a0 | 0x1680
        | 0x2000..=0x200a | 0x2028 | 0x2029 | 0x202f | 0x205f | 0x3000)
}

pub(crate) fn equal_ascii(chars: &[u16], ascii: &[u8]) -> bool {
    chars
        .iter()
        .copied()
        .eq(ascii.iter().map(|&b| u16::from(b)))
}

// Canonical signed ASCII digits, stored as UTF-16 units for exact revision
// comparison. Byte records may narrow these known ASCII units without loss.
pub(crate) struct Decimal([u16; 20], usize);
impl Decimal {
    #[inline(never)]
    pub(crate) fn of(value: i64) -> Self {
        let mut digits = [0; 20];
        let mut cursor = digits.len();
        let mut n = value.unsigned_abs();
        loop {
            cursor -= 1;
            digits[cursor] = u16::from(b'0' + (n % 10) as u8);
            n /= 10;
            if n == 0 { break; }
        }
        if value < 0 {
            cursor -= 1;
            digits[cursor] = u16::from(b'-');
        }
        Self(digits, cursor)
    }
    pub(crate) fn units(&self) -> &[u16] { &self.0[self.1..] }
}

// Kotlin's numeric parser uses Character.digit(char, 10). Retain the BMP
// decimal digits, including on legacy provider records containing them.
fn digit(c: u16) -> Option<i64> {
    if c < 128 {
        return (48..=57).contains(&c).then(|| i64::from(c - 48));
    }
    const ZERO: &[u16] = &[
        0x0660, 0x06f0, 0x07c0, 0x0966, 0x09e6, 0x0a66, 0x0ae6, 0x0b66, 0x0be6, 0x0c66, 0x0ce6,
        0x0d66, 0x0de6, 0x0e50, 0x0ed0, 0x0f20, 0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0,
        0x1a80, 0x1a90, 0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0,
        0xaa50, 0xabf0, 0xff10,
    ];
    let idx = ZERO.partition_point(|&zero| zero <= c).checked_sub(1)?;
    let d = c - ZERO[idx];
    (d < 10).then_some(i64::from(d))
}

pub(crate) fn number(chars: &[u16]) -> Option<i64> {
    let (&first, rest) = chars.split_first()?;
    let negative = first == 45;
    let digits = if matches!(first, 43 | 45) {
        rest
    } else {
        chars
    };
    if digits.is_empty() {
        return None;
    }
    let value = digits.iter().try_fold(0_i64, |value, &c| {
        value.checked_mul(10)?.checked_sub(digit(c)?)
    })?;
    if negative {
        Some(value)
    } else {
        value.checked_neg()
    }
}

// Normal URIs use only the fixed stack buffer. Arbitrarily long legacy IDs
// still compare exactly via GetStringChars, and borrowed data never escapes.
pub(crate) unsafe fn utf16<T>(
    env: Env,
    string: Object,
    run: impl FnOnce(&[u16]) -> T,
) -> Option<T> {
    utf16_bounded(env, string, usize::MAX, run)
}

pub(crate) unsafe fn utf16_bounded<T>(
    env: Env,
    string: Object,
    max: usize,
    run: impl FnOnce(&[u16]) -> T,
) -> Option<T> {
    let mut local = MaybeUninit::uninit();
    let text = borrow(env, string, max, &mut local)?;
    Some(run(text.units))
}

const LOCAL: usize = 384;

// Keep string acquisition and release out of the monomorphized parsers. Each
// nested read owns separate scratch and keeps its own JNI lease until return.
struct Text<'a> {
    units: &'a [u16],
    env: Env,
    owner: Object, // null for local scratch
}

impl Drop for Text<'_> {
    #[inline(never)]
    fn drop(&mut self) {
        if !self.owner.is_null() {
            // ReleaseStringChars is valid even if a callback left an exception pending.
            unsafe {
                ((**self.env).release_string_chars)(self.env, self.owner, self.units.as_ptr())
            }
        }
    }
}

#[inline(never)]
unsafe fn borrow(
    env: Env,
    string: Object,
    max: usize,
    local: &mut MaybeUninit<[u16; LOCAL]>,
) -> Option<Text<'_>> {
    if string.is_null() {
        return None;
    }
    let j = &**env;
    let len = (j.get_string_length)(env, string);
    if len < 0 || len as usize > max || len as usize > isize::MAX as usize / 2 {
        return None;
    }
    let mut text = Text {
        units: &[],
        env,
        owner: core::ptr::null_mut(),
    };
    if len as usize > LOCAL {
        let chars = (j.get_string_chars)(env, string, core::ptr::null_mut());
        if chars.is_null() {
            return None;
        }
        text.units = core::slice::from_raw_parts(chars, len as usize);
        text.owner = string;
    } else if len != 0 {
        let scratch = local.write([0; LOCAL]);
        (j.get_string_region)(env, string, 0, len, scratch.as_mut_ptr());
        if (j.exception_check)(env) != 0 {
            return None;
        }
        text.units = &scratch[..len as usize];
    }
    Some(text)
}

//! Library rename editor policy. Android keeps editable text, the actual
//! recording identity and the already-authorized file mutation.

const BUSY: i32 = 1;
const CLOSED: i32 = 2;
const READY: i32 = 4;
const WORK: i32 = 8;

pub fn editor(op: i32, facts: i32) -> i32 {
    let state = facts & (BUSY | CLOSED);
    match op {
        0 if state == 0 && facts & READY != 0 => WORK, // draft input/submit
        1 if state == 0 => BUSY | WORK,                // validated draft enters IO
        2 => state & CLOSED,                           // accepted terminal retires this owner
        3 => state | CLOSED,
        4 if state == 0 => WORK, // local dismiss is not a file mutation
        // An attached but hidden presentation retires locally before the
        // original passive fallback. Detached owners have no UI callbacks.
        5 => match facts & 3 {
            3 => 1, // visible
            1 => 2, // hidden
            _ => 0, // detached
        },
        _ => state,
    }
}

fn whitespace(ch: u16) -> bool {
    // Kotlin/JVM Char.isWhitespace is Character.isWhitespace OR isSpaceChar.
    // These are the stable BMP space categories and Java's extra separators.
    matches!(ch, 0x0009..=0x000d | 0x001c..=0x0020 | 0x00a0 | 0x1680 |
        0x2000..=0x200a | 0x2028..=0x2029 | 0x202f | 0x205f | 0x3000)
}

fn illegal(ch: u16) -> bool {
    // Only the seven released punctuation classes (plus backslash).
    matches!(
        ch,
        0x005c | 0x002f | 0x002a | 0x003f | 0x0022 | 0x003c | 0x003e | 0x007c
    )
}

/// Incremental scan preserves UTF-16 code units, including paired and
/// unpaired surrogates. Only a range comes back; Java owns the original
/// text plus localized validation errors.
#[derive(Default)]
pub struct Name {
    size: i32,
    first: Option<i32>,
    last: i32,
    dot: i32,
    illegal: bool,
}

impl Name {
    pub fn feed(&mut self, chunk: &[u16], seed: bool) {
        for (index, &ch) in chunk.iter().enumerate() {
            let at = self.size + index as i32;
            if seed {
                if ch == u16::from(b'.') {
                    self.dot = at;
                }
            } else {
                if !whitespace(ch) {
                    if self.first.is_none() {
                        self.first = Some(at);
                    }
                    self.last = at + 1;
                }
                self.illegal |= illegal(ch);
            }
        }
        self.size += chunk.len() as i32;
    }

    pub fn result(self, seed: bool) -> i64 {
        if seed {
            // An extension cannot remove a leading dot from a lone basename.
            if self.dot > 0 {
                self.dot as i64
            } else {
                self.size as i64
            }
        } else if let Some(first) = self.first {
            if self.illegal {
                -2
            } else {
                (i64::from(first) << 32) | i64::from(self.last)
            }
        } else {
            -1
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn name(utf16: &[u16], seed: bool) -> i64 {
        let mut scan = Name::default();
        for c in utf16.chunks(2) {
            scan.feed(c, seed);
        }
        scan.result(seed)
    }

    #[test]
    fn authorization_keeps_busy_and_closed_terminal_distinct() {
        assert_eq!(editor(0, READY), WORK);
        assert_eq!(editor(0, READY | BUSY), BUSY);
        assert_eq!(editor(4, BUSY), BUSY);
        assert_eq!(editor(1, 0), BUSY | WORK);
        let closed = editor(3, BUSY);
        assert_eq!(closed, CLOSED | BUSY);
        assert_eq!(editor(2, closed), CLOSED);
        assert_eq!(editor(0, READY | CLOSED), CLOSED);
        assert_eq!(editor(4, 0), WORK);
        assert_eq!(editor(5, 0), 0);
        assert_eq!(editor(5, 1), 2);
        assert_eq!(editor(5, 3), 1);
    }

    #[test]
    fn extensions_and_utf16_trimming_keep_exact_source_offsets() {
        assert_eq!(name(&[46, 97], true), 2); // only leading dot
        assert_eq!(name(&[46, 97, 46, 98], true), 2);
        assert_eq!(name(&[97, 46, 98, 46, 99], true), 3);
        assert_eq!(
            name(&[0x00a0, 0xd800, 0x20, 0xdc00, 0x001c], false),
            (1 << 32) | 4
        );
        assert_eq!(name(&[0x2029, 0x202f, 0x3000], false), -1);
        assert_eq!(name(&[0x0085], false), 1); // not Java whitespace
        assert_eq!(name(&[0x00a0, 0x002f, 0x20], false), -2);
    }
}

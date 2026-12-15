//! Foreground calibration editor and terminal sample admission. PCM capture,
//! timing observations, the Android recorder and cancellation stay outside.

const RUNNING: i32 = 1;
const HOLDING: i32 = 2;
const CLOSED: i32 = 4;
const WORK: i32 = 8;

const COMPLETE: i32 = 1;
const CANCELLED: i32 = 2;
const ERROR: i32 = 4;
const TOO_SHORT: i32 = 8;
const AT_END: i32 = 16;

pub const BINS: usize = 96;

pub fn editor(op: i32, input: i32) -> i32 {
    let state = input & 7;
    let facts = input >> 3;
    match op {
        // Enabled config in a running, focused window. The host obtains
        // the current draft and adopts the proposed phase before invoking IO.
        0 if state & (CLOSED | RUNNING) == 0 && facts & 3 == 3 => {
            state | RUNNING | (if facts & 4 != 0 { HOLDING } else { 0 }) | WORK
        }
        // Release changes the visible posture before sending the control.
        1 if state & 7 == RUNNING | HOLDING && facts & 1 != 0 => (state & !HOLDING) | WORK,
        2 => state & CLOSED, // finish or cancel current recorder token
        3 => state | CLOSED, // mark closed before synchronous cancellation
        4 => terminal_mask(),
        5 => outcome_word(),
        _ => state,
    }
}

const fn terminal_mask() -> i32 {
    let mut table = 0;
    let mut i = 0;
    while i < 16 {
        if i & (COMPLETE | CANCELLED | ERROR) != 0 {
            table |= 1 << i;
        }
        i += 1;
    }
    table
}

const fn outcome_word() -> i32 {
    let mut table = 0;
    let mut i = 0;
    while i < 16 {
        let next = if i & CANCELLED != 0 {
            1
        } else if i & TOO_SHORT != 0 {
            2
        } else if i & ERROR != 0 {
            3
        } else {
            0
        };
        table |= next << (2 * i);
        i += 1;
    }
    table
}

/// Bad frames never enter the fitter. A non-finite peak is invalid before
/// considering the loud interruption condition, even if another peak is loud.
pub fn spectrum(rate: i32, facts: i32, peaks: &[f32; BINS]) -> i32 {
    if facts != COMPLETE | AT_END
        || !(7_000..=192_000).contains(&rate)
        || !peaks.iter().all(|value| value.is_finite())
    {
        return -1;
    }
    if peaks.iter().any(|&value| value > -18.0) {
        return -2;
    }
    (rate / 2).min(20_000)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn closure_precedes_recorder_cancel_and_cannot_rearm_a_sample() {
        for facts in 0..8 {
            let held = editor(0, (3 | 4) << 3) & 7;
            assert_eq!(held, RUNNING | HOLDING);
            let closed = editor(3, held);
            assert_eq!(closed, RUNNING | HOLDING | CLOSED);
            assert_eq!(editor(1, closed | (facts << 3)), closed);
            assert_eq!(editor(2, closed), CLOSED);
            assert_eq!(editor(0, CLOSED | (facts << 3)), CLOSED);
            assert_eq!(editor(0, held | (facts << 3)), held);
        }
        let released = editor(1, RUNNING | HOLDING | 8);
        assert_eq!(released, RUNNING | WORK);
        assert_eq!(editor(1, (released & 7) | 8), RUNNING);
    }

    #[test]
    fn wait_terminal_and_error_precedence_are_separate() {
        let terminal = editor(4, 0);
        let reasons = editor(5, 0);
        for bits in 0..16 {
            assert_eq!(
                terminal & (1 << bits) != 0,
                bits & (COMPLETE | CANCELLED | ERROR) != 0
            );
            let expected = if bits & CANCELLED != 0 {
                1
            } else if bits & TOO_SHORT != 0 {
                2
            } else if bits & ERROR != 0 {
                3
            } else {
                0
            };
            assert_eq!(reasons >> (bits * 2) & 3, expected);
        }
        assert_eq!(terminal & (1 << TOO_SHORT), 0);
    }

    #[test]
    fn only_the_complete_valid_quiet_sample_can_replace_a_draft() {
        for status in 0..32 {
            assert_eq!(
                spectrum(7_001, status, &[-18.; BINS]),
                if status == COMPLETE | AT_END {
                    3_500
                } else {
                    -1
                }
            );
        }
        assert_eq!(spectrum(192_000, 17, &[-18.; BINS]), 20_000);
        assert_eq!(spectrum(192_001, 17, &[-18.; BINS]), -1);
        let mut peaks = [-18.; BINS];
        peaks[0] = -17.999_998;
        assert_eq!(spectrum(8_000, 17, &peaks), -2);
        peaks[BINS - 1] = f32::NAN;
        assert_eq!(spectrum(8_000, 17, &peaks), -1);
    }
}

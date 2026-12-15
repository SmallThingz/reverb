//! Main-looper state for one saved-recording revision. The service still owns
//! ordinary playback. The row owns its preview epoch, cursor, both boundaries,
//! fine-seek residual, and the single-use intent to resume after a gesture.
//! No player, observer, callback, clock or recording identity crosses the ABI.
use super::{adjust, fine, hit, project, END, PLAYHEAD, START};

const PREPARED: i64 = 1;
const TRIM: i64 = 2;
const RESUME: i64 = 4;
const RELEASED: i64 = 8;
const IN_FLIGHT: i64 = 16;
const SCRUB: i64 = 64;
const SHUTTLE: i64 = 128;
const STARTING: i64 = 512;
const PLAYING: i64 = 1024;
const TARGET: i64 = 3 << 14;
const GESTURE: i64 = SCRUB | SHUTTLE | RESUME;
const PRESENTED: i64 = PREPARED | TRIM | SCRUB | SHUTTLE | STARTING | PLAYING | TARGET;
const RESET: i64 = f64::NAN.to_bits() as i64;

const DRAW: i64 = 1;
const STOP: i64 = 2;
const CLOCK: i64 = 4;
const CLEAR_ERROR: i64 = 8;
const RESUME_SEEK: i64 = 16;
const PAUSE_SOURCE: i64 = 32;
const PLAY: i64 = 64;
const FAILED: i64 = 128;
const ACCEPT: i64 = 256;
const DISCARD: i64 = 512;
const STOP_SHUTTLE: i64 = 1024;

fn round_ms(ms: f64) -> i32 {
    let whole = ms as i32;
    whole.saturating_add(i32::from(ms - whole as f64 >= 0.5))
}

fn invalidate(flags: &mut i64, epoch: &mut i64) -> i64 {
    *epoch = epoch.wrapping_add(1);
    *flags &= !(STARTING | IN_FLIGHT);
    if *flags & (TRIM | PREPARED) == TRIM | PREPARED {
        STOP
    } else {
        0
    }
}

/// Words: flags, generation, cursor, duration, start, end, residual bits.
/// Before preparation the residual slot holds the open epoch instead. A pause
/// during asynchronous prepare revokes playback without losing that open.
pub fn step(state: &mut [i64; 7], event: i32, value: i64, option: bool, arg: i32) -> i64 {
    let old = *state;
    let [flags, epoch, cursor, duration, start, end, carry] = state;
    let trim = *flags & TRIM != 0;
    let ready = *flags & PREPARED != 0;
    let d = (*duration).clamp(1, i32::MAX as i64) as i32;
    let mut target = if trim {
        ((*flags & TARGET) >> 14) as i32
    } else {
        PLAYHEAD
    };
    let mut work = 0;
    match event {
        0 if !trim => {
            // ordinary transport snapshot, not a local playback grant
            *flags &= !(PREPARED | PLAYING);
            if arg & 1 != 0 {
                *flags |= PREPARED;
            }
            if arg & 2 != 0 {
                *flags |= PLAYING;
            }
            if arg & 8 != 0 {
                *cursor = (value >> 32).max(0);
                *duration = (value as i32).max(1) as i64;
            }
        }
        1 if !trim => {
            // enter editor
            *epoch = epoch.wrapping_add(1);
            *carry = *epoch;
            *flags = TRIM | ((START as i64) << 14);
            *start = 0;
            *end = d as i64;
            *cursor = 0;
            work = CLEAR_ERROR;
        }
        2 | 3 if trim && !ready && *flags & RELEASED == 0 && value == *carry => {
            if event == 3 {
                return FAILED;
            }
            *duration = arg.max(1) as i64;
            if *end >= (d - 1) as i64 {
                *end = *duration;
            }
            *cursor = (*cursor).clamp(0, *duration);
            *flags |= PREPARED;
            *carry = RESET;
        }
        4 => {
            // release, including a rejected or failed preview
            invalidate(flags, epoch);
            if *flags & RELEASED != 0 {
                return 0;
            }
            work = ACCEPT | if trim { CLOCK } else { 0 };
            if option && ready {
                work |= DISCARD;
            }
            *flags = (*flags & !(PREPARED | PLAYING | GESTURE)) | RELEASED;
            *carry = RESET;
        }
        5 => {
            // leave editor after the reader has been released
            *flags &= !(TRIM | RELEASED);
            *carry = RESET;
            work = CLEAR_ERROR;
        }
        6 => {
            // pause. Never sample a stopped AudioTrack or overwrite a drag.
            if trim && *flags & SCRUB == 0 {
                *cursor = arg as i64;
            }
            work = invalidate(flags, epoch) | if trim { CLOCK } else { 0 };
            *flags &= !(GESTURE | PLAYING);
            if !trim || ready {
                *carry = RESET;
            }
        }
        7 | 8 => {
            // revoke resume / retire gesture without pausing the service
            *flags &= if event == 7 { !RESUME } else { !GESTURE };
            if !trim || ready {
                *carry = RESET;
            }
        }
        9 | 10 => {
            // seek or request preview, after live ownership checks
            work = invalidate(flags, epoch);
            if !trim || ready {
                *carry = RESET;
            }
            if event == 9 {
                *cursor = arg.clamp(0, d) as i64;
            }
            if trim {
                work |= CLOCK;
                if ready && *flags & RELEASED == 0 {
                    *flags &= !PLAYING;
                    if option && *start < *end {
                        *cursor = (*cursor).clamp(*start, *end);
                        if *cursor == *end {
                            *cursor = project(16 | target, d, *start as i32, *end as i32, 0, 0);
                        }
                        *flags |= STARTING | IN_FLIGHT;
                        work |= PLAY;
                    }
                }
            }
        }
        11..=15 if trim && value == *epoch && *flags & IN_FLIGHT != 0 => {
            work = ACCEPT;
            match event {
                11 if *flags & SCRUB == 0 => *cursor = (arg as i64).clamp(*start, *end),
                12 => *flags = (*flags & !STARTING) | PLAYING,
                13 => {
                    *flags &= !(PLAYING | STARTING | IN_FLIGHT);
                    *cursor = *end;
                    work |= CLOCK;
                }
                14 => {
                    *flags &= !IN_FLIGHT;
                    work |= FAILED;
                }
                15 => *flags &= !(STARTING | IN_FLIGHT), // synchronous refusal
                _ => return 0,
            }
        }
        16 | 17 | 18 => {
            // shuttle start, waveform down, waveform move
            if event != 18 {
                let resume = if trim {
                    *flags & (PLAYING | STARTING) != 0
                } else {
                    option
                };
                let pause = if trim { *flags & PLAYING != 0 } else { option };
                work = invalidate(flags, epoch);
                *flags = (*flags & !GESTURE) | SCRUB | if resume { RESUME } else { 0 };
                if !trim || ready {
                    *carry = RESET;
                }
                if event == 16 {
                    *flags |= SHUTTLE;
                    if !trim {
                        *cursor = arg as i64;
                    }
                } else {
                    if pause {
                        work |= PAUSE_SOURCE;
                    }
                    if !trim {
                        *flags &= !TARGET;
                    }
                    *flags &= !PLAYING;
                }
            }
            if event != 16 && *flags & SCRUB != 0 {
                let x = (value >> 32) as i32;
                let width = value as i32;
                let ms = project(28, d, 0, 0, x, width) as i32;
                if trim && event == 17 {
                    let density = f32::from_bits(arg as u32);
                    let width = f32::from_bits(width as u32);
                    let threshold = round_ms((d as f32 * (24.0 * density) / width) as f64).max(1);
                    target = hit(ms, *start as i32, *end as i32, threshold, target);
                    *flags = (*flags & !TARGET) | ((target as i64) << 14);
                }
                work |= apply(target, d, cursor, start, end, ms);
            }
        }
        19 | 20 if *flags & (SCRUB | SHUTTLE) == SCRUB | SHUTTLE && (!trim || ready) => {
            let current = match target {
                START => *start,
                END => *end,
                _ => *cursor,
            };
            let seconds = f32::from_bits(arg as u32);
            let ms = fine(
                target,
                d,
                f64::from_bits(*carry as u64),
                current as i32,
                seconds,
            );
            if event == 20 {
                return ms.to_bits() as i64;
            } // speculative grain, no commit
            if !seconds.is_finite() {
                return 0;
            }
            *carry = ms.to_bits() as i64;
            work |= apply(target, d, cursor, start, end, round_ms(ms));
        }
        21 if *flags & (SCRUB | SHUTTLE) != 0 => {
            if option && *flags & RESUME != 0 {
                work |= RESUME_SEEK;
                if trim {
                    *cursor = project(16 | target, d, *start as i32, *end as i32, 0, 0);
                }
            } else if trim {
                *cursor = if target == START {
                    *start
                } else if target == END {
                    *end
                } else {
                    *cursor
                };
            }
            *flags &= !GESTURE;
            if !trim || ready {
                *carry = RESET;
            }
            work |= ACCEPT;
        }
        22 if (0..=2).contains(&arg) => {
            *flags = (*flags & !TARGET) | ((arg as i64) << 14);
            if !trim || ready {
                *carry = RESET;
            }
        }
        23 if trim && (START..=END).contains(&arg) => {
            let requested = f64::from_bits(value as u64);
            if !requested.is_finite() {
                return 0;
            }
            *flags = (*flags & !TARGET) | ((arg as i64) << 14);
            work = apply(arg, d, cursor, start, end, round_ms(requested.max(0.0))) | CLOCK | ACCEPT;
        }
        // A stale grain may not stop the replacement shuttle or pause a
        // replacement service owner. Failure may resume only the exact
        // gesture while its owner still has a live control grant.
        24 | 25 if value == *epoch && *flags & SHUTTLE != 0 => {
            work = match event {
                24 if !trim && !option => STOP_SHUTTLE,
                24 if !trim && *flags & RESUME != 0 => PAUSE_SOURCE,
                25 if option && *flags & RESUME != 0 => match arg & 3 {
                    1 if !trim => RESUME_SEEK,
                    2 if trim => PLAY,
                    _ => 0,
                },
                _ => 0,
            };
        }
        _ => return 0,
    }
    if (*flags ^ old[0]) & PRESENTED != 0 || old[2..6] != state[2..6] {
        work |= DRAW;
    }
    work
}

fn apply(target: i32, d: i32, cursor: &mut i64, start: &mut i64, end: &mut i64, ms: i32) -> i64 {
    if target == PLAYHEAD {
        *cursor = ms as i64;
        return 0;
    }
    let pair = adjust(d, *start as i32, *end as i32, target, ms);
    *start = pair >> 32;
    *end = pair as i32 as i64;
    *cursor = if target == START { *start } else { *end };
    CLEAR_ERROR
}

#[cfg(test)]
mod tests {
    use super::*;
    fn row(d: i64) -> [i64; 7] {
        [0, 0, 0, d, 0, d, RESET]
    }
    fn send(s: &mut [i64; 7], event: i32) -> i64 {
        step(s, event, 0, false, 0)
    }

    #[test]
    fn delayed_prepare_survives_pause_but_not_release_and_reentry() {
        let mut s = row(10_000);
        send(&mut s, 1);
        let old = s[1];
        send(&mut s, 6);
        step(&mut s, 2, old, false, 5_000);
        assert_eq!((s[3], s[5], s[0] & PREPARED), (5000, 5000, PREPARED));
        assert_ne!(step(&mut s, 4, 0, true, 0) & DISCARD, 0);
        send(&mut s, 5);
        send(&mut s, 1);
        let before = s;
        assert_eq!(step(&mut s, 2, old, false, 3000), 0);
        assert_eq!(step(&mut s, 3, old, false, 0), 0);
        assert_eq!(s, before);
        let epoch = s[1];
        assert_eq!(step(&mut s, 3, epoch, false, 0), FAILED);
    }

    #[test]
    fn shuttle_callbacks_cannot_act_on_a_newer_drag_or_service_owner() {
        let mut s = row(10_000);
        step(&mut s, 16, 0, true, 4000);
        let first = s[1];
        assert_eq!(step(&mut s, 24, first, true, 0), PAUSE_SOURCE);
        assert_eq!(step(&mut s, 24, first, false, 0), STOP_SHUTTLE);
        assert_eq!(step(&mut s, 25, first, false, 1), 0);
        assert_eq!(step(&mut s, 25, first, true, 1), RESUME_SEEK);
        send(&mut s, 7);
        assert_eq!(step(&mut s, 25, first, true, 1), 0);
        assert_eq!(step(&mut s, 21, 0, true, 0) & RESUME_SEEK, 0);
        assert_eq!(send(&mut s, 21), 0);
        step(&mut s, 16, 0, true, 100);
        assert_eq!(step(&mut s, 24, first, false, 0), 0);
        assert_eq!(step(&mut s, 25, first, true, 1), 0);
        assert_ne!(step(&mut s, 21, 0, true, 0) & RESUME_SEEK, 0);
        assert_eq!(s[2], 100);
    }

    #[test]
    fn waveform_end_handle_drag_and_cancel_never_restart_trim() {
        let mut s = row(12_000);
        send(&mut s, 1);
        let open = s[1];
        step(&mut s, 2, open, false, 12_000);
        step(&mut s, 9, 0, true, 2000);
        let at = |x: f32| (i64::from(x.to_bits()) << 32) | i64::from(1000f32.to_bits());
        step(&mut s, 17, at(995.), false, 1f32.to_bits() as i32);
        assert_eq!(s[0] & TARGET, (END as i64) << 14);
        step(&mut s, 18, at(750.), false, 0);
        assert_eq!((s[2], s[4], s[5]), (9000, 0, 9000));
        let mut normal = s;
        assert_eq!(send(&mut s, 21) & RESUME_SEEK, 0);
        assert_eq!(s[2], 9000);
        assert_ne!(step(&mut normal, 21, 0, true, 0) & RESUME_SEEK, 0);
        assert_eq!(normal[2], 6000);
    }

    #[test]
    fn edit_uses_accessible_bounds_and_rejects_nonfinite_requests() {
        for duration in [1, 49, 50, 51, 10_000, i32::MAX as i64] {
            let mut s = row(duration);
            send(&mut s, 1);
            let before = s;
            assert_eq!(step(&mut s, 23, f64::NAN.to_bits() as i64, false, START), 0);
            assert_eq!(s, before);
            for target in [START, END] {
                for value in [-100f64, 0., 10.49, 20.5, 50., 100., 1e10] {
                    step(&mut s, 23, value.to_bits() as i64, false, target);
                    assert!((0..=s[5]).contains(&s[4]));
                    assert!(s[5] <= duration && s[5] - s[4] >= duration.min(50));
                    assert_eq!(s[2], if target == START { s[4] } else { s[5] });
                }
            }
        }
    }
}

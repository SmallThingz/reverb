//! rustc --edition 2021 --test app/src/test/rust/grain.rs
#[path = "../../main/rust/grain.rs"]
mod grain;

#[test]
fn physical_recovery_is_bounded_and_independent_across_transports() {
    let mut proof = [0; 6];
    let mut update = |event, now, queued, value| {
        grain::pressure(&mut proof, 96_000, event, now, 24_000_000, queued, value)
    };
    assert!(!update(1, 0, 384, 16_000_000));
    assert!(!update(2, 0, 0, 0));
    assert!(!update(2, 1, 0, 1));
    assert!(!update(0, 2, 0, 0));
    assert!(update(1, 250_000_000, 384, 16_000_000));
    assert!(!update(1, 250_000_001, 0, 99_000_000));
    assert!(!update(2, 3, 0, 2));
    assert!(!update(2, 4, 0, 3));
    assert!(!update(2, 5, 385, 4));
    assert!(update(2, 6, 384, 5));
    assert!(!update(0, 7, 0, 0));
    assert!(!update(2, 8, 0, 90));
    assert_eq!(&proof[..3], &[1, 768, 0]);
}

#[test]
fn slow_renders_need_two_fresh_samples_at_low_water() {
    let mut state = [0; 6];
    let mut slow = |now, age| grain::pressure(&mut state, 48_000, 1, now, age, 192, 16_000_000);
    assert!(!slow(1, 0));
    assert!(!slow(2, 24_000_001));
    assert!(!slow(3, 0));
    assert!(!slow(250_000_004, 0));
    assert!(!slow(250_000_003, 0));
    assert!(slow(250_000_004, 0));
}

#[test]
fn stale_command_can_prime_once_but_not_drive_open_loop() {
    let step = |primed| grain::plan(1.0, 0.5, 1.0, 0.9, 1.0, true, 24_000_000,
        0, primed, f64::NAN, f64::NAN, f64::NAN);
    let (flags, [_, from, to, _]) = step(false);
    assert_eq!(flags & grain::WAIT, 0);
    assert_eq!((from, to), (0.976, 1.0));
    assert_ne!(step(true).0 & grain::WAIT, 0);
}

#[test]
fn gestures_keep_queued_direction_across_invalid_rate_and_stop() {
    let grant = |rate, old| grain::command(rate, true, 0.0, 6.0, 0.0, 6.0, old);
    let flags = |word: i64| word >> 56;
    for rate in [0.0, -0.0, f32::NAN, f32::NEG_INFINITY, f32::INFINITY] {
        let stopped = grant(rate, -1);
        assert_eq!(flags(stopped), 0);
        assert_eq!(stopped as u32, if rate.is_finite() { rate.to_bits() } else { 0 });
    }
    assert_eq!(flags(grant(1.0, -1)), 2 | 4 | 8 | 16 | 32);
    assert_eq!(flags(grant(-1.0, 0)), 16 | 32);
    assert_eq!(flags(grain::command(0.25, true, 0.1, 6.0, 0.0, 5.0, 1)), 2 | 4);
    assert_eq!(grant(f32::MAX, 0) as u32, 4096_f32.to_bits());
    assert_eq!(grant(-f32::MAX, 0) as u32, (-4096_f32).to_bits());
}

#[test]
fn parking_never_suppresses_a_prime_or_fresh_deadline() {
    for age in [-1, 0, 23_999_999, 24_000_000, 24_000_001, i64::MAX] {
        for rate in [-9.0, -0.9, 0.2, 0.9, 1.5, 4.0] {
            for primed in [false, true] {
                let flags = grain::plan(0.5, 0.0, 1.0, rate, 1.0, true, age,
                    0, primed, 0.5, f64::NAN, f64::NAN).0;
                assert_eq!(flags & grain::PARK != 0, primed && age >= 24_000_000);
                if flags & grain::PARK != 0 { assert_ne!(flags & grain::WAIT, 0); }
            }
        }
    }
}

#[test]
fn nominal_phase_rounds_exact_halves_up_in_both_directions() {
    let shift = |edge: f64, rate| {
        let (start, end) = if rate > 0.0 { (edge, edge + 0.024) } else { (0.0, edge) };
        grain::window([edge, start, end, edge], 0.0, 1.0, 48_000, true, 0.0, 0.1,
            rate, 1.0, true, 0.0).2
    };
    let half: f64 = 0.5 / 48_000.0;
    for rate in [-1.0, 1.0] {
        assert_eq!(shift(half.next_down(), rate), 0);
        assert_eq!(shift(half, rate), 3);
    }
}

#[test]
fn ordinary_and_fast_48k_requests_remain_distinct() {
    let requests = grain::track_plan(1, 48_000, true, true);
    let lanes = [0, 16, 32, 48].map(|shift| (requests >> shift) as u16);
    assert_eq!(lanes, [0xc000 | 4800, 0x4000 | 4800, 9600, 4800]);
    assert_eq!(grain::track_plan(0, 44_100, true, false), (4800 << 16) | 0x4000 | 4410);
    assert_eq!(grain::track_plan(-1, 44_100, false, true), 4800);
}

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

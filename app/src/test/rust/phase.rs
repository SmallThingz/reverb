//! rustc --edition 2021 --test app/src/test/rust/phase.rs -o /tmp/phase-test && /tmp/phase-test
#[path = "../../main/rust/phase.rs"]
mod phase;

fn search(input: &[u8], tail: &[u8], first: i32, last: i32) -> i32 {
    unsafe {
        phase::reverb_phase_candidate(
            input.as_ptr(),
            input.len() as i32,
            tail.as_ptr(),
            tail.len() as i32,
            1,
            32,
            first,
            last,
            120,
            120,
            40,
            0,
            4,
        )
    }
}

#[test]
fn periodic_ties_prefer_nearest_then_first_in_order() {
    let pcm: Vec<u8> = (0..232)
        .flat_map(|n| (1000i16 * (n % 16 - 8)).to_le_bytes())
        .collect();
    let tail = &pcm[48..128];
    assert_eq!(search(&pcm, tail, 8, 56), 24);
    assert_eq!(search(&pcm, tail, 32, 56), 40);
    assert_eq!(search(&pcm, &[0; 80], 8, 56), 32);
    assert_eq!(search(&pcm, &tail[..79], 8, 56), -1);
    assert_eq!(search(&pcm, tail, 8, 113), -1);
}

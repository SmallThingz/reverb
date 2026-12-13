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

#[test]
fn coherence_requires_each_lane_and_rejects_solo_transients() {
    let tone: Vec<_> = (0..256).flat_map(|i| {
        let value = if i % 2 == 0 { i16::MIN } else { i16::MAX };
        [value.to_le_bytes(), 800i16.to_le_bytes()]
    }).collect();
    let mut altered = tone.clone();
    let accepts = |pair: &[[u8; 2]]| phase::coherent_prefix(&tone, pair, 2, || true);
    assert!(accepts(&tone));
    altered[17] = i16::MAX.to_le_bytes();
    assert!(!accepts(&altered));
    assert!(!phase::coherent_prefix(&altered, &altered, 2, || true));
    altered = tone.iter().map(|s| (!i16::from_le_bytes(*s)).to_le_bytes()).collect();
    assert!(!accepts(&altered));
    assert!(phase::coherent_prefix(&[[0; 2]; 32], &[[30; 2]; 32], 1, || true));
}

#[test]
fn coherence_fences_each_tile_and_rejects_partial_or_oversized_input() {
    let pcm = [[0; 2]; 4608];
    for n in [16, 127, 128, 129, 2304] {
        let frames = &pcm[..n * 2];
        let mut checks = 0;
        let stop = (n + 127) / 128;
        assert!(!phase::coherent_prefix(frames, frames, 2, || { checks += 1; checks < stop }));
        assert_eq!(checks, stop);
    }
    assert!(!phase::coherent_prefix(&pcm, &pcm, 1, || true));
    assert!(!phase::coherent_prefix(&pcm, &pcm[..2], 2, || true));
    assert!(!phase::coherent_prefix(&pcm[..33], &pcm[..33], 2, || true));
}

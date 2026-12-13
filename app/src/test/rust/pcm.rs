//! rustc --edition 2021 --test app/src/test/rust/pcm.rs -o /tmp/pcm-test && /tmp/pcm-test
#[path = "../../main/rust/pcm.rs"]
mod pcm;

#[test]
fn float_sanitization_and_half_ties_match_android() {
    let samples = [
        f32::NAN,
        f32::INFINITY,
        f32::NEG_INFINITY,
        -2.0,
        2.0,
        -0.5 / 32768.0,
        0.5 / 32768.0,
        -1.5 / 32768.0,
        1.5 / 32768.0,
        f32::from_bits(0.5f32.to_bits() - 1) / 32768.0,
    ];
    let mut scratch = [0u64; 516];
    let mut out = [0u8; 2048];
    let n = samples.len() as i32;
    unsafe {
        let ptr = scratch.as_mut_ptr().cast::<u8>();
        for (i, x) in samples.into_iter().enumerate() {
            ptr.add(i * 4)
                .copy_from_nonoverlapping(x.to_le_bytes().as_ptr(), 4);
        }
        let len = pcm::reverb_pcm_tile(
            ptr.cast(),
            0,
            n,
            core::ptr::null(),
            out.as_mut_ptr(),
            4,
            1,
            2,
            1,
            0,
            0,
            n.into(),
            n.into(),
            0,
            1.0,
            f64::NAN,
            0,
            n,
        );
        assert_eq!(len, n * 2);
    }
    for (i, sample) in [0i16, 0, 0, -32768, 32767, 0, 1, -1, 2, 0]
        .iter()
        .enumerate()
    {
        assert_eq!(&out[2 * i..2 * i + 2], &sample.to_le_bytes());
    }
}

#[test]
fn a_retained_pair_precedes_packed_linear_lookahead() {
    let mut scratch = [0u64; 516];
    let mut out = [0u8; 2048];
    unsafe {
        let ptr = scratch.as_mut_ptr().cast::<u8>();
        ptr.cast::<[f32; 2]>().write([-1.0, -1.0]);
        ptr.add(8).write(192);
        let len = pcm::reverb_pcm_tile(
            ptr.cast(),
            1,
            2,
            core::ptr::null(),
            out.as_mut_ptr(),
            1,
            1,
            1,
            2,
            0,
            0,
            2,
            4,
            0,
            0.5,
            f64::NAN,
            0,
            4,
        );
        assert_eq!(len, 8);
    }
    assert_eq!(&out[..8], &[0, 0, 96, 96, 192, 192, 192, 192]);
}

#[test]
fn native_rate_in_place_playback_handles_both_overlap_directions() {
    let mut bytes = [0; 512];
    for (i, sample) in bytes[..256].iter_mut().enumerate() {
        *sample = i as u8;
    }
    unsafe { pcm::reverb_pcm_playback(bytes.as_mut_ptr(), 256, 1) };
    for (i, pair) in bytes.chunks_exact(2).enumerate() {
        assert_eq!(pair, &((i as i16 - 128) * 256).to_le_bytes());
    }

    let floats = [f32::NAN, f32::INFINITY, -1.0, 1.0, -0.25, 0.5 / 32768.0];
    for (dst, x) in bytes.chunks_exact_mut(4).zip(floats) {
        dst.copy_from_slice(&x.to_le_bytes());
    }
    unsafe { pcm::reverb_pcm_playback(bytes.as_mut_ptr(), floats.len() as i32, 4) };
    for (pair, expected) in bytes
        .chunks_exact(2)
        .zip([0i16, 0, -32768, 32767, -8192, 1])
    {
        assert_eq!(pair, &expected.to_le_bytes());
    }
}

#[test]
fn decoded_flac_keeps_rate_denominator_and_extends_last_frame() {
    let mut scratch = [0u64; 516];
    let mut out = [0u8; 2048];
    unsafe {
        let p = scratch.as_mut_ptr().cast::<u8>();
        p.add(2)
            .copy_from_nonoverlapping(16_000i16.to_le_bytes().as_ptr(), 2);
        // Two decoded mono samples at 32 kHz, previewed at 48 kHz.
        let n = pcm::reverb_pcm_tile(
            p.cast(),
            0,
            2,
            core::ptr::null(),
            out.as_mut_ptr(),
            2,
            1,
            2,
            1,
            0,
            0,
            2,
            3,
            -48_000,
            32_000.0,
            0.0,
            0,
            3,
        );
        assert_eq!(n, 6);
    }
    for (pair, code) in out.chunks_exact(2).zip([0i16, 10_667, 16_000]) {
        assert_eq!(pair, &code.to_le_bytes());
    }
}

#[test]
fn probe_peak_ignores_invalid_floats_and_unread_suffix() {
    fn peak(bytes: &[u8], len: i32, width: i32) -> f32 {
        assert!(len as usize <= bytes.len());
        unsafe { pcm::reverb_pcm_peak(bytes.as_ptr(), len, width) }
    }
    assert_eq!(peak(&[128, 192, 0], 2, 1), 0.5);
    assert_eq!(peak(&[128, 192, 0], 3, 1), 1.0);
    assert_eq!(peak(&[0, 0x80], 2, 2), 1.0);
    let bytes: Vec<_> = [f32::NEG_INFINITY, f32::NAN, -0.125, 1.1]
        .into_iter()
        .flat_map(f32::to_le_bytes)
        .collect();
    assert_eq!(peak(&bytes, 8, 4).to_bits(), 0);
    assert_eq!(peak(&bytes, 12, 4), 0.125);
    assert_eq!(peak(&bytes, 16, 4), 1.0);
    assert_eq!(peak(&bytes, 15, 4), -1.0);
    assert_eq!(peak(&[128; 512], 512, 1), 0.0);
    assert_eq!(peak(&[128; 513], 513, 1), -1.0);
}

#[test]
fn shuttle_edges_keep_stereo_order_and_mix_the_start_of_the_tail() {
    let mut out = [1, 0, 2, 0, 3, 0, 4, 0, 99];
    unsafe {
        assert_eq!(
            pcm::reverb_pcm_edges(out.as_mut_ptr(), 9, core::ptr::null(), 0, 2, 0, 4),
            1
        );
    }
    assert_eq!(out, [3, 0, 4, 0, 1, 0, 2, 0, 99]);
    // A single-frame overlap uses gain 0.5, with half ties rounding toward +infinity.
    let previous = [4, 0, 0xfb, 0xff, 0, 0, 0, 0];
    unsafe {
        assert_eq!(
            pcm::reverb_pcm_edges(out.as_mut_ptr(), 9, previous.as_ptr(), 8, 2, 1, 10),
            1
        );
    }
    assert_eq!(out, [4, 0, 0, 0, 1, 0, 2, 0, 99]);
}

#[test]
fn pcm16_peak_is_bit_exact_for_every_length_offset_and_interleaved_lane() {
    let mut data = [0u8; 512 + 16];
    for samples in 1..=256 {
        for offset in 0..16 {
            let s = &mut data[offset..offset + samples * 2];
            for (i, x) in s.chunks_exact_mut(2).enumerate() {
                let value = ((i * 1297 + samples * 83 + offset) % 65535) as i32 - 32767;
                x.copy_from_slice(&(value as i16).to_le_bytes());
            }
            let expected = s.chunks_exact(2).map(|x| i16::from_le_bytes([x[0], x[1]]).unsigned_abs())
                .max().unwrap() as f32 / 32768.0;
            let peak = |bytes: &[u8]| unsafe { pcm::reverb_pcm_peak(bytes.as_ptr(), bytes.len() as i32, 2) };
            assert_eq!(peak(s), expected);
            for index in [offset % samples, samples.saturating_sub(1 + offset), samples - 1] {
                let i = index * 2;
                let saved = [s[i], s[i + 1]];
                s[i..i + 2].copy_from_slice(&i16::MIN.to_le_bytes());
                assert_eq!(peak(s), 1.0);
                s[i..i + 2].copy_from_slice(&saved);
            }
        }
    }
}

#[test]
fn pcm16_peak_rejects_partial_samples_and_excludes_undeclared_suffix() {
    let mut data = [0u8; 514];
    data[511] = 0x80;
    let peak = |size| unsafe { pcm::reverb_pcm_peak(data.as_ptr(), size, 2) };
    for size in (1..512).step_by(2) {
        assert_eq!(peak(size), -1.0);
    }
    assert_eq!(peak(510), 0.0);
    assert_eq!(peak(512), 1.0);
    assert_eq!(peak(514), -1.0);
}

#[test]
fn waveform_shape_matches_float_curve_and_saturates_non_finite_endpoints() {
    for sample in 0..=32768 {
        let raw = sample as f32 / 32768.0;
        let signal = ((raw - 0.00008f32).max(0.0) * 3.6f32).clamp(0.0, 1.0);
        let expected = f64::from(signal).powf(f64::from(0.28f32)) as f32;
        assert_eq!(pcm::shape(raw), expected);
    }
    assert_eq!(pcm::shape(f32::NEG_INFINITY), 0.0);
    assert_eq!(pcm::shape(f32::INFINITY), 1.0);
    assert!(pcm::shape(f32::NAN).is_nan());
}

#[test]
fn downsampled_pairs_match_single_frames_at_both_edges_and_odd_tail() {
    let table: Vec<f32> = (0..=32768)
        .map(|n| {
            let x = std::f64::consts::PI * n as f64 / 1024.0;
            if n == 0 { 1.0 } else { (x.sin() / x) as f32 }
        })
        .collect();
    let mut data = [0u8; 1024 * 8];
    for (i, byte) in data.iter_mut().enumerate() {
        *byte = (i * 79 + i / 7) as u8;
    }
    for (step, before, offset) in [
        (2, 0, f64::NAN),               // Export, integer phase.
        (4, 0, 0.25),                   // Trimmed source grid.
        (2, -1, 0.5),                   // WAV.
        (4, -24000, 0.25),              // Decoded FLAC.
        (2, -24000, 1.0 - 1.0e-13),     // Rounding can change the fraction.
        (2, -1, 2.5),                   // Last sample clamps to the source edge.
    ] {
        let radius = (32.0 * step as f64 / 0.9).ceil() as i32;
        let total = 1024 / step;
        for (width, channels) in [(1, 1), (2, 2), (4, 2)] {
            let stride = width * channels;
            let render = |start: i32, count: i32| {
                let center = |frame: i32| {
                    let x = if offset.is_nan() { 0.0 } else { offset } + (frame * step) as f64;
                    (x.floor() as i32).min(1023)
                };
                let low = (center(start) - radius).max(0);
                let end = (center(start + count - 1) + radius + 1).min(1024);
                let mut scratch = vec![0u64; (4 * radius + 516) as usize];
                let mut output = vec![0; count as usize * 8];
                let n = unsafe {
                    data.as_ptr().add((low * stride) as usize).copy_to_nonoverlapping(
                        scratch.as_mut_ptr().cast(), ((end - low) * stride) as usize,
                    );
                    pcm::reverb_pcm_tile(
                        scratch.as_mut_ptr().cast(), 0, end - low, table.as_ptr(),
                        output.as_mut_ptr(), width, channels, 4, 2, low.into(), start.into(),
                        1024, total.into(), before, (step * (-before).max(1)) as f64, offset,
                        radius, count,
                    )
                };
                assert_eq!(n, count * 8);
                output
            };
            for (start, count) in [(0, 7), (103, 18), (total - 19, 19)] {
                let one: Vec<u8> = (start..start + count).flat_map(|i| render(i, 1)).collect();
                assert_eq!(render(start, count), one, "{step}/{before}/{offset} {width}/{channels} at {start}");
            }
        }
    }
}

#[test]
fn grain_publishes_only_the_body_and_reuses_an_exact_sized_tail() {
    let mut samples = [0u8; 24];
    samples[16..].copy_from_slice(&[1, 2, 3, 4, 5, 6, 7, 8]);
    let mut tail = [0x4fu8; 8];
    unsafe {
        let bytes = pcm::publish_grain(samples.as_mut_ptr(), 24, tail.as_mut_ptr(), 8, 2, 48_000, false);
        assert_eq!(bytes, 16);
        assert_ne!(&samples[..4], &[0; 4]);
        assert_eq!(&samples[8..16], &[0; 8]);
        assert_eq!(&tail, &samples[16..]);
        let saved = samples;
        assert_eq!(pcm::publish_grain(samples.as_mut_ptr(), 23, tail.as_mut_ptr(), 8, 2, 48_000, false), 0);
        assert_eq!(pcm::publish_grain(samples.as_mut_ptr(), 24, samples.as_mut_ptr(), 8, 2, 48_000, false), 0);
        assert_eq!(samples, saved);
    }
}

#[test]
fn frozen_runs_keep_exact_large_half_ties_and_fail_before_overflow() {
    let mut cursor = [0; 8];
    let frames = (1_i64 << 55) + 1;
    assert_eq!(pcm::next_run(&mut cursor, frames, 2, 1, 0), Some((1_i64 << 54) + 1));
    assert_eq!(pcm::next_run(&mut cursor, 1, 2, 1, 0), Some(0));
    let mut full = [0; 8];
    assert_eq!(pcm::next_run(&mut full, i64::MAX, i32::MAX, i32::MAX, 0), Some(i64::MAX));
    let saved = full;
    assert_eq!(pcm::next_run(&mut full, 1, i32::MAX, i32::MAX, 0), None);
    assert_eq!(full, saved);
    assert_eq!(pcm::next_run(&mut [0; 8], i64::MAX, 1, 2, 0), None);
}

#[test]
fn frozen_budget_skips_old_runs_without_rephasing_the_first_kept_run() {
    // At 8 kHz the cumulative boundaries are 1, 1, 5, 7. A zero run
    // with a different rate must not reset the half frame carried over.
    let runs = [(1, 16_000), (0, 8_000), (12, 24_000), (2, 8_000)];
    let mut cursor = [0; 8];
    for (index, (frames, rate)) in runs.into_iter().enumerate() {
        let seal = if index + 1 == runs.len() { 4 } else { 0 };
        pcm::next_run(&mut cursor, frames, rate, 8_000, seal).unwrap();
    }
    let mut duration = 0.0_f64;
    for ((frames, rate), (target, skip)) in runs.into_iter().zip([(0, 0), (0, 0), (4, 2), (2, 0)]) {
        assert_eq!(pcm::next_run(&mut cursor, frames, rate, 8_000, 0), Some(target));
        if target != 0 {
            assert_eq!(cursor[0], skip);
        }
        duration += frames as f64 / rate as f64;
        assert_eq!(cursor[1], duration.to_bits() as i64);
    }
}

#[test]
fn fresh_seal_equals_replayed_cut_on_the_original_grid() {
    for (frames, rate, target) in [
        (0, 48000, 8000), (1, 16000, 8000), (7, 44117, 48000),
        (1027, 44100, 44100), ((1 << 55) + 1, 2, 1), (i64::MAX, i32::MAX, i32::MAX),
    ] {
        let boundary = pcm::next_run(&mut [0; 8], frames, rate, target, 0).unwrap();
        for budget in [1, 17, 300, i64::MAX - 1] {
            let mut cursor = [0; 8];
            assert_eq!(pcm::next_run(&mut cursor, frames, rate, target, budget), Some(boundary));
            let cut = (boundary - budget).max(0);
            assert_eq!(cursor, [!cut, 0, 0, 0, 0, 0, 0, cut]);
            assert_eq!(pcm::next_run(&mut cursor, frames, rate, target, 0), Some(boundary));
            assert_eq!(cursor[0], cut);
        }
    }
}

#[test]
fn stale_or_invalid_phase_cannot_issue_a_whole_run_receipt() {
    let mut cursor = [0; 8];
    assert_eq!(pcm::next_run(&mut cursor, 9, 8_000, 8_000, 2), Some(9));
    assert_eq!(pcm::next_run(&mut cursor, 9, 8_000, 8_000, 2), Some(0));
    assert_eq!(cursor, [0, 0, 0, 0, 0, 0, 0, 7]);
    for (slot, value) in [(2, -1), (3, -1), (4, -1), (5, 1), (6, f64::NAN.to_bits() as i64), (7, -1)] {
        let mut invalid = [0; 8];
        invalid[slot] = value;
        let saved = invalid;
        assert_eq!(pcm::next_run(&mut invalid, 9, 8000, 8000, 3), None);
        assert_eq!(invalid, saved);
    }
}

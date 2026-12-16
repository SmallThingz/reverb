//! rustc --edition 2021 --test app/src/test/rust/silence.rs -o /tmp/silence-test && /tmp/silence-test
#[allow(dead_code)]
#[path = "../../main/rust/jni.rs"]
mod jni;
#[path = "../../main/rust/silence.rs"]
mod silence;

// Pre-specialization scalar order, including per-frame scaling, invalid
// sanitization and the sticky per-window invalid flag across channels.
fn verify(pcm: &[u8], width: usize, channels: usize) {
    let mut samples = vec![f64::NAN; pcm.len() / width / channels];
    let (mut invalid, mut expected_invalid) = (0, 0);
    for lane in 0..channels {
        let (sum, zero) =
            silence::decode_lane(pcm, width, channels, lane, &mut samples, &mut invalid);
        let (mut expected, mut all_zero) = (0.0_f64, true);
        for (i, frame) in pcm.chunks_exact(width * channels).enumerate() {
            let bytes = &frame[lane * width..(lane + 1) * width];
            let x = match width {
                1 => (f64::from(bytes[0]) - 128.) / 128.,
                2 => f64::from(i16::from_ne_bytes(bytes.try_into().unwrap())) / 32768.,
                4 => f64::from(f32::from_ne_bytes(bytes.try_into().unwrap())),
                _ => unreachable!(),
            };
            let value = if x.is_finite() {
                x
            } else {
                expected_invalid = 1;
                0.
            };
            assert_eq!(samples[i].to_bits(), value.to_bits());
            expected += value;
            all_zero &= value == 0.;
        }
        assert_eq!(sum.to_bits(), expected.to_bits());
        assert_eq!(zero, all_zero);
        assert_eq!(invalid, expected_invalid);
    }
}

#[test]
fn every_integer_code_preserves_value_and_lane_sum() {
    verify(&(0..=u8::MAX).collect::<Vec<_>>(), 1, 2);
    let bytes: Vec<_> = (i16::MIN..=i16::MAX).flat_map(i16::to_ne_bytes).collect();
    for block in bytes.chunks(8192 * 2) {
        verify(block, 2, 1);
        verify(block, 2, 2);
    }
}

#[test]
fn extrema_and_zero_sum_are_not_digital_silence() {
    for channels in 1..=2 {
        verify(&vec![0; 8192 * channels], 1, channels);
        verify(&vec![128; 8192 * channels], 1, channels);
        let min: Vec<_> = i16::MIN.to_ne_bytes().repeat(8192 * channels);
        verify(&min, 2, channels);
    }
    let pcm: Vec<_> = [i16::MAX, 0, -i16::MAX, 0]
        .into_iter()
        .flat_map(i16::to_ne_bytes)
        .collect();
    verify(&pcm, 2, 2);
    verify(&[127, 128, 129, 128], 1, 2);
}

#[test]
fn float_invalidity_survives_a_quiet_sibling_but_not_a_new_window() {
    let pcm: Vec<_> = [
        f32::NAN,
        -0.,
        f32::INFINITY,
        0.,
        f32::NEG_INFINITY,
        -0.,
        f32::MAX,
        0.,
        -f32::MAX,
        0.,
        f32::from_bits(1),
        0.,
    ]
    .into_iter()
    .flat_map(f32::to_ne_bytes)
    .collect();
    verify(&pcm, 4, 2);
    verify(&pcm[24..], 4, 2);
}

// Independent full, scalar radix-2 transform. The two output buffers may
// contain arbitrary previous-window results; neither starts zeroed.
#[test]
fn split_fft_preserves_every_consumed_complex_bin() {
    use std::f64::consts::TAU;
    for n in [512, 1024, 2048, 4096, 8192] {
        let ny = n / 2;
        let mut twiddle = vec![0.; n];
        for (i, pair) in twiddle.chunks_exact_mut(2).enumerate() {
            let angle = -TAU * i as f64 / n as f64;
            pair.copy_from_slice(&[angle.cos(), angle.sin()]);
        }
        let mut real: Vec<_> = (0..n)
            .map(|i| ((i * 733 % 2017) as f64 - 1008.) / 1024.)
            .collect();
        let mut expected = real.clone();
        let mut imaginary = vec![0.; n];
        let mut len = 2;
        while len <= n {
            for base in (0..n).step_by(len) {
                for j in 0..len / 2 {
                    let a = base + j;
                    let b = a + len / 2;
                    let k = 2 * j * (n / len);
                    let (c, s) = (twiddle[k], twiddle[k + 1]);
                    let x = c * expected[b] - s * imaginary[b];
                    let y = c * imaginary[b] + s * expected[b];
                    expected[b] = expected[a] - x;
                    imaginary[b] = imaginary[a] - y;
                    expected[a] += x;
                    imaginary[a] += y;
                }
            }
            len *= 2;
        }
        let mut low = vec![f64::NAN; ny];
        let mut high = vec![f64::INFINITY; ny];
        silence::fft(&mut real, &mut low, &mut high, &twiddle);
        for bin in 0..=ny {
            let im = if bin == ny { high[0] } else { low[bin] };
            assert_eq!(real[bin].to_bits(), expected[bin].to_bits());
            assert_eq!(im.to_bits(), imaginary[bin].to_bits());
        }
    }
}

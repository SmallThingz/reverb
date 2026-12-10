//! Measured polar contour, sampled by the retained Android Canvas view.
use std::f32::consts::TAU;

const POINTS: usize = 64;
const BANDS: usize = 8;

fn response(input: f32) -> f32 {
    if input.is_finite() { input.clamp(0.0, 1.0).sqrt() } else { 0.0 }
}

struct Direction {
    x: f32,
    y: f32,
    band_weight: f32,
}

// Compute with this target's math implementation, just as in the scalar contour.
static DIRECTIONS: std::sync::LazyLock<[Direction; POINTS]> = std::sync::LazyLock::new(|| {
    std::array::from_fn(|i| {
        let angle = TAU * i as f32 / POINTS as f32;
        let (y, x) = angle.sin_cos();
        Direction { x, y, band_weight: 0.65 + 0.35 * (3.0 * angle).cos() }
    })
});

fn contour(size: f32, compact: bool, visually_enabled: bool, activity: f32, bins: &[f32; BANDS], xy: &mut [f32; POINTS * 2]) {
    let energy = response(activity);
    let levels = bins.map(response);
    // The resting life values and base-radius equation come from the reference renderer.
    let resting_life = if visually_enabled { 0.38 } else { 0.36 };
    let resting_radius = 0.095 + resting_life * 0.235;
    for (i, (point, direction)) in xy.chunks_exact_mut(2).zip(DIRECTIONS.iter()).enumerate() {
        let position = i as f32 * BANDS as f32 / POINTS as f32;
        let index = position as usize;
        let t = position.fract();
        let blend = t * t * (3.0 - 2.0 * t);
        let level = levels[index] * (1.0 - blend) + levels[(index + 1) % BANDS] * blend;
        let fraction = if compact { resting_radius } else {
            0.33 + 0.018 * energy + 0.064 * level * direction.band_weight
        };
        point.copy_from_slice(&[direction.x * size * fraction, direction.y * size * fraction]);
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{EnvUnowned, errors::{Error, ThrowRuntimeExAndDefault}, objects::{JFloatArray, JObject}, sys::jboolean};

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_nativeui_NativeMeasuredBlob_shape<'a>(
        mut incoming: EnvUnowned<'a>, _: JObject<'a>, size: f32, compact: jboolean, visually_enabled: jboolean, activity: f32,
        bins: JFloatArray<'a>, points: JFloatArray<'a>,
    ) {
        incoming.with_env(|env| -> Result<(), Error> {
            let mut bands = [0.0; BANDS];
            bins.get_region(env, 0, &mut bands)?;
            let mut xy = [0.0; POINTS * 2];
            contour(size, compact, visually_enabled, activity, &bands, &mut xy);
            points.set_region(env, 0, &xy)
        }).resolve::<ThrowRuntimeExAndDefault>()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Preserve the original operation order as an independent numerical reference.
    fn scalar_contour(size: f32, compact: bool, visually_enabled: bool, activity: f32, bins: &[f32; BANDS], xy: &mut [f32; POINTS * 2]) {
        let energy = response(activity);
        // The resting life values and base-radius equation come from the reference renderer.
        let resting_life = if visually_enabled { 0.38 } else { 0.36 };
        let resting_radius = 0.095 + resting_life * 0.235;
        for (i, point) in xy.chunks_exact_mut(2).enumerate() {
            let position = i as f32 * BANDS as f32 / POINTS as f32;
            let index = position as usize;
            let t = position.fract();
            let blend = t * t * (3.0 - 2.0 * t);
            let level = response(bins[index]) * (1.0 - blend) + response(bins[(index + 1) % BANDS]) * blend;
            let angle = TAU * i as f32 / POINTS as f32;
            let fraction = if compact { resting_radius } else {
                0.33 + 0.018 * energy + 0.064 * level * (0.65 + 0.35 * (3.0 * angle).cos())
            };
            let (y, x) = angle.sin_cos();
            point.copy_from_slice(&[x * size * fraction, y * size * fraction]);
        }
    }

    #[test]
    fn cached_contour_matches_every_scalar_coordinate_bit() {
        let mut seed = 7_u32;
        for frame in 0..128 {
            let bins = std::array::from_fn(|i| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                if frame == 0 {
                    [f32::NAN, f32::NEG_INFINITY, f32::INFINITY, -0.0, -0.5, 0.0, 1.0, 2.0][i]
                } else {
                    (seed >> 8) as f32 / 8388608.0 - 0.25
                }
            });
            for size in [0.0, 1.0, 63.5, 512.0] {
                for compact in [false, true] {
                    for enabled in [false, true] {
                        let mut expected = [0.0; POINTS * 2];
                        let mut actual = expected;
                        let activity = bins[frame % BANDS];
                        scalar_contour(size, compact, enabled, activity, &bins, &mut expected);
                        contour(size, compact, enabled, activity, &bins, &mut actual);
                        assert_eq!(actual.map(f32::to_bits), expected.map(f32::to_bits),
                            "frame {frame}, size {size}, compact {compact}, enabled {enabled}");
                    }
                }
            }
        }
    }

    #[test]
    fn downscale_preserves_contour_and_transparent_margin() {
        let mut full = [0.0; POINTS * 2];
        let mut small = full;
        let bands = [0.01, 0.4, 0.9, 0.01, 1.0, 0.2, 0.7, 0.0];
        for compact in [true, false] {
            contour(512.0, compact, true, 0.15, &bands, &mut full);
            contour(64.0, compact, true, 0.15, &bands, &mut small);
            for (x, y) in full.iter().zip(small) {
                assert_eq!(x / 8.0, y);
                assert!(y.abs() < 27.0);
            }
        }
    }

    #[test]
    fn resting_radius_scales_with_the_measured_short_side() {
        for size in [64.0, 256.0] {
            for (enabled, fraction) in [(true, 0.1843), (false, 0.1796)] {
                let mut xy = [0.0; POINTS * 2];
                contour(size, true, enabled, 1.0, &[1.0; BANDS], &mut xy);
                for point in xy.chunks_exact(2) {
                    assert!((point[0].hypot(point[1]) - size * fraction).abs() < 0.0001);
                }
            }
        }
    }

    #[test]
    fn quiet_band_changes_the_local_silhouette() {
        let mut bands = [0.0; BANDS];
        let mut quiet = [0.0; POINTS * 2];
        let mut live = quiet;
        contour(200.0, false, true, 0.0, &bands, &mut quiet);
        bands[0] = 0.01;
        contour(200.0, false, true, 0.0, &bands, &mut live);
        assert!(live[0] - quiet[0] > 1.0);
        assert_eq!(quiet[POINTS], live[POINTS]);
    }
}

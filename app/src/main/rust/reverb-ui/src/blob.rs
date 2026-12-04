//! Measured polar contour, sampled by the retained Android Canvas view.
use std::f32::consts::TAU;

const POINTS: usize = 64;
const BANDS: usize = 8;

fn response(input: f32) -> f32 {
    if input.is_finite() { input.clamp(0.0, 1.0).sqrt() } else { 0.0 }
}

fn contour(size: f32, compact: bool, activity: f32, bins: &[f32; BANDS], xy: &mut [f32; POINTS * 2]) {
    let energy = response(activity);
    for (i, point) in xy.chunks_exact_mut(2).enumerate() {
        let position = i as f32 * BANDS as f32 / POINTS as f32;
        let index = position as usize;
        let t = position.fract();
        let blend = t * t * (3.0 - 2.0 * t);
        let level = response(bins[index]) * (1.0 - blend) + response(bins[(index + 1) % BANDS]) * blend;
        let angle = TAU * i as f32 / POINTS as f32;
        let fraction = if compact { 0.095 } else {
            0.33 + 0.018 * energy + 0.064 * level * (0.65 + 0.35 * (3.0 * angle).cos())
        };
        let (y, x) = angle.sin_cos();
        point.copy_from_slice(&[x * size * fraction, y * size * fraction]);
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{EnvUnowned, errors::{Error, ThrowRuntimeExAndDefault}, objects::{JFloatArray, JObject}, sys::jboolean};

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_nativeui_NativeMeasuredBlob_shape<'a>(
        mut incoming: EnvUnowned<'a>, _: JObject<'a>, size: f32, compact: jboolean, activity: f32,
        bins: JFloatArray<'a>, points: JFloatArray<'a>,
    ) {
        incoming.with_env(|env| -> Result<(), Error> {
            let mut bands = [0.0; BANDS];
            bins.get_region(env, 0, &mut bands)?;
            let mut xy = [0.0; POINTS * 2];
            contour(size, compact, activity, &bands, &mut xy);
            points.set_region(env, 0, &xy)
        }).resolve::<ThrowRuntimeExAndDefault>()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn downscale_preserves_contour_and_transparent_margin() {
        let mut full = [0.0; POINTS * 2];
        let mut small = full;
        let bands = [0.01, 0.4, 0.9, 0.01, 1.0, 0.2, 0.7, 0.0];
        for compact in [true, false] {
            contour(512.0, compact, 0.15, &bands, &mut full);
            contour(64.0, compact, 0.15, &bands, &mut small);
            for (x, y) in full.iter().zip(small) {
                assert_eq!(x / 8.0, y);
                assert!(y.abs() < 27.0);
            }
        }
    }

    #[test]
    fn quiet_band_changes_the_local_silhouette() {
        let mut bands = [0.0; BANDS];
        let mut quiet = [0.0; POINTS * 2];
        let mut live = quiet;
        contour(200.0, false, 0.0, &bands, &mut quiet);
        bands[0] = 0.01;
        contour(200.0, false, 0.0, &bands, &mut live);
        assert!(live[0] - quiet[0] > 1.0);
        assert_eq!(quiet[POINTS], live[POINTS]);
    }
}

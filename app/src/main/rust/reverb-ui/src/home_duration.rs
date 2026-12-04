//! Snapshot the pinned native-ui picker for the four visible Android columns.
use jni::{EnvUnowned, errors::ThrowRuntimeExAndDefault, objects::{JClass, JIntArray}};
use native_ui::duration_wheel::{DurationColumn, DurationProfile, DurationWheel};

// One terminal result, one overflow mask, then count, selected slot and seven faces per column.
const STRIDE: usize = 9;
const SIZE: usize = 2 + 4 * STRIDE;

fn faces(maximum: f64, seconds: f64, profile: i32, column: i32, slot: i32) -> [i32; SIZE] {
    let profile = DurationProfile::ALL.get(profile as usize).copied().unwrap_or_default();
    let mut model = DurationWheel::new(maximum, seconds, profile);
    if let Some(&active) = DurationColumn::ALL.get(column as usize) {
        model.begin(active);
        model.select_position(f64::from(slot));
    }
    let mut result = [0; SIZE];
    for (i, col) in DurationColumn::ALL.into_iter().enumerate() {
        let choices = model.choices(col);
        let count = choices.len() as i32;
        let selected = model.slot(col) as i32;
        let base = 2 + i * STRIDE;
        result[base] = count;
        result[base + 1] = selected;
        if model.column_has_error(col) { result[1] |= 1 << i; }
        for offset in -3..=3 {
            let neighbor = (selected + offset).rem_euclid(count) as u32;
            result[base + 2 + (offset + 3) as usize] = choices.value(neighbor).unwrap_or_default() as i32;
        }
    }
    result[0] = model.settle().and_then(|selection| selection.changed_seconds).map_or(-1, |s| s as i32);
    result
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeHomeDurationWheel_readFaces<'a>(
    mut incoming: EnvUnowned<'a>, _: JClass<'a>, maximum: f64, seconds: f64, profile: i32,
    column: i32, slot: i32, output: JIntArray<'a>,
) {
    incoming.with_env(|env| output.set_region(env, 0, &faces(maximum, seconds, profile, column, slot)))
        .resolve::<ThrowRuntimeExAndDefault>()
}

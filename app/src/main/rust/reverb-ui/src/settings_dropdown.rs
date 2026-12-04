//! Use the pinned dropdown plan for the Android wheel's mounted rows. Fractional
//! edge slots are clipped by the host. The extra neighbors slide in during a fling.
use native_ui::dsl::anchored_dropdown::AnchoredDropdownPlan;

fn mounted_rows(count: i32, position: f32, above: i32, below: i32) -> Option<(usize, usize)> {
    let count = usize::try_from(count).ok()?;
    let plan = AnchoredDropdownPlan::new(count, position.round() as usize,
        usize::try_from(above).ok()?, usize::try_from(below).ok()?)?;
    let rows = plan.mounted_rows(position)?;
    Some((*rows.start(), *rows.end()))
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeSettingsDropdownWindow_mountedRows(
    _: jni::EnvUnowned<'_>, _: jni::objects::JClass<'_>, count: i32, position: f32, above: i32, below: i32,
) -> i64 {
    mounted_rows(count, position, above, below)
        .map_or(-1, |(first, last)| ((first as i64) << 32) | last as i64)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn moving_rows_clip_at_the_list_ends_without_wrapping() {
        assert_eq!(mounted_rows(12, 0., 2, 3), Some((0, 4)));
        assert_eq!(mounted_rows(12, 4.5, 2, 3), Some((1, 9)));
        assert_eq!(mounted_rows(12, 11., 2, 3), Some((8, 11)));
        assert_eq!(mounted_rows(0, 0., 0, 0), None);
    }
}

#[cfg(test)]
mod placement_tests {
    use crate::settings;

    #[test]
    fn recording_pairs_share_a_row_and_an_available_single_fills_it() {
        let fields = ["choice.channels", "choice.sample", "choice.rate", "choice.source", "choice.route"];
        let layout = |ids: &[&str]| settings::layout(ids.iter().map(|&id| (id, "settings-dropdown")),
            16, 343, 0, 1.).0;
        let rows = layout(&fields);
        assert_eq!(rows[0], native_ui::IRect::new(16, 0, 343, 72));
        for (left, right) in [(1, 2), (3, 4)] {
            assert_eq!(rows[left].bottom - rows[left].top, 72);
            assert_eq!(rows[left].top, rows[right].top);
            assert_eq!(rows[left].right, rows[right].left);
            assert_eq!(rows[left].top, rows[left - 1].bottom);
        }
        assert_eq!(layout(&["choice.rate", "choice.source"])[1], native_ui::IRect::new(16, 72, 343, 144));
    }
}

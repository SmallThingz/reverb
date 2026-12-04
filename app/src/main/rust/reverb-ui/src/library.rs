use jni::{Env, errors::Error, jni_sig, jni_str, JValue, objects::JObject};
use native_ui::IRect;

pub(crate) fn selection_toolbar(id: &str, width: i32, density: f32, rtl: bool) -> Option<IRect> {
    let px = |dp: f32| (dp * density).round() as i32;
    let inset = px(16.).min(width / 8);
    let end = width - inset;
    let side = px(46.).min((end - inset) / 3);
    let y = (px(58.) - side + 1) / 2;
    let (left, right) = match id {
        "library.selection.clear" => (inset, inset + side),
        "library.selection.count" => ((inset + side + px(16.)).min(end - 2 * side), end - 2 * side),
        "library.selection.share" => (end - 2 * side, end - side),
        "library.selection.delete" => (end - side, end),
        _ => return None,
    };
    let (left, right) = if rtl { (width - right, width - left) } else { (left, right) };
    Some(IRect::new(left, y, right, y + side))
}

/// Library rows are full-width. Related commands share a row when each target can retain
/// 120 dp; the exact-time editors and waveform always have their own reading-order rows.
pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32, right: i32, top: i32, density: f32,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round().max(1.0) as i32;
    let gap = px(6);
    let pairable = |id: &str| matches!(id.rsplit('.').next(),
        Some("play" | "trim" | "rename" | "share" | "info" | "delete" | "cancel" | "save"));
    let mut items = items.into_iter().peekable();
    let mut y = top;
    let mut bounds = Vec::new();
    while let Some((id, kind)) = items.next() {
        let height = px(match kind {
            "library-range" => 96,
            "heading" => 44,
            "text" | "edit" => 64,
            _ => 56,
        });
        let bottom = y.saturating_add(height);
        if kind == "button" && pairable(id) && right.saturating_sub(left) >= px(246) &&
            items.peek().is_some_and(|(next_id, next_kind)| *next_kind == "button" && pairable(next_id)) {
            let middle = left + (right - left - gap) / 2;
            bounds.push(IRect::new(left, y, middle, bottom));
            bounds.push(IRect::new(middle + gap, y, right, bottom));
            items.next();
        } else {
            bounds.push(IRect::new(left, y, right, bottom));
        }
        y = bottom.saturating_add(gap);
    }
    (bounds, y)
}

pub fn mount_range(env: &mut Env, fields: &JObject, id: &str, bounds: IRect) -> Result<(), Error> {
    let key = env.new_string(id)?;
    env.call_static_method(
        jni_str!("app/smallthingz/reverb/NativeLibraryRangeSlots"),
        jni_str!("mount"), jni_sig!("(Landroid/widget/FrameLayout;Ljava/lang/String;IIII)V"),
        &[JValue::Object(fields), JValue::Object(key.as_ref()), JValue::Int(bounds.left),
          JValue::Int(bounds.top), JValue::Int(bounds.right - bounds.left), JValue::Int(bounds.bottom - bounds.top)],
    )?;
    Ok(())
}

#[cfg(test)]
mod selection_tests {
    use super::*;

    #[test]
    fn selection_count_uses_space_between_the_three_mirrored_actions() {
        for (id, left, right) in [("clear", 16, 62), ("count", 78, 292),
            ("share", 292, 338), ("delete", 338, 384)] {
            let id = format!("library.selection.{id}");
            assert_eq!(selection_toolbar(&id, 400, 1., false), Some(IRect::new(left, 6, right, 52)));
            assert_eq!(selection_toolbar(&id, 400, 1., true), Some(IRect::new(400-right, 6, 400-left, 52)));
        }
    }
}

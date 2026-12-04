use jni::{Env, errors::Error, jni_sig, jni_str, JValue, objects::JObject};
use native_ui::IRect;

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

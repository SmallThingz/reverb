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
            "library-range" | "fine-seek" => 96,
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
            let rect = IRect::new(left, y, right, bottom);
            bounds.push(rect);
            // The heading title and selected interval share one catalog slot.
            if kind == "heading" && id.ends_with(".trim-heading") && items.next_if(|(next, role)|
                *role == "text" && next.strip_suffix(".interval") == Some(id)
            ).is_some() {
                bounds.push(rect);
            }
        }
        y = bottom.saturating_add(gap);
    }
    (bounds, y)
}

/// Physical pixels for the expanded trim card. Font scaling has already been applied
/// to text rows; the waveform and the gap below it retain their appearance dimensions.
#[derive(Clone, Copy)]
pub(crate) struct TrimGeometry {
    pub inset: i32,
    pub wave_height: i32,
    pub control_gap: i32,
    pub heading_height: i32,
    pub heading_gap: i32,
}

impl TrimGeometry {
    pub(crate) fn inset_for(self, width: i32) -> i32 {
        self.inset.min((width - 1).max(0) / 2)
    }

    pub(crate) fn place(self, rects: &mut [IRect], wave: usize, cancel: usize, save: usize,
        measured: (i32, i32), gap: i32) -> i32 {
        let outer = rects[wave];
        let inset = self.inset_for(outer.right - outer.left);
        let left = outer.left + inset;
        let right = outer.right - inset;
        rects[wave] = IRect::new(left, outer.top, right, outer.top + self.wave_height);
        let shift = rects[wave].bottom + self.control_gap - rects[wave + 1].top;
        for rect in &mut rects[wave + 1..] {
            rect.top += shift;
            rect.bottom += shift;
        }
        let first = cancel.min(save);
        let last = cancel.max(save);
        let top = rects[first].top;
        let previous_bottom = rects[last].bottom;
        let (signed_cancel, save_height) = measured;
        let cancel_height = signed_cancel.abs();
        if signed_cancel < 0 {
            rects[cancel] = IRect::new(left, top, right, top + cancel_height);
            let save_top = rects[cancel].bottom + gap;
            rects[save] = IRect::new(left, save_top, right, save_top + save_height);
        } else {
            let middle = left + (right - left - gap).max(0) / 2;
            rects[cancel] = IRect::new(left, top, middle, top + cancel_height);
            rects[save] = IRect::new(middle + gap, top, right, top + save_height);
        }
        let footer_shift = rects[cancel].bottom.max(rects[save].bottom) - previous_bottom;
        for rect in &mut rects[last + 1..] {
            rect.top += footer_shift;
            rect.bottom += footer_shift;
        }
        shift + footer_shift
    }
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
    fn selected_interval_shares_only_its_own_heading_band() {
        let title = ("a.trim-heading", "heading");
        let interval = ("a.trim-heading.interval", "text");
        let wave = ("a.range", "library-range");
        for (right, density) in [(200, 1.0), (360, 1.0), (500, 1.25)] {
            let (before, height) = layout([title, wave], 14, right, 32, density);
            let (paired, paired_height) = layout([title, interval, wave], 14, right, 32, density);
            assert_eq!(paired, [before[0], before[0], before[1]]);
            assert_eq!(paired_height, height);
            let (other, _) = layout([title, ("b.trim-heading.interval", "text"), wave], 14, right, 32, density);
            assert!(other[1].top > other[0].bottom);
        }
    }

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

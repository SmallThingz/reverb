//! Permission and buffer rows carry supporting text. The last row is the step navigation.
use native_ui::IRect;

pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32, right: i32, top: i32, density: f32, clearance_width_dp: i32, compression_height_px: i32,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round() as i32;
    let width = right - left;
    let gap = px(8);
    let mut y = top;
    let mut bounds = Vec::new();
    let mut items = items.into_iter().peekable();
    while let Some((id, kind)) = items.next() {
        if kind == "settings-calibration"
            && items.peek().is_some_and(|(_, kind)| *kind == "settings-clearance")
        {
            let fit_width = px(clearance_width_dp).clamp(0, width.max(0) / 3);
            let bottom = y + px(72);
            bounds.push(IRect::new(left, y, right - fit_width, bottom));
            bounds.push(IRect::new(right - fit_width, y, right, bottom));
            items.next();
            y = bottom + gap;
            continue;
        }
        if kind == "compression-slider" {
            let bottom = y + compression_height_px;
            bounds.push(IRect::new(left, y, right, bottom));
            y = bottom + gap;
            continue;
        }
        let footer = matches!(id, "back" | "next" | "finish");
        if footer { y += gap; }
        let height = match id {
            "permission.ALL_FILES" => 140,
            _ if id.starts_with("permission.") || id.starts_with("buffer.") => 88,
            "order" | "intro" | "invalid.silence" => 80,
            _ if kind == "settings-curve" => 245,
            _ if kind == "edit" => 76,
            _ => 56,
        };
        let bottom = y + px(height);
        if id == "back" && width >= px(264) &&
            items.peek().is_some_and(|(id, _)| matches!(*id, "next" | "finish"))
        {
            let split = left + (width - gap) / 2;
            bounds.push(IRect::new(left, y, split, bottom));
            bounds.push(IRect::new(split + gap, y, right, bottom));
            items.next();
        } else {
            bounds.push(IRect::new(left, y, right, bottom));
        }
        y = if items.peek().is_some_and(|(_, kind)| *kind == "compression-slider") { bottom } else { bottom + gap };
    }
    (bounds, y)
}

//! Permission and buffer rows carry supporting text. The last row is the step navigation.
use native_ui::IRect;

pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32, right: i32, top: i32, density: f32,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round() as i32;
    let width = right - left;
    let gap = px(8);
    let mut y = top;
    let mut bounds = Vec::new();
    let mut items = items.into_iter().peekable();
    while let Some((id, kind)) = items.next() {
        let footer = matches!(id, "back" | "next" | "finish");
        if footer { y += gap; }
        let height = match id {
            "permission.ALL_FILES" => 140,
            _ if id.starts_with("permission.") || id.starts_with("buffer.") => 88,
            "order" | "intro" | "invalid.silence" => 80,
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
        y = bottom + gap;
    }
    (bounds, y)
}

//! Compact topic and occurrence rows within each local event day.
use native_ui::IRect;

pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32,
    right: i32,
    top: i32,
    density: f32,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round() as i32;
    let width = right - left;
    let mut bounds = Vec::new();
    let mut y = top;
    let mut items = items.into_iter().peekable();
    while let Some((id, kind)) = items.next() {
        if id == "back" {
            bounds.push(IRect::new(left, top - px(56), (left + px(52)).min(right), top));
            continue;
        }
        let role = id.split('.').next().unwrap_or(id);
        let indent = match role {
            "row" => 8,
            "detail" | "copy" | "delete" => 12,
            _ => 0,
        };
        // The topic ID includes the full durable message. Reserve multiline space on narrow
        // displays; a long exception message must never cover its first occurrence's controls.
        let height = match role {
            "day" => { y += px(12); 44 }
            "group" => {
                y += px(6);
                let message = id.split_once(".message:").map_or("", |(_, text)| text);
                let available_chars = ((width as f32 / density - 32.0) / 9.0).max(1.0) as usize;
                let lines: usize = message.lines().map(|line| line.chars().count().div_ceil(available_chars).max(1)).sum();
                (20 + 22 * lines as i32).max(48)
            }
            "row" => 56,
            "detail" => 96,
            _ if kind == "text" => 64,
            _ => 52,
        };
        let bottom = y + px(height);
        let paired = matches!(id, "selection.start" | "selection.delete" | "confirm.delete")
            && items.peek().is_some_and(|(next, _)| matches!(*next, "clear.all" | "selection.exit" | "cancel"))
            && width >= px(272);
        if paired {
            let gap = px(6);
            let mid = left + (width - gap) / 2;
            bounds.push(IRect::new(left, y, mid, bottom));
            bounds.push(IRect::new(mid + gap, y, right, bottom));
            items.next();
        } else {
            bounds.push(IRect::new((left + px(indent)).min(right), y, right, bottom));
        }
        y = bottom + px(if role == "row" || role == "group" { 1 } else { 4 });
    }
    (bounds, y)
}

//! Measured Settings toolbar and single scrolling form. Scenes mirrors these
//! logical-start positions for RTL and scales the rows for system font size.
use native_ui::IRect;

pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32, right: i32, top: i32, density: f32,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round() as i32;
    let width = right - left;
    let mut items = items.into_iter().peekable();
    let mut bounds = Vec::new();
    let mut y = top;
    while let Some((id, kind)) = items.next() {
        if matches!(id, "nav:back" | "undo") && items.peek().is_some_and(|(id, _)| *id == "save") {
            let slot = px(56).min(width / 3);
            // scenes.rs reserves the toolbar immediately before the body.
            let bar_top = top - px(crate::appearance::TOOLBAR_HEIGHT as i32);
            bounds.push(IRect::new(left, bar_top, left + slot, top));
            bounds.push(IRect::new(right - slot, bar_top, right, top));
            items.next();
            y += px(12);
            continue;
        }
        if let Some(prefix) = ["option.theme.", "option.mode."].into_iter().find(|&prefix| id.starts_with(prefix)) {
            let mut count = 1;
            while items.peek().is_some_and(|(key, _)| key.starts_with(prefix)) {
                items.next();
                count += 1;
            }
            let columns = (width / px(80).max(1)).clamp(1, count);
            for i in 0..count {
                let col = i % columns;
                let row_top = y + i / columns * px(48);
                bounds.push(IRect::new(left + width * col / columns, row_top,
                    left + width * (col + 1) / columns, row_top + px(48)));
            }
            y += (count + columns - 1) / columns * px(48) + px(12);
            continue;
        }
        let height = match (id, kind) {
            ("restart.warning" | "restart.battery" | "restart.notifications", _) => 96,
            (_, "heading") => 44,
            (_, "edit") => 72,
            _ => 56,
        };
        if kind == "heading" { y += px(12); }
        let inset = if id.starts_with("option.") { px(12).min(width / 4) } else { 0 };
        let bottom = y + px(height);
        bounds.push(IRect::new(left + inset, y, right, bottom));
        y = bottom + px(4);
    }
    (bounds, y)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn toolbar_flanks_title_and_theme_wraps_on_narrow_widths() {
        for action in ["nav:back", "undo"] {
            for (width, columns) in [(180, 2), (360, 3)] {
                let ids = [(action, "button"), ("save", "button"), ("theme", "heading"),
                    ("option.theme.SYSTEM", "choice"), ("option.theme.LIGHT", "choice"),
                    ("option.theme.DARK", "choice"), ("choice.mode", "button")];
                let (rows, bottom) = layout(ids, 0, width, 66, 1.0);
                assert_eq!(rows.len(), ids.len());
                assert_eq!(rows[0].top, 8);
                assert_eq!(rows[0].bottom, rows[1].bottom);
                assert!(rows[0].right < rows[1].left);
                assert!(rows[2].top >= rows[0].bottom);
                assert_eq!(rows[3].top, rows[4].top);
                assert_eq!(rows[3].bottom - rows[3].top, 48);
                assert_eq!(rows[3].top == rows[5].top, columns == 3);
                assert!(rows[6].top >= rows[5].bottom && bottom >= rows[6].bottom);
            }
        }
    }
}

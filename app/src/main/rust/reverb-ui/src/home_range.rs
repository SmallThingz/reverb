//! The waveform belongs to the draft. Only the view kind identifies its mount.
use crate::window::{Page, Scene};
use native_ui::IRect;

pub(crate) fn layout(page: &Page, scene: &mut Scene) {
    let margin = scene.dp(16.).min(scene.width / 8);
    let left = margin;
    let right = scene.width - margin;
    let gap = scene.dp(8.);
    let scale = scene.font_scale.max(1.);
    let row = scene.dp(56. * scale);
    let paired = right - left >= scene.dp(248. * scale);
    let wave_height = scene.dp(if scene.height < scene.dp(390.) { 232. } else { 250. });
    let wheel_height = scene.dp(160.);
    let preparing = page.items.iter().any(|item| item.id == "range.preparing");
    let mut slots = Vec::new();
    let mut y = margin;
    let explicit_heading = page.items.iter().any(|item| item.id == "range.heading");
    let title = !explicit_heading && !page.title.is_empty();
    if title { y += row + gap; }
    // The start and end editors share a row on wider screens, as do Cancel and Submit.
    for group in [
        &["range.heading"][..], &["range.duration"], &[], &["range.start", "range.end"],
        &["range.preview"], &["draft.cancel", "range.submit"],
    ] {
        let mut indices = Vec::new();
        if group.is_empty() {
            indices.extend(page.items.iter().enumerate().filter(|(_, item)|
                item.kind == "library-range" || item.id == "range.preparing").map(|(i, _)| i));
        } else {
            indices.extend(group.iter().filter_map(|id| page.items.iter().position(|item| item.id == *id)));
        }
        let height = if group.is_empty() { wave_height } else { row };
        if preparing && indices.is_empty() {
            // Preserve the future waveform and footer positions without mounting draft inputs.
            y += match group {
                ["range.duration"] => wheel_height + gap,
                ["range.start", "range.end"] => (row + gap) * if paired { 1 } else { 2 },
                ["range.preview"] => row + gap,
                _ => 0,
            };
        }
        if paired && indices.len() == 2 && group.len() == 2 {
            let mid = left + (right - left - gap) / 2;
            let first = IRect::new(left, y, mid, y + height);
            let last = IRect::new(mid + gap, y, right, y + height);
            let (a, b) = if scene.rtl { (last, first) } else { (first, last) };
            slots.push((indices[0], a));
            slots.push((indices[1], b));
            y += height + gap;
        } else {
            for index in indices {
                let height = if page.items[index].kind == "home-duration" { wheel_height } else { height };
                slots.push((index, IRect::new(left, y, right, y + height)));
                y += height + gap;
            }
        }
    }
    for index in 0..page.items.len() {
        if !slots.iter().any(|(placed, _)| *placed == index) {
            slots.push((index, IRect::new(left, y, right, y + row)));
            y += row + gap;
        }
    }
    let inset = ((scene.height - (y - gap + margin)) / 2).max(0);
    if title { scene.title(left, margin + inset, right, margin + inset + row); }
    slots.sort_by_key(|(index, _)| *index);
    for (index, r) in slots {
        scene.item(index, r.left, r.top + inset, r.right, r.bottom + inset);
    }
}

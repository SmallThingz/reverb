//! Android supplies the height of the body after measuring the fixed export bar and IME.
use crate::window::{Page, Scene};

pub(crate) fn layout(page: &Page, scene: &mut Scene) {
    let body = scene.height;
    let compact = (body as f32) / scene.density < 390.;
    let wheel = if compact { 0 } else { scene.dp(160.).min(body) };
    let wheel_gap = if compact { 0 } else { scene.dp(4.).min(body - wheel) };
    let timeline = scene.dp(if compact { 232. } else { 250. }).min(body - wheel - wheel_gap);
    let remaining = body - wheel - wheel_gap - timeline;
    let gap = scene.dp(if compact { 2. } else { 8. }).min(remaining);
    let puck = scene.dp(if compact { 120. } else { 132. }).min(remaining - gap);
    let top = (remaining - gap - puck + 1) / 2;
    let timeline_top = top + wheel + wheel_gap;
    let puck_top = timeline_top + timeline + gap;
    let wave = scene.dp(146.).min(timeline);
    let wave_top = timeline_top + scene.dp(42.);
    let side = scene.dp(12.).min(scene.width / 2);
    let wheel_side = scene.dp(24.).min(scene.width / 2);
    let right = scene.width - side;

    // Retain the Android text editors. Use the timeline's lower band if it fits, or
    // extend the scroll content after the released body when the IME leaves little room.
    let scale = scene.font_scale.max(1.);
    let field = scene.dp(48. * scale);
    let paired = right - side >= scene.dp(248. * scale);
    let field_gap = scene.dp(4.);
    let field_height = if paired { field } else { 2 * field + field_gap };
    let field_top = if timeline_top + timeline - wave_top - wave >= field_height {
        timeline_top + timeline - field_height
    } else {
        (puck_top + puck).max(wave_top + wave)
    };
    let mid = side + (right - side - field_gap).max(0) / 2;
    let has_puck = page.items.iter().any(|i| i.kind == "fine-seek");
    for (index, item) in page.items.iter().enumerate() {
        match (item.kind.as_str(), item.id.as_str()) {
            (_, "range.duration") if !compact =>
                scene.item(index, wheel_side, top, scene.width - wheel_side, top + wheel),
            // The Home host uses this outer timeline to place the waveform and its sibling
            // targets with the active appearance. Coordinates are unscrolled fieldsHost pixels.
            ("library-range", _) => scene.item(index, 0, timeline_top, scene.width, timeline_top + timeline),
            // Preparation has no controls or custom appearance yet. Paint its interior directly.
            (_, "range.preparing") => scene.item(index, side, wave_top, right, wave_top + wave),
            ("fine-seek", _) => scene.item(index, 0, puck_top, scene.width, puck_top + puck),
            (_, "range.start" | "range.end") => {
                let end = item.id == "range.end";
                let (left, top, right) = if !paired {
                    (side, field_top + if end { field + field_gap } else { 0 }, right)
                } else if end != scene.rtl {
                    (mid + field_gap, field_top, right)
                } else {
                    (side, field_top, mid)
                };
                scene.item(index, left, top, right, top + field);
            }
            // An editor with no usable puck still exposes its existing playback action.
            (_, "range.preview") if !has_puck || puck == 0 => {
                let y = (field_top + field_height).max(puck_top + puck);
                scene.item(index, side, y, right, y + field);
            }
            // The fixed footer owns Cancel, the selected buffer and Export. The title
            // is a page declaration, and the mounted puck already owns play/pause.
            _ => {}
        }
    }
}

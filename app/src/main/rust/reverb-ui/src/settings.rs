//! Measured Settings toolbar and single scrolling form. Scenes mirrors these
//! logical-start positions for RTL and scales the rows for system font size.
use native_ui::IRect;

pub fn layout<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    left: i32, right: i32, top: i32, density: f32,
) -> (Vec<IRect>, i32) {
    layout_with_geometry(items, left, right, top, density, Geometry::default())
}

#[derive(Copy, Clone)]
pub(crate) struct Geometry {
    pub clearance_width_dp: i32,
    pub tile_gutter_dp: i32,
    pub compression_height_px: i32,
}

impl Default for Geometry {
    fn default() -> Self { Self { clearance_width_dp: 104, tile_gutter_dp: 16, compression_height_px: 0 } }
}

pub(crate) fn layout_with_geometry<'a>(
    items: impl IntoIterator<Item = (&'a str, &'a str)>,
    outer_left: i32, outer_right: i32, top: i32, density: f32, geometry: Geometry,
) -> (Vec<IRect>, i32) {
    let px = |dp: i32| (dp as f32 * density).round() as i32;
    let entries: Vec<_> = items.into_iter().collect();
    let mut items = entries.iter().copied().peekable();
    let mut bounds = Vec::new();
    let mut y = top;
    while let Some((id, kind)) = items.next() {
        let viewport = outer_right + outer_left;
        let left = if id.starts_with("tile.") || id == "tiles.title" {
            px(geometry.tile_gutter_dp).clamp(0, viewport / 2)
        } else { outer_left };
        let right = viewport - left;
        let width = right - left;
        if id.starts_with("tile.buffer.") && items.peek().is_some_and(|(key, _)| key.starts_with("tile.buffer.")) {
            let middle = left + width / 2;
            y += px(8);
            let bottom = y + px(56);
            bounds.push(IRect::new(left, y, middle, bottom));
            bounds.push(IRect::new(middle, y, right, bottom));
            items.next();
            y = bottom + px(4);
            continue;
        }
        if id == "tile.save" && items.peek().is_some_and(|(key, _)| *key == "tile.cancel") {
            let middle = left + width / 2;
            let bottom = y + px(56);
            bounds.push(IRect::new(middle, y, right, bottom));
            bounds.push(IRect::new(left, y, middle, bottom));
            items.next();
            y = bottom + px(6);
            continue;
        }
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
        // Paired field group: each estimate belongs immediately below its own editor.
        let second = match id { "time.one" => Some("time.loop"), "size.one" => Some("size.loop"), _ => None };
        if let Some(second) = second {
            let mut remaining = items.clone();
            if remaining.next() == Some(("estimate.one", "text"))
                && remaining.next() == Some((second, "edit"))
                && remaining.next() == Some(("estimate.loop", "text"))
            {
                let padding = px(20).min(width / 2);
                let inner = width - 2 * padding;
                let gap = px(24).min(inner);
                let split = left + padding + (inner - gap) / 2;
                let field_top = y + padding;
                let estimate_top = field_top + px(72);
                let bottom = estimate_top + px(32);
                for (start, end) in [(left + padding, split), (split + gap, right - padding)] {
                    bounds.push(IRect::new(start, field_top, end, estimate_top));
                    bounds.push(IRect::new(start, estimate_top, end, bottom));
                }
                items = remaining;
                y = bottom + padding;
                continue;
            }
        }
        if kind == "settings-dropdown" {
            let bottom = y + px(72);
            let partner = match id {
                "choice.sample" => Some("choice.rate"),
                "choice.source" => Some("choice.route"),
                _ => None,
            };
            if items.peek().is_some_and(|&(next, kind)| Some(next) == partner && kind == "settings-dropdown") {
                let middle = left + width / 2;
                bounds.push(IRect::new(left, y, middle, bottom));
                bounds.push(IRect::new(middle, y, right, bottom));
                items.next();
            } else {
                bounds.push(IRect::new(left, y, right, bottom));
            }
            y = bottom;
            continue;
        }
        if kind == "settings-calibration" && items.peek().is_some_and(|(_, kind)| *kind == "settings-clearance")
        {
            let fit_width = px(geometry.clearance_width_dp).clamp(0, width / 3);
            let bottom = y + px(72);
            bounds.push(IRect::new(left, y, right - fit_width, bottom));
            bounds.push(IRect::new(right - fit_width, y, right, bottom));
            items.next();
            y = bottom + px(4);
            continue;
        }
        if kind == "compression-slider" {
            // Width and height include the composite's padding and measured endpoint labels.
            let bottom = y + geometry.compression_height_px;
            bounds.push(IRect::new(left, y, right, bottom));
            y = bottom + px(4);
            continue;
        }
        if kind == "settings-duration" {
            let inset = px(if id == "quick.duration" { 14 } else { 8 }).min(width / 2);
            let bottom = y + px(160);
            bounds.push(IRect::new(left + inset, y, right - inset, bottom));
            y = bottom + px(duration_vertical_inset(id));
            continue;
        }
        let height = match (id, kind) {
            ("restart.warning" | "restart.battery" | "restart.notifications", _) => 96,
            (_, "settings-curve") => 245,
            ("estimate.one" | "estimate.loop", _) => 32,
            (_, "heading") => 44,
            (_, "edit") => 72,
            _ => 56,
        };
        if kind == "heading" { y += px(12); }
        let inset = if id.starts_with("option.") { px(12).min(width / 4) } else { 0 };
        let bottom = y + px(height);
        bounds.push(IRect::new(left + inset, y, right, bottom));
        // The released recording group joins the end of notification settings to restart.
        let joins_restart = matches!(id, "quick.save" | "quick.duration" | "quick.duration.error")
            && items.peek().is_some_and(|(next, _)| *next == "restart.auto");
        let gap = match items.peek() {
            Some(&(_, "compression-slider")) => 0,
            Some(&(id, "settings-duration")) => duration_vertical_inset(id),
            _ if joins_restart => 0,
            _ => 4,
        };
        y = bottom + px(gap);
    }
    (bounds, y)
}

/// Replace the form's Storage slots with the released weighted paragraph/icon row.
/// The same scene feeds mounted controls, scrolling and the detached preview.
pub(crate) fn fit_storage(
    page: &crate::window::Page, scene: &mut crate::window::Scene, intrinsic: &mut i32,
    measure: impl FnOnce(&str, i32, &str, i32) -> crate::window::Result<[i32; 3]>,
) -> crate::window::Result<Option<IRect>> {
    let placements = &scene.placements;
    let Some(first) = placements.iter().position(|&(i, _)| page.items[i].id == "directory") else {
        return Ok(None);
    };
    let key = |slot: usize| placements.get(slot).map(|&(i, _)| page.items[i].id.as_str());
    let custom = key(first + 1) == Some("directory.default");
    let choose = first + 1 + usize::from(custom);
    if key(choose) != Some("directory.choose") { return Ok(None); }
    let has_move = key(choose + 1) == Some("directory.move");
    let last = choose + usize::from(has_move);
    let outer = placements[first].1;
    let width = outer.right - outer.left;
    let inset = scene.dp(16.).min(width / 2);
    let inner = width - 2 * inset;
    let target = scene.dp(48.);
    let gap = scene.dp(8.);
    let reset_width = if custom { target.min(inner) } else { 0 };
    let reset_gap = if custom { gap.min(inner - reset_width) } else { 0 };
    let available = inner - reset_width - reset_gap;
    let choose_width = target.min(available);
    let path_gap = gap.min(available - choose_width);
    let path_width = available - choose_width - path_gap;
    let path = &page.items[placements[first].0].label;
    let move_label = if has_move { page.items[placements[last].0].label.as_str() } else { "" };
    let [path_height, move_width, move_height] = measure(path, path_width, move_label, inner)?;
    let row_height = path_height.max(target);
    let pad_y = scene.dp(10.);
    let top = outer.top + pad_y;
    let bottom = top + row_height + if has_move { move_height } else { 0 } + pad_y;
    let delta = bottom - placements[last].1.bottom;
    let rtl = scene.rtl;
    let rect = |start: i32, y, w, h| {
        let x = if rtl { outer.right - inset - start - w } else { outer.left + inset + start };
        IRect::new(x, y, x + w, y + h)
    };
    let rows = &mut scene.placements;
    rows[first].1 = rect(0, top + (row_height - path_height) / 2, path_width, path_height);
    let icon_top = top + (row_height - target) / 2;
    if custom { rows[first + 1].1 = rect(path_width + path_gap, icon_top, reset_width, target); }
    rows[choose].1 = rect(inner - choose_width, icon_top, choose_width, target);
    if has_move { rows[last].1 = rect(0, top + row_height, move_width.min(inner), move_height); }
    for (_, bounds) in &mut rows[last + 1..] {
        bounds.top += delta;
        bounds.bottom += delta;
    }
    *intrinsic += delta;
    Ok(Some(IRect::new(outer.left, outer.top, outer.right, bottom)))
}

pub(crate) fn duration_vertical_inset(id: &str) -> i32 {
    if id == "quick.duration" { 8 } else { 4 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn last_notification_row_meets_restart_without_changing_internal_spacing_or_width() {
        for middle in [vec![], vec![("quick.duration", "edit")],
            vec![("quick.duration", "edit"), ("quick.duration.error", "text")]] {
            let mut items = vec![("quick.save", "toggle")];
            items.extend(middle);
            items.extend([("restart.auto", "toggle"), ("following", "text")]);
            let restart = items.len() - 2;
            let (rows, _) = layout(items, 16, 344, 8, 1.);
            for (index, pair) in rows.windows(2).enumerate() {
                assert_eq!(pair[1].top - pair[0].bottom, if index + 1 == restart { 0 } else { 4 });
            }
            assert!(rows.iter().all(|row| (row.left, row.right) == (16, 344)));
        }
    }

    #[test]
    fn window_recipe_places_clearance_tile_selectors_footer_and_section_gutters() {
        let calibration = [("curve.graph", "settings-curve"),
            ("calibration.press", "settings-calibration"), ("clearance.fit", "settings-clearance")];
        let tiles = [("tile.buffer.ONE_SHOT", "toggle"), ("tile.buffer.LOOPING", "toggle"),
            ("tile.seconds", "edit"), ("tile.message", "text"), ("tile.save", "button"), ("tile.cancel", "button")];
        let groups = [("restart.warning", "text"), ("tiles.title", "heading"), ("tile.create", "button"),
            ("storage.title", "heading"), ("directory", "text")];
        for (recipe, width, gutter) in [(Geometry::default(), 104, 16),
            (Geometry { clearance_width_dp: 78, tile_gutter_dp: 24, ..Geometry::default() }, 78, 24)] {
            let (rows, _) = layout_with_geometry(calibration, 16, 464, 0, 1., recipe);
            assert_eq!(rows[0].top, 0);
            assert_eq!(rows[2].right - rows[2].left, width);
            let (rows, bottom) = layout_with_geometry(tiles, 16, 344, 0, 1., recipe);
            assert_eq!((rows[0].left, rows[0].top, rows[1].top, rows[1].right), (gutter, 8, 8, 360 - gutter));
            assert_eq!(rows[0].right, rows[1].left);
            assert!(rows[1].bottom < rows[2].top && rows[2].bottom < rows[3].top);
            assert!(rows[3].bottom < rows[4].top);
            assert_eq!(rows[4].top, rows[5].top);
            assert_eq!(rows[5].right, rows[4].left);
            assert_eq!(rows[4].bottom.max(rows[5].bottom) + 6, bottom);
            let (rows, _) = layout_with_geometry(groups, 16, 344, 0, 1., recipe);
            for (row, inset) in rows.iter().zip([16, gutter, gutter, 16, 16]) {
                assert_eq!((row.left, row.right), (inset, 360 - inset));
            }
        }
    }

    #[test]
    fn graph_precedes_calibration_and_fit_controls() {
        let items = [("curve.graph", "settings-curve"), ("calibration.press", "settings-calibration"),
            ("clearance.fit", "settings-clearance"), ("calibration.elapsed", "text")];
        for width in [160, 300, 480] {
            let (rows, _) = layout(items, 16, 16 + width, 70, 1.0);
            assert_eq!(rows.len(), 4);
            assert_eq!(rows[0].bottom - rows[0].top, 245);
            assert!(rows[0].bottom <= rows[1].top);
            assert_eq!(rows[1].top, rows[2].top);
            assert_eq!(rows[1].right, rows[2].left);
            assert_eq!(rows[2].right - rows[2].left, 104.min(width / 3));
            assert!(rows[2].bottom <= rows[3].top);
        }
    }

    #[test]
    fn both_estimates_line_up_with_their_own_buffer_field() {
        let fields = [("size.one", "edit"), ("estimate.one", "text"),
            ("size.loop", "edit"), ("estimate.loop", "text")];
        let (rows, _) = layout(fields, 16, 377, 0, 1.0);
        assert_eq!(rows.len(), 4);
        assert_eq!((rows[0].left, rows[2].right), (36, 357));
        assert_eq!(rows[2].left - rows[0].right, 24);
        assert_eq!(rows[0].top, rows[2].top);
        for field in [0, 2] {
            assert_eq!(rows[field].bottom, rows[field + 1].top);
            assert_eq!(rows[field].left, rows[field + 1].left);
            assert_eq!(rows[field].right, rows[field + 1].right);
        }
    }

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

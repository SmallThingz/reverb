//! Place the active screen in the measured app viewport. Android supplies all
//! dimensions in physical pixels after applying window and keyboard insets.
use crate::{
    appearance::TOOLBAR_HEIGHT,
    home, incidents, library, onboarding, settings,
    window::{Page, Scene},
};
use native_ui::IRect;

fn mirror(rect: IRect, width: i32) -> IRect {
    IRect::new(width - rect.right, rect.top, width - rect.left, rect.bottom)
}

fn place(scene: &mut Scene, index: usize, rect: IRect) {
    scene.item(index, rect.left, rect.top, rect.right, rect.bottom);
}

pub(crate) fn layout(page: &Page, scene: &mut Scene) {
    layout_with_geometry(page, scene, settings::Geometry::default());
}

/// Returns the Settings intrinsic bottom, including the footer inset, before viewport clamping.
pub(crate) fn layout_with_geometry(page: &Page, scene: &mut Scene, geometry: settings::Geometry) -> Option<i32> {
    layout_with_capture(page, scene, geometry, None)
}

pub(crate) fn layout_with_capture(page: &Page, scene: &mut Scene, geometry: settings::Geometry,
    capture: Option<&home::CaptureRows>) -> Option<i32> {
    let margin = scene.dp(16.).min(scene.width / 8);
    let right = scene.width - margin;
    let text_scale = scene.font_scale.max(1.);
    if page.route == "home" && page.items.iter().any(|item| item.kind == "library-range" || item.id == "range.preparing") {
        super::home_range::layout(page, scene);
        return None;
    }
    let stationary_home = page.route == "home" &&
        page.items.iter().any(|item| item.id.starts_with("home.capture."));
    let permission_home = page.route == "home" && page.items.iter().any(|item| item.id == "permission.allow");
    if stationary_home || permission_home {
        let mut overflow = scene.height.max(home::minimum_height(scene.density));
        for (index, item) in page.items.iter().enumerate() {
            let bounds = if permission_home {
                home::permission_layout(&item.id, scene.width, scene.height, scene.density, scene.rtl, scene.font_scale)
            } else if let Some(rows) = capture {
                home::layout_with_rows(&item.id, scene.width, scene.height, scene.density, scene.rtl, rows)
            } else {
                home::layout(&item.id, scene.width, scene.height, scene.density, scene.rtl)
            };
            if let Some(rect) = bounds {
                place(scene, index, rect);
            } else {
                let bottom = overflow + scene.dp(56. * text_scale);
                scene.item(index, margin, overflow, right, bottom);
                overflow = bottom;
            }
        }
        return None;
    }

    let mut top = scene.dp(8.);
    let library_page = page.route == "library";
    let normal_bar = library_page && page.items.iter().any(|item| item.id == "nav:about");
    let selection_bar = library_page && page.items.iter().any(|item| item.id == "library.selection.count");
    let (width, density, rtl) = (scene.width, scene.density, scene.rtl);
    let toolbar_bounds = |id: &str| {
        if selection_bar {
            library::selection_toolbar(id, width, density, rtl)
        } else if normal_bar && matches!(id, "nav:back" | "nav:about" | "nav:settings") {
            home::toolbar(id, width, density, rtl)
        } else {
            None
        }
    };
    if normal_bar || selection_bar {
        top += home::minimum_height(scene.density);
    } else if !page.title.is_empty() {
        let bottom = top + scene.dp(TOOLBAR_HEIGHT * text_scale);
        let slot = scene.dp(56.).min((right - margin) / 3);
        let (left_inset, right_inset) = match (page.route.as_str(), scene.rtl) {
            ("settings", _) => (slot, slot),
            ("incidents", true) => (0, slot),
            ("incidents", false) => (slot, 0),
            _ => (0, 0),
        };
        scene.title(margin + left_inset, top, right - right_inset, bottom);
        top = bottom;
    }
    let keys = page.items.iter().filter(|i| toolbar_bounds(&i.id).is_none()).map(|i| (i.id.as_str(), match i.kind.as_str() {
        "settings-tile-label" => "text", "settings-tile-action" => "button", kind => kind,
    }));
    let (rows, body_bottom) = match page.route.as_str() {
        "onboarding" => onboarding::layout(keys, margin, right, top, scene.density),
        "library" => library::layout(keys, margin, right, top, scene.density),
        "incidents" => incidents::layout(keys, margin, right, top, scene.density),
        "settings" => settings::layout_with_geometry(keys, margin, right, top, scene.density, geometry),
        _ => settings::layout(keys, margin, right, top, scene.density),
    };
    let mut rows = rows.into_iter();
    let scaled_y = |y: i32| top + ((y - top) as f32 * text_scale).round() as i32;
    let mut editor_offset = 0;
    let mut editor_bottom = None;

    for (index, item) in page.items.iter().enumerate() {
        if let Some(rect) = toolbar_bounds(&item.id) {
            place(scene, index, rect);
            continue;
        }
        let mut row = rows.next().expect("layout must place every body item");
        if scene.rtl { row = mirror(row, scene.width); }
        // Scale positions from the same origin so adjacent corners stay joined.
        // Touch targets retain their minimum height with smaller system fonts.
        if page.route == "settings" && item.id.starts_with("tile.buffer.")
            && (index == 0 || !page.items[index - 1].id.starts_with("tile.buffer.")) {
            let inset = scene.dp(8.);
            editor_offset = scaled_y(row.top - inset) + inset - scaled_y(row.top);
        }
        row.top = scaled_y(row.top) + editor_offset;
        row.bottom = scaled_y(row.bottom) + editor_offset;
        if page.route == "settings" && item.id == "tile.cancel" {
            editor_bottom = Some(row.bottom + scene.dp(6.));
        }
        place(scene, index, row);
    }
    (page.route == "settings").then(|| editor_bottom.unwrap_or_else(|| scaled_y(body_bottom)))
}

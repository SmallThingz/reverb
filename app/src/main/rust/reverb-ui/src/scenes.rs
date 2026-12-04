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
    let margin = scene.dp(16.).min(scene.width / 8);
    let right = scene.width - margin;
    let text_scale = scene.font_scale.max(1.);
    let stationary_home = page.route == "home" &&
        page.items.iter().any(|item| item.id.starts_with("home.capture."));
    let permission_home = page.route == "home" && page.items.iter().any(|item| item.id == "permission.allow");
    if stationary_home || permission_home {
        let mut overflow = scene.height.max(home::minimum_height(scene.density));
        for (index, item) in page.items.iter().enumerate() {
            let bounds = if permission_home {
                home::permission_layout(&item.id, scene.width, scene.height, scene.density, scene.rtl, scene.font_scale)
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
        return;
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
    let keys = page.items.iter().filter(|i| toolbar_bounds(&i.id).is_none()).map(|i| (i.id.as_str(), i.kind.as_str()));
    let rows = match page.route.as_str() {
        "onboarding" => onboarding::layout(keys, margin, right, top, scene.density).0,
        "library" => library::layout(keys, margin, right, top, scene.density).0,
        "incidents" => incidents::layout(keys, margin, right, top, scene.density).0,
        _ => settings::layout(keys, margin, right, top, scene.density).0,
    };
    let mut rows = rows.into_iter();
    for (index, item) in page.items.iter().enumerate() {
        if let Some(rect) = toolbar_bounds(&item.id) {
            place(scene, index, rect);
            continue;
        }
        let mut row = rows.next().expect("layout must place every body item");
        if scene.rtl { row = mirror(row, scene.width); }
        // Scale positions from the same origin so adjacent corners stay joined.
        // Touch targets retain their minimum height with smaller system fonts.
        row.top = top + ((row.top - top) as f32 * text_scale).round() as i32;
        row.bottom = top + ((row.bottom - top) as f32 * text_scale).round() as i32;
        place(scene, index, row);
    }
}

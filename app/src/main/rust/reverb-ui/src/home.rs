//! Geometry of the stationary Home surface. Inputs and outputs are physical pixels.
use native_ui::IRect;

#[path = "home_duration.rs"]
mod duration;

pub fn minimum_height(density: f32) -> i32 {
    (58.0 * density).round() as i32
}

// The three actions share a 58dp native toolbar, including when capture permission is missing.
pub(crate) fn toolbar(id: &str, width: i32, density: f32, rtl: bool) -> Option<IRect> {
    let px = |dp: f32| (dp * density).round() as i32;
    let margin = px(14.).min(width / 8);
    let side = px(46.).min((width - margin * 2) / 3);
    let centered = id == "nav:about";
    let residual = if centered && side == px(46.) { (px(48.) - side) % 2 } else { 0 };
    let start = match id {
        "nav:incidents" | "nav:back" => margin,
        "nav:about" => (width - side + 1) / 2 + residual,
        "nav:settings" => width - margin - side,
        _ => return None,
    };
    let x = if rtl && id != "nav:about" { width - side - start } else { start };
    Some(IRect::from_xywh(x, (px(58.) - side + 1) / 2 + residual, side, side))
}

/// The permission body centers the explanation and review button below the toolbar.
/// Library stays at bottom center on this page, independent of the capture controls.
pub fn permission_layout(id: &str, width: i32, height: i32, density: f32, rtl: bool, font_scale: f32) -> Option<IRect> {
    if width <= 0 || !density.is_finite() || density <= 0. { return None; }
    if let Some(bounds) = toolbar(id, width, density, rtl) { return Some(bounds); }
    let px = |dp: f32| (dp * density).round() as i32;
    let font_scale = font_scale.max(1.);
    let margin = px(24.).min(width / 8);
    let top = px(58.);
    let detail = px(60. * font_scale);
    let button = px(48. * font_scale);
    let gap = px(12.);
    let group = detail + gap + button;
    let height = height.max(minimum_height(density)).max(top + group + 2 * (button + px(76.)));
    let center_top = top + (height - top - group) / 2;
    let centered = |w: i32, y: i32, h: i32| IRect::from_xywh((width - w) / 2, y, w, h);
    Some(match id {
        "permission.detail" => IRect::new(margin, center_top, width - margin, center_top + detail),
        "permission.allow" => centered(px(152. * font_scale).min(width - 2 * margin), center_top + detail + gap, button),
        "permission.error" => IRect::new(margin, center_top + group, width - margin, center_top + group + button),
        "nav:library" => centered(px(54.).min(width), height - px(76.), px(54.)),
        _ => return None,
    })
}

/// The full reachable swipe area above the stationary selector and action cluster.
pub(crate) fn swipe_bounds(width: i32, height: i32, density: f32) -> IRect {
    let top = minimum_height(density).min(height.max(0));
    let gutter = (18. * density).round() as i32;
    let available = (width - 2 * gutter).max(0);
    let remaining = (height - top - (112. * density).round() as i32 - gutter).max(0);
    IRect::from_xywh(gutter.min(width / 2), top, available, remaining)
}

/// Capture controls are stationary while the selected buffer changes.
pub fn layout(id: &str, width: i32, height: i32, density: f32, rtl: bool) -> Option<IRect> {
    if width <= 0 || !density.is_finite() || density <= 0.0 {
        return None;
    }
    if let Some(bounds) = toolbar(id, width, density, rtl) { return Some(bounds); }
    let px = |dp: f32| (dp * density).round() as i32;
    let swipe = swipe_bounds(width, height, density);
    let top = swipe.top;
    let gutter = swipe.left;
    let available = swipe.width();
    let cluster_height = px(112.).min((height - swipe.top).max(0));
    let blob_height = swipe.height();
    let cluster_top = swipe.bottom;
    let blob = px((available as f32 / density * 0.90).min(blob_height as f32 / density * 0.94).min(372.));
    let half = |spare: i32| (spare + 1) / 2;
    let blob_left = swipe.left + half(available - blob);
    let blob_top = swipe.top + half(blob_height - blob);
    let cy = blob_top + blob / 2;
    let centered = |w, h, y| IRect::from_xywh(half(width - w), y, w, h);
    let physical = |r: IRect| if rtl {
        IRect::new(width - r.right, r.top, width - r.left, r.bottom)
    } else { r };

    // The four actions may reclaim the side gutters to preserve 48dp touch targets.
    let target = px(54.).min((48. * density).ceil() as i32);
    let cluster = px(256.).min(available.max(width.min(4 * target + 5 * px(8.))));
    let cluster_left = half(width - cluster);
    let control = |selector: bool, index: i32| {
        let (n, w, h, spacing, preferred) = if selector {
            (2, px(242.).min(cluster), px(54.).min(cluster_height), px(6.), px(112.))
        } else {
            (4, cluster, px(70.).min(cluster_height), px(8.), px(54.))
        };
        let minimum = if !selector { target } else if w < px(242.) { preferred } else { 0 };
        let gap = if selector { spacing.min((w - n).max(0) / (n + 1)) }
            else { spacing.min((w - n * target).max(0) / (n + 1)) };
        let mut remaining = w - (n + 1) * gap;
        let (share, extra) = (remaining / n, remaining % n);
        let mut start = gap;
        let mut child = 0;
        for i in 0..=index {
            child = if share < minimum { share + i32::from(i < extra) }
                else { preferred.min(remaining - minimum * (n - 1 - i)) };
            if i < index { start += child + gap; }
            remaining -= child;
        }
        let x = cluster_left + half(cluster - w) + if rtl { w - start - child } else { start };
        let inner = (h - 2 * spacing).max(0);
        let child_h = if selector { inner } else { inner.min(preferred) };
        let y = cluster_top + if selector { 0 } else { cluster_height - h }
            + spacing.min(h / 2) + half(inner - child_h);
        IRect::from_xywh(x, y, child, child_h)
    };
    let status_bottom = (cluster_top - px(12.)).max(top);
    Some(match id {
        "home.select.one" => control(true, 0),
        "home.select.loop" => control(true, 1),
        id if id.starts_with("home.capture.") => IRect::from_xywh(blob_left, blob_top, blob, blob),
        "home.primary" => centered(blob, px(25.0), cy + px(6.0)),
        "home.secondary" => centered(blob, px(21.0), cy + px(30.0)),
        id if id.starts_with("home.full.") => control(false, 0),
        id if id.starts_with("home.range.") => control(false, 1),
        id if id.starts_with("home.clear.") => control(false, 2),
        "nav:library" => control(false, 3),
        // Show nonblocking feedback between the blob and fixed control cluster. An operation
        // with a Cancel action shares the same strip with its logical-end control.
        "home.status" => physical(IRect::new(gutter, (status_bottom - px(48.0)).max(top), (width - gutter - px(80.0)).max(gutter), status_bottom)),
        "export.cancel" => physical(IRect::new((width - gutter - px(80.0)).max(gutter), (status_bottom - px(48.0)).max(top), width - gutter, status_bottom)),
        id if id.starts_with("clear.cancel.") => physical(IRect::new((width - gutter - px(80.0)).max(gutter), (status_bottom - px(48.0)).max(top), width - gutter, status_bottom)),
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn released_421dpi_home_bounds_after_the_host_applies_the_top_inset() {
        // 1080x2400 release hierarchy; Android supplied a 100px top inset.
        let bounds = |id| layout(id, 1080, 2300, 421. / 160., false).unwrap();
        assert_eq!(bounds("nav:incidents"), IRect::new(37, 16, 158, 137));
        assert_eq!(bounds("nav:about"), IRect::new(481, 17, 602, 138));
        assert_eq!(bounds("nav:settings"), IRect::new(922, 16, 1043, 137));
        assert_eq!(bounds("home.capture.one"), IRect::new(97, 612, 984, 1499));
        assert_eq!(bounds("home.full.one"), IRect::new(224, 2090, 366, 2232));
        assert_eq!(bounds("nav:library"), IRect::new(713, 2090, 855, 2232));
    }

    #[test]
    fn compact_home_reclaims_horizontal_gutters_and_constrains_to_the_actual_height() {
        let bounds = |id| layout(id, 200, 150, 1., false).unwrap();
        assert_eq!(bounds("home.capture.one").height(), 0);
        let first = bounds("home.full.one");
        let last = bounds("nav:library");
        assert!(first.left < 18 && last.right > 182);
        assert!(first.width() >= 48 && last.width() >= 48 && last.bottom <= 150);
    }

    #[test]
    fn small_window_keeps_the_actions_in_order_and_flips_their_physical_positions() {
        for (w, h, density) in [(320, 240, 1.0), (1080, 2200, 2.75)] {
            let bounds = |id, rtl| layout(id, w, h, density, rtl).unwrap();
            let one = bounds("home.select.one", false);
            let right = bounds("home.select.one", true);
            assert_eq!((one.left, one.right), (w - right.right, w - right.left));
            let clear = bounds("home.clear.one", false);
            let library = bounds("nav:library", false);
            assert_eq!(library.left - clear.right, (8.0 * density).round() as i32);
            assert!(bounds("home.capture.one", false).bottom <= one.top);
            assert!(one.bottom <= clear.top);
            assert!(library.bottom < h.max(minimum_height(density)));
        }
    }

    #[test]
    fn toolbar_matches_home_on_both_sides_of_the_permission_gate() {
        for (width, density) in [(360, 1.0_f32), (983, 2.625), (240, 2.)] {
            for rtl in [false, true] {
                let bounds = |id| {
                    let capture = layout(id, width, 780, density, rtl).unwrap();
                    assert_eq!(Some(capture), permission_layout(id, width, 780, density, rtl, 1.5));
                    capture
                };
                let incidents = bounds("nav:incidents");
                let brand = bounds("nav:about");
                let settings = bounds("nav:settings");
                let (left, right) = if rtl { (settings, incidents) } else { (incidents, settings) };
                assert!(left.right <= brand.left && brand.right <= right.left);
                assert!((brand.left + brand.right - width).abs() <= 3);
                assert_eq!(left.left, width - right.right);
                if density == 1. {
                    assert_eq!(left, IRect::new(14, 6, 60, 52));
                    assert_eq!(brand, IRect::new(157, 6, 203, 52));
                }
                let detail = permission_layout("permission.detail", width, 780, density, rtl, 1.5).unwrap();
                let allow = permission_layout("permission.allow", width, 780, density, rtl, 1.5).unwrap();
                let library = permission_layout("nav:library", width, 780, density, rtl, 1.5).unwrap();
                assert!(brand.bottom <= detail.top && detail.bottom < allow.top && allow.bottom < library.top);
            }
        }
    }
}

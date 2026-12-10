//! Geometry of the stationary Home surface. Inputs and outputs are physical pixels.
use native_ui::{
    layout::{CaptureControlLayout, CaptureControlRow, CaptureControlRowStyle, LayoutDirection, MeasureSpec, MeasureSpecs},
    units::Density,
    IRect, ISize,
};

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

/// Physical window coordinates. Android measures the two retained selectors at the widths
/// and shared AT_MOST height in `selector_measure` before final placement.
#[derive(Debug, Clone, Copy, Eq, PartialEq)]
pub(crate) struct CaptureRows {
    pub surface: IRect,
    pub swipe: IRect,
    pub selector_measure: [i32; 3],
    selectors: [IRect; 2],
    actions: [IRect; 4],
}

impl CaptureRows {
    pub(crate) fn measure(
        width: i32, height: i32, density: f32, rtl: bool,
        style: CaptureControlRowStyle, selector_heights: Option<[i32; 2]>,
    ) -> Option<Self> {
        if width <= 0 || height < 0 || selector_heights.is_some_and(|pair| pair.iter().any(|&h| h < 0)) {
            return None;
        }
        let layout = CaptureControlLayout::new(style, Density::new(density))?;
        let px = |dp: i32| (dp as f32 * density).round() as i32;
        let gutter = px(18);
        let available = width.saturating_sub(gutter.saturating_mul(2)).max(0);
        let top = minimum_height(density).min(height);

        // The parent can give up its side gutters to preserve the four action targets.
        let target = px(style.action_size).min((48. * density).ceil() as i32);
        let target_row_width = target.saturating_mul(4).saturating_add(px(style.action_spacing).saturating_mul(5));
        let size = layout.measure_size(MeasureSpecs {
            width: MeasureSpec::at_most(available.max(width.min(target_row_width))),
            height: MeasureSpec::at_most(height - top),
        });
        let body_height = (height - top - size.height).saturating_sub(gutter).max(0);
        let swipe = IRect::from_xywh(gutter.min(width / 2), top, available, body_height);
        let surface = IRect::from_xywh((width - size.width + 1) / 2, swipe.bottom, size.width, size.height);
        let direction = if rtl { LayoutDirection::RightToLeft } else { LayoutDirection::LeftToRight };
        let (specs, selectors) = measure_and_place_row(layout, CaptureControlRow::Selectors, surface, direction, selector_heights);
        let (_, actions) = measure_and_place_row(layout, CaptureControlRow::Actions, surface, direction, None);
        Some(Self {
            surface, swipe, selectors, actions,
            selector_measure: [specs[0].width.size(), specs[1].width.size(), specs[0].height.size()],
        })
    }
}

fn measure_and_place_row<const N: usize>(
    layout: CaptureControlLayout, row: CaptureControlRow, surface: IRect,
    direction: LayoutDirection, measured_heights: Option<[i32; N]>,
) -> ([MeasureSpecs; N], [IRect; N]) {
    let mut specs = [MeasureSpecs { width: MeasureSpec::Exactly(0), height: MeasureSpec::Exactly(0) }; N];
    layout.measure_row(row, surface.size(), &mut specs, |out, constraints| *out = constraints);
    let mut bounds = std::array::from_fn(|i| {
        let spec = specs[i];
        let height = measured_heights.as_ref().map_or(spec.height.size(), |heights| heights[i]);
        IRect::from_xywh(0, 0, spec.width.size(), spec.height.resolve(height))
    });
    layout.place_row(row, surface.size(), direction, &mut bounds, |r| r.size(), |r, origin| {
        *r = IRect::from_xywh(surface.left + origin.x, surface.top + origin.y, r.width(), r.height());
    });
    (specs, bounds)
}

pub(crate) fn swipe_bounds(width: i32, height: i32, density: f32) -> IRect {
    CaptureRows::measure(width, height, density, false, CaptureControlRowStyle::default(), None)
        .map_or(IRect::empty(), |rows| rows.swipe)
}

/// Capture controls are stationary while the selected buffer changes.
pub fn layout(id: &str, width: i32, height: i32, density: f32, rtl: bool) -> Option<IRect> {
    let rows = CaptureRows::measure(width, height, density, rtl, CaptureControlRowStyle::default(), None)?;
    layout_with_rows(id, width, height, density, rtl, &rows)
}

pub(crate) fn layout_with_rows(
    id: &str, width: i32, _height: i32, density: f32, rtl: bool, rows: &CaptureRows,
) -> Option<IRect> {
    if let Some(bounds) = toolbar(id, width, density, rtl) { return Some(bounds); }
    let px = |dp: f32| (dp * density).round() as i32;
    let swipe = rows.swipe;
    let top = swipe.top;
    let gutter = swipe.left;
    let available = swipe.width();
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

    let status_bottom = (cluster_top - px(12.)).max(top);
    Some(match id {
        "home.select.one" => rows.selectors[0],
        "home.select.loop" => rows.selectors[1],
        id if id.starts_with("home.capture.") => IRect::from_xywh(blob_left, blob_top, blob, blob),
        "home.primary" => centered(blob, px(25.0), cy + px(6.0)),
        "home.secondary" => centered(blob, px(21.0), cy + px(30.0)),
        id if id.starts_with("home.full.") => rows.actions[0],
        id if id.starts_with("home.range.") => rows.actions[1],
        id if id.starts_with("home.clear.") => rows.actions[2],
        "nav:library" => rows.actions[3],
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
    fn measured_selector_heights_reuse_the_provisional_surface_and_leave_actions_fixed() {
        let measure = |heights| {
            CaptureRows::measure(350, 350, 1.1, false, CaptureControlRowStyle::default(), heights).unwrap()
        };
        let provisional = measure(None);
        assert_eq!(provisional.selector_measure, [123, 122, 45]);
        let measured = measure(Some([29, 8]));
        assert_eq!(measured.surface, provisional.surface);
        assert_eq!(measured.swipe.bottom, measured.surface.top);
        assert_eq!(measured.actions, provisional.actions);
        let origin = measured.surface;
        assert_eq!(measured.selectors[0], IRect::from_xywh(origin.left + 15, origin.top + 15, 123, 29));
        assert_eq!(measured.selectors[1], IRect::from_xywh(origin.left + 145, origin.top + 26, 122, 8));
    }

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

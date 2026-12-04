//! Fit the two measured Android selector headers into the scrolling Settings list.
use crate::window::{Page, Result, Scene, WindowError};
use native_ui::IRect;
use std::ops::Range;

#[derive(Default)]
pub(crate) struct Selectors {
    headers: Vec<Range<usize>>,
    pub body: Option<(Range<usize>, IRect)>,
}

impl Selectors {
    pub fn owns(&self, index: usize) -> bool {
        self.headers.iter().any(|range| range.contains(&index))
    }
}

fn shift(rows: &mut [(usize, IRect)], dy: i32, intrinsic: &mut i32) {
    for (_, rect) in rows {
        rect.top += dy;
        rect.bottom += dy;
    }
    *intrinsic += dy;
}

pub(crate) fn fit(page: &Page, scene: &mut Scene, intrinsic: &mut i32,
    mut measure: impl FnMut(&str) -> Result<Vec<i32>>,
) -> Result<Selectors> {
    let mut fitted = Selectors::default();
    for (id, count) in [("theme", 3), ("choice.mode", 2)] {
        let Some(first) = page.items.iter().position(|item| item.id == id) else { continue };
        let sizes = measure(id)?;
        if sizes.is_empty() { continue; } // A partial/synthetic page uses its declared single rows.
        let next = first + 1 + count;
        if sizes.len() != 4 + (count + 1) * 4 || next > scene.placements.len() {
            return Err(WindowError::Invalid("Invalid measured Settings selector"));
        }
        let vertical_padding = scene.dp(20.);
        let title_inset = scene.dp(12.);
        let width = scene.width;
        let rows = &mut scene.placements;
        // A generic heading already reserved leading space. Theme owns its 12dp top inset.
        let origin = rows[first].1.top - if id == "theme" { title_inset } else { 0 };
        for ((_, rect), coords) in rows[first..next].iter_mut().zip(sizes[4..].chunks_exact(4)) {
            *rect = IRect::new(coords[0], origin + coords[1], coords[2], origin + coords[3]);
        }
        fitted.headers.push(first..next);
        let header_end = origin + sizes[0];
        if next == rows.len() {
            *intrinsic = header_end;
            continue;
        }
        if id == "theme" {
            let delta = header_end - rows[next].1.top;
            shift(&mut rows[next..], delta, intrinsic);
            continue;
        }
        let field = &page.items[rows[next].0].id;
        if field != "time.one" && field != "size.one" {
            let delta = header_end + sizes[2] - rows[next].1.top;
            shift(&mut rows[next..], delta, intrinsic);
            continue;
        }
        let end = next + rows[next..].iter().take_while(|(i, _)| {
            let key = &page.items[*i].id;
            matches!(key.as_str(), "size.one" | "size.loop" | "time.one" | "time.loop" |
                "estimate.one" | "estimate.loop") || key.starts_with("validation.")
        }).count();
        let top = header_end + sizes[2];
        let delta = top + vertical_padding - rows[next].1.top;
        shift(&mut rows[next..], delta, intrinsic);
        let gutter = sizes[1].min(width / 2);
        let pad = vertical_padding.min((width - 2 * gutter) / 2);
        let inner = width - 2 * gutter - 2 * pad;
        let gap = (24. * scene.density).round() as i32;
        let gap = gap.min(inner);
        let middle = (inner - gap) / 2;
        let mut bottom = top;
        for (i, rect) in &mut rows[next..end] {
            let key = &page.items[*i].id;
            let (start, stop) = if key.ends_with(".one") {
                (gutter + pad, gutter + pad + middle)
            } else if key.ends_with(".loop") {
                (gutter + pad + middle + gap, width - gutter - pad)
            } else {
                (gutter + pad, width - gutter - pad)
            };
            if scene.rtl { rect.left = width - stop; rect.right = width - start; }
            else { rect.left = start; rect.right = stop; }
            bottom = bottom.max(rect.bottom);
        }
        bottom += vertical_padding;
        fitted.body = Some((next..end, IRect::new(gutter, top, width - gutter, bottom)));
        if end < rows.len() {
            let following = bottom + sizes[3] + if page.items[rows[end].0].id == "audio.title" { title_inset } else { 0 };
            let delta = following - rows[end].1.top;
            shift(&mut rows[end..], delta, intrinsic);
        } else {
            *intrinsic = bottom + sizes[3];
        }
    }
    Ok(fitted)
}

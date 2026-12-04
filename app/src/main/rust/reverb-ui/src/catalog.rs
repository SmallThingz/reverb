//! Keep Library's bounded native declarations at their positions in the complete catalog.
use std::collections::BTreeMap;
use native_ui::IRect;
use crate::{library, scenes, window::{Item, Page, Scene, Result, WindowError}};

pub(crate) enum MeasuredParts { Rename, TrimFooter }

pub(crate) struct Update {
    pub kinds: Option<Vec<u8>>,
    pub rows: Vec<Option<usize>>,
}

#[derive(Default)]
pub(crate) struct Catalog {
    kinds: Vec<u8>,
    rows: Vec<Option<usize>>,
    metrics: Option<(i32, u32, u32)>,
    corrections: BTreeMap<usize, i32>,
    pub starts: Vec<i32>,
    pub report: bool,
}

impl Catalog {
    pub fn bind(&mut self, update: Update) -> Result<()> {
        let count = update.kinds.as_ref().unwrap_or(&self.kinds).len();
        if update.rows.iter().flatten().any(|&i| i >= count) {
            return Err(WindowError::Invalid("Library item outside its catalog"));
        }
        if let Some(kinds) = update.kinds {
            self.kinds = kinds;
            self.metrics = None;
        }
        self.rows = update.rows;
        Ok(())
    }

    pub fn layout(&mut self, page: &Page, scene: &mut Scene,
        trim: Option<library::TrimGeometry>, mut measure: impl FnMut(MeasuredParts, i32) -> Result<(i32, i32)>) -> Result<()> {
        let mut preamble = Page { route: page.route.clone(), title: page.title.clone(), items: Vec::new() };
        let mut indices = Vec::new();
        let mut groups = BTreeMap::<usize, Vec<usize>>::new();
        for (index, row) in self.rows.iter().enumerate() {
            if let Some(slot) = row {
                groups.entry(*slot).or_default().push(index);
            } else {
                preamble.items.push(page.items[index].clone());
                indices.push(index);
            }
        }
        // Measure where the existing screen layout puts its first catalog row.
        preamble.items.push(Item { kind: "library-recording".into(), ..Item::default() });
        scenes::layout(&preamble, scene);
        let (_, anchor) = scene.placements.pop().ok_or(WindowError::Invalid("Missing catalog origin"))?;
        for (index, _) in &mut scene.placements { *index = indices[*index]; }

        let scale = scene.font_scale.max(1.);
        let scaled = |pixels: i32| (pixels as f32 * scale).round() as i32;
        let px = |dp: f32| (dp * scene.density).round().max(1.) as i32;
        let nominal = |kind: u8| {
            let height = match kind { 1 => 44., 2 => 64., 3 => 96., _ => 56. };
            scaled(px(height) + px(6.))
        };
        let mut measured = Vec::new();
        let mut corrections = BTreeMap::new();
        for (slot, children) in groups {
            let keys = children.iter().map(|&i| (page.items[i].id.as_str(), page.items[i].kind.as_str()));
            let (mut rects, end) = library::layout(keys, anchor.left, anchor.right, 0, scene.density);
            if rects.len() != children.len() { return Err(WindowError::Invalid("Incomplete Library row layout")); }
            // The rename outline and support are one measured Android field. Keep both
            // rectangles for reveal, and carry their actual extent into subsequent slots.
            let mut delta = 0;
            let mut support = None;
            for (&index, rect) in children.iter().zip(&mut rects) {
                let item = &page.items[index];
                let old_bottom = scaled(rect.bottom);
                rect.top = scaled(rect.top) + delta;
                rect.bottom = old_bottom + delta;
                if item.kind == "fine-seek" {
                    // The physical drawing band is independent of editor font scaling.
                    rect.bottom = rect.top + px(96.).min(scene.height.max(0));
                } else if item.rename_editor() {
                    let (outline, message) = measure(MeasuredParts::Rename, rect.right - rect.left)?;
                    rect.bottom = rect.top + outline;
                    support = Some((rect.bottom, message));
                } else if item.rename_support() {
                    let (top, height) = support.take().ok_or(WindowError::Invalid("Missing rename field"))?;
                    rect.top = top;
                    rect.bottom = top + height;
                }
                delta = rect.bottom - old_bottom;
            }
            if let Some(trim) = trim {
                let heading = children.iter().position(|&i| page.items[i].id.ends_with(".trim-heading"));
                if let Some(heading) = heading {
                    let wave = children.iter().position(|&i| page.items[i].kind == "library-range");
                    let footer = |suffix: &str| children.iter().position(|&i|
                        page.items[i].kind == "library-trim-button" && page.items[i].id.ends_with(suffix));
                    if let (Some(wave), Some(cancel), Some(save)) = (wave, footer(".cancel"), footer(".save")) {
                        if wave >= cancel.min(save) { return Err(WindowError::Invalid("Invalid trim footer order")); }
                        let width = rects[wave].right - rects[wave].left;
                        let inset = trim.inset_for(width);
                        rects[heading].left += inset;
                        rects[heading].right -= inset;
                        let parts = measure(MeasuredParts::TrimFooter, width - 2 * inset)?;
                        if parts.0 == 0 || parts.0 == i32::MIN || parts.1 <= 0 {
                            return Err(WindowError::Invalid("Unmeasured trim actions"));
                        }
                        delta += trim.place(&mut rects, wave, cancel, save, parts, px(6.));
                    }
                }
            }
            let extent = scaled(end) + delta;
            if extent != nominal(self.kinds[slot]) { corrections.insert(slot, extent); }
            measured.push((slot, children, rects));
        }
        let metrics = (anchor.top, scene.density.to_bits(), scale.to_bits());
        if self.metrics != Some(metrics) || self.corrections != corrections {
            self.starts.clear();
            let mut top = anchor.top;
            for (slot, &kind) in self.kinds.iter().enumerate() {
                self.starts.push(top);
                let extent = corrections.get(&slot).copied().unwrap_or_else(|| nominal(kind));
                top = top.checked_add(extent).ok_or(WindowError::Invalid("Library catalog too tall"))?;
            }
            self.starts.push(top);
            self.corrections = corrections;
            self.metrics = Some(metrics);
            self.report = true;
        }
        for (slot, children, rects) in measured {
            let top = self.starts[slot];
            for (index, rect) in children.into_iter().zip(rects) {
                let (l, r) = if scene.rtl { (scene.width - rect.right, scene.width - rect.left) } else { (rect.left, rect.right) };
                scene.placements.push((index, IRect::new(l, top + rect.top, r, top + rect.bottom)));
            }
        }
        Ok(())
    }
}

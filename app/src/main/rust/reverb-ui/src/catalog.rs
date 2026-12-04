//! Keep Library's bounded native declarations at their positions in the complete catalog.
use std::collections::BTreeMap;
use native_ui::IRect;
use crate::{library, scenes, window::{Item, Page, Scene, Result, WindowError}};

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

    pub fn layout(&mut self, page: &Page, scene: &mut Scene) -> Result<()> {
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
            let (rects, end) = library::layout(keys, anchor.left, anchor.right, 0, scene.density);
            if rects.len() != children.len() { return Err(WindowError::Invalid("Incomplete Library row layout")); }
            let extent = scaled(end);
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
                scene.placements.push((index, IRect::new(l, top + scaled(rect.top), r, top + scaled(rect.bottom))));
            }
        }
        Ok(())
    }
}

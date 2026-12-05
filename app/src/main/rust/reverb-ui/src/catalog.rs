//! Keep Library's bounded native declarations at their positions in the complete catalog.
use std::collections::BTreeMap;
use native_ui::IRect;
use crate::{library, scenes, window::{Item, Page, Scene, Result, WindowError}};

pub(crate) enum MeasuredParts { Rename, TrimFooter }

pub(crate) enum Kinds {
    Retain,
    Full(Vec<u8>),
    ReplacePrefix { previous: usize, kinds: Vec<u8> },
}

pub(crate) struct Update {
    pub kinds: Kinds,
    pub rows: Vec<Option<usize>>,
}

#[derive(Default)]
pub(crate) struct Catalog {
    // Preserve the full packet's backing allocation. Subsequent prefix packets only
    // change the first slice; finished rows keep their original bytes and offsets.
    full: Option<Vec<u8>>,
    prefix: Vec<u8>,
    finished_from: Option<usize>,
    rows: Vec<Option<usize>>,
    metrics: Option<(i32, u32, u32)>,
    corrections: BTreeMap<usize, i32>,
    pub starts: Vec<i32>,
    pub report: bool,
}

impl Catalog {
    pub fn bind(&mut self, update: Update) -> Result<()> {
        let old_len = self.full.as_ref().map(Vec::len);
        let count = match &update.kinds {
            Kinds::Full(bytes) => bytes.len(),
            Kinds::Retain => {
                let total = old_len.ok_or(WindowError::Invalid("Missing full Library catalog"))?;
                total - self.finished_from.unwrap_or(0) + self.prefix.len()
            }
            Kinds::ReplacePrefix { previous, kinds } => {
                let total = old_len.ok_or(WindowError::Invalid("Missing full Library catalog"))?;
                let split = self.finished_from.unwrap_or(*previous);
                if split > total || (self.finished_from.is_some() && *previous != self.prefix.len()) {
                    return Err(WindowError::Invalid("Stale Library catalog prefix"));
                }
                (total - split).checked_add(kinds.len()).ok_or(WindowError::Invalid("Library catalog too large"))?
            }
        };
        if update.rows.iter().flatten().any(|&i| i >= count) {
            return Err(WindowError::Invalid("Library item outside its catalog"));
        }
        match update.kinds {
            Kinds::Full(bytes) => {
                self.full = Some(bytes);
                self.prefix = Vec::new();
                self.finished_from = None;
                self.metrics = None;
            }
            Kinds::ReplacePrefix { previous, kinds } => {
                self.finished_from.get_or_insert(previous);
                self.prefix = kinds;
                self.metrics = None;
            }
            Kinds::Retain => {}
        }
        self.rows = update.rows;
        Ok(())
    }

    pub fn layout(&mut self, page: &Page, scene: &mut Scene,
        trim: Option<library::TrimGeometry>, mut measure: impl FnMut(MeasuredParts, i32) -> Result<(i32, i32)>) -> Result<()> {
        let finished = &self.full.as_deref().unwrap_or_default()[self.finished_from.unwrap_or(0)..];
        let prefix = &self.prefix;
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
                    // The physical heading height and gap belong only to this exact
                    // title/timestamp/wave group. Footer availability does not size the heading.
                    let title = &page.items[children[heading]];
                    let has_interval = children.get(heading + 1).is_some_and(|&next| {
                        let stamp = &page.items[next];
                        stamp.kind == "text" && stamp.id.strip_suffix(".interval") == Some(title.id.as_str())
                    });
                    if title.kind == "heading" && has_interval && wave == Some(heading + 2) {
                        if trim.heading_height >= 0 {
                            rects[heading].bottom = rects[heading].top + trim.heading_height;
                        }
                        rects[heading + 1] = rects[heading];
                        let next = heading + 2;
                        let shift = rects[heading].bottom + trim.heading_gap - rects[next].top;
                        for rect in &mut rects[next..] {
                            rect.top += shift;
                            rect.bottom += shift;
                        }
                        delta += shift;
                    }
                    let footer = |suffix: &str| children.iter().position(|&i|
                        page.items[i].kind == "library-trim-button" && page.items[i].id.ends_with(suffix));
                    if let (Some(wave), Some(cancel), Some(save)) = (wave, footer(".cancel"), footer(".save")) {
                        if wave >= cancel.min(save) { return Err(WindowError::Invalid("Invalid trim footer order")); }
                        let width = rects[wave].right - rects[wave].left;
                        let inset = trim.inset_for(width);
                        rects[heading].left += inset;
                        rects[heading].right -= inset;
                        if has_interval { rects[heading + 1] = rects[heading]; }
                        let parts = measure(MeasuredParts::TrimFooter, width - 2 * inset)?;
                        if parts.0 == 0 || parts.0 == i32::MIN || parts.1 <= 0 {
                            return Err(WindowError::Invalid("Unmeasured trim actions"));
                        }
                        delta += trim.place(&mut rects, wave, cancel, save, parts, px(6.));
                    }
                }
            }
            let extent = scaled(end) + delta;
            let kind = if slot < prefix.len() { prefix[slot] } else { finished[slot - prefix.len()] };
            if extent != nominal(kind) { corrections.insert(slot, extent); }
            measured.push((slot, children, rects));
        }
        let metrics = (anchor.top, scene.density.to_bits(), scale.to_bits());
        if self.metrics != Some(metrics) || self.corrections != corrections {
            self.starts.clear();
            let mut top = anchor.top;
            for (slot, &kind) in prefix.iter().chain(finished).enumerate() {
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

#[cfg(test)]
mod wire_tests {
    use super::*;
    use crate::window::Page;

    // A genuine page packet with no hydrated controls. Sections are carried in the trailer.
    fn decode(trailer: &[u8]) -> Result<Update> {
        let mut bytes = b"\0\0\0\x07library\0\0\0\0\0\0\0\0".to_vec();
        bytes.extend_from_slice(trailer);
        Page::decode(&bytes)?.1.ok_or(WindowError::Invalid("Missing test catalog"))
    }

    #[test]
    fn prefix_packets_keep_the_full_allocation_and_reject_stale_or_truncated_changes() {
        let mut catalog = Catalog::default();
        let first = [3, 0, 0, 0, 1, 0, 0, 0, 2, 2, 1];
        assert!(catalog.bind(decode(&first).unwrap()).is_err());
        catalog.bind(decode(&[2, 0, 0, 0, 4, 2, 1, 0, 0]).unwrap()).unwrap();
        let backing = catalog.full.as_ref().unwrap().as_ptr();
        catalog.bind(decode(&first).unwrap()).unwrap();
        assert_eq!(catalog.prefix, [2, 1]);
        assert_eq!(catalog.finished_from, Some(1));
        assert_eq!(catalog.full.as_ref().unwrap().as_ptr(), backing);
        assert!(decode(&first[..first.len() - 1]).is_err());
        // A replay expects one prior prefix entry. The accepted prefix now has two.
        assert!(catalog.bind(decode(&first).unwrap()).is_err());
        let mut outside = decode(&[3, 0, 0, 0, 2, 0, 0, 0, 0]).unwrap();
        outside.rows = vec![Some(3)];
        assert!(catalog.bind(outside).is_err());
        assert_eq!(catalog.prefix, [2, 1]);
        catalog.bind(decode(&[3, 0, 0, 0, 2, 0, 0, 0, 0]).unwrap()).unwrap();
        assert!(catalog.prefix.is_empty());
        assert_eq!(&catalog.full.as_ref().unwrap()[1..], &[1, 0, 0]);
        assert_eq!(catalog.full.as_ref().unwrap().as_ptr(), backing);
        catalog.bind(decode(&[1]).unwrap()).unwrap();
        catalog.bind(decode(&[2, 0, 0, 0, 1, 3]).unwrap()).unwrap();
        assert_eq!(catalog.finished_from, None);
        assert_eq!(catalog.full.unwrap(), [3]);
    }
}

#![cfg(test)]
#![allow(dead_code)]

#[path = "../../../../../../native-components/app/reverb/android/renderer/src/catalog_state/physical.rs"]
mod physical;
#[path = "../../../../../../native-components/app/reverb/android/renderer/src/catalog_state/viewport.rs"]
mod viewport;
#[path = "../../../../../../native-components/app/reverb/android/renderer/src/catalog_state/window.rs"]
mod window;

use physical::Physical;
use window::{Part, Publication, Rows};

fn rows(ids: &[&str]) -> Rows {
    let mut units = Vec::new();
    let ends = ids.iter().map(|id| {
        units.extend(id.encode_utf16());
        units.len() as u32
    }).collect();
    let mut page = Publication::default();
    let part = Part::decode(units, ends, vec![0; ids.len()]).unwrap();
    assert_eq!(page.publish(Some(part), None), Some(true));
    page.rows
}

const IDS: &[&str] = &["day", "recording.a", "recording.b", "recording.c"];
const STARTS: &[i32] = &[180, 230, 292, 354, 416];

#[test]
fn partial_row_restore_and_preamble() {
    let mut p = Physical::default();
    assert_eq!(p.commit(1, 1, rows(IDS), STARTS, 0), Ok(None));
    for (y, index, offset, restored) in [(247, 1, 17, 247), (292, 2, 0, 292),
                                          (75, 0, 0, 0), (187, 0, 7, 187)] {
        let saved = p.checkpoint(1, 1, STARTS, y).unwrap();
        assert_eq!((saved.index(), saved.offset()), (index, offset));
        assert_eq!(p.restore(1, 1, STARTS, saved), Some(restored));
    }
}

#[test]
fn insertion_and_preamble_changes_preserve_the_physical_anchor() {
    let mut p = Physical::default();
    let mut ids = IDS.to_vec();
    let below = &[180, 230, 292, 354, 416, 478];
    let before = &[180, 230, 292, 354, 416, 478, 540];
    let shifted = &[200, 250, 312, 374, 436, 498, 560];
    assert_eq!(p.commit(1, 1, rows(&ids), STARTS, 0), Ok(None));

    p.begin(STARTS, 247);
    ids.insert(2, "new");
    assert_eq!(p.commit(1, 2, rows(&ids), below, 247), Ok(None));
    let saved = p.checkpoint(1, 2, below, 247).unwrap();
    assert_eq!((saved.index(), saved.offset()), (1, 17));

    p.begin(below, 247);
    ids.insert(1, "earlier");
    assert_eq!(p.commit(1, 3, rows(&ids), before, 247), Ok(Some(309)));
    let saved = p.checkpoint(1, 3, before, 309).unwrap();
    assert_eq!((saved.index(), saved.offset()), (2, 17));

    p.begin(before, 309);
    assert_eq!(p.commit(1, 3, rows(&ids), shifted, 309), Ok(Some(329)));
}

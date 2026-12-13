use reverb_ui::{Gesture::*, Position, Request, Row};

// Trace of NativeLibraryController at 142bae74. Columns are the effects of
// activate, leadingLongClick, longClick and multiSelect, each from fresh state.
// Bits 0..6 encode the facts below, independent of Android views or audio.
#[test]
fn controller_gestures() {
    let mut cases = 0;
    for line in include_str!("gestures.txt").lines().skip(1) {
        let mut columns = line.split_ascii_whitespace();
        let bits: u8 = columns.next().unwrap().parse().unwrap();
        let flag = |bit: u8| bits & (1u8 << bit) != 0;
        let row = Row {
            saving_trim: flag(0),
            renaming: flag(1),
            info_open: flag(2),
            pending_save: flag(3),
            locally_busy: flag(4),
            selecting: flag(5),
            expanded: flag(6),
        };
        for gesture in [Tap, LeadingHold, Hold, SelectFromMenu] {
            let action = row.route(gesture);
            assert_eq!(format!("{action:?}"), columns.next().unwrap(), "{bits} {gesture:?}");
            cases += 1;
        }
        assert!(columns.next().is_none());
    }
    assert!(cases >= 48);
}

fn pos(index: usize, offset: i32) -> Position {
    Position { index, offset }
}

#[test]
fn reveal_follows_id_across_layouts_and_never_persists_a_transient_index() {
    let mut request = Request::Reveal("clip");
    assert_eq!(request.placement(8, None::<fn(&&str) -> Option<usize>>), None);
    for prefix in [0, 2, 1, 0] {
        let lookup = |key: &&str| (*key == "clip").then_some(prefix + 3);
        assert_eq!(request.placement(8, Some(lookup)), Some(pos(prefix + 3, 0)));
        request.placed(None);
        assert_eq!(request.save(Some(pos(1, 4))), pos(1, 4));
    }
    request.placed(Some(pos(3, 0)));
    assert!(matches!(request, Request::Idle));
}

#[test]
fn missing_or_out_of_range_keys_cannot_resurface() {
    for index in [None, Some(8)] {
        let mut request = Request::Reveal(9);
        assert_eq!(request.placement(8, Some(|_: &i32| index)), None);
        assert!(matches!(request, Request::Idle));
    }
    let mut request = Request::Reveal(9);
    request.cancel_reveal();
    assert!(matches!(request, Request::Idle));
}

#[test]
fn saved_scroll_clamps_only_against_the_actual_layout() {
    let mut request = Request::<u32>::Restore(pos(10, 7));
    let no_index = None::<fn(&u32) -> Option<usize>>;
    request.cancel_reveal();
    assert_eq!(request.placement(0, no_index), None);
    assert_eq!(request.placement(2, no_index), Some(pos(1, 0)));
    assert_eq!(request.save(None), pos(10, 7));
    assert_eq!(request.placement(11, no_index), Some(pos(10, 7)));
    request.placed(Some(pos(10, 7)));
    assert_eq!(request.save(None), pos(0, 0));
}

#[test]
fn playback_reveal_visual_authority() {
    use reverb_ui::RevealAction::{self, *};
    for suppressed in [false, true] {
        assert_eq!(RevealAction::begin(true, suppressed), Reuse);
        for current in [false, true] {
            assert_eq!(RevealAction::complete(false, current, suppressed), Stale);
        }
        assert_eq!(RevealAction::complete(true, false, suppressed), Retire);
    }
    assert_eq!(RevealAction::begin(false, false), Start);
    assert_eq!(RevealAction::begin(false, true), StartSuppressed);
    assert_eq!(RevealAction::complete(true, true, true), Retire);
    assert_eq!(RevealAction::complete(true, true, false), Accept);
}

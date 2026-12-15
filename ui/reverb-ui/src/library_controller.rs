//! Retained Library commands. Every result is consumed synchronously on the UI
//! thread. No owner keys, storage identifiers, revision truncation or handles.
//! A callback or suspension that can change ownership starts a fresh event.
use crate::{Action::*, Gesture::*, Row};

fn row(flags: i32) -> Row {
    Row {
        saving_trim: flags & 1 != 0,
        renaming: flags & 2 != 0,
        info_open: flags & 4 != 0,
        pending_save: flags & 8 != 0,
        locally_busy: flags & 16 != 0,
        selecting: flags & 32 != 0,
        expanded: flags & 64 != 0,
    }
}

pub fn gesture(event: i32, flags: i32) -> crate::Action {
    let intent = match event {
        0 => Tap,
        1 => LeadingHold,
        2 => Hold,
        3 => SelectFromMenu,
        _ => return Ignore,
    };
    row(flags).route(intent)
}

// Dismiss before opening; player changes can synchronously re-enter the
// controller, so toggle after collapse is a command, not a stale selection bit.
const DISMISS: i32 = 1;
const MENU: i32 = 2;
const CLEAR_INFO: i32 = 4;
const RENAME: i32 = 8;
const INFO: i32 = 16;
const COLLAPSE: i32 = 32;
const EXPAND: i32 = 64;
const TOGGLE: i32 = 128;
const SELECT: i32 = 256;
const REMOVE: i32 = 512;
const TRIM: i32 = 1024;
const UNAVAILABLE: i32 = 2048;
const CANCEL_RESTORE: i32 = 4096;

fn command(event: i32, facts: i32) -> i32 {
    let target = row(facts);
    let mutable = !target.saving_trim && !target.pending_save;
    let toggle = CANCEL_RESTORE | if facts & 512 != 0 { REMOVE } else { SELECT };
    match event {
        0..=3 => match gesture(event, facts) {
            Ignore => 0,
            DismissInfo => CLEAR_INFO,
            OpenMenu => MENU,
            CloseMenuExpand => DISMISS | EXPAND,
            CloseMenuCollapse => DISMISS | COLLAPSE,
            CloseMenuToggle => DISMISS | toggle,
            Toggle => toggle,
            CloseMenuCollapseToggle => DISMISS | COLLAPSE | TOGGLE,
            CloseMenuCollapseSelect => DISMISS | COLLAPSE | SELECT,
        },
        4 if mutable => DISMISS | CLEAR_INFO | RENAME | COLLAPSE,
        5 if mutable && !target.renaming && !target.locally_busy && facts & 128 == 0 => {
            DISMISS | INFO | COLLAPSE
        }
        6 if mutable && facts & 256 != 0 => DISMISS | EXPAND | TRIM,
        6 if mutable => DISMISS | UNAVAILABLE,
        7 if mutable => toggle,
        _ => 0,
    }
}

const CHECKING: i32 = 1;
const LEFT: i32 = 2;
const PROMPT: i32 = 4;
const REDRAW: i32 = 8;
const BACKGROUND: i32 = 16;
const REARM: i32 = 32;
const STAGE: i32 = 64;
const OFFER: i32 = 128;
const WAIT: i32 = 256;
const STOP: i32 = 512;
const CLEAR_TARGETS: i32 = 1024;
const REFRESH: i32 = 2048;

// STOP is advisory while the OS dialog is up. Explicit hide/dispose still
// retires the old owner. LEFT is sticky until planning returns even if the
// screen reopens; its direct subset may never become a new Undo in that case.
fn consent(event: i32, facts: i32) -> i32 {
    let old = facts & 7;
    let closed = facts & 8 != 0;
    let retired = closed || old & LEFT != 0;
    let targets = facts & 16 != 0;
    let checking = old & CHECKING != 0;
    let prompt = old & PROMPT != 0;
    let next = match event {
        16 if !prompt && (checking || targets) => old | STOP,
        17 if checking => old | LEFT,
        17 => old | BACKGROUND,
        18 => CHECKING,
        // Prompt submission may call back into the lifecycle synchronously.
        19 if checking && !closed => old | PROMPT,
        20 if checking && retired => old | STAGE,
        20 if checking && targets => old | OFFER,
        20 if checking && !prompt => old | REARM,
        // Read LEFT and CLOSED *again* after synchronous publication.
        21 if checking => old
            | if retired { BACKGROUND } else { 0 }
            | if prompt && !closed { WAIT } else { 0 },
        // Failed advisory plan: no new targets have been accepted.
        22 if checking => (old & !PROMPT) | if retired { BACKGROUND } else { REARM },
        23 if checking => if prompt && !closed { PROMPT } else { CLEAR_TARGETS },
        // A completed prompt can resume inline before event 23.
        24 if prompt => (old & !PROMPT) | REARM | CLEAR_TARGETS | if targets { REFRESH } else { 0 },
        _ => old,
    };
    next | if (old ^ next) & (CHECKING | PROMPT) != 0 { REDRAW } else { 0 }
}

/// 32: batch admission (one snapshot, not an ABI call per recording).
/// 33: decide read-back and publication only after exact identity settlement.
pub fn route(event: i32, facts: i32) -> i32 {
    match event {
        0..=7 if facts & !1023 == 0 => command(event, facts),
        16..=24 => consent(event, facts),
        32 if facts & 1 == 0 || crate::library_rows::publication(facts) & 4 == 0 => 0,
        32 if facts & 12 == 12 => 2, // API 30+ MediaStore needs planning
        32 => 1,
        33 if facts & 7 != 0 => 1, // failed, interrupted cleanup or incomplete receipt: scan
        // Scan settlement: revision equality is checked a second time by
        // the Undo reducer. A pending handoff plan pins its exact snapshot.
        34 if facts & 8 != 0 => i32::from(facts & 16 != 0),
        34 if facts & (CHECKING | LEFT) == (CHECKING | LEFT) => 0,
        34 => 2,
        // Parent or DB metadata is not an authoritative scan. An empty
        // result can trigger reconciliation without erasing retained rows.
        35 if facts & 4 != 0 => 0,
        35 if facts & 3 == 1 => 2,
        35 => 3,
        // Session entry: invalidate hidden work or read a cold catalog,
        // then guarantee the first frame before admitting a provider scan.
        36 if facts & 1 == 0 => 1,
        36 => (250 << 2) | ((!facts) & 2),
        _ => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gestures_and_live_menu_guards_match_released_effect_order() {
        for f in 0..1024 {
            let allowed = f & 9 == 0;
            let toggle = if f & 512 == 0 { SELECT } else { REMOVE } | CANCEL_RESTORE;
            for event in 0..8 {
                let expected = match event {
                    0 if f & 7 == 4 => CLEAR_INFO,
                    0 if allowed && f & 6 == 0 && f & 32 != 0 => DISMISS | toggle,
                    0 if allowed && f & 6 == 0 && f & 64 != 0 => DISMISS | COLLAPSE,
                    0 if allowed && f & 6 == 0 => DISMISS | EXPAND,
                    1 if allowed && f & 6 == 0 => DISMISS | COLLAPSE | TOGGLE,
                    2 if f & 62 == 0 => MENU,
                    2 if allowed && f & 22 == 0 => toggle,
                    3 if allowed => DISMISS | COLLAPSE | SELECT,
                    4 if allowed => DISMISS | CLEAR_INFO | RENAME | COLLAPSE,
                    5 if allowed && f & (2 | 16 | 128) == 0 => DISMISS | INFO | COLLAPSE,
                    6 if allowed && f & 256 == 0 => DISMISS | UNAVAILABLE,
                    6 if allowed => DISMISS | EXPAND | TRIM,
                    7 if allowed => toggle,
                    _ => 0,
                };
                assert_eq!(route(event, f), expected, "event={event} facts={f}");
            }
        }
        // An intervening collapse callback can install a save or change selection.
        assert_eq!(route(1, 0), DISMISS | COLLAPSE | TOGGLE);
        assert_eq!(route(7, 8), 0);
        assert_eq!(route(7, 512), CANCEL_RESTORE | REMOVE);
    }

    #[test]
    fn background_ownership_survives_reopening_before_the_plan_arrives() {
        assert_eq!(route(18, 0), CHECKING | REDRAW);
        assert_eq!(route(16, CHECKING), CHECKING | STOP);
        let left = route(17, CHECKING);
        assert_eq!(left, CHECKING | LEFT);
        assert_eq!(route(34, left), 0);
        assert_eq!(route(20, left | 16), left | STAGE);
        assert_eq!(route(21, left), left | BACKGROUND);
        assert_eq!(route(23, left), CLEAR_TARGETS | REDRAW);
        assert_eq!(route(34, 8), 0); // different receipt
        assert_eq!(route(34, 8 | 16), 1);
        assert_eq!(route(34, 0), 2);
    }

    #[test]
    fn synchronous_disposal_during_undo_publication_transfers_once() {
        let both = CHECKING | PROMPT;
        assert_eq!(route(19, CHECKING), both | REDRAW);
        assert_eq!(route(16, both | 16), both);
        assert_eq!(route(20, both | 16), both | OFFER);
        assert_eq!(route(21, both), both | WAIT);
        assert_eq!(route(21, both | 8), both | BACKGROUND);
        assert_eq!(route(23, both | 8), CLEAR_TARGETS | REDRAW);
        assert_eq!(route(21, 8), 0);
    }

    #[test]
    fn prompt_can_resume_inline_or_later_and_only_refresh_matching_playback() {
        for inline in [false, true] {
            let both = CHECKING | PROMPT;
            let old = if inline { both } else { route(23, both) & 7 };
            let keep = if inline { CHECKING } else { 0 };
            let effects = keep | CLEAR_TARGETS | REDRAW | REARM;
            assert_eq!(route(24, old), effects);
            assert_eq!(route(24, old | 16), effects | REFRESH);
            assert_eq!(route(24, keep), keep);
        }
        assert_eq!(route(22, CHECKING), CHECKING | REARM);
        assert_eq!(route(22, CHECKING | LEFT), CHECKING | LEFT | BACKGROUND);
        assert_eq!(route(22, CHECKING | PROMPT), CHECKING | REDRAW | REARM);
    }

    #[test]
    fn batches_recheck_optimistic_phase_and_catalog_sessions_revoke_old_proof() {
        for f in 0..128 {
            let expected = if f & 113 != 17 { 0 } else if f & 12 == 12 { 2 } else { 1 };
            assert_eq!(route(32, f), expected);
        }
        for f in 0..8 {
            assert_eq!(route(33, f), i32::from(f != 0));
        }
        assert_eq!(route(35, 1), 2); // empty parent must not erase retained rows
        assert_eq!(route(35, 3), 3);
        assert_eq!(route(35, 4), 0);
        assert_eq!(route(36, 2), 1);
        assert_eq!(route(36, 1), (250 << 2) | 2);
        assert_eq!(route(36, 3), 250 << 2);
    }
}

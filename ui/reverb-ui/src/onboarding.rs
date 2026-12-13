//! The first-run screen owns no Android handles. Only the host can request a
//! permission, report a grant, render a page, or persist the returned state.

// Stable permission ordinals, also the bit positions in saved attempted masks.
const MIC: i32 = 0;
const STORAGE: i32 = 1;
const RECOVERY: i32 = 2;
const NOTIFICATIONS: i32 = 3;
const BATTERY: i32 = 4;
const ALL_FILES: i32 = 5;
const OVERLAY: i32 = 6;
const ORDER: [i32; 7] = [
    MIC,
    STORAGE,
    ALL_FILES,
    RECOVERY,
    NOTIFICATIONS,
    BATTERY,
    OVERLAY,
];

const MIC_OK: i32 = 1;
const NEED_STORAGE: i32 = 2;
const STORAGE_OK: i32 = 4;
const NEED_RECOVERY: i32 = 8;
const RECOVERY_OK: i32 = 16;
const NEED_NOTIFICATIONS: i32 = 32;
const NOTIFICATIONS_OK: i32 = 64;
const BATTERY_OK: i32 = 128;
const INTERACTIVE: i32 = 256;
const FILES_AVAILABLE: i32 = 512;
const FILES_OK: i32 = 1024;
const OVERLAY_OK: i32 = 2048;
const RESUMED: i32 = 4096;

fn missing(facts: i32, permission: i32) -> bool {
    match permission {
        MIC => facts & MIC_OK == 0,
        STORAGE => facts & (NEED_STORAGE | STORAGE_OK) == NEED_STORAGE,
        RECOVERY => facts & (NEED_RECOVERY | RECOVERY_OK | FILES_OK) == NEED_RECOVERY,
        NOTIFICATIONS => facts & (NEED_NOTIFICATIONS | NOTIFICATIONS_OK) == NEED_NOTIFICATIONS,
        BATTERY => facts & BATTERY_OK == 0,
        ALL_FILES => facts & (FILES_AVAILABLE | FILES_OK) == FILES_AVAILABLE,
        OVERLAY => facts & OVERLAY_OK == 0,
        _ => false,
    }
}

const ATTEMPTED: i32 = 127;
const BATTERY_LEFT: i32 = 1 << 10;
const REVIEW: i32 = 1 << 11;
const REVIEW_LEFT: i32 = 1 << 12;
const ACCEPTED: i32 = 1 << 13;
const NEXT: i32 = 1;
const LEAVE: i32 = 2;
const RETURN: i32 = 3;
const REVIEW_DENIAL: i32 = 4;
const REVIEW_FILES: i32 = 5;
const REVIEW_OVERLAY: i32 = 6;
const MANUAL: i32 = 8;
const COMPLETE: i32 = 16;

/// Low 13 bits: attempts, pending ordinal + 1, battery departure, external
/// review, review departure. Upper bits carry event data on input only.
/// The transient ACCEPTED bit never survives restoration or a second tap.
pub fn advance(event: i32, input: i32) -> i32 {
    let state = input & (ACCEPTED - 1);
    let facts = input >> 13;
    let pending = ((state >> 7) & 7) - 1;
    match event {
        0 => {
            if pending < 0 {
                return state & ATTEMPTED;
            }
            let keep = if pending == BATTERY {
                BATTERY_LEFT
            } else if state & REVIEW != 0 {
                REVIEW | REVIEW_LEFT
            } else {
                0
            };
            (state & (1023 | keep)) | (1 << pending)
        }
        NEXT | 8..=14 => {
            if pending >= 0 || facts & (INTERACTIVE | RESUMED) != INTERACTIVE | RESUMED {
                return state;
            }
            let permission = if event == NEXT {
                let Some(p) = ORDER.into_iter().find(|&p| {
                    state & (1 << p) == 0
                        && missing(facts, p)
                        && (p != ALL_FILES || facts & RECOVERY_OK == 0)
                }) else {
                    return state;
                };
                p
            } else {
                let p = event - MANUAL;
                if !missing(facts, p) {
                    return state;
                }
                p
            };
            (state & ATTEMPTED) | (1 << permission) | ((permission + 1) << 7) | ACCEPTED
        }
        16..=22 if pending == event - COMPLETE => state & ATTEMPTED,
        // Previously requested and no rationale: a new dialog would not appear.
        REVIEW_DENIAL if (MIC..=NOTIFICATIONS).contains(&pending) && facts == 1 => {
            state | REVIEW | ACCEPTED
        }
        REVIEW_FILES if pending == ALL_FILES => state | REVIEW | ACCEPTED,
        REVIEW_OVERLAY if pending == OVERLAY => state | REVIEW | ACCEPTED,
        LEAVE if pending == BATTERY => state | BATTERY_LEFT,
        LEAVE if state & REVIEW != 0 => state | REVIEW_LEFT,
        RETURN if state & (BATTERY_LEFT | REVIEW_LEFT) != 0 => state & ATTEMPTED,
        _ => state,
    }
}

/// Presentation only. A predictive gesture pins the original page even if
/// cancelling the in-flight pager animation changes its settled page.
pub fn chrome(facts: i32) -> i32 {
    let settled = (facts >> 12) & 3;
    let target = (facts >> 14) & 3;
    let source = ((facts >> 16) & 3) - 1;
    let blocked = facts & (3 << 18) != 0; // finishing or closed
    let page = if source >= 0 { source } else { settled };
    let footer = if source >= 0 {
        source
    } else {
        settled.min(target)
    };
    let highlight = footer != 0
        || (!missing(facts, MIC)
            && facts & STORAGE_OK != 0
            && !missing(facts, RECOVERY)
            && !missing(facts, NOTIFICATIONS));
    let back = !blocked && (page > 0 || source >= 0);
    // Window ready, no back motion or scroll, pager actually at rest.
    let visible = if !blocked && facts & (7 << 20) == 1 << 20 && settled == target {
        settled + 1
    } else {
        0
    };
    page | (footer << 2) | ((highlight as i32) << 4) | ((back as i32) << 5) | (visible << 6)
}

/// Click-time action: -1 ignore, 0..=2 navigate, 3 finish. A pinned Back
/// owns the pager. A pending button only blocks Finish, not another button.
pub fn footer(facts: i32) -> i32 {
    let settled = facts & 3;
    let target = (facts >> 2) & 3;
    let current = settled.min(target);
    if facts & 128 != 0 || settled == 3 || target == 3 {
        -1
    } else if facts & 16 != 0 {
        (settled - 1).max(0)
    } else if current < 2 {
        current + 1
    } else if facts & (32 | 64 | 256) == 0 {
        3
    } else {
        -1
    }
}

/// Per-page presentation delta. A preview keeps the checked values and colors,
/// but cannot receive input. Progress updates retain the text/geometry leases:
/// Android's progress view updates the live state description itself.
pub fn page(facts: i32) -> i32 {
    let audio = facts & 3 == 2;
    let reset = facts & 4 != 0;
    let enabled = facts & 8 != 0;
    let interactive = facts & 16 != 0;
    let codec_available_or_selected = facts & (32 | 64) != 0;
    let silence_available = facts & 128 != 0;
    let appearance = reset || facts & 256 != 0;
    let codec = audio && (reset || facts & 512 != 0);
    let silence = audio && (reset || facts & 1024 != 0);
    let progress_only = facts & 2048 != 0;
    let refresh = audio && (appearance || codec || (silence && !progress_only));
    let cancel = !interactive && (appearance || codec || silence);
    (appearance as i32)
        | ((codec as i32) << 1)
        | ((silence as i32) << 2)
        | ((refresh as i32) << 3)
        | ((cancel as i32) << 4)
        | (((enabled && codec_available_or_selected) as i32) << 5)
        | (((enabled && silence_available) as i32) << 6)
        | (((enabled && interactive) as i32) << 7)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn restoration_is_idempotent_and_blocks_duplicate_claims() {
        for raw in 0..ACCEPTED {
            let state = advance(0, raw);
            assert_eq!(advance(0, state), state);
            if state >> 7 != 0 {
                let input = state | ((INTERACTIVE | RESUMED) << 13);
                for event in [NEXT, MANUAL, MANUAL + OVERLAY] {
                    assert_eq!(advance(event, input), state);
                }
            }
        }
    }

    #[test]
    fn automatic_claim_skips_redundant_storage_access_but_allows_explicit_retry() {
        let facts = INTERACTIVE
            | RESUMED
            | MIC_OK
            | STORAGE_OK
            | RECOVERY_OK
            | FILES_AVAILABLE
            | BATTERY_OK
            | OVERLAY_OK;
        assert_eq!(advance(NEXT, facts << 13), 0);
        let claimed = advance(MANUAL + ALL_FILES, facts << 13);
        assert_ne!(claimed & ACCEPTED, 0);
        let review = advance(REVIEW_FILES, claimed);
        assert_eq!(advance(RETURN, review), review & !ACCEPTED);
        assert_eq!(advance(RETURN, advance(LEAVE, review)), 1 << ALL_FILES);
    }

    #[test]
    fn preview_and_finish_keep_distinct_audio_controls() {
        let preview = 2 | 4 | 8 | 64 | 128;
        assert_eq!(page(preview), 127);
        assert_eq!(page(preview & !8), 31);
        assert_eq!(page(preview | 16), 239);
        // A selected codec can be switched off even when no longer available.
        assert_eq!(page(preview & !64) & 32, 0);
        assert_ne!(page(preview) & 32, 0);
    }

    #[test]
    fn only_progress_reuses_audio_accessibility_leases() {
        let tick = 2 | 8 | 16 | 1024 | 2048;
        assert_eq!(page(tick) & 31, 4);
        assert_eq!(page(tick & !2048) & 31, 12);
        assert_eq!(page(tick | 256) & 31, 13);
        assert_eq!(page(tick | 512) & 31, 14);
        assert_eq!(page(tick | 4) & 31, 15);
        for other in [0, 1] {
            assert_eq!(page(tick - 2 + other) & 31, 0);
        }
    }

    #[test]
    fn pinned_preview_cannot_expose_interactive_pages() {
        let ready = 1 << 20;
        let pinned = 3 << 16;
        let animating = 1 << 21;
        assert_eq!(chrome(ready | pinned | animating), 2 | (2 << 2) | 16 | 32);
        assert_eq!(chrome(ready), 64);
        assert_eq!(chrome(ready | (1 << 14)), 0);
        assert_eq!(chrome(ready | (1 << 18)), 0);
    }
}

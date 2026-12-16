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

// Same permission bits as chrome, followed by the live draft. The high
// bits in current describe changes to Android-owned editor/palette objects.
const ONE_SHOT: i32 = 1 << 12;
const LOOPING: i32 = 1 << 13;
const OUTPUT: i32 = 1 << 14;
const SKIP: i32 = 1 << 15;
const AVAILABLE: i32 = 1 << 16;
const VALID: i32 = 1 << 17;
const CONTROLS: i32 = 1 << 18;
const INPUT: i32 = 1 << 19;
const EDITABLE: i32 = 1 << 20;
const RESET: i32 = 1 << 21;
const LEVEL: i32 = 1 << 22;
const SILENCE: i32 = 1 << 23;
const TICK: i32 = 1 << 24;

/// Pack permissions, buffers, audio, then the predictive Back destination
/// (1-based in bits 25..26) in one pass. No references to retained Views,
/// offsets or editor contents cross the boundary. In the buffers byte, bits
/// 5 and 6 carry the next toggle values instead of audio availability.
pub fn retained_pages(previous: i32, current: i32) -> i32 {
    let preview = (current >> 25) & 3;
    let plan = |slot: i32| {
        let index = if slot == 3 { preview - 1 } else { slot };
        let interactive = if slot == 3 { 0 } else { INPUT };
        let changed = (previous ^ current) & (!INPUT | interactive);
        let mut flags = index;
        // Slots not yet applied when a synchronous callback republishes.
        if current & (RESET | (1 << (27 + slot))) != 0 || changed & (CONTROLS | INPUT) != 0 {
            flags |= 4;
        }
        if current & CONTROLS != 0 {
            flags |= 8;
        }
        if current & interactive != 0 {
            flags |= 16;
        }
        let appearance = match index {
            0 => 0xfff,
            1 => ONE_SHOT | LOOPING,
            _ => AVAILABLE | VALID,
        };
        if changed & appearance != 0 {
            flags |= 256;
        }
        if index == 2 {
            if current & AVAILABLE != 0 {
                flags |= 32;
            }
            if current & OUTPUT != 0 {
                flags |= 64;
            }
            if current & EDITABLE != 0 {
                flags |= 128;
            }
            if current & LEVEL != 0 || changed & (AVAILABLE | OUTPUT) != 0 {
                flags |= 512;
            }
            if current & SILENCE != 0 || changed & SKIP != 0 {
                flags |= 1024;
            }
            if current & TICK != 0 && changed & SKIP == 0 {
                flags |= 2048;
            }
        }
        let mut result = page(flags);
        if index == 0 && result & 1 != 0 {
            // A permanent row's grant changes its title and trailing glyph
            // leases without changing the set of rows or scroll position.
            result |= 8;
        } else if index == 1 {
            result |= (!current & (ONE_SHOT | LOOPING)) >> 7;
        }
        result
    };
    let mut result = plan(0) | (plan(1) << 8) | (plan(2) << 16);
    if preview != 0 {
        result |= plan(3) << 24;
    }
    result
}

/// Activity-local first run and subsequent Home admission. No handles, global
/// mutable state, system queries or callbacks. The host stores the low word before
/// processing commands. An effect may synchronously deliver another event: never
/// restore an earlier word after returning from a launcher or view callback.
pub mod owner {
    use super::{MIC, NOTIFICATIONS, OVERLAY, RECOVERY, STORAGE};

    // Request history is distinct from prompt attempts and live grants. Only
    // the first four history bits plus Home notification pending are persisted.
    const PENDING: i32 = 16;
    const MIC_OK: i32 = 32;
    const STORAGE_OK: i32 = 64;
    const NOTIFIED: i32 = 256;
    const REQUIRED: i32 = 1 << 12;
    const DENIED: i32 = 1 << 13;
    const FIRST_RUN: i32 = 1 << 14;
    const FINISHING: i32 = 1 << 15;
    const PAGE: i32 = 3 << 16; // 0 hidden; 1 permissions, 2 buffers, 3 audio
    const ATTACHED: i32 = 1 << 18;
    const CLOSED: i32 = 1 << 19;
    const STATE: i32 = (1 << 20) - 1;

    const BEFORE: i32 = i32::MIN;
    const OPTIONAL: i32 = 1 << 20;
    const AUDIO: i32 = 1 << 21;
    const HOME: i32 = 1 << 22;
    const INVITE: i32 = 1 << 23;
    const RECOVERED: i32 = 1 << 24;
    const PUBLISH: i32 = 1 << 25;
    const SCHEDULE: i32 = 1 << 26;
    const CANCEL: i32 = 1 << 27;
    const OFFER: i32 = 1 << 28;
    const LAUNCH: i32 = 1 << 29;
    const NOTIFICATION_CHECK: i32 = 1 << 30;

    fn set(state: i32, bit: i32, yes: bool) -> i32 {
        if yes { state | bit } else { state & !bit }
    }

    // event: low byte; Android-sampled arguments in the next byte.
    pub(super) fn transition(event: i32, state: i32) -> i32 {
        let s = state & STATE;
        let first = s & FIRST_RUN != 0;
        let arg = (event >> 8) & 255;
        let page = (s & PAGE) >> 16;
        let op = event & 255;
        if s & CLOSED != 0 {
            return s;
        }
        match op {
            0 => set(s, REQUIRED, s & (MIC_OK | STORAGE_OK) == (MIC_OK | STORAGE_OK)), // new owner
            1 => s | ATTACHED,
            2 => s | CLOSED,
            3 | 4 => { // start, resume
                let grants = (arg & 3) << 5;
                let changed = s & (MIC_OK | STORAGE_OK) != grants;
                let next = set((s & !(MIC_OK | STORAGE_OK)) | grants, REQUIRED, grants == (MIC_OK | STORAGE_OK));
                let action = match (first, op, changed) {
                    (true, 3, _) => OPTIONAL,
                    (true, _, _) => OPTIONAL | AUDIO | BEFORE,
                    (false, 3, _) => HOME,
                    (false, _, true) => HOME | INVITE,
                    _ => INVITE,
                };
                next | action | PUBLISH
            }
            5 => s & !DENIED | PUBLISH,
            6 => { // A failed commit reopens editor input; success is consumed only when resumed.
                let refresh = s & FINISHING != 0 && arg == 0;
                set(s, FINISHING, arg != 0) | PUBLISH | if refresh { AUDIO } else { 0 }
            }
            7 if first && arg == 1 => (s & !FIRST_RUN) | HOME | PUBLISH,
            8 if arg <= 3 && page != arg => {
                let mark = arg == 1 && s & (32 << OVERLAY) == 0;
                (s & !PAGE) | (arg << 16) | SCHEDULE
                    | if mark { OFFER } else { 0 }
                    | if arg != 3 { CANCEL } else { 0 }
            }
            9 => (s & !(31 << 7)) | ((arg & 31) << 7), // optional grants
            10 => set(s, 32 << OVERLAY, arg != 0),
            11 if arg <= NOTIFICATIONS => s | (1 << arg), // reserve before Android launch
            12..=15 => { // contract result; never substitute a notification reread
                let permission = op - 12;
                let allowed = arg & 1 != 0;
                let updated = set(s, 32 << permission, allowed) | PUBLISH | SCHEDULE;
                match permission {
                    MIC | STORAGE => {
                        let required = set(updated, REQUIRED, arg & 2 != 0);
                        set(required, DENIED, !first && !allowed)
                            | if !first && allowed { HOME } else { 0 }
                    }
                    RECOVERY if allowed => updated | RECOVERED,
                    NOTIFICATIONS => updated & !PENDING | if first { 0 } else { INVITE },
                    _ => updated,
                }
            }
            16 => { // Home must recheck grants independently of the last contract result.
                if arg & 3 == 3 {
                    let ready = (s | REQUIRED) & !DENIED;
                    return ready | if arg & 4 != 0 && s & (1 << NOTIFICATIONS) == 0 {
                        NOTIFICATION_CHECK
                    } else { INVITE };
                }
                let request = 1 << if arg & 1 == 0 { MIC } else { STORAGE };
                (s & !REQUIRED) | if s & request != 0 { DENIED } else { request | LAUNCH }
            }
            17 if arg == 0 => s | (1 << NOTIFICATIONS) | PENDING | LAUNCH,
            17 => s | NOTIFIED | INVITE,
            _ => s,
        }
    }

    /// Admission at action time, not at render time. Finish intentionally does
    /// not require granted permissions or an idle commit: process CAS owns it.
    pub(super) fn gates(state: i32) -> i32 {
        if state & CLOSED != 0 {
            return 0;
        }
        if state & FIRST_RUN == 0 {
            return i32::from(state & (REQUIRED | DENIED | PENDING) == REQUIRED);
        }
        let page = (state & PAGE) >> 16;
        let editable = state & FINISHING == 0;
        2 // refresh audio
            | (i32::from(page == 1) << 2)
            | (i32::from(page == 1 && state & ATTACHED != 0) << 3)
            | (i32::from(page == 3) << 4)
            | (i32::from(editable) << 5)
            | (i32::from(editable && page == 3) << 6)
    }
    /// The low word is stored before touching launchers. Gates are part of
    /// the state projection: drawing and repeated progress need no JNI.
    pub fn dispatch(state: i32, op: i32, arg: i32) -> i64 {
        let result = transition((op & 255) | ((arg & 255) << 8), state);
        let next = result & STATE;
        let mut effects = result & !STATE;
        if op == 7 && effects & HOME != 0 {
            effects |= 1 << 19;
        }
        if effects & LAUNCH != 0 {
            effects |= if op == 17 { NOTIFICATIONS } else if arg & 1 == 0 { MIC } else { STORAGE };
        }
        (i64::from(effects) << 32) | i64::from(next | (gates(next) << 20))
    }

    #[test]
    fn grant_reservation_precedes_launch_and_reentrant_result() {
        for (op, arg, permission) in [(16, 0, MIC), (16, 1, STORAGE), (17, 0, NOTIFICATIONS)] {
            let plan = dispatch(0, op, arg);
            assert_eq!((plan >> 32) as i32, LAUNCH | permission);
            assert_ne!(plan as i32 & (1 << permission), 0);
        }
        let first = dispatch(FIRST_RUN, 7, 1);
        assert_ne!((first >> 32) as i32 & (1 << 19), 0);
        assert_eq!(dispatch(first as i32, 7, 1) >> 32, 0);
    }
}

/// Three-way merge for recording defaults. Inputs are comparisons of typed
/// objects, not serialized curves; the adapter retains the exact instances.
/// Bits 0..4 select edited fields; bits 5..6 are resolved format and silence.
pub fn audio_merge(facts: i32) -> i32 {
    let has = |mask| facts & mask != 0;
    let changed = facts & 31;
    let flac = if has(1) { has(32) } else { has(64) };
    let silence = if has(2) { has(128) } else { has(256) };
    let level_valid = if has(4) { has(512) } else { has(1024) };
    let curve_conflict = has(8) && has(2048) && !has(4096 | 8192);
    if (flac && !has(16384)) || !level_valid || curve_conflict {
        return -1;
    }
    let measured = has(1 << 15);
    let decoded = has(1 << 16);
    let require_input = has(1 << 17);
    let matches_input = has(1 << 18);
    if has(16) && measured && (!decoded || (require_input && !matches_input)) {
        return -1;
    }
    if silence && has(8) && require_input && !matches_input {
        return -1;
    }
    changed | ((flac as i32) << 5) | ((silence as i32) << 6)
}

#[cfg(test)]
mod owner_tests {
    use super::owner::{gates, transition};

    #[test]
    fn home_checks_platform_grants_and_reserves_before_reentrant_results() {
        let state = |n: i32| n & 0xfffff;
        let requested = transition(16, 0);
        assert_eq!(requested, 1 | (1 << 29));
        let denied = transition(12, state(requested));
        assert_eq!(state(denied), 1 | 8192);
        assert_eq!(transition(16, denied), state(denied));
        let granted = transition(12 | (1 << 8), denied);
        // Callback true while the platform still says storage missing.
        assert_eq!(state(granted), 1 | 32);
        assert_ne!(granted & (1 << 22), 0);
        let storage = transition(16 | (1 << 8), granted);
        assert_eq!(storage, 3 | 32 | (1 << 29));
        let ready = transition(16 | (7 << 8), storage);
        assert_ne!(ready & (1 << 30), 0);
        let notification = transition(17, ready);
        assert_eq!(state(notification) & 31, 27);
        assert_eq!(gates(notification), 0);
        let refused = transition(15, notification);
        assert_eq!(state(refused) & (31 | 256), 11);
        assert_eq!(gates(refused), 1);
        assert_eq!(transition(16 | (7 << 8), refused), state(refused) | (1 << 23));
    }

    #[test]
    fn only_a_resumed_commit_can_route_home_and_closed_is_terminal() {
        let first = transition(1, 1 << 14);
        let permission = transition(8 | 256, first);
        assert_eq!(gates(permission), 2 | 4 | 8 | 32);
        let resumed = transition(4, permission);
        assert!(resumed < 0); // schedule before publishing the possibly reentrant snapshot
        assert_eq!(resumed & (1 << 26), 0);
        let audio = transition(8 | (3 << 8), resumed);
        assert_eq!(gates(audio), 2 | 16 | 32 | 64);
        let saving = transition(6 | 256, audio);
        assert_eq!(gates(saving), 2 | 16);
        let committed = transition(7 | 256, saving);
        assert_ne!(committed & (1 << 22), 0);
        assert_eq!(transition(7 | 256, committed) & (1 << 22), 0);
        let disposed = transition(2, saving);
        assert_eq!(gates(disposed), 0);
        for event in 0..18 {
            assert_eq!(transition(event | 256, disposed), disposed);
        }
    }

    #[test]
    fn audio_merge_preserves_latest_unedited_values_and_rejects_conflicts() {
        let normal = 1024 | 16384;
        assert_eq!(super::audio_merge(normal | 64 | 256), 32 | 64);
        assert_eq!(super::audio_merge(normal | 64 | 256 | 1 | 2), 3);
        assert_eq!(super::audio_merge(1024 | 1 | 32), -1);
        assert_eq!(super::audio_merge(normal | 8 | 2048), -1);
        assert_eq!(super::audio_merge(normal | 8 | 2048 | 4096), 8);
        assert_eq!(super::audio_merge(normal | 8 | 2048 | 8192), 8);
        assert_eq!(super::audio_merge(normal | 8 | 256 | (1 << 17)), -1);
        assert_eq!(super::audio_merge(normal | 16 | (1 << 15)), -1);
        assert_eq!(super::audio_merge(normal | 16), 16);
    }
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
    fn every_permission_transition_reconciles_retained_and_preview_text() {
        for bits in 0..=0xfff {
            let old = bits | INPUT | CONTROLS;
            let shown = old | (1 << 25);
            assert_eq!(retained_pages(old, shown) & 0x1f1f1f1f, 0);
            for bit in 0..12 {
                let frame = retained_pages(old, shown ^ (1 << bit));
                assert_eq!(frame & 0x1f1f1f1f, 0x19000009);
                assert_eq!(frame & 0x808080, 0x808080);
                assert!(frame >= 0); // preview never accepts actions
            }
        }
    }

    #[test]
    fn retained_controls_follow_live_values_and_never_dispatch_from_preview() {
        for buttons in [0, ONE_SHOT, LOOPING, ONE_SHOT | LOOPING] {
            let old = INPUT | CONTROLS;
            let now = old | buttons | (2 << 25);
            let frame = retained_pages(old, now);
            let next = ((!buttons >> 7) & 96) as u8;
            assert_eq!((frame >> 8) as u8 & 224, next | 128);
            assert_eq!((frame >> 24) as u8 & 224, next);
            assert_eq!(retained_pages(now, now ^ INPUT) & 0x1f1f1f1f, 0x001f1119);
            assert_eq!(retained_pages(now, now ^ CONTROLS) & 0x1f1f1f1f, 0x110f0109);
            assert_eq!(retained_pages(now, now ^ CONTROLS) & 0x808080, 0);
        }
    }

    #[test]
    fn reentrant_bind_resets_only_unapplied_slots() {
        let now = CONTROLS | (1 << 25);
        for (pending, work) in [(14, 0x191f1100), (12, 0x191f0000), (8, 0x19000000), (0, 0)] {
            assert_eq!(
                retained_pages(now, now | (pending << 27)) & 0x1f1f1f1f,
                work
            );
        }
    }

    #[test]
    fn retained_audio_keeps_progress_live_and_rebuilds_only_impacted_rows() {
        let base = CONTROLS | INPUT | EDITABLE | OUTPUT;
        let audio = |change| (retained_pages(base, base ^ change) >> 16) as u8;
        assert_eq!(audio(0), 224);
        assert_eq!(audio(LEVEL), 234);
        assert_eq!(audio(AVAILABLE), 235);
        assert_eq!(audio(OUTPUT), 202);
        assert_eq!(audio(VALID), 233);
        assert_eq!(audio(SILENCE | TICK), 228);
        assert_eq!(audio(SILENCE | TICK | SKIP), 236);
        assert_eq!(audio(SILENCE | EDITABLE), 172);
        assert_eq!(audio(RESET | SILENCE | TICK), 239);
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

/// One first-run draft/back transaction plan per input or replacement.
/// Android retains Bundle values, actual curve/location objects and pager Jobs.
pub mod draft {
    const RESTORE: i32 = 0;
    const REFRESH: i32 = 1;
    const EDIT: i32 = 2;
    const ATTACH: i32 = 3;
    const BACK: i32 = 4;

    fn bit(value: bool, offset: u32) -> i32 {
        (value as i32) << offset
    }

    fn valid_level(level: i32) -> bool {
        (0..=8).contains(&level)
    }

    pub fn plan(event: i32, a: i32, b: i32, c: i32, facts: i32) -> i64 {
        let has = |at| (facts & (1_i32 << at)) != 0;
        match event {
            RESTORE => {
                // Six interop bits: two buffer switches, original output/silence,
                // current output/silence. Old records may omit each bit separately.
                let initial = (a & 15) | ((a & 12) << 2) | bit(a & 2 == 0, 0);
                let received = (a >> 6) & 63;
                let saved = (a >> 12) & 63;
                i64::from((initial & !received) | (received & saved)
                    | bit(valid_level(b), 6) | bit(valid_level(c), 7))
            }
            REFRESH => {
                let output = has(0) == has(1);
                let silence = has(3) == has(4);
                let level = has(6) && a == b;
                let curve = has(7);
                let histogram = has(8);
                // Effective config adopts skip-silence separately. A stored
                // curve's enabled bit cannot invalidate the rendered draft.
                let changed = has(11)
                    || (output && has(0) != has(2))
                    || (silence && has(3) != has(5))
                    || (level && a != c)
                    || (curve && !has(9))
                    || (histogram && !has(10));
                i64::from(bit(output, 0) | bit(silence, 1) | bit(level, 2) |
                    bit(curve, 3) | bit(histogram, 4) | bit(changed, 5))
            }
            EDIT => i64::from(has(0) && match a {
                0 | 1 | 3 => true,
                2 => b == 0 || has(2),
                4 => has(1) && valid_level(b),
                5 => has(1),
                _ => false,
            }),
            // 0: cancel late attachment, 1: replace in place, 2: move first
            // attachment to its arrival-order position among multiple owners.
            ATTACH if !has(0) || has(1) => 0,
            ATTACH if has(2) && !has(3) => 2,
            ATTACH => 1,
            BACK => {
                let source = a.max(0);
                (i64::from(source) << 32) | i64::from((source - 1).max(0))
            }
            _ => -1,
        }
    }
}

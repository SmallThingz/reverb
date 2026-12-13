//! Redraw scope and presentation-only reopen intent. Android supplies immutable
//! identity/equality changes, never row identifiers, paths or playback handles.
const FIRST: i32 = 1;
const CATALOG: i32 = 2;
const SELECTION: i32 = 4;
const BLOCKED: i32 = 8;
const SELECTING: i32 = 16;
const ACTIVE: i32 = 32;
const INFO: i32 = 64;
const RENAME: i32 = 128;
const EXPANDED: i32 = 256;
const OWNER: i32 = 512;
const TRIM: i32 = 1024;
const WAVEFORM: i32 = 2048;
const PLAYING: i32 = 4096;

/// Low bits: rebuild catalog, update all visible rows, advance binding revision.
/// Higher bits select which old/new identity pairs must be invalidated. A
/// playback-only transition must not advance the revision of every holder.
pub fn delta(changes: i32) -> i32 {
    let first = changes & FIRST != 0;
    let binding = changes & (WAVEFORM - 1) != 0;
    let all = changes & (FIRST | SELECTING | ACTIVE | INFO | RENAME) != 0;
    let mut work = i32::from(changes & CATALOG != 0)
        | (i32::from(all) << 1)
        | (i32::from(binding) << 2)
        | (i32::from(changes & INFO != 0) << 7)
        | (i32::from(changes & RENAME != 0) << 8)
        | (i32::from(changes & PLAYING != 0) << 9);
    if !first {
        work |= ((changes & (SELECTION | BLOCKED)) << 1)
            | (i32::from(changes & (EXPANDED | OWNER | WAVEFORM) != 0) << 5)
            | (i32::from(changes & TRIM != 0) << 6);
    }
    work
}

/// 0 wait without scanning, 1 retire, 2 cheap catalog lookup, 3 final lookup.
/// A successful lookup is not permission to start playback or seek.
pub fn reopen(facts: i32) -> i32 {
    if facts & 1 == 0 {
        return 0;
    }
    // Playback, source identity, generation and transport intent must all
    // match. Existing row, rename, info, menu, selection or trim wins.
    if facts & 0x7ff != 31 {
        return 1;
    }
    if facts & 4096 != 0 {
        3
    } else if facts & 2048 != 0 {
        0
    } else {
        2
    }
}

/// Plan retained Library work after a Main shell update. An unchanged shell
/// must not synthesize a second publication or interfere with a queued one.
/// A transient editor/player or outstanding reveal still needs reconciliation.
pub fn host(facts: i32) -> i32 {
    let was_active = facts & 1 != 0;
    let active = facts & 2 != 0;
    if was_active == active && facts & 0xfc == 0 {
        return 0;
    }
    let cancel_reveal = !active;
    let reset_scroll = active && !was_active;
    4 | i32::from(cancel_reveal) | (i32::from(reset_scroll) << 1) | (facts & 24)
}

/// Presentation of one bound holder. Info wins modal precedence while the
/// old rename or player is being detached. Only the automatic player needs
/// fresh waveform proof; collapsing leases immediately lose preview access.
pub fn binding(facts: i32) -> i32 {
    let info = facts & 3 == 3;
    let rename = facts & 12 == 12;
    let hidden = if facts & 1 != 0 {
        !info
    } else {
        facts & 4 != 0 && !rename
    };
    let player = facts & 16 != 0;
    let expanded = info || player;
    let enabled = facts & 32 == 0 && !rename && !hidden;
    let waveform = !player || facts & 64 != 0;
    let preview = expanded && facts & 128 != 0;
    let next = i32::from(info)
        | (i32::from(rename) << 1)
        | (i32::from(hidden) << 2)
        | (i32::from(expanded) << 3)
        | (i32::from(enabled) << 4)
        | (i32::from(waveform) << 5)
        | (i32::from(preview) << 6)
        | ((facts & 256) >> 1);
    if facts & 512 == 0 {
        return next;
    }

    // Fold holder lifetime into the existing bound-row decision, never into a
    // catalog scan. Old work flags must not become part of presentation equality.
    let previous = (facts >> 16) & 255;
    let same_format = facts & 1024 != 0;
    let same_revision = facts & 2048 != 0;
    let same_playing = facts & 4096 != 0;
    if same_format && same_revision && same_playing && previous == next {
        return next | 256;
    }
    let same_recording = facts & 8192 != 0;
    let same_key = facts & 16384 != 0;
    let has_lease = facts & 32768 != 0;
    // Collapse keeps its exit animation. Only an expanded switch between Info
    // and Player replaces the lease. A key change retires the entire holder.
    let replace = same_key && has_lease && expanded && (previous ^ next) & 1 != 0;
    next | (i32::from(same_format && same_recording) << 9)
        | (i32::from(!same_key) << 10)
        | (i32::from(same_key && !same_recording) << 11)
        | (i32::from(replace) << 12)
}

/// Catalog lookups are ephemeral. Avoid an index for a bounded number of
/// owners; index only requested IDs for sparse multiselect, all IDs for
/// dense selections. Packed counts saturate at 65,535; only cost changes.
pub fn lookup(counts: i32) -> i32 {
    let rows = (counts as u32) >> 16;
    let owners = counts as u32 & 0xffff;
    if rows == 0 || owners <= 2 {
        0
    } else if owners * 2 < rows {
        1
    } else {
        2
    }
}

/// Retained Library catalog lifecycle. UI-thread generation checks, owner
/// cancellation and the actual frame/IO effects stay on Android. Catalog-only
/// refreshes never mint waveform proof or resolve a deferred playback restore.
pub fn catalog(word: i32) -> i32 {
    // Keep the three publication facts in their existing wire positions.
    const LOADED: i32 = 1;
    const SPINNER: i32 = 2;
    const FAILED: i32 = 4;
    const READY: i32 = 8;
    const DEFERRED: i32 = 16;
    const RESTORE: i32 = 32;
    const SETTLED: i32 = 64;
    const WAVEFORM: i32 = 256;
    const PUBLISH: i32 = 512;
    const PREFIX: i32 = 1024;
    const YES: i32 = 2048;
    let old = word & 511;
    let event = word >> 9;
    let opening = event & 16 != 0;
    let automatic = event & 32 != 0;
    let next = match event & 15 {
        0 => old & !(RESTORE | WAVEFORM), // deactivating
        1 => old & !(RESTORE | WAVEFORM | SETTLED), // fresh opening
        2 => old & !LOADED, // parent metadata changed
        3 => old & !(LOADED | FAILED | READY | DEFERRED), // hidden, spinner retires separately
        4 => old | RESTORE | PUBLISH, // local catalog read finished
        5 => (old & !DEFERRED) | READY | if old & DEFERRED != 0 { YES } else { 0 },
        6 | 7 if old & READY != 0 => old | YES, // submit to the existing generation owner
        7 => old | SPINNER | DEFERRED, // first-frame delay, coalesce pulls
        8 => old | SPINNER,
        9 => old & !SPINNER,
        10 => old & !FAILED, // admitted scan
        11 => old | SETTLED | LOADED | WAVEFORM | if opening || automatic { PUBLISH } else { 0 },
        12 => (old & !LOADED) | SETTLED | FAILED | if opening { PUBLISH } else { 0 },
        13 => (old & !FAILED) | LOADED, // independent catalog result
        14 => (old & !LOADED) | FAILED,
        _ => old,
    };
    let changed = old ^ next;
    next | if changed & (LOADED | SPINNER | FAILED) != 0 { PUBLISH } else { 0 }
        | if changed & FAILED != 0 { PREFIX } else { 0 }
}

/// A visible catalog is not "ready" until the jobs have also loaded.
/// A process prompt blocks the trash button but must not block waveform
/// proof or make an unopened player visible.
pub fn publication(facts: i32) -> i32 {
    let loaded = facts & 3 == 3;
    let failed = facts & 12 != 0;
    let trash = facts & 112 == 16;
    let waveform = facts & 384 != 128;
    i32::from(loaded)
        | (i32::from(failed) << 1)
        | (i32::from(trash) << 2)
        | (i32::from(waveform) << 3)
}

/// Optimistic UI ownership only. The adapter supplies exact revision equality
/// (or pending rows on handoff), never a recording, permission or receipt.
/// An empty refresh can revoke an open notice, not a physical owner.
pub fn undo(word: i32) -> i32 {
    const IDLE: i32 = 0;
    const OPEN: i32 = 1;
    const FOREGROUND: i32 = 2;
    const BACKGROUND: i32 = 3;
    let exact = word & 4 != 0;
    let leaving_during_check = word & 24 == 24;
    match (word >> 5, word & 3) {
        (0, IDLE | OPEN) => OPEN,                            // extend
        (1, OPEN) if exact => FOREGROUND,                    // deadline
        (2, OPEN) if exact && !leaving_during_check => IDLE, // Undo
        (3, IDLE | OPEN) if exact => BACKGROUND,             // pending on stop
        (4, BACKGROUND) if exact => IDLE,                    // receipt settled
        (5, OPEN) | (6, FOREGROUND) => IDLE,                 // empty / finished
        _ => -1,
    }
}

/// Notification open and Library share use the same one-shot handoff. The
/// low byte is a per-request token, the next byte an input Event or output
/// effect. A foreground check can reenter: only a still-held request may open.
pub fn open_delivery(word: i32) -> i32 {
    const NEW: i32 = 0;
    const READY: i32 = 1;
    const FAILED: i32 = 2;
    const RETIRED: i32 = 3;
    const SILENT: i32 = 4;
    const DONE: i32 = 5;
    let phase = word & 255;
    match (word >> 8, phase) {
        (0, NEW) => READY | 0x100,   // retain payload, check foreground
        (1, NEW) => FAILED | 0x100,  // retain original failure, check foreground
        (2, READY | FAILED) => phase | 0x100,
        (3, NEW) => RETIRED,
        (4, NEW) => SILENT,
        (1, RETIRED) | (3, FAILED) => DONE | 0x400, // report without navigating
        (0, RETIRED | SILENT) | (1, SILENT) | (3, READY) | (4, READY | FAILED) => DONE | 0x500,
        (5, READY) => DONE | 0x200,  // launch verified Intent
        (5, FAILED) => DONE | 0x300, // visible failure with passive fallback
        _ => phase,                  // duplicate completion, late grant, repeated retirement
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn catalog_defers_one_spinner_until_frame_then_retains_proof_until_hide() {
        let step = |state, event| catalog((state & 511) | (event << 9));
        let pull = step(0, 7);
        assert_eq!(pull, 2 | 16 | 512);
        assert_eq!(step(pull, 6), 2 | 16);
        let first = step(pull, 5);
        assert_eq!(first, 2 | 8 | 2048);
        assert_eq!(step(first, 5), 2 | 8);
        assert_eq!(step(first, 6), 2 | 8 | 2048);
        let scanned = step(first, 11);
        assert_eq!(scanned, 1 | 2 | 8 | 64 | 256 | 512);
        assert_eq!(step(scanned, 11), scanned & 511);
        assert_eq!(step(scanned, 11 | 32), scanned);
        let error = step(scanned, 12);
        assert_eq!(error, 2 | 4 | 8 | 64 | 256 | 512 | 1024);
        assert_eq!(step(error, 12 | 32), error & 511);
        assert_eq!(step(error, 12 | 16), (error & 511) | 512);
        let hidden = step(step(error, 0), 3);
        assert_eq!(hidden, 2 | 64 | 512 | 1024);
        let reopened = step(step(hidden, 9), 1);
        assert_eq!(reopened, 0);
        assert_eq!(step(reopened, 13), 1 | 512);
        assert_eq!(step(reopened, 4), 32 | 512);
    }

    #[test]
    fn only_a_matching_owner_can_end_a_window() {
        for facts in 0..32 {
            let phase = facts & 3;
            let current = facts & 4 != 0;
            let held = facts & 8 != 0 && facts & 16 != 0;
            let expected = [
                (phase < 2, 1),
                (phase == 1 && current, 2),
                (phase == 1 && current && !held, 0),
                (phase < 2 && current, 3),
                (phase == 3 && current, 0),
                (phase == 1, 0),
                (phase == 2, 0),
                (false, 0),
            ];
            for (event, (accepted, next)) in expected.into_iter().enumerate() {
                let word = (event as i32) << 5 | facts;
                assert_eq!(undo(word), if accepted { next } else { -1 });
            }
        }
    }

    #[test]
    fn no_catalog_sized_lookup_for_a_sparse_selection() {
        assert_eq!(lookup(512 << 16), 0);
        assert_eq!(lookup(512 << 16 | 2), 0);
        assert_eq!(lookup(512 << 16 | 3), 1);
        assert_eq!(lookup(512 << 16 | 256), 2);
        assert_eq!(lookup(-1), 2);
        assert_eq!(lookup(-65536 | 1024), 1);
    }

    #[test]
    fn playback_proof_is_independent_of_catalog_readiness_and_consent() {
        for facts in 0..512 {
            let plan = publication(facts);
            assert_eq!(plan & 1 != 0, facts & 1 != 0 && facts & 2 != 0);
            assert_eq!(plan & 2 != 0, facts & 4 != 0 || facts & 8 != 0);
            assert_eq!(plan & 4 != 0, facts & 16 != 0 && facts & 96 == 0);
            assert_eq!(plan & 8 != 0, facts & 128 == 0 || facts & 256 != 0);
        }
    }

    #[test]
    fn modal_actions_preview_and_waveform_proof_have_separate_lifetimes() {
        assert_eq!(binding(0), 16 | 32);
        assert_eq!(binding(3 | 128), 1 | 8 | 16 | 32 | 64);
        assert_eq!(binding(12 | 128), 2 | 32);
        assert_eq!(binding(1 | 12), 2 | 4 | 32);
        assert_eq!(binding(16 | 128 | 256), 8 | 16 | 64 | 128);
        assert_eq!(binding(16 | 32 | 64), 8 | 32);
        assert_eq!(binding(128 | 256), 16 | 32 | 128);
    }

    #[test]
    fn holder_replaces_modal_role_but_keeps_exiting_animation() {
        let player = binding(16);
        let held = (player << 16) | 512 | 8192 | 16384 | 32768;
        assert_eq!(binding(held | 3), binding(3) | 4096);
        assert_eq!(binding(held), binding(0));
        assert_eq!(binding((held & !16384) | 3), binding(3) | 1024);
        assert_eq!(binding((held & !8192) | 3), binding(3) | 2048 | 4096);
        assert_eq!(binding(held | 16 | 1024 | 2048 | 4096), player | 256);
    }

    #[test]
    fn retained_library_only_republishes_when_needed() {
        assert_eq!(host(0), 0);
        assert_eq!(host(3), 0);
        assert_eq!(host(1), 5);
        assert_eq!(host(2), 6);
        for reason in [4, 8, 16, 32, 64, 128] {
            let work = 4 | (reason & 24);
            assert_eq!(host(3 | reason), work);
            assert_eq!(host(reason), work | 1);
            assert_eq!(host(2 | reason), work | 2);
        }
    }

    #[test]
    fn first_bind_and_metadata_do_not_scan_rows() {
        assert_eq!(delta(0), 0);
        assert_eq!(delta(FIRST | CATALOG | SELECTION | BLOCKED), 7);
        assert_eq!(delta(CATALOG), 5);
        assert_eq!(delta(OWNER), 4 | 32);
        assert_eq!(delta(WAVEFORM | PLAYING), 32 | 512);
        assert_eq!(delta(INFO | RENAME), 2 | 4 | 128 | 256);
        assert_eq!(delta(SELECTING | BLOCKED | SELECTION), 2 | 4 | 8 | 16);
    }

    #[test]
    fn restore_cannot_override_a_newer_ui_or_transport_intent() {
        assert_eq!(reopen(31), 2);
        assert_eq!(reopen(31 | 2048), 0);
        assert_eq!(reopen(31 | 2048 | 4096), 3);
        for bit in 1..11 {
            assert_eq!(reopen((31 ^ (1 << bit)) | 4096), 1);
        }
        assert_eq!(reopen(30 | 4096), 0);
    }
}

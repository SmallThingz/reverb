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
    i32::from(info)
        | (i32::from(rename) << 1)
        | (i32::from(hidden) << 2)
        | (i32::from(expanded) << 3)
        | (i32::from(enabled) << 4)
        | (i32::from(waveform) << 5)
        | (i32::from(preview) << 6)
        | ((facts & 256) >> 1)
}

#[cfg(test)]
mod tests {
    use super::*;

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

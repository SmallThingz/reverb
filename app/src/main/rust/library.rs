//! Scalar-only UI ABI. The JVM owns row identities and executes the returned action.
use reverb_ui::{Action::*, Gesture::*, Row};

#[no_mangle]
pub extern "C" fn reverb_library_route(gesture: i32, flags: i32) -> i32 {
    let gesture = match gesture {
        0 => Tap,
        1 => LeadingHold,
        2 => Hold,
        3 => SelectFromMenu,
        _ => return 0,
    };
    if flags & !127 != 0 {
        return 0;
    }
    let row = Row {
        saving_trim: flags & 1 != 0,
        renaming: flags & 2 != 0,
        info_open: flags & 4 != 0,
        pending_save: flags & 8 != 0,
        locally_busy: flags & 16 != 0,
        selecting: flags & 32 != 0,
        expanded: flags & 64 != 0,
    };
    // Stable wire values, never rely on the Rust discriminant.
    match row.route(gesture) {
        Ignore => 0,
        DismissInfo => 1,
        OpenMenu => 2,
        CloseMenuExpand => 3,
        CloseMenuCollapse => 4,
        CloseMenuToggle => 5,
        Toggle => 6,
        CloseMenuCollapseToggle => 7,
        CloseMenuCollapseSelect => 8,
    }
}

use reverb_ui::{Position, Request};

// Android keeps the request's identity and lifetime. No global state or native
// handles. A keyed lookup is resolved just before this call, never at enqueue.
#[no_mangle]
pub extern "C" fn reverb_library_placement(count: i32, keyed: i32, index: i32) -> i32 {
    let mut request = if keyed != 0 {
        Request::Reveal(())
    } else {
        // Only the index affects clamping. Return KEEP to reuse the exact saved
        // pair (including its offset) unless placement requires a new anchor.
        Request::Restore(Position { index: index.max(0) as usize, offset: 0 })
    };
    match request.placement(count.max(0) as usize, Some(|_: &()| usize::try_from(index).ok())) {
        None if matches!(request, Request::Idle) => -1, // expired
        None => -2, // empty, wait
        Some(p) if keyed == 0 && p.index == index.max(0) as usize => -3, // keep
        Some(p) => p.index as i32, // new anchor, zero offset
    }
}

// Return the original two signed JVM words, without allocating arrays on save.
#[no_mangle]
pub extern "C" fn reverb_library_save(
    keyed: i32, index: i32, offset: i32, actual_index: i32, actual_offset: i32,
) -> i64 {
    let position = |index: i32, offset| Position { index: index as u32 as usize, offset };
    let request = if keyed != 0 {
        Request::Reveal(())
    } else {
        Request::Restore(position(index, offset))
    };
    let saved = request.save(Some(position(actual_index, actual_offset)));
    ((saved.index as i64) << 32) | i64::from(saved.offset as u32)
}

// Only identity comparisons cross the boundary, not recording ids or playback tokens.
#[no_mangle]
pub extern "C" fn reverb_library_reveal(begin: u8, matches: u8, current: u8, suppressed: u8) -> i32 {
    use reverb_ui::RevealAction::{self, *};
    let action = if begin != 0 {
        RevealAction::begin(matches != 0, suppressed != 0)
    } else {
        RevealAction::complete(matches != 0, current != 0, suppressed != 0)
    };
    match action {
        Reuse | Stale => 0,
        Start => 1,
        StartSuppressed => 2,
        Retire => 3,
        Accept => 4,
    }
}

#[no_mangle]
pub extern "C" fn reverb_main_navigate(state: i64, event: i32, target: i32, a: f32, b: f32) -> i64 {
    reverb_ui::main_screen::navigate(state, event, target, a, b)
}

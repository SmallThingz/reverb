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

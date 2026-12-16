//! Scalar-only UI ABI. The JVM owns row identities and executes the returned action.
use reverb_ui::{library_controller, Action::*};

// Android Settings has two subscriptions with different lifetimes. Only the
// panel key survives an event; connection identity and the Job stay in Android.
// Keys 0..3 = active | saving << 1. STOP suspends the service, not a pending
// read. A failed bind retries on START or a fresh acquisition, never an edit.
fn settings_subscriptions(word: i32) -> i32 {
    const CLOSE: i32 = 4;
    const START: i32 = 5;
    const STOP: i32 = 6;
    const RELEASE: i32 = 8;
    const BIND: i32 = 16;
    const END_READ: i32 = 32;
    const BEGIN_READ: i32 = 64;

    let old = word & 7;
    let event = (word >> 3) & 7;
    let started = word & 64 != 0;
    let bound = word & 128 != 0;
    if old >= CLOSE || old == event || event > STOP {
        return old;
    }
    let next = if event < START { event } else { old };
    let service = if event == STOP || next == 0 || next == CLOSE {
        if bound {
            RELEASE
        } else {
            0
        }
    } else if !bound && started && (old == 0 || event == START) {
        BIND
    } else {
        0
    };
    let read = match (old, next) {
        (1, 1) => 0,
        (1, _) => END_READ,
        (_, 1) => BEGIN_READ,
        _ => 0,
    };
    next | service | read
}

#[no_mangle]
pub extern "C" fn reverb_library_route(gesture: i32, flags: i32) -> i32 {
    if gesture & !255 == 0x4c49_0000 {
        return reverb_ui::library_info::lease(gesture & 255, flags);
    }
    if gesture == 0x4143_0000 {
        return reverb_ui::layers::activity(flags);
    }
    if gesture == 0x484f_0000 {
        return reverb_ui::home::poses();
    }
    if gesture == 0x484f_0004 {
        return reverb_ui::home::lease_actions();
    }
    if gesture == 0x484f_0002 {
        return reverb_ui::home::clock(flags);
    }
    if gesture & !255 == 0x484f_0100 {
        return reverb_ui::home::control(gesture & 255, flags);
    }
    if gesture == 0x484f_0001 {
        return reverb_ui::home::surface(flags);
    }
    if gesture & !255 == 0x4c52_0100 {
        return reverb_ui::recording_rename::editor(gesture & 255, flags);
    }
    if gesture == 0x4c53_0001 {
        return reverb_ui::library_rows::delta(flags);
    }
    if gesture == 0x4c53_0002 {
        return reverb_ui::library_rows::reopen(flags);
    }
    if gesture == 0x4c53_0003 {
        return reverb_ui::library_rows::host(flags);
    }
    if gesture == 0x4c53_0005 {
        return reverb_ui::library_rows::lookup(flags);
    }
    if gesture == 0x4c53_0006 {
        return reverb_ui::library_rows::publication(flags);
    }
    if gesture == 0x4c53_0009 {
        return reverb_ui::library_rows::catalog(flags);
    }
    if gesture == 0x4c53_0008 {
        return reverb_ui::library_rows::open_delivery(flags);
    }
    if gesture == 0x4c53_0007 {
        return reverb_ui::library_rows::undo(flags);
    }
    if gesture == 0x4c53_0004 {
        return reverb_ui::library_rows::binding(flags);
    }
    if gesture == 0x4c53_0000 {
        return reverb_ui::library_chrome::pending(flags);
    }
    if gesture == 0x504c_0003 {
        return reverb_ui::seek::binding(flags);
    }
    if gesture == 0x504c_0002 {
        return reverb_ui::seek::source(flags);
    }
    if gesture == 0x504c_0001 {
        return reverb_ui::seek::controls(flags);
    }
    if gesture == 0x504c_0000 {
        return reverb_ui::seek::player(flags);
    }
    if gesture == 0x4f42_0000 {
        return reverb_ui::onboarding::audio_merge(flags);
    }
    if (0x5354_0006..=0x5354_0011).contains(&gesture) {
        return reverb_ui::settings::preferences(gesture & 255, flags);
    }
    if gesture & !255 == 0x5355_0000 {
        return reverb_ui::settings::restart(gesture & 255, flags);
    }
    if gesture == 0x4f43_0002 {
        return reverb_ui::onboarding::footer(flags);
    }
    if gesture == 0x4f43_0001 {
        return reverb_ui::onboarding::page(flags);
    }
    if gesture == 0x4f43_0000 {
        return reverb_ui::onboarding::chrome(flags);
    }
    if gesture & !255 == 0x4f50_0000 {
        return reverb_ui::onboarding::advance(gesture & 255, flags);
    }
    if gesture & !255 == 0x5354_0100 {
        return reverb_ui::calibration::editor(gesture & 255, flags);
    }
    if gesture == 0x5354_0002 {
        return reverb_ui::settings::actions(flags);
    }
    if gesture == 0x5354_0003 {
        return reverb_ui::settings::picker(flags);
    }
    if gesture == 0x5354_0004 {
        return reverb_ui::settings::reconcile(flags);
    }
    if gesture == 0x5354_0005 {
        return settings_subscriptions(flags);
    }
    if gesture == 0x5354_0001 {
        return reverb_ui::settings::sections(flags);
    }
    if gesture == 0x5354_0000 {
        return reverb_ui::settings_chrome(flags);
    }
    if gesture == 0x4c4d_0000 {
        return reverb_ui::recording_menu::project(flags);
    }
    // Tagged chrome query: low 11 bits are presentation facts; the other word is the count.
    if gesture & !0x7ff == 0x4c43_0000 {
        return reverb_ui::library_chrome::project(flags, gesture & 0x7ff);
    }
    if gesture & !255 == 0x4c42_0000 {
        return library_controller::route(gesture & 255, flags);
    }
    if flags & !127 != 0 {
        return 0;
    }
    // Stable wire values, never rely on the Rust discriminant.
    match library_controller::gesture(gesture, flags) {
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
    if event == 0x4c59_0000 { return reverb_ui::layers::project(target); }
    if event == 0x4c59_0001 { return i64::from(reverb_ui::main_screen::surfaces(state, target)); }
    if event == 0x4c59_0002 { return reverb_ui::main_screen::shell(state, target); }
    reverb_ui::main_screen::navigate(state, event, target, a, b)
}

// A zero result declines an edit. Valid durations and unit divisors are positive.
#[no_mangle]
pub extern "C" fn reverb_settings_duration(event: i32, value: i32, maximum: i32, flags: i32) -> i32 {
    use reverb_ui::duration::{unit, Edit, Wheel};
    let event = match event {
        0 => Edit::Set,
        1 => Edit::Forward,
        -1 => Edit::Backward,
        2 => Edit::Settle,
        3 => return unit(value).unwrap_or(0),
        0x5154_0000 => return reverb_ui::quick_tiles::section(value, maximum, flags),
        0x5154_0001 => return reverb_ui::quick_tiles::editor(value, maximum, flags),
        _ => return 0,
    };
    let wheel = Wheel {
        tile: flags & 1 != 0,
        enabled: flags & 2 != 0,
        live_owner: flags & 4 != 0,
        interacting: flags & 8 != 0,
        same_gesture: flags & 16 != 0,
    };
    wheel.edit(event, value, maximum).unwrap_or(0)
}

#[no_mangle]
pub extern "C" fn reverb_settings_draft(state: i32, event: i32, dirty: u8, edited: u8, output_changed: u8) -> i32 {
    reverb_ui::settings::transition(state, event, dirty != 0, edited != 0, output_changed != 0)
}

// Catalog refresh is shared by Library and Settings Move availability. The
// dispatcher keeps opaque suspend callbacks and destination identities; this
// owner decides replacement, admission, spinner handoff and retirement.
const fn refresh_plan(event: usize, facts: u8) -> u8 {
    let first = facts & 1 != 0;
    let second = facts & 2 != 0;
    let third = facts & 4 != 0;
    match event {
        // Rejected, replace pending, or replace and acquire the single drain.
        0 => if !first { 0 } else if second { 1 } else { 2 },
        // Start the pending callback only after checking cancellation and visibility.
        1 => (first && second) as u8,
        // Spinner effects: advance generation, publish true, publish false.
        2 => 1 | ((first as u8) << 1),
        3 => 1 | 4,
        4 => if first { 4 } else { 0 },
        // Move availability: ACTIVE=1, CLOSED=2, REPLACE_OR_PUBLISH=4.
        // Equal target/revision only deduplicates within the active lifetime.
        5 => if second || (first && third) { 0 } else { 1 | 4 },
        6 => if second || third { 2 } else { 4 },
        7 => (first && !second && third) as u8,
        _ => 0,
    }
}

pub(crate) const REFRESH_PLANS: [u8; 64] = {
    let mut plans = [0; 64];
    let mut n = 0;
    while n < plans.len() {
        plans[n] = refresh_plan(n / 8, (n % 8) as u8);
        n += 1;
    }
    plans
};

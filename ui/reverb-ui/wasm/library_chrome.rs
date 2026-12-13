//! UI-only smoke fixture. Link only reverb-ui, never the Android DSO or recorder.
#![no_std]
#![no_main]

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    core::arch::wasm32::unreachable()
}

/// Exact same model as Android. The host localizes the stable label tokens.
#[no_mangle]
pub extern "C" fn library_chrome(count: i32, facts: i32) -> i32 {
    reverb_ui::library_chrome::project(count, facts)
}

#[no_mangle]
pub extern "C" fn library_pending(facts: i32) -> i32 {
    reverb_ui::library_chrome::pending(facts)
}

#[no_mangle]
pub extern "C" fn library_progress(previous: f32, sample: f32, facts: i32) -> i64 {
    reverb_ui::library_chrome::progress(previous, sample, facts)
}

/// Presentation only. No pointer, recording identity or callback is supplied.
#[no_mangle]
pub extern "C" fn recording_menu(facts: i32) -> i32 {
    reverb_ui::recording_menu::project(facts)
}

#[no_mangle]
pub extern "C" fn settings_actions(facts: i32) -> i32 {
    reverb_ui::settings::actions(facts)
}

#[no_mangle]
pub extern "C" fn settings_picker(facts: i32) -> i32 {
    reverb_ui::settings::picker(facts)
}

#[no_mangle]
pub extern "C" fn settings_reconcile(facts: i32) -> i32 {
    reverb_ui::settings::reconcile(facts)
}

#[no_mangle]
pub extern "C" fn settings_sections(facts: i32) -> i32 {
    reverb_ui::settings::sections(facts)
}

#[no_mangle]
pub extern "C" fn settings_chrome(facts: i32) -> i32 {
    reverb_ui::settings_chrome(facts)
}

/// Synthetic presentation facts only. No permission requests or event dispatch.
#[no_mangle]
pub extern "C" fn onboarding_page(facts: i32) -> i32 {
    reverb_ui::onboarding::page(facts)
}

#[no_mangle]
pub extern "C" fn onboarding_chrome(facts: i32) -> i32 {
    reverb_ui::onboarding::chrome(facts)
}

#[no_mangle]
pub extern "C" fn tile_section(count: i32, limit: i32, facts: i32) -> i32 {
    reverb_ui::quick_tiles::section(count, limit, facts)
}

#[no_mangle]
pub extern "C" fn tile_editor(seconds: i32, maximum: i32, facts: i32) -> i32 {
    reverb_ui::quick_tiles::editor(seconds, maximum, facts)
}

#[no_mangle]
pub extern "C" fn touch_axis(start: f32, end: f32, extent: f32, minimum: f32, outside: i32) -> i64 {
    reverb_ui::layout::touch_axis(start, end, extent, minimum, outside != 0)
}

#[no_mangle]
pub extern "C" fn layout(
    slot: i32, width: i32, height: i32, density: f32,
    left: i32, top: i32, right: i32, bottom: i32,
    reserved: i32, child_width: i32, child_height: i32,
) -> i64 {
    reverb_ui::layout::Frame { width, height, density, left, top, right, bottom }
        .slot(slot, reserved, child_width, child_height)
}

#[no_mangle]
pub extern "C" fn drag(event: i32, state: i64, flags: i32, a: f32, b: f32) -> i64 {
    reverb_ui::gesture::step(event, state, flags, a, b)
}

#[no_mangle]
pub extern "C" fn activity(facts: i32) -> i32 {
    reverb_ui::layers::activity(facts)
}

#[no_mangle]
pub extern "C" fn main_layers(facts: i32) -> i64 {
    reverb_ui::layers::project(facts)
}

/// Synthetic waveform state only. No audio or playback APIs.
#[no_mangle]
pub extern "C" fn seek(op: i32, duration: i32, start: i32, end: i32, value: i32, aux: i32) -> i64 {
    reverb_ui::seek::project(op, duration, start, end, value, aux)
}

#[no_mangle]
pub extern "C" fn player_source(facts: i32) -> i32 {
    reverb_ui::seek::source(facts)
}

#[no_mangle]
pub extern "C" fn player_controls(facts: i32) -> i32 {
    reverb_ui::seek::controls(facts)
}

#[no_mangle]
pub extern "C" fn player_binding(facts: i32) -> i32 {
    reverb_ui::seek::binding(facts)
}

#[no_mangle]
pub extern "C" fn player_chrome(facts: i32) -> i32 {
    reverb_ui::seek::player(facts)
}

#[no_mangle]
pub extern "C" fn curve_controls(previous: i32, hz: i32, next: i32, db: i32) -> i64 {
    reverb_ui::curve::controls(previous, hz, next, db)
}

#[no_mangle]
pub extern "C" fn curve_drag(
    x: f32, y: f32, dx: f32, dy: f32, slop: f32,
    left: f32, top: f32, width: f32, height: f32,
) -> i64 {
    reverb_ui::curve::Plot { left, top, width, height }.drag(x, y, dx, dy, slop)
}

#[no_mangle]
pub extern "C" fn retention_amount(size: i32, value: f64) -> i64 {
    reverb_ui::retention::amount(size != 0, value)
}

#[no_mangle]
pub extern "C" fn retention_form(
    facts: i32, rate: i32, frame: i32, first: i32, looping: i32, a: i64, b: i64,
) -> i32 {
    reverb_ui::retention::form(facts, rate, frame, [first, looping], [a, b])
}

/// Synthetic screens only. These exports do not access a recorder.
#[no_mangle]
pub extern "C" fn home_snapshot(connection: i64, current: i64, generation: i64, latest: i64, facts: i32) -> i32 {
    reverb_ui::home::snapshot(connection, current, generation, latest, facts)
}

#[no_mangle]
pub extern "C" fn home_poses() -> i32 {
    reverb_ui::home::poses()
}

#[no_mangle]
pub extern "C" fn home_clock(facts: i32) -> i32 {
    reverb_ui::home::clock(facts)
}

#[no_mangle]
pub extern "C" fn home_surface(facts: i32) -> i32 {
    reverb_ui::home::surface(facts)
}

/// Navigation and admission for simulated UI events, never Android dispatch.
#[no_mangle]
pub extern "C" fn main_navigate(state: i64, event: i32, target: i32, a: f32, b: f32) -> i64 {
    reverb_ui::main_screen::navigate(state, event, target, a, b)
}

#[no_mangle]
pub extern "C" fn main_surfaces(state: i64, facts: i32) -> i32 {
    reverb_ui::main_screen::surfaces(state, facts)
}

#[no_mangle]
pub extern "C" fn library_delta(changes: i32) -> i32 {
    reverb_ui::library_rows::delta(changes)
}

#[no_mangle]
pub extern "C" fn library_reopen(facts: i32) -> i32 {
    reverb_ui::library_rows::reopen(facts)
}

#[no_mangle]
pub extern "C" fn library_host(facts: i32) -> i32 {
    reverb_ui::library_rows::host(facts)
}

#[no_mangle]
pub extern "C" fn library_lookup(counts: i32) -> i32 {
    reverb_ui::library_rows::lookup(counts)
}

#[no_mangle]
pub extern "C" fn library_publication(facts: i32) -> i32 {
    reverb_ui::library_rows::publication(facts)
}

#[no_mangle]
pub extern "C" fn library_undo(word: i32) -> i32 {
    reverb_ui::library_rows::undo(word)
}

#[no_mangle]
pub extern "C" fn library_binding(facts: i32) -> i32 {
    reverb_ui::library_rows::binding(facts)
}

#[no_mangle]
pub extern "C" fn incident(event: i32, facts: i32, value: i64) -> i64 {
    reverb_ui::incidents::project(event, facts, value)
}

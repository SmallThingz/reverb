//! Android supplies platform state to the same scalar UI policy used by the web.
use crate::{jni::{Env, Object}, library::*};

macro_rules! route {
    ($entry:ident ($($arg:ident: $ty:ty),*) -> $out:ty, $call:expr) => {
        #[no_mangle]
        extern "system" fn $entry(_env: Env, _this: Object, $($arg: $ty),*) -> $out { $call }
    };
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_calibrationSpectrum(
    env: Env, _: Object, peaks: Object, rate: i32, facts: i32,
) -> i32 {
    use reverb_ui::calibration::{spectrum, BINS};
    let table = &**env;
    if peaks.is_null() || (table.get_array_length)(env, peaks) != BINS as i32 { return -1; }
    let mut measured = [0.0; BINS];
    (table.get_float_region)(env, peaks, 0, BINS as i32, measured.as_mut_ptr());
    if (table.exception_check)(env) != 0 { return -1; }
    spectrum(rate, facts, &measured)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_focusCandidates(
    env: Env, _: Object, rectangles: Object, count: i32, mode: i32,
) -> i32 {
    use reverb_ui::focus::{Ranking, HEAD, STRIDE};
    const CHUNK: usize = 64;
    let table = &**env;
    if rectangles.is_null() || count <= 0 || !(0..8).contains(&mode) { return -1; }
    let Some(length) = count.checked_mul(STRIDE as i32).and_then(|n| n.checked_add(HEAD as i32)) else { return -1; };
    if (table.get_array_length)(env, rectangles) < length { return -1; }

    let mut header = [0.0; HEAD];
    (table.get_float_region)(env, rectangles, 0, HEAD as i32, header.as_mut_ptr());
    if (table.exception_check)(env) != 0 { return -1; }
    let mut ranking = Ranking::new(mode, header);
    let mut rows = [[0.0; STRIDE]; CHUNK];
    let mut offset = 0;
    while offset < count {
        let batch = (count - offset).min(CHUNK as i32);
        (table.get_float_region)(env, rectangles, HEAD as i32 + offset * STRIDE as i32,
            batch * STRIDE as i32, rows.as_mut_ptr().cast());
        if (table.exception_check)(env) != 0 { return -1; }
        for (index, row) in rows[..batch as usize].iter().enumerate() {
            ranking.consider(offset + index as i32, *row);
        }
        offset += batch;
    }
    ranking.selected()
}

route!(Java_app_smallthingz_reverb_LibraryRouter_route(gesture: i32, flags: i32) -> i32,
    reverb_library_route(gesture, flags));
route!(Java_app_smallthingz_reverb_LibraryRouter_firstRunPages(previous: i32, current: i32) -> i32,
    reverb_ui::onboarding::retained_pages(previous, current));
route!(Java_app_smallthingz_reverb_LibraryRouter_firstRun(state: i32, event: i32, arg: i32) -> i64,
    reverb_ui::onboarding::owner::dispatch(state, event, arg));
route!(Java_app_smallthingz_reverb_LibraryRouter_pendingProgress(previous: f32, sample: f32, facts: i32) -> i64,
    reverb_ui::library_chrome::progress(previous, sample, facts));
route!(Java_app_smallthingz_reverb_LibraryRouter_placement(count: i32, keyed: u8, index: i32) -> i32,
    reverb_library_placement(count, i32::from(keyed), index));
route!(Java_app_smallthingz_reverb_LibraryRouter_save(keyed: u8, index: i32, offset: i32, actual_index: i32, actual_offset: i32) -> i64,
    reverb_library_save(i32::from(keyed), index, offset, actual_index, actual_offset));
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_renameName(
    env: Env, _: Object, text: Object, seed: u8,
) -> i64 {
    use reverb_ui::recording_rename::Name;
    let table = &**env;
    if text.is_null() { return -1; }
    let size = (table.get_string_length)(env, text);
    let mut scan = Name::default();
    let mut chunk = [0u16; 64];
    let mut at = 0;
    while at < size {
        let count = (size - at).min(chunk.len() as i32);
        (table.get_string_region)(env, text, at, count, chunk.as_mut_ptr());
        if (table.exception_check)(env) != 0 { return -1; }
        scan.feed(&chunk[..count as usize], seed != 0);
        at += count;
    }
    scan.result(seed != 0)
}

route!(Java_app_smallthingz_reverb_LibraryRouter_reveal(begin: u8, hits: u8, current: u8, suppressed: u8) -> i32,
    reverb_library_reveal(begin, hits, current, suppressed));
route!(Java_app_smallthingz_reverb_LibraryRouter_incident(event: i32, facts: i32, value: i64) -> i64,
    reverb_ui::incidents::project(event, facts, value));

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_incidentLabel(
    env: Env, _: Object, mode: i32, code: i32, status: i32,
) -> Object {
    let label = reverb_ui::incidents::label(mode, code, status);
    let text = label.text();
    ((**env).new_string)(env, text.as_ptr(), text.len() as i32)
}

route!(Java_app_smallthingz_reverb_LibraryRouter_homeSnapshot(connection: i64, current: i64,
    generation: i64, latest: i64, facts: i32) -> i32,
    reverb_ui::home::snapshot(connection, current, generation, latest, facts));
route!(Java_app_smallthingz_reverb_LibraryRouter_navigate(state: i64, event: i32, target: i32, a: f32, b: f32) -> i64,
    reverb_main_navigate(state, event, target, a, b));
route!(Java_app_smallthingz_reverb_LibraryRouter_duration(event: i32, value: i32, maximum: i32, flags: i32) -> i32,
    reverb_settings_duration(event, value, maximum, flags));
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_retentionInput(
    env: Env, _: Object, size: u8, raw: Object,
) -> i64 {
    use crate::utf16::{blank, number, utf16};
    use crate::capture_policy::duration_from_units;
    utf16(env, raw, |text| {
        reverb_ui::retention::input(size != 0, text, blank, number, duration_from_units)
    }).unwrap_or(-1)
}
route!(Java_app_smallthingz_reverb_LibraryRouter_retentionAmount(size: u8, value: f64) -> i64,
    reverb_ui::retention::amount(size != 0, value));
route!(Java_app_smallthingz_reverb_LibraryRouter_retentionForm(facts: i32, rate: i32, frame: i32,
    first: i32, looping: i32, first_bytes: i64, loop_bytes: i64) -> i32,
    reverb_ui::retention::form(facts, rate, frame, [first, looping], [first_bytes, loop_bytes]));
route!(Java_app_smallthingz_reverb_LibraryRouter_draft(state: i32, event: i32, dirty: u8, edited: u8, output_changed: u8) -> i32,
    reverb_settings_draft(state, event, dirty, edited, output_changed));
route!(Java_app_smallthingz_reverb_LibraryRouter_touchAxis(start: f32, end: f32, extent: f32, minimum: f32, outside: u8) -> i64,
    reverb_ui::layout::touch_axis(start, end, extent, minimum, outside != 0));
route!(Java_app_smallthingz_reverb_LibraryRouter_layout(slot: i32, width: i32, height: i32, density: f32,
    left: i32, top: i32, right: i32, bottom: i32, reserved: i32, child_width: i32, child_height: i32) -> i64,
    reverb_ui::layout::Frame { width, height, density, left, top, right, bottom }
        .slot(slot, reserved, child_width, child_height));
route!(Java_app_smallthingz_reverb_LibraryRouter_drag(event: i32, state: i64, flags: i32, a: f32, b: f32) -> i64,
    reverb_ui::gesture::step(event, state, flags, a, b));
route!(Java_app_smallthingz_reverb_LibraryRouter_seek(op: i32, duration: i32, start: i32, end: i32, value: i32, aux: i32) -> i64,
    reverb_ui::seek::project(op, duration, start, end, value, aux));
route!(Java_app_smallthingz_reverb_LibraryRouter_curveControls(previous: i32, hz: i32, next: i32, db: i32) -> i64,
    reverb_ui::curve::controls(previous, hz, next, db));
route!(Java_app_smallthingz_reverb_LibraryRouter_curveDrag(x: f32, y: f32, dx: f32, dy: f32, slop: f32,
    left: f32, top: f32, width: f32, height: f32) -> i64,
    reverb_ui::curve::Plot { left, top, width, height }.drag(x, y, dx, dy, slop));

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_editSettings(
    env: Env, _: Object, storage: Object, op: i32, value: u8, extra: u8, a: i64, b: i64,
) -> i32 {
    use reverb_ui::settings::draft::{dispatch, Frame};
    let mut frame = Frame::default();
    let size = frame.len() as i32;
    if storage.is_null() || ((**env).get_array_length)(env, storage) != size { return -1; }
    ((**env).get_long_region)(env, storage, 0, size, frame.as_mut_ptr());
    if ((**env).exception_check)(env) != 0 { return -1; }
    let result = dispatch(&mut frame, op, value != 0, extra != 0, a, b);
    ((**env).set_long_region)(env, storage, 0, size, frame.as_ptr());
    result
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_quickTileDraft(
    env: Env, _: Object, storage: Object, op: i32, value: i32, maximum: i32, parent: i64, facts: i32,
) -> i32 {
    use reverb_ui::quick_tiles::creation::{dispatch, WORDS};
    let table = &**env;
    if storage.is_null() || (table.get_array_length)(env, storage) != WORDS as i32 { return -1; }
    let mut frame = [0; WORDS];
    (table.get_long_region)(env, storage, 0, WORDS as i32, frame.as_mut_ptr());
    if (table.exception_check)(env) != 0 { return -1; }
    let previous = frame;
    let result = dispatch(&mut frame, op, value, maximum, parent, facts);
    if previous != frame {
        (table.set_long_region)(env, storage, 0, WORDS as i32, frame.as_ptr());
    }
    result
}

route!(Java_app_smallthingz_reverb_LibraryRouter_quickTileCapacity(matches: u8, revision: i64, live: i64, maximum: i32) -> i32,
    reverb_ui::quick_tiles::creation::loaded_maximum(matches != 0, revision, live, maximum));
route!(Java_app_smallthingz_reverb_LibraryRouter_quickTileFresh(seconds: i32, maximum: i32, retained: f64, prior_maximum: i32,
    prior_retained: f64, facts: i32) -> i64,
    reverb_ui::quick_tiles::creation::fresh(seconds, maximum, retained, prior_maximum, prior_retained, facts));

route!(Java_app_smallthingz_reverb_LibraryRouter_firstRunDraft(event: i32, a: i32, b: i32, c: i32, facts: i32) -> i64,
    reverb_ui::onboarding::draft::plan(event, a, b, c, facts));

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_infoPathPlan(
    env: Env, _: Object, file: u8, input: Object, root: Object,
) -> i64 {
    use crate::utf16::{blank, utf16};
    use reverb_ui::library_info::path_plan;
    utf16(env, input, |value| {
        utf16(env, root, |parent| {
            path_plan(file != 0, value, parent, file == 0 && value.iter().all(|&unit| blank(unit)))
        })
    }).flatten().unwrap_or(-1)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_infoPathText(
    env: Env, _: Object, kind: i32, start: i32, input: Object, label: Object,
) -> Object {
    use crate::utf16::utf16;
    use reverb_ui::library_info::{format_path, RAW_FILE};
    if start < 0 { return core::ptr::null_mut(); }
    utf16(env, input, |value| {
        if kind == RAW_FILE && !value.contains(&(b'\\' as u16)) { return Some(input); }
        utf16(env, label, |label| {
            let output = format_path(kind, start as usize, value, label)?;
            let size = output.unit_count()?;
            let count = i32::try_from(size).ok()?;
            let table = &**env;
            const STACK: usize = 256;
            if size <= STACK {
                let mut scratch = [0; STACK];
                for (slot, unit) in scratch.iter_mut().zip(output.units()) { *slot = unit; }
                return Some((table.new_string)(env, scratch.as_ptr(), count));
            }
            extern "C" { fn malloc(n: usize) -> Object; fn free(ptr: Object); }
            // Only unusually long labels/paths need heap scratch. Do not
            // truncate Unicode or change the display path at this boundary.
            let bytes = size.checked_mul(2)?;
            if bytes > isize::MAX as usize { return None; }
            let scratch = malloc(bytes).cast::<u16>();
            if scratch.is_null() {
                let cls = (table.find_class)(env, c"java/lang/OutOfMemoryError".as_ptr());
                if !cls.is_null() {
                    (table.throw_new)(env, cls, c"Recording location text".as_ptr());
                    (table.delete_local_ref)(env, cls);
                }
                return Some(core::ptr::null_mut());
            }
            for (index, unit) in output.units().enumerate() { scratch.add(index).write(unit); }
            let result = (table.new_string)(env, scratch, count);
            free(scratch.cast());
            Some(result)
        }).flatten()
    }).flatten().unwrap_or(core::ptr::null_mut())
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_refreshPlans(
    env: Env, _: Object,
) -> Object {
    let data = &REFRESH_PLANS;
    let jni = &**env;
    let result = (jni.new_byte_array)(env, data.len() as i32);
    if !result.is_null() {
        (jni.set_byte_region)(env, result, 0, data.len() as i32, data.as_ptr().cast());
    }
    result
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_LibraryRouter_catalogPlans(
    env: Env, _: Object,
) -> Object {
    let data = &reverb_ui::library_catalog::PLANS;
    let table = &**env;
    let result = (table.new_byte_array)(env, data.len() as i32);
    if !result.is_null() {
        (table.set_byte_region)(env, result, 0, data.len() as i32, data.as_ptr().cast());
    }
    result
}

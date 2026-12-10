//! The Android cursor owns one opaque model, confined by its synchronized JVM owner.
use smallthingz_native_ui::reverb::{PlaybackAnchor, RangePlayhead};

#[repr(C)]
pub struct Line {
    x: f32,
    top: f32,
    bottom: f32,
    stroke_width: f32,
    argb: u32,
}

#[no_mangle]
pub extern "C" fn reverb_range_open() -> *mut RangePlayhead {
    Box::into_raw(Box::new(RangePlayhead::default()))
}

/// All model pointers originate from open. The owner excludes concurrent access and releases once.
#[no_mangle]
pub unsafe extern "C" fn reverb_range_close(model: *mut RangePlayhead) {
    drop(Box::from_raw(model));
}

#[no_mangle]
pub unsafe extern "C" fn reverb_range_bind(
    model: *mut RangePlayhead, duration: f32, snapshot_ready: bool, interaction_ready: bool,
    has_anchor: bool, transport_id: u64, epoch: i64, position_ms: i32, sampled_at_ms: i64,
    playing: bool, start_ms: i32, end_ms: i32,
) {
    let anchor = has_anchor.then_some(PlaybackAnchor {
        transport_id, epoch, position_ms, sampled_at_ms, playing, start_ms, end_ms,
    });
    (*model).bind(duration, snapshot_ready, interaction_ready, anchor);
}

#[no_mangle]
pub unsafe extern "C" fn reverb_range_line(
    model: *const RangePlayhead, now: i64, width: u32, height: u32, density: f32,
    marker: u32, output: *mut Line,
) -> bool {
    let Some(line) = (*model).line_at(now, width, height, density, marker) else { return false };
    output.write(Line {
        x: line.x, top: line.top, bottom: line.bottom, stroke_width: line.stroke_width, argb: line.argb,
    });
    true
}

#[no_mangle]
pub unsafe extern "C" fn reverb_range_needs_frame(model: *const RangePlayhead, now: i64, visible: bool) -> bool {
    (*model).needs_frame_at(now, visible)
}

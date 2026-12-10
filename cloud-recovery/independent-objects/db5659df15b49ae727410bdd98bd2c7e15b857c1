use std::{cell::RefCell, collections::HashMap};

use jni::{
    EnvUnowned,
    errors::{Error, ThrowRuntimeExAndDefault},
    objects::{JByteBuffer, JFloatArray, JObject},
    sys::{jboolean, jfloat, jint, jlong},
};
use native_ui::{
    Color, IRect, Surface,
    dsl::waveform::{
        ProgressiveWaveformBody, ProgressiveWaveformData,
        ProgressiveWaveformFrame, WaveformBodyPalette,
    },
    units::Density,
};
use smallthingz_native_ui::reverb::{PlaybackAnchor, RangePlayhead};

#[derive(Default)]
struct Timeline {
    body: ProgressiveWaveformBody,
    cursor: RangePlayhead,
    duration_ms: i32,
    anchor: Option<PlaybackAnchor>,
    surface: Option<Surface>,
    has_waveform: bool,
    frame: Option<ProgressiveWaveformFrame>,
}

impl Timeline {
    fn select(&mut self, start: f32, end: f32) {
        let frame = self.frame.get_or_insert_with(settled_frame);
        frame.start_fraction = start;
        frame.end_fraction = end;
        self.body.set_frame(*frame);
    }

    fn motion(&mut self, morph: f32, coarse: f32, detail: f32, phase: f32) {
        let frame = self.frame.get_or_insert_with(settled_frame);
        frame.morph_progress = morph;
        frame.visible_coarse_fraction = coarse;
        frame.visible_detail_fraction = detail;
        frame.wobble_phase_seconds = phase;
        self.body.set_frame(*frame);
    }

    fn bind_cursor(&mut self) {
        self.cursor.bind(self.duration_ms.max(1) as f32 / 1000.0, self.has_waveform, self.duration_ms > 0, self.anchor);
    }

    fn render_body(&mut self, w: i32, h: i32, density: f32, ink: u32, accent: u32) -> Option<&[u8]> {
        if !valid_size(w, h) || !density.is_finite() || density <= 0.0 { return None; }
        if self.surface.as_ref().is_none_or(|surface| surface.width() != w || surface.height() != h) {
            self.surface = Surface::new_raster_n32_premul(w, h);
        }
        let surface = self.surface.as_mut()?;
        surface.pixels_mut().fill(0);
        let bounds = IRect::from_xywh(0, 0, w, h);
        let mut canvas = surface.canvas();
        self.body.draw(&mut canvas, bounds, Density::new(density), WaveformBodyPalette {
            body: Color(accent), emphasis: Color(ink), track: Color(ink).with_alpha(70),
        });
        drop(canvas);
        Some(surface.pixels())
    }
}

fn valid_size(w: i32, h: i32) -> bool {
    (1..=8192).contains(&w) && (1..=1024).contains(&h) && i64::from(w) * i64::from(h) <= 2_097_152
}

// All entry points run on the view's UI thread. A retired handle can never address a new view.
thread_local! {
    static MODELS: RefCell<HashMap<i64, Timeline>> = RefCell::new(HashMap::new());
    static NEXT: std::cell::Cell<i64> = const { std::cell::Cell::new(1) };
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeLibraryRaster_create(_: EnvUnowned, _: JObject) -> jlong {
    NEXT.with(|next| {
        let id = next.get();
        let Some(successor) = id.checked_add(1) else { return 0 };
        next.set(successor);
        MODELS.with_borrow_mut(|models| { models.insert(id, Timeline::default()); });
        id
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeLibraryRaster_release(_: EnvUnowned, _: JObject, id: jlong) {
    MODELS.with_borrow_mut(|models| { models.remove(&id); });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeLibraryRaster_waveform<'a>(
    incoming: EnvUnowned<'a>, _: JObject<'a>, id: jlong, coarse: JFloatArray<'a>, detail: JFloatArray<'a>,
) {
    upload_waveform(incoming, id, coarse, detail, None);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_progress<'a>(
    incoming: EnvUnowned<'a>, _: JObject<'a>, id: jlong, coarse: JFloatArray<'a>, coarse_built: jint,
    detail: JFloatArray<'a>, detail_built: jint,
) {
    upload_waveform(incoming, id, coarse, detail, Some((coarse_built, detail_built)));
}

fn upload_waveform<'a>(
    mut incoming: EnvUnowned<'a>, id: jlong, coarse: JFloatArray<'a>, detail: JFloatArray<'a>,
    built: Option<(i32, i32)>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        let n = coarse.len(env)?;
        let m = detail.len(env)?;
        if !(1..=512).contains(&n) || !(1..=512).contains(&m) { return Ok(()); }
        let mut a = vec![0.0; n];
        let mut b = vec![0.0; m];
        coarse.get_region(env, 0, &mut a)?;
        detail.get_region(env, 0, &mut b)?;
        MODELS.with_borrow_mut(|models| {
            if let Some(model) = models.get_mut(&id) {
                let (ca, cb) = built.unwrap_or((n as i32, m as i32));
                model.has_waveform = ca > 0 || cb > 0;
                model.bind_cursor();
                model.body.set_waveform(Some(ProgressiveWaveformData::new(a, ca, b, cb, cb > 0)));
            }
        });
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeLibraryRaster_bind(
    _: EnvUnowned, _: JObject, id: jlong, duration: jint, start: jint, end: jint, transport: jlong,
    epoch: jlong, position: jint, at: jlong, playing: jboolean, lower: jint, upper: jint,
) {
    MODELS.with_borrow_mut(|models| {
        let Some(model) = models.get_mut(&id) else { return };
        let duration_f = duration.max(1) as f32;
        let start = start.clamp(0, duration.max(0));
        let end = end.clamp(start, duration.max(0));
        model.select(start as f32 / duration_f, end as f32 / duration_f);
        model.duration_ms = duration;
        model.anchor = (transport > 0).then_some(PlaybackAnchor {
            transport_id: transport as u64, epoch, position_ms: position, sampled_at_ms: at,
            playing, start_ms: lower, end_ms: upper,
        });
        model.bind_cursor();
    });
}

// Home supplies complete snapshots and its separate opening material.
fn settled_frame() -> ProgressiveWaveformFrame {
    ProgressiveWaveformFrame {
        morph_progress: 1.0, visible_coarse_fraction: 1.0, visible_detail_fraction: 1.0,
        start_fraction: 0.0, end_fraction: 1.0, wobble_phase_seconds: 0.0, morph_from_blob: false,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_motion(
    _: EnvUnowned, _: JObject, id: jlong, morph: jfloat, coarse: jfloat, detail: jfloat, phase: jfloat,
) {
    MODELS.with_borrow_mut(|models| {
        if let Some(model) = models.get_mut(&id) {
            model.motion(morph, coarse, detail, phase);
        }
    });
}

// Only the UI thread accesses a handle. The view copies this borrowed surface into
// its bitmap synchronously and releases it in finally, before drawing any layers.
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_app_smallthingz_reverb_RangeLayers_body(
    env: *mut jni::sys::JNIEnv, _: jni::sys::jobject, id: jlong, w: jint, h: jint,
    density: jfloat, ink: jint, accent: jint,
) -> jni::sys::jobject {
    MODELS.with_borrow_mut(|models| {
        let Some(pixels) = models.get_mut(&id).and_then(|model|
            model.render_body(w, h, density, ink as u32, accent as u32))
        else { return std::ptr::null_mut() };
        unsafe {
            ((**env).v1_4.NewDirectByteBuffer)(env, pixels.as_ptr().cast_mut().cast(), pixels.len() as jlong)
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_retireWaveform(_: EnvUnowned, _: JObject, id: jlong) {
    MODELS.with_borrow_mut(|models| {
        if let Some(model) = models.get_mut(&id) {
            model.body.retire_waveform();
            model.has_waveform = false;
            model.bind_cursor();
        }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_releaseBody(_: EnvUnowned, _: JObject, id: jlong) {
    MODELS.with_borrow_mut(|models| {
        if let Some(model) = models.get_mut(&id) { model.surface = None; }
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_line<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, id: jlong, buffer: JByteBuffer<'a>,
    w: jint, h: jint, density: jfloat, now: jlong, ink: jint,
) -> jint {
    let line = MODELS.with_borrow(|models| models.get(&id)?.cursor.line_at(now, w as u32, h as u32, density, ink as u32));
    let Some(line) = line else { return 0 };
    incoming.with_env(|env| -> Result<jint, Error> {
        if env.get_direct_buffer_capacity(&buffer)? < 16 { return Ok(0); }
        let dst = env.get_direct_buffer_address(&buffer)?;
        let geometry = [line.x, line.top, line.bottom, line.stroke_width];
        unsafe { std::ptr::copy_nonoverlapping(geometry.as_ptr().cast::<u8>(), dst, 16); }
        Ok(line.argb as jint)
    }).resolve::<ThrowRuntimeExAndDefault>()
}

fn needs_frame_after_draw(cursor: &RangePlayhead, sampled_at: i64, finished_at: i64) -> bool {
    // If playback ended during painting, the displayed line still precedes the endpoint.
    cursor.needs_frame_at(finished_at, true) || cursor.needs_frame_at(sampled_at, true)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_RangeLayers_needsFrameAfterDraw(
    _: EnvUnowned, _: JObject, id: jlong, sampled_at: jlong, finished_at: jlong,
) -> jboolean {
    MODELS.with_borrow(|models| models.get(&id).is_some_and(|model|
        needs_frame_after_draw(&model.cursor, sampled_at, finished_at)))
}

// Compatibility entry point for NativeLibraryRaster.draw and the reference benchmark.
use native_ui::dsl::waveform::{PlacedWaveform, PlayheadGeometry};

impl Timeline {
    fn render(&mut self, w: i32, h: i32, density: f32, now: i64, ink: u32, accent: u32) -> Option<&[u8]> {
        self.render_body(w, h, density, ink, accent)?;
        let surface = self.surface.as_mut()?;
        let bounds = IRect::from_xywh(0, 0, w, h);
        let mut canvas = surface.canvas();
        let line = self.cursor.line_at(now, w as u32, h as u32, density, ink);
        PlacedWaveform { bounds, geometry: line.map(|line| PlayheadGeometry {
            x: line.x, top: line.top, bottom: line.bottom, stroke: line.stroke_width,
            color: Color(line.argb), visual_alpha: 1.0,
        }) }.draw(&mut canvas);
        drop(canvas);
        Some(surface.pixels())
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeLibraryRaster_draw<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, id: jlong, buffer: JByteBuffer<'a>,
    w: jint, h: jint, density: jfloat, now: jlong, ink: jint, accent: jint,
) -> jboolean {
    incoming.with_env(|env| -> Result<bool, Error> {
        if !valid_size(w, h) { return Ok(false); }
        let bytes = (w as usize) * (h as usize) * 4;
        if env.get_direct_buffer_capacity(&buffer)? < bytes { return Ok(false); }
        let dst = env.get_direct_buffer_address(&buffer)?;
        Ok(MODELS.with_borrow_mut(|models| {
            let Some(model) = models.get_mut(&id) else { return false };
            if let Some(pixels) = model.render(w, h, density, now, ink as u32, accent as u32) {
                // dst is a caller-owned direct buffer live for the synchronous call, disjoint
                // from the Rust surface. Java consumes it only after this function returns.
                unsafe { std::ptr::copy_nonoverlapping(pixels.as_ptr(), dst, bytes); }
                return model.cursor.needs_frame_at(now, true);
            }
            false
        }))
    }).resolve::<ThrowRuntimeExAndDefault>()
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selection_rebind_preserves_the_progressive_body_and_its_loading_phase() {
        let mut timeline = Timeline::default();
        timeline.body.set_waveform(Some(ProgressiveWaveformData::new(
            vec![0.8; 32], 16, vec![0.2; 128], 32, true,
        )));
        timeline.motion(0.65, 0.5, 0.25, 0.0);
        timeline.select(0.25, 0.75);
        let sample = |t: &mut Timeline| t.render_body(180, 72, 1.0, 0xffffffff, 0xff448844).unwrap().to_vec();
        let before = sample(&mut timeline);
        timeline.motion(0.65, 0.5, 0.25, 0.4);
        let moving = sample(&mut timeline);
        assert!(before != moving, "advancing wobble must repaint the partial waveform");
        timeline.select(0.25, 0.75);
        assert!(sample(&mut timeline) == moving, "a selection rebind must preserve the frame");
        let frame = timeline.frame.unwrap();
        assert_eq!((frame.start_fraction, frame.end_fraction), (0.25, 0.75));
        assert_eq!((frame.visible_coarse_fraction, frame.visible_detail_fraction), (0.5, 0.25));
        timeline.motion(1.0, 0.5, 0.25, 0.4);
        assert!(sample(&mut timeline) != moving, "settling the morph must change the material");
    }

    #[test]
    fn crossing_the_endpoint_during_draw_requests_one_final_frame() {
        let mut cursor = RangePlayhead::default();
        cursor.bind(1.0, true, true, Some(PlaybackAnchor {
            transport_id: 1, epoch: 0, position_ms: 0, sampled_at_ms: 0,
            playing: true, start_ms: 0, end_ms: 1000,
        }));
        let x = |now| cursor.line_at(now, 4096, 96, 2.0, 0xff123456).unwrap().x;
        assert!(x(999) < x(1000));
        assert!(!cursor.needs_frame_at(1000, true));
        assert!(needs_frame_after_draw(&cursor, 999, 1000));
        assert_eq!(x(1016), 4095.0);
        assert!(!needs_frame_after_draw(&cursor, 1016, 1017));
    }

    #[test]
    fn actual_transport_advances_over_the_rendered_recording_and_stops_at_the_selected_end() {
        let mut timeline = Timeline::default();
        timeline.body.set_waveform(Some(ProgressiveWaveformData::new(
            vec![0.15, 0.75], 2, vec![0.25, 0.9, 0.6, 0.1], 4, true,
        )));
        timeline.body.set_frame(ProgressiveWaveformFrame {
            morph_progress: 1.0, visible_coarse_fraction: 1.0, visible_detail_fraction: 1.0,
            start_fraction: 0.25, end_fraction: 0.75, wobble_phase_seconds: 0.0, morph_from_blob: false,
        });
        let body = timeline.render(120, 48, 2.0, 1000, 0xffff_ffff, 0xff44_9944).unwrap().to_vec();
        assert!(body.chunks_exact(4).any(|pixel| pixel[1] > pixel[0] && pixel[3] != 0));
        let anchor = PlaybackAnchor {
            transport_id: 7, position_ms: 250, sampled_at_ms: 1000, playing: true,
            epoch: 3, start_ms: 250, end_ms: 750,
        };
        timeline.cursor.bind(1.0, true, true, Some(anchor));
        for (now, x, advancing) in [(1000, 30, true), (1250, 60, true), (1501, 90, false)] {
            let image = timeline.render(120, 48, 2.0, now, 0xffff_ffff, 0xff44_9944).unwrap();
            for (index, (a, b)) in body.chunks_exact(4).zip(image.chunks_exact(4)).enumerate() {
                if a != b { assert!((x - 2..=x + 1).contains(&((index % 120) as i32))); }
            }
            let offset = (24 * 120 + x as usize) * 4;
            assert_ne!(image[offset..offset + 4], body[offset..offset + 4]);
            assert_eq!(timeline.cursor.needs_frame_at(now, true), advancing);
        }
        timeline.cursor.bind(1.0, false, true, Some(anchor));
        assert_eq!(timeline.render(120, 48, 2.0, 1600, 0xffff_ffff, 0xff44_9944).unwrap(), body);
    }
}

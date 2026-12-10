//! Android owns pointer capture and the accepted setting. The pinned discrete slider
//! owns snapping, directed keys, semantic requests, thumb geometry and rasterization.
use std::{
    cell::RefCell,
    collections::HashMap,
    sync::atomic::{AtomicI64, Ordering},
};

use jni::{
    EnvUnowned,
    errors::{Error, ThrowRuntimeExAndDefault},
    objects::{JByteBuffer, JObject},
    sys::jboolean,
};
use native_ui::{
    Color, IRect, Surface,
    dsl::discrete_slider::{DiscreteSlider, SliderKey, SliderKeyResult, SliderPaint, SliderProgressResult, SliderStyle},
    layout::LayoutDirection,
};

struct Control {
    slider: DiscreteSlider<'static>,
    bounds: IRect,
    surface: Option<Surface>,
    density: f32,
    direction: LayoutDirection,
}

thread_local! {
    static CONTROLS: RefCell<HashMap<i64, Control>> = RefCell::default();
}
static NEXT: AtomicI64 = AtomicI64::new(1);

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCompressionSliderRust_create(
    _: EnvUnowned, _: JObject,
) -> i64 {
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    let control = Control {
        slider: DiscreteSlider::new("", 8, 0).expect("positive compression maximum"),
        bounds: IRect::empty(),
        surface: None,
        density: 1.0,
        direction: LayoutDirection::LeftToRight,
    };
    CONTROLS.with_borrow_mut(|all| all.insert(id, control));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCompressionSliderRust_close(
    _: EnvUnowned, _: JObject, id: i64,
) {
    CONTROLS.with_borrow_mut(|all| all.remove(&id));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCompressionSliderRust_bind(
    _: EnvUnowned, _: JObject, id: i64, level: i32, enabled: bool, width: i32, height: i32,
    density: f32, rtl: bool,
) {
    CONTROLS.with_borrow_mut(|all| {
        let Some(control) = all.get_mut(&id) else { return };
        let direction = if rtl { LayoutDirection::RightToLeft } else { LayoutDirection::LeftToRight };
        let bounds = IRect::from_xywh(0, 0, width, height);
        control.slider.bind(level, enabled);
        if control.slider.place(bounds, density, direction, SliderStyle::DEFAULT).is_ok() {
            control.bounds = bounds;
            control.density = density;
            control.direction = direction;
        }
    });
}

// -2 ignored, -1 accepted without a new value, 0..8 request a new owner value.
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCompressionSliderRust_input(
    _: EnvUnowned, _: JObject, id: i64, op: i32, value: f32,
) -> i32 {
    CONTROLS.with_borrow_mut(|all| {
        let Some(control) = all.get_mut(&id) else { return -2 };
        let slider = &mut control.slider;
        match op {
            1 => if slider.press(value) { -1 } else { -2 },
            2 => if slider.begin_drag() { -1 } else { -2 },
            3 => slider.drag_by(value).unwrap_or(-1),
            4 => slider.tap().unwrap_or(-1),
            5 => { slider.cancel_pointer(); -1 },
            6..=13 => {
                let key = [SliderKey::Up, SliderKey::Down, SliderKey::Left, SliderKey::Right,
                    SliderKey::Home, SliderKey::End, SliderKey::PageUp, SliderKey::PageDown][(op - 6) as usize];
                match slider.key(key) {
                    SliderKeyResult::Ignored => -2,
                    SliderKeyResult::Handled(level) => level.unwrap_or(-1),
                }
            }
            14..=16 => {
                let result = if op == 14 { slider.set_progress_result(value) }
                    else { slider.scroll_progress_result(op == 15) };
                match result {
                    SliderProgressResult::Unhandled => -2,
                    SliderProgressResult::Handled(level) => level.unwrap_or(-1),
                }
            }
            _ => -2,
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeCompressionSliderRust_draw<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, id: i64, buffer: JByteBuffer<'a>,
    thumb: i32, active: i32, inactive: i32, active_tick: i32, grain_alpha: i32,
) -> jboolean {
    incoming.with_env(|env| -> Result<bool, Error> {
        let capacity = env.get_direct_buffer_capacity(&buffer)?;
        let dst = env.get_direct_buffer_address(&buffer)?;
        Ok(CONTROLS.with_borrow_mut(|all| {
            let Some(control) = all.get_mut(&id) else { return false };
            let w = control.bounds.width();
            let h = control.bounds.height();
            if w <= 0 || h <= 0 { return false; }
            let bytes = (w as usize).checked_mul(h as usize).and_then(|area| area.checked_mul(4));
            let Some(bytes) = bytes.filter(|&n| n <= capacity) else { return false };
            if control.surface.as_ref().is_none_or(|s| s.width() != w || s.height() != h) {
                control.surface = Surface::new_raster_n32_premul(w, h);
            }
            let colors = SliderPaint {
                thumb: Color(thumb as u32), active: Color(active as u32),
                inactive: Color(inactive as u32), active_tick: Color(active_tick as u32),
            };
            let Some(surface) = control.paint(colors, grain_alpha.clamp(0, 255) as u32) else { return false };
            // Java owns the disjoint direct buffer for this synchronous draw.
            unsafe { std::ptr::copy_nonoverlapping(surface.pixels().as_ptr(), dst, bytes) };
            true
        }))
    }).resolve::<ThrowRuntimeExAndDefault>()
}

// Generate only the rows sampled by this control, using the same 1024-pixel
// period, seed and strip generator as the released NoiseTexture.
struct GrainRows {
    rows: Vec<u32>,
    state: u32,
}

impl GrainRows {
    fn through(&mut self, height: usize) -> &[u32] {
        use smallthingz_native_ui::surface::{TILE_SIDE, fill_grain};
        let required = height.min(TILE_SIDE) * TILE_SIDE;
        let old = self.rows.len();
        if required > old {
            self.rows.resize(required, 0);
            self.state = fill_grain(&mut self.rows[old..], self.state);
        }
        &self.rows
    }
}

thread_local! {
    static GRAIN: RefCell<GrainRows> = const { RefCell::new(GrainRows {
        rows: Vec::new(), state: smallthingz_native_ui::surface::GRAIN_SEED,
    }) };
}

impl Control {
    fn paint(&mut self, colors: SliderPaint, grain_alpha: u32) -> Option<&Surface> {
        let surface = self.surface.as_mut()?;
        surface.pixels_mut().fill(0);
        // Draw the body with the real scene before the stop and ticks. A zero
        // tick radius leaves its track, gap and thumb geometry unchanged.
        let style = SliderStyle { tick_radius_dp: 0.0, ..SliderStyle::DEFAULT };
        self.slider.place(self.bounds, self.density, self.direction, style).ok()?;
        self.slider.scene(colors).draw(&mut surface.canvas());
        self.slider.place(self.bounds, self.density, self.direction, SliderStyle::DEFAULT).ok()?;
        let geometry = self.slider.geometry();
        let width = surface.width();
        let height = surface.height();
        let body_height = geometry.thumb.height().max(geometry.track.height());
        let body_top = ((height - body_height) as f32 * 0.5).round() as i32;
        let track_top = body_top + geometry.track.top - geometry.visual_top;
        GRAIN.with_borrow_mut(|cache| {
            use smallthingz_native_ui::surface::TILE_SIDE;
            cache.through(height as usize);
            for (y, row) in surface.pixels_mut().chunks_exact_mut(width as usize * 4).enumerate() {
                for (x, rgba) in row.chunks_exact_mut(4).enumerate() {
                    if rgba[3] == 0 { continue; }
                    // Kotlin translates the Canvas for its track, while the thumb
                    // uses the visual body's own origin. Both use repeating local px.
                    let thumb = (geometry.thumb.left..geometry.thumb.right).contains(&(x as i32));
                    let origin_x = if thumb { 0 } else { geometry.track.left };
                    let origin_y = if thumb { body_top } else { track_top };
                    let gx = (x as i32 - origin_x).rem_euclid(TILE_SIDE as i32) as usize;
                    let gy = (y as i32 - origin_y).rem_euclid(TILE_SIDE as i32) as usize;
                    let sample = cache.through(gy + 1)[gy * TILE_SIDE + gx];
                    let coverage = skia_rs_core::mul_div_255_round(grain_alpha, u32::from(rgba[3]));
                    let alpha = skia_rs_core::mul_div_255_round(u32::from(coverage), sample >> 24);
                    let inverse = 255 - u32::from(alpha);
                    let ink = if sample & 255 == 0 { 0 } else { alpha };
                    for (i, channel) in rgba.iter_mut().enumerate() {
                        let src = if i == 3 { alpha } else { ink };
                        *channel = src + skia_rs_core::mul_div_255_round(u32::from(*channel), inverse);
                    }
                }
            }
        });
        // The pinned scene uses its active paint for both the active track and
        // the stops on the opposite side. Clip at the thumb and enable only
        // each side's stop color, preserving the textured tracks underneath.
        let divider = (geometry.thumb.left + geometry.thumb.width() / 2).clamp(0, width);
        let rtl = self.direction == LayoutDirection::RightToLeft;
        let blank = Color::TRANSPARENT;
        let mut canvas = surface.canvas();
        for (left, right, active_side) in [(0, divider, !rtl), (divider, width, rtl)] {
            canvas.save();
            canvas.clip_rect(&IRect::new(left, 0, right, height).to_rect(), Default::default(), false);
            self.slider.scene(SliderPaint {
                thumb: blank, inactive: blank,
                active: if active_side { blank } else { colors.active },
                active_tick: if active_side { colors.active_tick } else { blank },
            }).draw(&mut canvas);
            canvas.restore();
        }
        drop(canvas);
        Some(surface)
    }
}

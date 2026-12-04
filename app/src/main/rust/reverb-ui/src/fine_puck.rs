//! One controller per physical Android field. Android dispatch has already inverted
//! ancestor transforms on the event passed to this leaf; this route uses local pixels.
#[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
mod probe;

use std::{cell::RefCell, collections::HashMap, sync::atomic::{AtomicI64, Ordering}};
use jni::{EnvUnowned, errors::{Error, ThrowRuntimeExAndDefault}, objects::{JFloatArray, JObject}};
use native_ui::{ISize, units::Density, fine_seek::{FineSeekStyle, FineSeekGeometry},
    fine_seek_controller::{Controller, Binding, Action, Host, Failure},
    input::{PointerHit, PointerHitLayout, PointerNode, PointerType,
        phase::{PointerCoordinates, PointerPhaseRoot, PointerPhaseHost, PointerPhaseEvent, PointerPass, PointerSample}}};
use skia_rs_core::{Point, Matrix, Size};

#[derive(Default)]
struct Effects {
    owner: Option<u64>,
    actions: Vec<[f32; 3]>,
}

type ResultOf<T> = Result<T, Failure<()>>;
impl Host for Effects {
    type Error = ();
    fn missing_binding(&mut self) -> Failure<()> { Failure::new(()) }
    fn create(&mut self, _: &mut Controller, generation: u64, _: u64) -> ResultOf<()> {
        self.owner = Some(generation);
        Ok(())
    }
    fn perform<F>(&mut self, state: &mut Controller, generation: u64, finish: bool, action: F) -> ResultOf<bool>
    where F: FnOnce(&mut Controller, &mut Self) -> ResultOf<()> {
        if self.owner != Some(generation) { return Ok(false); }
        if finish { self.owner = None; }
        action(state, self)?;
        Ok(true)
    }
    fn cancel(&mut self, state: &mut Controller, generation: u64) -> ResultOf<()> {
        if self.owner == Some(generation) {
            self.owner = None;
            state.gesture_cancelled(self, generation, true)?;
        }
        Ok(())
    }
    fn action(&mut self, _: &mut Controller, action: Action) -> ResultOf<()> {
        let mut words = match action {
            Action::Begin(_, rate) => [1., rate, 0.],
            Action::Commit(_, delta, tolerance) => [2., delta, tolerance],
            Action::Shuttle(_, rate, pending) => [3., rate, pending],
            Action::End(_) => [4., 0., 0.], Action::Cancel(_) => [5., 0., 0.],
            Action::Toggle(_) => [6., 0., 0.],
            Action::Invalidate => [7., 0., 0.],
            _ => return Ok(()),
        };
        // stop_drag redraws before delivering End/Cancel. Android must claim the
        // terminal callback before redrawing, since either callback can reenter.
        if matches!(action, Action::End(_) | Action::Cancel(_))
            && self.actions.last().is_some_and(|previous| previous[0] == 7.) {
            self.actions.pop();
            words[1] = 1.;
        }
        self.actions.push(words);
        Ok(())
    }
}

struct Leaf(Size);
impl PointerHitLayout for Leaf {
    type NodeId = u8;
    fn placed(&self) -> bool { true }
    fn size(&self) -> Size { self.0 }
    fn minimum_touch_target(&self) -> Size { self.0 }
    fn nodes(&self) -> &[PointerNode<u8>] {
        &[PointerNode { id: 0, attached: true, share_with_siblings: false }]
    }
    fn children_in_hit_order(&self) -> &[Self] { &[] }
    fn screen_to_local(&self, p: Point) -> Point { p }
    fn within_layer_bounds(&self, _: Point) -> bool { true }
}
struct Route<'a> {
    #[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
    handle: i64,
    tap_owner: Option<u64>,
    tap_consumed: bool,
    leaf: Leaf, controller: &'a mut Controller, effects: &'a mut Effects, geometry: FineSeekGeometry, width: i32,
}
impl PointerPhaseHost for Route<'_> {
    type Node = u8;
    type Layout = Leaf;
    type Error = Failure<()>;
    fn hit_layout(&self) -> &Leaf { &self.leaf }
    fn attached(&self, _: u8) -> bool { true }
    fn coordinates(&mut self, _: u8) -> ResultOf<PointerCoordinates> {
        Ok(PointerCoordinates { screen_to_local: Matrix::IDENTITY, origin_on_screen: Point::zero() })
    }
    fn dispatch(&mut self, _: u8, pass: PointerPass, event: &PointerPhaseEvent<'_>) -> ResultOf<()> {
        #[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
        let trace = probe::before(self.handle, pass, event)
            .map(|before| (before, self.effects.actions.len()));
        if pass == PointerPass::Main && event.changes().any(|change|
            self.tap_owner == Some(change.source.id) && change.consumed()) {
            self.tap_consumed = true;
        }
        let result = self.controller.pointer(self.effects, event, pass, &self.geometry, self.width);
        #[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
        if let Some((before, count)) = trace {
            probe::after(self.handle, pass, event, &before, self.controller, self.effects.actions.len() - count);
        }
        result
    }
    fn cancel(&mut self, _: u8, _: &mut PointerPhaseRoot<u8>) -> ResultOf<()> { self.controller.cancel(self.effects) }
}

#[derive(Default)]
struct Puck {
    controller: Controller,
    effects: Effects,
    root: PointerPhaseRoot<u8>,
    previous: [Option<Point>; 32],
    samples: Vec<PointerSample>,
    tap_owner: Option<u64>,
}
thread_local! { static PUCKS: RefCell<HashMap<i64, Puck>> = RefCell::default(); }
static NEXT: AtomicI64 = AtomicI64::new(1);

fn measured_geometry(size: ISize, logical_height: i32, density: f32, style: &FineSeekStyle) -> FineSeekGeometry {
    FineSeekGeometry::new(size, Density::new(density), (logical_height >= 0).then_some(logical_height), style)
}

/// Samples the same geometry as the live controller without acquiring a pointer session.
#[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekProbe_geometry<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, width: i32, height: i32, logical_height: i32,
    density: f32, start_y: f32, delta_y: f32, output: JFloatArray<'a>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        let geometry = measured_geometry(ISize::new(width, height), logical_height, density, &FineSeekStyle::default());
        let pull = geometry.drag_pull(width, width as f32 * 0.5, start_y, delta_y);
        output.set_region(env, 0, &[
            geometry.input_vertical_travel, geometry.vertical_gesture_travel, geometry.draw_vertical_travel,
            pull.raw_vertical, geometry.hit_width as f32, geometry.hit_height as f32,
            geometry.puck_bounds(0.0, 0.0).top as f32,
        ])
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekProbe_sampleHorizontal<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, width: i32, height: i32, logical_height: i32,
    density: f32, pull: f32, elapsed_nanos: i64, output: JFloatArray<'a>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        let style = FineSeekStyle::default();
        let geometry = measured_geometry(ISize::new(width, height), logical_height, density, &style);
        output.set_region(env, 0, &[
            geometry.input_horizontal_travel, geometry.draw_horizontal_travel,
            geometry.puck_origin(pull, 0.0).x as f32, style.return_remaining(elapsed_nanos),
        ])
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_create(_: EnvUnowned, _: JObject) -> i64 {
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    PUCKS.with_borrow_mut(|all| all.insert(id, Puck::default()));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_close(_: EnvUnowned, _: JObject, id: i64) {
    #[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
    probe::clear_trace(id);
    PUCKS.with_borrow_mut(|all| all.remove(&id));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_step<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, id: i64, op: i32, w: i32, h: i32, logical: i32,
    density: f32, slop: f32, duration: f32, compact: bool, enabled: bool, key: i64,
    x: f32, y: f32, nanos: i64, output: JFloatArray<'a>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        let capacity = output.len(env)?;
        if capacity < 64 { return Ok(()); }
        let mut contact_words = [0f32; 32 * 5];
        let mut word_count = 0;
        if (1..=3).contains(&op) {
            if capacity == 64 {
                // The original packet carries one touch through the scalar x/y arguments.
                let phase = match op { 1 => 1., 3 => 2., _ => 3. };
                contact_words[..5].copy_from_slice(&[1., x, y, phase, 1.]);
                word_count = 5;
            } else {
                let mut count = [0f32; 1];
                output.get_region(env, 64, &mut count)?;
                let count = count[0] as usize;
                if !(1..=32).contains(&count) { return Ok(()); }
                word_count = count * 5;
                if capacity < 65 + word_count { return Ok(()); }
                output.get_region(env, 65, &mut contact_words[..word_count])?;
            }
        }
        let packet = PUCKS.with_borrow_mut(|all| {
            let puck = all.get_mut(&id)?;
            let size = ISize::new(w, h);
            let style = FineSeekStyle::default();
            let geometry = measured_geometry(size, logical, density, &style);
            let c = &mut puck.controller;
            let e = &mut puck.effects;
            e.actions.clear();
            let mut tap_consumed = false;
            match op {
                0 => {
                    c.set_style(style);
                    c.bind(e, Binding { callbacks:key as u64, key:Some(key as u64), enabled, range:!compact,
                        duration_seconds:duration }, slop).ok()?;
                }
                1..=3 => {
                    puck.samples.clear();
                    for contact in contact_words[..word_count].chunks_exact(5) {
                        let index = contact[0] as usize;
                        let previous = puck.previous.get_mut(index)?;
                        let point = Point::new(contact[1], contact[2]);
                        let pressed = contact[3] != 2.;
                        // Android may deliver an already-held contact to this leaf for the
                        // first time. Establish its hit path on its first local appearance.
                        let previously_pressed = contact[3] != 1. && previous.is_some();
                        let pointer_type = match contact[4] as i32 {
                            1 => PointerType::Touch, 2 => PointerType::Stylus,
                            3 => PointerType::Mouse, 4 => PointerType::Eraser, _ => PointerType::Unknown,
                        };
                        puck.samples.push(PointerSample {
                            id:index as u64, screen:point, previous_screen:previous.unwrap_or(point),
                            pressed, previously_pressed, pointer_type,
                        });
                        *previous = pressed.then_some(point);
                    }
                    if op == 1 { puck.tap_owner = puck.samples.first().map(|contact| contact.id); }
                    let mut route = Route {
                        #[cfg(all(target_os = "linux", feature = "fine-seek-host-probes"))]
                        handle: id,
                        tap_owner:puck.tap_owner, tap_consumed:false,
                        leaf:Leaf(Size::new(w as f32,h as f32)), controller:c, effects:e, geometry, width:w };
                    puck.root.dispatch(&mut route, &puck.samples, &mut [PointerHit::scratch_entry(0)]).ok()?;
                    tap_consumed = route.tap_consumed;
                }
                4 => { c.frame(e,nanos).ok()?; }
                5 | 7 => {
                    if op == 5 { c.cancel(e) } else { c.release(e) }.ok()?;
                    puck.root = PointerPhaseRoot::default();
                    puck.previous.fill(None);
                    puck.tap_owner = None;
                }
                _ => {}
            }
            let pull = c.pull();
            let draw = geometry.project(size,pull.horizontal,pull.constrained_vertical(),c.dragging(),&style);
            let bounds = geometry.puck_bounds(pull.horizontal,pull.constrained_vertical());
            let mut out = [0.;64];
            out[..12].copy_from_slice(&[bounds.left as f32,bounds.top as f32,bounds.right as f32,bounds.bottom as f32,
                draw.puck_center.x,draw.puck_center.y,draw.puck_radius,draw.field_start.x,draw.field_start.y,
                draw.field_center_alpha,c.needs_frames() as u8 as f32,c.dragging() as u8 as f32]);
            for (segment, values) in draw.field_cubics.iter().zip(out[12..36].chunks_exact_mut(6)) {
                values.copy_from_slice(&[segment.control1.x,segment.control1.y,segment.control2.x,segment.control2.y,segment.end.x,segment.end.y]);
            }
            out[36..44].copy_from_slice(&[draw.field_edge_alpha,draw.field_overlay_alpha,draw.dot_radius,draw.dot_alpha,
                draw.glow.map_or(0.,|g|g.radius),draw.glow.map_or(0.,|g|g.alpha),style.glyph_size_dp,e.actions.len() as f32]);
            for (effect, words) in e.actions.iter().zip(out[44..].chunks_exact_mut(3)) { words.copy_from_slice(effect); }
            out[63] = tap_consumed as u8 as f32;
            Some(out)
        });
        if let Some(words) = packet { output.set_region(env,0,&words)?; }
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

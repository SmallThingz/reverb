//! One controller per physical Android field. Android dispatch has already inverted
//! ancestor transforms on the event passed to this leaf; this route uses local pixels.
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
        self.actions.push(match action {
            Action::Begin(_, rate) => [1., rate, 0.],
            Action::Commit(_, delta, tolerance) => [2., delta, tolerance],
            Action::Shuttle(_, rate, pending) => [3., rate, pending],
            Action::End(_) => [4., 0., 0.], Action::Cancel(_) => [5., 0., 0.],
            Action::Toggle(_) => [6., 0., 0.],
            _ => return Ok(()),
        });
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
        self.controller.pointer(self.effects, event, pass, &self.geometry, self.width)
    }
    fn cancel(&mut self, _: u8, _: &mut PointerPhaseRoot<u8>) -> ResultOf<()> { self.controller.cancel(self.effects) }
}

#[derive(Default)]
struct Puck {
    controller: Controller,
    effects: Effects,
    root: PointerPhaseRoot<u8>,
    previous: Option<Point>,
}
thread_local! { static PUCKS: RefCell<HashMap<i64, Puck>> = RefCell::default(); }
static NEXT: AtomicI64 = AtomicI64::new(1);

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_create(_: EnvUnowned, _: JObject) -> i64 {
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    PUCKS.with_borrow_mut(|all| all.insert(id, Puck::default()));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_close(_: EnvUnowned, _: JObject, id: i64) {
    PUCKS.with_borrow_mut(|all| all.remove(&id));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekRust_step<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, id: i64, op: i32, w: i32, h: i32, logical: i32,
    density: f32, slop: f32, duration: f32, compact: bool, enabled: bool, key: i64,
    x: f32, y: f32, nanos: i64, output: JFloatArray<'a>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        if output.len(env)? < 64 { return Ok(()); }
        let packet = PUCKS.with_borrow_mut(|all| {
            let puck = all.get_mut(&id)?;
            let size = ISize::new(w, h);
            let style = FineSeekStyle::default();
            let geometry = FineSeekGeometry::new(size, Density::new(density), (logical >= 0).then_some(logical), &style);
            let c = &mut puck.controller;
            let e = &mut puck.effects;
            e.actions.clear();
            match op {
                0 => {
                    c.set_style(style);
                    c.bind(e, Binding { callbacks:key as u64, key:Some(key as u64), enabled, range:!compact,
                        duration_seconds:duration }, slop).ok()?;
                }
                1..=3 => {
                    let point = Point::new(x,y);
                    let sample = PointerSample { id: 1, screen: point, previous_screen:puck.previous.unwrap_or(point),
                        pressed:op != 3, previously_pressed:op != 1, pointer_type:PointerType::Touch };
                    let mut route = Route { leaf:Leaf(Size::new(w as f32,h as f32)), controller:c, effects:e, geometry, width:w };
                    puck.root.dispatch(&mut route, &[sample], &mut [PointerHit::scratch_entry(0)]).ok()?;
                    puck.previous = (op != 3).then_some(point);
                }
                4 => { c.frame(e,nanos).ok()?; }
                5 => { c.cancel(e).ok()?; puck.root = PointerPhaseRoot::default(); puck.previous = None; }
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
            Some(out)
        });
        if let Some(words) = packet { output.set_region(env,0,&words)?; }
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

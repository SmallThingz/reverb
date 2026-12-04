//! Android projection of the portable native-ui dial. Handles belong to the UI thread.
use jni::{EnvUnowned, errors::{Error, ThrowRuntimeExAndDefault}, objects::{JFloatArray, JObject}};
use native_ui::{
    IRect, ISize,
    dsl::{ArcDial, ArcDialAction, ArcDialContact, ArcDialKey, ArcDialLabel, ArcDialMeasurement,
          ArcDialMetrics, ArcDialPointer, ArcDialRange, ArcDialResponse},
    layout::{MeasureSpec, MeasureSpecs},
    units::Density,
};
use std::{cell::RefCell, collections::HashMap, sync::atomic::{AtomicI64, Ordering}};

thread_local! { static DIALS: RefCell<HashMap<i64, ArcDial<'static>>> = RefCell::default(); }
static NEXT: AtomicI64 = AtomicI64::new(1);

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeClearanceDialRust_create(
    _: EnvUnowned, _: JObject, min: f32, max: f32, reset: f32,
) -> i64 {
    let Some(range) = ArcDialRange::new(min, max, reset) else { return 0 };
    let id = NEXT.fetch_add(1, Ordering::Relaxed);
    DIALS.with_borrow_mut(|dials| dials.insert(id, ArcDial::new(range, "", "")));
    id
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeClearanceDialRust_close(
    _: EnvUnowned, _: JObject, id: i64,
) {
    if let Some(mut dial) = DIALS.with_borrow_mut(|dials| dials.remove(&id)) {
        dial.close();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeClearanceDialRust_bind(
    _: EnvUnowned, _: JObject, id: i64, value: f32, enabled: bool,
) {
    DIALS.with_borrow_mut(|dials| {
        if let Some(dial) = dials.get_mut(&id) && value.is_finite() { dial.bind(value, enabled); }
    });
}

// The low word carries routing effects. Only a changed value occupies the high word.
fn pack(response: ArcDialResponse) -> i64 {
    let mut flags = i64::from(response.handled);
    if response.clicked { flags |= 16; }
    flags |= match response.disallow_intercept { Some(true) => 4, Some(false) => 8, None => 0 };
    if let Some(next) = response.changed {
        flags |= 2 | (i64::from(next.to_bits()) << 32);
    }
    flags
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeClearanceDialRust_event(
    _: EnvUnowned, _: JObject, handle: i64, op: i32, id: i32, x: f32, y: f32, density: f32,
) -> i64 {
    DIALS.with_borrow_mut(|dials| {
        let Some(dial) = dials.get_mut(&handle) else { return 0 };
        let contact = ArcDialContact { id: id as u32, x, y };
        let density = Density::new(density);
        let response = match op {
            1 => dial.pointer(ArcDialPointer::Down(contact), density),
            2 => dial.pointer(ArcDialPointer::Move(&[contact]), density),
            3 => dial.pointer(ArcDialPointer::Up, density),
            4 => dial.pointer(ArcDialPointer::Cancel, density),
            5 => dial.pointer(ArcDialPointer::PointerUp(contact.id), density),
            6 | 7 => {
                let key = match id {
                    1 => ArcDialKey::Increase, 2 => ArcDialKey::Decrease,
                    3 => ArcDialKey::Home, 4 => ArcDialKey::End, 5 => ArcDialKey::Reset,
                    _ => ArcDialKey::Other,
                };
                dial.key(key, op == 6)
            }
            8 => {
                let action = match id {
                    1 => ArcDialAction::Increment, 2 => ArcDialAction::Decrement,
                    3 => ArcDialAction::SetProgress(Some(x)), 4 => ArcDialAction::Reset,
                    _ => return 0,
                };
                let changed = dial.action(action);
                ArcDialResponse { handled: changed.is_some(), changed, ..Default::default() }
            }
            _ => return 0,
        };
        pack(response)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeClearanceDialRust_face<'a>(
    mut incoming: EnvUnowned<'a>, _: JObject<'a>, handle: i64, width: i32, height: i32,
    max_label_height: i32, label_width: i32, label_height: i32, density: f32, out: JFloatArray<'a>,
) {
    incoming.with_env(|env| -> Result<(), Error> {
        let packet = DIALS.with_borrow(|dials| {
            let dial = dials.get(&handle)?;
            let specs = MeasureSpecs { width: MeasureSpec::exactly(width), height: MeasureSpec::exactly(height) };
            let measured = ArcDialMeasurement::measure(specs, ArcDialMetrics::default(), Density::new(density),
                |label, _| match label {
                    ArcDialLabel::Maximum => ISize::new(width, max_label_height),
                    ArcDialLabel::Current => ISize::new(label_width, label_height),
                });
            let placed = measured.place(IRect::new(0, 0, width, height));
            let face = dial.geometry(placed);
            Some([face.center.x, face.center.y, face.radius, face.sweep, face.bead.x, face.bead.y,
                  placed.label.left as f32, placed.label.top as f32, placed.face_height as f32])
        });
        if let Some(values) = packet { out.set_region(env, 0, &values)?; }
        Ok(())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

/// Allocate the portable face at its final placed width. The paired press button shares this
/// row, and following rows keep their pre-existing gaps. Heights here are already physical pixels.
pub(crate) fn reserve_face<E>(
    page: &crate::window::Page, scene: &mut crate::window::Scene, intrinsic: &mut Option<i32>,
    measure_maximum: impl FnOnce(i32) -> Result<i32, E>,
) -> Result<(), E> {
    if !matches!(page.route.as_str(), "settings" | "onboarding") { return Ok(()) }
    let Some(&(index, bounds)) = scene.placements.iter().find(|(i, _)| page.items[*i].kind == "settings-clearance")
        else { return Ok(()) };
    let width = bounds.width();
    if width <= 0 { return Ok(()) }
    let maximum_height = measure_maximum(width)?;
    let measured = ArcDialMeasurement::measure(
        MeasureSpecs { width: MeasureSpec::exactly(width), height: MeasureSpec::Unspecified(0) },
        ArcDialMetrics::default(), Density::new(scene.density),
        |label, _| match label {
            ArcDialLabel::Maximum => ISize::new(width, maximum_height),
            ArcDialLabel::Current => ISize::new(0, 0),
        },
    );
    let extra = measured.size().height - bounds.height();
    if extra <= 0 { return Ok(()) }
    for (i, rect) in &mut scene.placements {
        let paired = i.checked_add(1) == Some(index) && page.items[*i].kind == "settings-calibration"
            && rect.top == bounds.top && rect.bottom == bounds.bottom;
        if *i == index || paired {
            rect.bottom += extra;
        } else if rect.top >= bounds.bottom {
            rect.top += extra;
            rect.bottom += extra;
        }
    }
    if let Some(bottom) = intrinsic { *bottom += extra; }
    Ok(())
}

//! Linux JVM tests observe the same projected changes before and after the mounted controller.
use super::{Controller, PUCKS, PointerPass, PointerPhaseEvent};
use jni::{EnvUnowned, errors::{Error, ThrowRuntimeExAndDefault}, objects::JObject, sys::jfloatArray};
use std::{cell::RefCell, collections::HashMap};

#[derive(Default)]
struct Trace {
    consume_main: Option<u64>,
    samples: Vec<f32>,
}

thread_local! { static TRACES: RefCell<HashMap<i64, Trace>> = RefCell::default(); }

pub(super) fn before(handle: i64, pass: PointerPass, event: &PointerPhaseEvent<'_>) -> Option<Vec<bool>> {
    TRACES.with_borrow(|traces| {
        let trace = traces.get(&handle)?;
        Some(event.changes().map(|change| {
            if pass == PointerPass::Main && trace.consume_main == Some(change.source.id) {
                change.consume();
            }
            change.consumed()
        }).collect())
    })
}

pub(super) fn after(handle: i64, pass: PointerPass, event: &PointerPhaseEvent<'_>, before: &[bool],
                    controller: &Controller, effect_count: usize) {
    TRACES.with_borrow_mut(|traces| {
        let Some(trace) = traces.get_mut(&handle) else { return };
        let pass = match pass { PointerPass::Initial => 0., PointerPass::Main => 1., PointerPass::Final => 2. };
        let pull = controller.pull();
        for (change, incoming) in event.changes().zip(before) {
            trace.samples.extend_from_slice(&[pass, change.source.id as f32, *incoming as u8 as f32,
                change.consumed() as u8 as f32, controller.dragging() as u8 as f32,
                pull.horizontal, pull.raw_vertical, effect_count as f32, controller.needs_frames() as u8 as f32]);
        }
    });
}

pub(super) fn clear_trace(handle: i64) {
    TRACES.with_borrow_mut(|traces| traces.remove(&handle));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekPhaseProbe_arm(
    _: EnvUnowned<'_>, _: JObject<'_>, handle: i64, consume_on_main_id: i64,
) {
    if PUCKS.with_borrow(|pucks| pucks.contains_key(&handle)) {
        TRACES.with_borrow_mut(|traces| traces.insert(handle, Trace {
            consume_main: u64::try_from(consume_on_main_id).ok(), samples: Vec::new(),
        }));
    }
}

fn array(mut incoming: EnvUnowned<'_>, values: &[f32]) -> jfloatArray {
    incoming.with_env(|env| -> Result<jfloatArray, Error> {
        let output = env.new_float_array(values.len())?;
        output.set_region(env, 0, values)?;
        Ok(output.into_raw())
    }).resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekPhaseProbe_read(
    incoming: EnvUnowned<'_>, _: JObject<'_>, handle: i64,
) -> jfloatArray {
    TRACES.with_borrow(|traces| array(incoming, traces.get(&handle).map_or(&[], |trace| trace.samples.as_slice())))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekPhaseProbe_snapshot(
    incoming: EnvUnowned<'_>, _: JObject<'_>, handle: i64,
) -> jfloatArray {
    PUCKS.with_borrow(|pucks| {
        let Some(puck) = pucks.get(&handle) else { return array(incoming, &[]) };
        let pull = puck.controller.pull();
        array(incoming, &[pull.horizontal, pull.raw_vertical, puck.controller.dragging() as u8 as f32,
            puck.controller.needs_frames() as u8 as f32])
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_app_smallthingz_reverb_NativeFineSeekPhaseProbe_clear(
    _: EnvUnowned<'_>, _: JObject<'_>, handle: i64,
) {
    clear_trace(handle);
}

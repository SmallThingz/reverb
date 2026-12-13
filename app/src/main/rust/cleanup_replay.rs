//! Fail-closed output cleanup journal replay. Android owns every I/O effect.
use crate::jni::{Env, Object, Value};
#[repr(i32)]
enum Step {
    Claim,
    Observe,
    Verify,
    ConfirmMissing,
    ConfirmParent,
    Delete,
}

fn may_retire(file: bool, claim: bool, effect: impl Fn(Step) -> Option<i32>) -> Option<bool> {
    use Step::*;
    if claim {
        match effect(Claim)? {
            0 => {}
            2 => return Some(effect(Delete)? == 1),
            _ => return Some(false),
        }
    }
    match effect(Observe)? {
        0 => {}
        1 => return Some(!file || effect(ConfirmMissing)? == 1),
        _ => return Some(false),
    }
    match effect(Verify)? {
        0 => Some(effect(Delete)? == 1),
        1 => Some(!file || effect(ConfirmParent)? == 1),
        _ => Some(false),
    }
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_OutputCleanupReplay_run(
    env: Env,
    _: Object,
    file: u8,
    claim: u8,
    callback: Object,
) -> u8 {
    if callback.is_null() {
        return 0;
    }
    let j = &**env;
    let ty = (j.get_object_class)(env, callback);
    if ty.is_null() {
        return 0;
    }
    let apply = (j.get_method_id)(env, ty, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    if apply.is_null() {
        return 0;
    }
    let effect = |step: Step| {
        let value = Value { int: step as i32 };
        let result = (j.call_int_a)(env, callback, apply, &value);
        ((j.exception_check)(env) == 0).then_some(result)
    };
    u8::from(may_retire(file != 0, claim != 0, effect).unwrap_or(false))
}

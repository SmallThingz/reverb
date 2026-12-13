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
    MatchExpected,
    Install,
    RevokeStaging,
    RetireSnapshot,
    RetireExact,
    ClaimFresh,
    ReplayClaim,
    SourceState,
    SourceChanged,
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

// Direct cleanup transfers verified staging authority to the exact pending
// record. Only canonical replay may settle an existing FILE claim. Check
// the entire snapshot after the source proof: a failed rename barrier can
// leave a missing source and a hidden claim under either token spelling.
fn suppress(file: bool, exact: bool, effect: impl Fn(Step) -> Option<i32>) -> Option<bool> {
    use Step::*;
    Some(match effect(Observe)? {
        0 => {
            effect(MatchExpected)? == 1
                && (!file || effect(Claim)? == 0)
                && (exact || effect(Install)? == 1)
                && effect(RevokeStaging)? == 1
                && effect(Delete)? == 1
                && effect(RetireExact)? == 1
        }
        1 => {
            (!file || (effect(ConfirmMissing)? == 1 && effect(Claim)? == 0))
                && effect(RevokeStaging)? == 1
                && effect(RetireSnapshot)? == 1
        }
        _ => false,
    })
}

// Direct cleanup and journal replay share this FILE claim settlement. A
// legacy claim can be restored, but never gives new deletion authority.
fn settle_file(authority: bool, claim: i32, effect: impl Fn(Step) -> Option<i32>) -> Option<bool> {
    use Step::*;
    let result = match claim {
        0 if authority => effect(ClaimFresh)?,
        2 => effect(ReplayClaim)?,
        _ => return Some(false),
    };
    // FileDeletionClaimResult: DELETED, MISMATCH_PRESERVED, RETRY.
    if !authority || !matches!(result, 0 | 1) || effect(ConfirmParent)? != 1 {
        return Some(false);
    }
    if result == 1 {
        return Some(true);
    }
    Some(match effect(SourceState)? {
        0 => effect(SourceChanged)? == 1, // regular file: do not retire the original owner
        1 | 3 => true,                    // missing or no longer regular
        _ => false,                       // unavailable
    })
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_OutputCleanupReplay_route(
    env: Env,
    _: Object,
    route: i32,
    flag: u8,
    state: i32,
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
    let allowed = flag != 0;
    let result = match route {
        0 if matches!(state, 0 | 1) => may_retire(allowed, state == 1, effect),
        1 if matches!(state, 0 | 1) => suppress(allowed, state == 1, effect),
        2 => settle_file(allowed, state, effect),
        _ => None,
    };
    u8::from(result.unwrap_or(false))
}

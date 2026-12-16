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
    Advance,
    AdvanceRetiring,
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

// The host advances one snapshot cursor. Advancing releases the previous
// row before acquiring another, and only AdvanceRetiring may commit removal
// of its exact raw receipt. Pending platform exceptions stop before advance;
// the host's outer finally must release any owned FILE row without retiring it.
fn replay_journal(effect: impl Fn(Step) -> Option<i32>) -> Option<bool> {
    use Step::*;
    let mut retired = false;
    loop {
        let (file, claim) = match effect(if retired { AdvanceRetiring } else { Advance })? {
            0 => return Some(true),
            4 => (false, false),
            5 => (true, false),
            7 => (true, true),
            _ => return Some(false),
        };
        retired = may_retire(file, claim, &effect)?;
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
        3 if !allowed && state == 0 => replay_journal(effect),
        _ => None,
    };
    u8::from(result.unwrap_or(false))
}

// One symbol for both phases, so a mismatched library fails before publication.
#[export_name = "Java_app_smallthingz_reverb_OutputCleanupReplay_stageRecovery"]
pub extern "system" fn stage_recovery(
    _: Env, _: Object, op: i32, code: i32, flag: u8, tracked: u8, format: i32,
) -> i32 {
    match op {
        // Plan: (kind, current, tracked, format). Never promote COPY, a live
        // session or an inconsistent marker. Format 0 queries eligibility only.
        0 if flag == 0 => match (code, tracked, format) {
            (1, _, 0) | (2, 1, 0) => 1,
            (1, 0, 1) => 1, // fresh WAV proof
            (2, 1, 1) => 2, // WAV observation against marker
            (2, 1, 2) => 3, // marker-backed FLAC
            _ => 0,
        },
        // Receipt: (previous, published). Earlier success still requires
        // relisting, but never grants retirement for a later failed publish.
        1 if tracked == 0 && format == 0 => match (code, flag) {
            (0..=2, 1) => 3, // retire this exact proof and relist
            (2, _) => 2,     // relist without retirement
            _ => 1,          // refresh suppression only
        },
        _ => 0,
    }
}

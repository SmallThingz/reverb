//! Restart, publication and destructive effects. I/O runs synchronously on
//! the caller's existing executor with an exception barrier at every step.
use super::{int, Env, Object};
#[repr(i32)]
enum Effect {
    ClaimState,
    Replay,
    Parent,
    FileState,
    ProviderState,
    ConfirmMissing,
    Pinned,
    Fingerprint,
    SameObject,
    MatchDigest,
    TargetCurrent,
    Recheck,
    Delete,
    Restore,
    TryClaim,
    ReserveState,
    Regular,
    Observe,
    ObserveVerified,
    Available,
    Eligible,
    FreshProof,
    Receipt,
    SameTarget,
    SameTree,
    Catalog,
}
const HOLD: i32 = 0;
const RETIRE: i32 = 1;
const CLEAN: i32 = 2;

// A planned deletion (even the "deleted" phase) can never start another physical
// deletion after process death. Only an existing claim permits REPLAY. Keep the
// catalog when a different asset was restored, or a present source reappears.
fn replay(has_claim: bool, file: bool, known: bool, effect: &impl Fn(Effect) -> Option<i32>) -> Option<i32> {
    use Effect::*;
    let clean = if known { CLEAN } else { RETIRE };
    if has_claim {
        match effect(ClaimState)? {
            0 => {
                return Some(match effect(Replay)? {
                    result @ (0 | 1) if effect(Parent)? == 1 => {
                        if result == 0 {
                            clean
                        } else {
                            RETIRE
                        }
                    }
                    _ => HOLD,
                })
            }
            1 => {}
            _ => return Some(HOLD),
        }
    }
    if !file && !known {
        return Some(RETIRE);
    }
    let state = effect(if file { FileState } else { ProviderState })?;
    Some(match state {
        0 => RETIRE,
        1 if !file || effect(ConfirmMissing)? == 1 => clean,
        _ => HOLD,
    })
}

// Two independent gates: a claimed file must match the original inode+bytes,
// and a move's destination must still match. Re-read the claimed identity last.
// Distinguish unavailable evidence from a mismatched object we must preserve.
fn claimed(restore: bool, moving: bool, effect: &impl Fn(Effect) -> Option<i32>) -> Option<i32> {
    use Effect::*;
    let preserve = || Some(if restore && effect(Restore)? == 1 { 2 } else { HOLD });
    if effect(Pinned)? != 1 {
        return preserve();
    }
    if effect(Fingerprint)? != 1 {
        return Some(HOLD);
    }
    if effect(SameObject)? != 1
        || effect(MatchDigest)? != 1
        || (moving && effect(TargetCurrent)? != 1)
        || effect(Recheck)? != 1
    {
        return preserve();
    }
    Some(if effect(Delete)? == 1 { 1 } else { HOLD })
}

#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_effects"]
unsafe extern "system" fn effects(
    env: Env,
    _: Object,
    operation: i32,
    first: u8,
    second: u8,
    third: u8,
    callback: Object,
) -> i32 {
    if callback.is_null() {
        return HOLD;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, callback);
    if class.is_null() {
        return HOLD;
    }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    if apply.is_null() {
        return HOLD;
    }
    let call = |n: i32| {
        let value = (j.call_int_a)(env, callback, apply, &int(n));
        ((j.exception_check)(env) == 0).then_some(value)
    };
    let effect = |step: Effect| call(step as i32);
    (match operation {
        1 => replay(first != 0, second != 0, third != 0, &effect),
        2 => claimed(first != 0, second != 0, &effect),
        3 => match effect(Effect::TryClaim) {
            Some(1) => Some(1),
            Some(2) => Some(i32::from(effect(Effect::ClaimState) == Some(0))),
            _ => None,
        },
        4 => recover_name(first != 0, call),
        5 => completion(first != 0, second != 0, third != 0, &effect),
        6 => preserve_moved(first != 0, second != 0, third != 0, call),
        11..=14 => recover_copy(operation - 10, first != 0, &effect),
        _ => None,
    })
    .unwrap_or(HOLD)
}

// A logical move is complete only with a successful durability barrier.
// Once a move succeeded but fsync did not, never try another move with that
// claim. An original-path collision may instead produce a visible recovery.
fn recover_name(original: bool, call: impl Fn(i32) -> Option<i32>) -> Option<i32> {
    if original {
        match call(-1)? {
            1 => return Some(1),
            2 => {}
            _ => return Some(0),
        }
    }
    for candidate in 0..10_000 {
        match call(candidate)? {
            1 => return Some(1),
            2 => {}
            _ => return Some(0),
        }
    }
    Some(0)
}

// A visible unexpected object gets suppression-only protection *before*
// rollback. Never short-circuit restoration or its barrier on suppression.
// A failed original move (collision, I/O or security) admits a recovery name;
// thereafter only a collision admits another. A completed move irrevocably
// ends name selection, even when its parent barrier fails.
fn preserve_moved(
    publication: bool,
    suppressed: bool,
    parent: bool,
    call: impl Fn(i32) -> Option<i32>,
) -> Option<i32> {
    if publication && !parent {
        return Some(i32::from(suppressed));
    }
    let moved = match call(-1)? {
        1 => true,
        2 | 3 if parent => recover_name(false, &call)? == 1,
        _ => false,
    };
    let durable = moved && call(-2)? == 1;
    Some(i32::from(durable || suppressed))
}

fn completion(
    media: bool,
    selected: bool,
    nonempty: bool,
    effect: &impl Fn(Effect) -> Option<i32>,
) -> Option<i32> {
    use Effect::*;
    if selected && effect(Eligible)? != 1 {
        return Some(HOLD);
    }
    if effect(FreshProof)? != 1 {
        return Some(HOLD);
    }
    let upgrade = media && effect(Receipt)? != 1;
    if upgrade || nonempty {
        if effect(Available)? != 1
            || effect(if upgrade { SameTarget } else { SameTree })? != 1
            || effect(Catalog)? != 1
        {
            return Some(HOLD);
        }
    }
    Some(1)
}

// A reservation never grants write authority. An incomplete created inode
// must be preserved; only an independently verified same inode can be forced
// and published. Android owns all fsyncs, handles and journal CAS operations.
fn recover_copy(phase: i32, named: bool, effect: &impl Fn(Effect) -> Option<i32>) -> Option<i32> {
    use Effect::*;
    let step =
        |seen: bool, same: bool, complete: bool| crate::journal_wire::copy_recovery(phase, seen, same, complete);
    let access = step(false, named, false);
    if access == 1 && (effect(ReserveState)? == 1 || effect(Regular)? == 0) {
        return Some(10);
    }
    match access {
        1 | 2 | 3 => {
            if effect(if access == 3 { ObserveVerified } else { Observe })? != 1 {
                return Some(11);
            }
        }
        _ => return Some(0),
    };
    let matches = match access {
        2 => effect(SameObject)? == 1,
        3 => effect(SameTarget)? == 1,
        _ => false,
    };
    let complete = access == 2 && matches && effect(MatchDigest)? == 1;
    Some(step(true, matches, complete))
}

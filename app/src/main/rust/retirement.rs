//! Synchronous cleanup of retired PCM under the store and durable-pin monitors.
//! Keep the exact hidden claim until either its unlink or its preservation is
//! durable; the ID stays owned until the last marker-removal barrier succeeds.
use crate::jni::{Env, Object, Value};

#[repr(i32)]
enum Step {
    Pinned,
    Defer,
    Recover,
    PendingMarker,
    ForceMarker,
    ClearBarrier,
    ExistingClaim,
    ForceChunks,
    SourceState,
    Regular,
    Proof,
    PreserveSource,
    Acquire,
    Invalidate,
    ClaimState,
    ClaimProof,
    Unlink,
    PreserveClaim,
    ForgetClaim,
    RemoveMarker,
    Release,
    Remember,
    Unavailable,
    NotRegular,
}

fn settle(replay_only: bool, effect: impl Fn(Step) -> Option<i32>) -> Option<bool> {
    use Step::*;
    let done = |step| Some(effect(step)? == 1);
    let hold = || {
        effect(Remember)?;
        Some(false)
    };
    let unavailable = |reason| {
        effect(Remember)?;
        effect(reason)?;
        Some(false)
    };
    let marker = || if done(RemoveMarker)? { done(Release) } else { hold() };
    let blocked = || {
        if effect(Pinned)? == 0 {
            return Some(false);
        }
        effect(Defer)?;
        Some(true)
    };
    if !replay_only {
        if blocked()? {
            return Some(false);
        }
        effect(Recover)?;
        if done(PendingMarker)? {
            if !done(ForceMarker)? {
                return hold();
            }
            effect(ClearBarrier)?;
        }
        if done(ExistingClaim)? {
            // The rename may have been visible before its parent was synced.
            if !done(ForceChunks)? {
                return hold();
            }
        } else {
            match effect(SourceState)? {
                0 => {}
                1 => return if done(ForceChunks)? { marker() } else { hold() },
                _ => return unavailable(Unavailable),
            }
            if !done(Regular)? {
                return unavailable(NotRegular);
            }
            match effect(Proof)? {
                1 => {
                    if !done(Acquire)? {
                        return hold();
                    }
                }
                0 => return if done(PreserveSource)? { marker() } else { hold() },
                _ => return Some(false), // retry already registered by the I/O adapter
            }
        }
    }

    // Pin ownership can change during the handoff. A changed or unreadable
    // post-rename inode can be quarantined, never deleted from the old proof.
    if blocked()? {
        return Some(false);
    }
    effect(Invalidate)?;
    let settled = match effect(ClaimState)? {
        1 => done(ForceChunks)?,
        0 => done(if done(ClaimProof)? { Unlink } else { PreserveClaim })?,
        _ => return unavailable(Unavailable),
    };
    if !settled {
        return hold();
    }
    effect(ForgetClaim)?;
    marker()
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_retire"]
unsafe extern "system" fn retire(env: Env, _: Object, replay_only: u8, callback: Object) -> u8 {
    if callback.is_null() {
        return 0;
    }
    let j = &**env;
    let class = (j.get_object_class)(env, callback);
    if class.is_null() {
        return 0;
    }
    let apply = (j.get_method_id)(env, class, c"applyAsInt".as_ptr(), c"(I)I".as_ptr());
    if apply.is_null() {
        return 0;
    }
    let result = settle(replay_only != 0, |step| {
        let value = (j.call_int_a)(env, callback, apply, &Value { int: step as i32 });
        ((j.exception_check)(env) == 0).then_some(value)
    });
    u8::from(result.unwrap_or(false))
}

// A five-word legacy marker still explains an absence but carries no
// descriptor binding; only a checksum-validated v3 can authorize recovery.
// The caller checks the original object separately on the live descriptor.
#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_matchesRetirement"]
unsafe extern "system" fn matches(
    env: Env,
    _: Object,
    fields: Object,
    id: i64,
    created: i64,
    rate: i32,
    channels: i32,
    format: i32,
    payload: i64,
    frames: i64,
    checksum: i32,
    generation: i64,
) -> u8 {
    let j = &**env;
    if fields.is_null() || (j.get_array_length)(env, fields) != 10 {
        return 0;
    }
    let mut original = [0i64; 9];
    (j.get_long_region)(env, fields, 0, 9, original.as_mut_ptr());
    u8::from(
        (j.exception_check)(env) == 0
            && original
                == [
                    id,
                    created,
                    i64::from(rate),
                    i64::from(channels),
                    i64::from(format),
                    payload,
                    frames,
                    i64::from(checksum),
                    generation,
                ],
    )
}

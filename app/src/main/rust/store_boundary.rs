//! Cold store transitions. The monitor, descriptor and original PCM remain
//! with the caller. No native reference or pin crosses an Android effect.
use crate::{
    capture_writer::{encode_chunk_slot, reverb_writer_grant, reverb_writer_prefix},
    capture_writer_jni::write_chunk_bytes,
    jni::{Env, Object, Value},
};

struct Effects {
    env: Env,
    owner: Object,
    method: Object,
}

impl Effects {
    unsafe fn new(env: Env, owner: Object) -> Option<Self> {
        if owner.is_null() {
            return None;
        }
        let j = &**env;
        let class = (j.get_object_class)(env, owner);
        if class.is_null() {
            return None;
        }
        let method = (j.get_method_id)(env, class, c"applyAsLong".as_ptr(), c"(JJ)J".as_ptr());
        (!method.is_null()).then_some(Self { env, owner, method })
    }

    unsafe fn send(&self, step: i64, value: i64) -> Option<i64> {
        let j = &**self.env;
        let result = (j.call_long_a)(
            self.env,
            self.owner,
            self.method,
            [Value { long: step }, Value { long: value }].as_ptr(),
        );
        ((j.exception_check)(self.env) == 0).then_some(result)
    }
}

// The new format is visible only after finalizing the previous active chunk.
// A zero limit disables appends without clearing exportable history.
const TIME: i32 = 1;
const LOOPING: i32 = 2;
const TERMINAL: i32 = 4;
const PROBE: i32 = 4;
const INTERIOR: i32 = 8;

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_limit"]
extern "system" fn limit(_: Env, _: Object, mode: i32, requested: i64, frame: i32) -> i64 {
    normalize(mode, requested, frame)
}

fn normalize(mode: i32, requested: i64, frame: i32) -> i64 {
    let n = requested.max(0);
    if mode & TIME != 0 {
        n
    } else if frame <= 0 {
        0
    } else {
        n - n % i64::from(frame)
    }
}

#[repr(i64)]
enum Step {
    Changed,
    Active,
    Finalize,
    Apply,
    Grant,
    Interior,
    Exceeded,
    ClearPending,
    MarkPending,
    TrimLoop,
    TrimSingle,
    ActiveHeader,
    RetryRecords,
    RetryMarkers,
    Index,
    Preservation,
    Loaded,
    CloseAccess,
    Closed,
    Eligible,
    NeedsMore,
    LoopStep,
    SingleStep,
    Empty,
    RemoveFirst,
    FinishClear,
}

struct Request {
    mode: i32,
    limit: i64,
    rate: i32,
    channels: i32,
    sample: i32,
    deferred: bool,
}

fn configure(req: Request, call: impl Fn(Step, i64) -> Option<i64>) -> Option<()> {
    use Step::*;
    if !matches!(req.sample, 1 | 2 | 4) {
        return None;
    }
    let (rate, channels) = if req.rate > 0 && (1..=2).contains(&req.channels) {
        (req.rate, req.channels)
    } else {
        (0, 0)
    };
    let geometry = i64::from(rate) << 32 | i64::from(channels);
    let frame = channels * req.sample;
    let mode = req.mode & (TIME | LOOPING);
    let looping = mode & LOOPING != 0;
    let normalized = normalize(mode, req.limit, frame);
    let effect = |step| call(step, 0);
    let mut sealed = false;
    if call(Changed, geometry)? != 0 || normalized == 0 {
        sealed = effect(Active)? != 0;
        effect(Finalize)?;
    }
    call(Apply, normalized)?;
    let grant = reverb_writer_grant(mode | PROBE, normalized, rate, frame);
    call(Grant, grant)?;
    if grant < 0 {
        call(Interior, reverb_writer_grant(mode | INTERIOR, normalized, rate, frame))?;
    }
    if looping && effect(Active)? != 0 && effect(Exceeded)? != 0 {
        effect(Finalize)?;
        sealed = true;
    }
    let clean = if normalized == 0 {
        ClearPending
    } else if req.deferred {
        MarkPending
    } else if looping {
        TrimLoop
    } else {
        TrimSingle
    };
    let changed = effect(clean)? != 0;
    if changed || sealed {
        effect(Index)?;
    }
    Some(())
}

fn transition(operation: i32, req: Request, call: impl Fn(Step, i64) -> Option<i64>) -> Option<i32> {
    use Step::*;
    let effect = |step| call(step, 0);
    let retries = || {
        effect(RetryRecords)?;
        effect(RetryMarkers)
    };
    match operation {
        0 => configure(req, &call)?,
        1 => {
            effect(ActiveHeader)?;
            retries()?;
            effect(Index)?;
        }
        2 => {
            // Normal close accumulates faults; terminal uncertainty forbids
            // checkpoint work and allows only the outstanding descriptor close.
            if req.mode & TERMINAL != 0 {
                effect(CloseAccess)?;
            } else {
                effect(Preservation)?;
                if effect(Loaded)? != 0 {
                    effect(ActiveHeader)?;
                    retries()?;
                    effect(Index)?;
                    effect(CloseAccess)?;
                }
            }
            effect(Closed)?;
        }
        3 => {
            // Result flags: progressed, needs more, blocked, lease blocked.
            if req.deferred {
                let result = effect(Eligible)?;
                if result >= 0 {
                    let progress = if result == 1 { 1 } else { 4 };
                    return Some(progress | if effect(NeedsMore)? != 0 { 2 } else { 0 });
                }
            }
            if effect(NeedsMore)? == 0 {
                effect(ClearPending)?;
                return Some(0);
            }
            let result = effect(if req.mode & LOOPING != 0 { LoopStep } else { SingleStep })?;
            if effect(NeedsMore)? != 0 {
                effect(MarkPending)?;
                return Some(match result {
                    0 => 3,
                    1 => 14,
                    _ => 6,
                });
            }
            effect(ClearPending)?;
            if result == 0 {
                effect(Index)?;
                return Some(1);
            }
        }
        4 | 5 => {
            let one = operation == 5;
            let empty = effect(Empty)? != 0;
            if !empty {
                loop {
                    effect(RemoveFirst)?;
                    if effect(Empty)? != 0 {
                        break;
                    }
                    if one {
                        return Some(0);
                    }
                }
            }
            effect(ClearPending)?;
            effect(FinishClear)?;
            if one && empty {
                return Some(2);
            }
            effect(Index)?;
            return Some(1);
        }
        _ => return None,
    }
    Some(0)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_boundary"]
unsafe extern "system" fn boundary(
    env: Env,
    _: Object,
    operation: i32,
    mode: i32,
    limit: i64,
    rate: i32,
    channels: i32,
    sample: i32,
    deferred: u8,
    callback: Object,
) -> i32 {
    let Some(io) = Effects::new(env, callback) else {
        return -1;
    };
    let request = Request {
        mode,
        limit,
        rate,
        channels,
        sample,
        deferred: deferred != 0,
    };
    transition(operation, request, |step, value| io.send(step as i64, value)).unwrap_or(-1)
}

// A short write owns exactly its complete frame prefix. Never trim a torn
// frame until independently preserved; both size and position must agree.
#[repr(i64)]
enum Partial {
    Observe,
    Commit,
    Preserve,
    Restore,
    Length,
    Position,
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_partial"]
unsafe extern "system" fn partial(
    env: Env,
    _: Object,
    start: i64,
    requested: i32,
    frame: i32,
    callback: Object,
) -> i32 {
    use Partial::*;
    let Some(io) = Effects::new(env, callback) else {
        return -1;
    };
    let call = |step: Partial, value| io.send(step as i64, value);
    (|| {
        let observed = call(Observe, 0)?;
        let prefix = reverb_writer_prefix(start, observed, requested, frame);
        if prefix < 0 {
            return Some(0);
        }
        if prefix > 0 {
            call(Commit, i64::from(prefix))?;
        }
        let end = start + i64::from(prefix);
        if observed != end {
            call(Preserve, end)?;
        }
        call(Restore, end)?;
        let actual = call(Length, 0)?;
        let position = call(Position, 0)?;
        Some(if actual == end && position == end { 1 } else { -1 })
    })()
    .unwrap_or(-1)
}

// Keep a single JVM-to-native crossing at the slot boundary. The descriptor
// owner installs this generation before I/O and restores the prior on failure.
#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_advanceSlot"]
unsafe extern "system" fn advance(
    env: Env,
    _: Object,
    dest: Object,
    previous: i64,
    state: i32,
    checksum: i32,
    payload: i64,
    frames: i64,
) -> i32 {
    let generation = if previous == i64::MAX { 1 } else { previous + 1 };
    let slot = encode_chunk_slot(generation, state, checksum, payload, frames);
    if !write_chunk_bytes(env, dest, &slot) {
        return -1;
    }
    if generation & 1 == 0 {
        88
    } else {
        48
    }
}

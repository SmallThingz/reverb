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

// The fast path for ordinary PCM never enters this protocol. Only a marker
// or a structurally valid crash-left claim reaches the synchronous owner.
#[repr(i64)]
enum Cold {
    Match,
    SameObject,
    Bind,
    Pinned,
    Unblock,
    Keep,
    Verify,
    Replay,
    Ambiguous,
    Claim,
    Unlink,
    Preserve,
    Stage,
    Chunks,
    Next,
    Absent,
    Recheck,
    Remove,
    Markers,
    Release,
}

const RETIREMENT_BATCH: usize = 64;

fn flush_batch(ids: &mut [i32], call: &impl Fn(Cold, i64) -> Option<i64>) -> Option<()> {
    use Cold::*;
    if ids.is_empty() {
        return Some(());
    }
    // First persist the missing numeric paths. Re-read pin and path evidence:
    // a changed or unavailable path retains its marker. Compact in-place.
    call(Chunks, 0)?;
    let mut removed = 0;
    for i in 0..ids.len() {
        let id = i64::from(ids[i] as u32);
        if call(Recheck, id)? == 1 {
            call(Remove, id)?;
            ids[removed] = ids[i];
            removed += 1;
        }
    }
    if removed != 0 {
        call(Markers, 0)?;
        for &id in &ids[..removed] {
            call(Release, i64::from(id as u32))?;
        }
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_cold"]
unsafe extern "system" fn cold(
    env: Env,
    _: Object,
    operation: i32,
    deferred: u8,
    count: i32,
    queued: Object,
    callback: Object,
) -> i32 {
    use Cold::*;
    let j = &**env;
    if queued.is_null()
        || (j.get_array_length)(env, queued) != RETIREMENT_BATCH as i32
        || !(0..RETIREMENT_BATCH as i32).contains(&count)
        || !(0..=2).contains(&operation)
    {
        return -1;
    }
    (|| {
        let io = Effects::new(env, callback)?;
        let call = |step: Cold, arg| io.send(step as i64, arg);
        let effect = |step| call(step, 0);
        let mut count = count as usize;
        if operation != 2 {
            let hidden = operation == 1;
            if effect(Match)? != 1 || (!hidden && effect(SameObject)? != 1) {
                if hidden {
                    return Some(0); // caller quarantines the unowned hidden file
                }
                effect(Ambiguous)?;
                return Some(count as i32);
            }
            if !hidden {
                effect(Bind)?;
            }
            let pinned = effect(Pinned)? != 0;
            if !pinned {
                effect(Unblock)?;
            }
            if pinned || deferred != 0 {
                if hidden && effect(SameObject)? != 1 {
                    return Some(0);
                }
                call(Keep, i64::from(pinned))?;
                return Some(if hidden { 1 } else { count as i32 });
            }
            if hidden {
                // Replay revalidates the complete descriptor again immediately
                // before settlement; false cannot become a successful release.
                if effect(Verify)? != 1 {
                    return Some(0);
                }
                return (effect(Replay)? == 1).then_some(1);
            }
            effect(Claim)?;
            effect(if call(Verify, 1)? == 1 { Unlink } else { Preserve })?;
            call(Stage, count as i64)?;
            count += 1;
            if count < RETIREMENT_BATCH {
                return Some(count as i32);
            }
        }

        // Copy only a complete or final numeric batch. Never hold an array
        // lease across Java I/O or let a pending exception run a second step.
        let mut ids = [0i32; RETIREMENT_BATCH];
        if count != 0 {
            (j.get_int_region)(env, queued, 0, count as i32, ids.as_mut_ptr());
            if (j.exception_check)(env) != 0 {
                return None;
            }
            flush_batch(&mut ids[..count], &call)?;
        }
        if operation == 2 {
            count = 0;
            loop {
                let id = effect(Next)?;
                if id == -1 {
                    break;
                }
                let key = u32::try_from(id).ok()?;
                if call(Absent, id)? == 1 {
                    ids[count] = key as i32;
                    count += 1;
                    if count == RETIREMENT_BATCH {
                        flush_batch(&mut ids, &call)?;
                        count = 0;
                    }
                }
            }
            flush_batch(&mut ids[..count], &call)?;
        }
        Some(0)
    })()
    .unwrap_or(-1)
}

// Only an unchanged revision and a positively absent destination can
// authorize a second copy. Neither a failed move nor a failed observation
// by itself proves that the source still owns the bytes.
#[repr(i32)]
enum Preserve {
    Move,
    SourcePresent,
    SourceMissing,
    TargetMissing,
    Unchanged,
    Moved,
    SyncTarget,
    SyncSource,
    Release,
    Uncertain,
    Changed,
    PendingChanged,
    Copy,
    VerifyTarget,
    VerifySource,
    VerifyIdentity,
    CommitCopy,
    Claim,
    Proof,
    Unlink,
    Rescue,
}

fn preserve(operation: i32, call: impl Fn(Preserve) -> Option<bool>) -> Option<bool> {
    use Preserve::*;
    let fail = |reason| {
        call(reason)?;
        Some(false)
    };
    let require = |step| call(step)?.then_some(());
    let sync = || {
        require(SyncTarget)?;
        require(SyncSource)
    };
    match operation {
        0 => {
            require(Move)?;
            if call(Moved)? && call(SourceMissing)? {
                sync()?;
                if !call(Moved)? {
                    return fail(Changed);
                }
                return call(Release);
            }
            if !call(TargetMissing)? || !call(Unchanged)? {
                return fail(Uncertain);
            }
            require(Release)?;
        }
        1 => {
            // A transient inspection error can hide a no-op. Otherwise
            // replay both barriers against the same object, never a new move.
            if call(SourcePresent)? && call(TargetMissing)? && call(Unchanged)? {
                return call(Release);
            }
            let owned = || Some(call(SourceMissing)? && call(Moved)?);
            if !owned()? {
                return fail(PendingChanged);
            }
            sync()?;
            if !owned()? {
                return fail(PendingChanged);
            }
            return call(Release);
        }
        2 => {} // torn frame evidence: retain original for the append owner
        _ => return None,
    }
    for step in [Copy, VerifyTarget, VerifySource, VerifyIdentity, CommitCopy] {
        require(step)?;
    }
    if operation == 2 {
        return Some(true);
    }
    require(Claim)?;
    call(if call(Proof)? { Unlink } else { Rescue })
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_preserve"]
unsafe extern "system" fn preserve_jni(env: Env, _: Object, operation: i32, owner: Object) -> u8 {
    let Some(test) = crate::recorder::predicate(env, owner) else {
        return 0;
    };
    u8::from(preserve(operation, |step| test(step as i32)).unwrap_or(false))
}

// Retention scheduler. The JVM exposes the live deque/identity and force
// effects; eager suffix geometry and the mutation order live in Rust.
#[repr(i64)]
enum Shrink {
    ActiveSync,
    Pending,
    Pin,
    ForceActive,
    Mark,
    Retire,
    Shorten,
    Next,
    Count,
    Tile,
    Prepare,
    RefreshTail,
    Exceeds,
}

const PROGRESSED: i32 = 0;
const LEASE_BLOCKED: i32 = 1;
const BLOCKED: i32 = 2;

fn shorten_loop(
    first_cut: i64,
    deferred: bool,
    exact: bool,
    call: impl Fn(Shrink, i64) -> Option<i64>,
) -> Option<i32> {
    use Shrink::*;
    let query = |step| Some(call(step, 0)? != 0);
    let mark = |pending| call(Mark, i64::from(pending));
    let mut cut = first_cut;
    let mut outcome = BLOCKED;
    loop {
        if cut == 0 || cut == -1 {
            if !deferred {
                mark(exact && cut == -1)?;
            }
            return Some(outcome);
        }
        if query(ActiveSync)? && !(query(Pending)? && query(Pin)? && cut > 0) {
            call(ForceActive, 0)?;
        }
        if !deferred {
            mark(false)?;
        }
        if cut == -2 {
            call(Retire, i64::from(deferred))?;
        } else if query(Pin)? {
            mark(true)?;
            return Some(if deferred { LEASE_BLOCKED } else { outcome });
        } else {
            call(Shorten, cut)?;
        }
        outcome = PROGRESSED;
        if deferred {
            return Some(outcome);
        }
        cut = call(Next, 0)?;
    }
}

unsafe fn shorten_suffix(
    env: Env,
    catalog: Object,
    mode: i32,
    limit: i64,
    deferred: bool,
    io: &Effects,
) -> Option<i32> {
    use Shrink::*;
    use crate::capture_writer::one_shot_suffix;
    let j = &**env;
    let call = |step: Shrink, arg| io.send(step as i64, arg);
    if catalog.is_null() || (j.get_array_length)(env, catalog) < 6 + 4 * 48 {
        return None;
    }
    let count = i32::try_from(call(Count, 0)?).ok()?;
    // Keep only the current row block. No array lease crosses a JVM effect.
    let mut tile = [0i64; 6 + 4 * 48];
    if deferred {
        (j.get_long_region)(env, catalog, 0, 2, tile.as_mut_ptr());
        if (j.exception_check)(env) != 0 {
            return None;
        }
    }
    let mut remaining = if deferred { count.min(1) } else { count };
    let mut retire = -1;
    while remaining > 0 {
        let rows = remaining.min(48);
        call(Tile, i64::from(rows))?;
        (j.get_long_region)(env, catalog, 6, rows * 4, tile[6..].as_mut_ptr());
        if (j.exception_check)(env) != 0 {
            return None;
        }
        retire = one_shot_suffix(&mut tile[..6 + 4 * rows as usize], remaining, mode, limit, deferred)?;
        if retire >= 0 {
            break;
        }
        remaining -= rows;
    }
    if deferred && retire < 0 {
        return Some(BLOCKED);
    }
    let keep = tile[2];
    call(Prepare, i64::from(retire.max(0)) << 32 | keep)?;
    if keep > 0 && call(Pin, 0)? != 0 {
        call(Mark, 1)?;
        return Some(LEASE_BLOCKED);
    }
    // Each successor marker must have settled before the prior row is cut.
    for ordinal in 0..retire {
        call(Retire, i64::from(ordinal))?;
    }
    if keep > 0 {
        call(Shorten, keep)?;
    }
    call(RefreshTail, 0)?;
    if !deferred {
        call(Mark, call(Exceeds, 0)?)?;
    }
    Some(PROGRESSED)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_shrink"]
unsafe extern "system" fn shrink(
    env: Env, _: Object, mode: i32, limit: i64, first_cut: i64, deferred: u8, exact: u8, catalog: Object, owner: Object,
) -> i32 {
    let Some(io) = Effects::new(env, owner) else { return -1 };
    let result = if catalog.is_null() {
        shorten_loop(first_cut, deferred != 0, exact != 0, |step, arg| io.send(step as i64, arg))
    } else {
        shorten_suffix(env, catalog, mode, limit, deferred != 0, &io)
    };
    result.unwrap_or(-1)
}

#[repr(i64)]
enum Truncate {
    PinAndDisarm,
    RequireUnreferenced,
    InvalidSpan,
    Finalize,
    Markers,
    Prepare,
    Open,
    Copy,
    Seal,
    Close,
    ReadReplacement,
    Move,
    ReadTarget,
    Matches,
    Original,
    Uncertain,
    Install,
    Force,
    Restore,
}

fn truncate(
    payload: i64, offset: i64, keep: i64, frame: i32, rate: i32, created: i64,
    call: impl Fn(Truncate, i64) -> Option<i64>,
) -> Option<i64> {
    use Truncate::*;
    let effect = |step| call(step, 0);
    effect(PinAndDisarm)?;
    effect(RequireUnreferenced)?;
    let suffix = crate::capture_writer::reverb_writer_trim_suffix(payload, offset, keep, frame);
    if suffix < 0 {
        effect(InvalidSpan)?;
        return None;
    }
    effect(Finalize)?;
    if suffix != 0 {
        effect(Markers)?;
    }
    let frames = offset / i64::from(frame);
    let advance = frames.wrapping_mul(1000) / i64::from(rate.max(1));
    let timestamp = if advance > 0 { created.saturating_add(advance) } else { created.wrapping_add(advance) };
    call(Prepare, timestamp)?;
    effect(Open)?;
    call(Copy, suffix)?;
    call(Seal, keep / i64::from(frame))?;
    effect(Close)?;
    effect(ReadReplacement)?;
    if effect(Move)? == 0 {
        effect(ReadTarget)?;
        // When a rename throws, an exact digest of the new object wins,
        // then an exact digest of the original. Anything else poisons writes.
        if call(Matches, 1)? == 0 {
            effect(if call(Matches, 0)? != 0 { Original } else { Uncertain })?;
            return None;
        }
    }
    // A successful rename changed the object even if the directory force
    // fails. Readers must see the new geometry before observing that error.
    effect(Install)?;
    effect(Force)?;
    if suffix == 0 {
        effect(Restore)?;
    }
    Some(0)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_truncate"]
unsafe extern "system" fn truncate_jni(
    env: Env, _: Object, payload: i64, offset: i64, keep: i64, frame: i32, rate: i32, created: i64, owner: Object,
) -> u8 {
    let Some(io) = Effects::new(env, owner) else { return 0 };
    u8::from(truncate(payload, offset, keep, frame, rate, created, |step, arg| io.send(step as i64, arg)).is_some())
}

#[repr(i64)]
enum Reopen {
    Pin,
    Scratch,
    Checksum,
    Access,
    Preserve,
    Length,
    Close,
    Seal,
}

fn reopen_active(
    actual: i64, aligned: i64, durable: i64, checksum: i32,
    call: impl Fn(Reopen, i64) -> Option<i64>,
) -> Option<i32> {
    use Reopen::*;
    if aligned == 0 {
        return Some(0); // too short/long or invalid base geometry: no mutation admitted
    }
    // Even a disproved ACTIVE checkpoint cannot escape a live durable pin.
    call(Pin, 0)?;
    if aligned < 0 {
        return Some(0);
    }
    call(Scratch, aligned.min(65536))?;
    if durable > 0 && call(Checksum, durable)? != i64::from(checksum) {
        return Some(0); // never bless already durable, changed PCM with a new CRC
    }
    let end = 128 + aligned;
    call(Access, 0)?;
    if actual != aligned {
        call(Preserve, end)?;
    }
    call(Length, end)?;
    call(Close, 0)?;
    // Fresh read after any physical repair; do not reuse the prefix digest.
    let crc = call(Checksum, aligned)?;
    call(Seal, crc)?;
    Some(1)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_reopenActive"]
unsafe extern "system" fn reopen_active_jni(
    env: Env, _: Object, actual: i64, aligned: i64, durable: i64, checksum: i32, owner: Object,
) -> i32 {
    if !(0..=1024 * 1024).contains(&actual)
        || aligned > actual || aligned < -1 || durable < 0 || (aligned > 0 && durable > aligned)
    {
        return -1;
    }
    let Some(io) = Effects::new(env, owner) else { return -1 };
    reopen_active(actual, aligned, durable, checksum, |stage, arg| io.send(stage as i64, arg)).unwrap_or(-1)
}

#[repr(i64)]
enum CreateChunk {
    Pin, Live, LiveCollision, Source, DiskCollision, UnknownSource, Marker, PendingMarker,
    UnknownMarker, DeleteMarker, MarkerFailure, ForceChunks, Timestamp, Predecessor,
    Prepare, Reserve, Open, HeaderPin, Header, Next, Publish,
}

fn create_chunk(
    id: u32, predecessor: i64,
    call: impl Fn(CreateChunk, i64) -> Option<i64>,
    encode: impl Fn(i64, bool, i64) -> Option<()>,
) -> Option<()> {
    use CreateChunk::*;
    let effect = |step| call(step, 0);
    let fail = |step| { effect(step)?; None };
    effect(Pin)?;
    if effect(Live)? != 0 { return fail(LiveCollision); }
    match effect(Source)? {
        0 => return fail(DiskCollision),
        1 => {}
        _ => return fail(UnknownSource),
    }
    let remove = match effect(Marker)? {
        0 => {
            // Persist known numeric absence before retiring its old marker.
            effect(ForceChunks)?;
            true
        }
        1 => effect(PendingMarker)? != 0,
        _ => return fail(UnknownMarker),
    };
    if remove && effect(DeleteMarker)? == 0 {
        return fail(MarkerFailure);
    }

    let timestamp = effect(Timestamp)?;
    let continues = u32::try_from(predecessor).is_ok_and(|p| p.wrapping_add(1) == id)
        && call(Predecessor, predecessor)? != 0;
    let geometry = call(Prepare, i64::from(continues))?;
    effect(Reserve)?;
    effect(Open)?;
    effect(HeaderPin)?;
    encode(timestamp, continues, geometry)?;
    effect(Header)?;
    effect(ForceChunks)?;
    let next = effect(Next)? as u32;
    call(Publish, i64::from(next.wrapping_add(1)))?;
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_createChunk"]
unsafe extern "system" fn create_chunk_jni(
    env: Env, _: Object, bytes: Object, id: i32, predecessor: i64, owner: Object,
) -> u8 {
    use crate::capture_writer::encode_chunk_header;
    let Some(io) = Effects::new(env, owner) else { return 0 };
    u8::from(create_chunk(id as u32, predecessor, |step, arg| io.send(step as i64, arg), |timestamp, continues, geometry| {
        let rate = (geometry >> 32) as i32;
        let channels = (geometry as i32) & 0xffff;
        let format = ((geometry as i32) >> 16) & 0xffff;
        let slot = encode_chunk_slot(1, 1, 0, 0, 0);
        let header = encode_chunk_header(id, timestamp, rate, channels, format, continues, &slot);
        write_chunk_bytes(env, bytes, &header).then_some(())
    }).is_some())
}

#[repr(i64)]
enum SealChunk {
    Guard, Prepare, SlotPin, SlotWrite, EncodeFailed, Close, Clear, DropEmpty, Poison, Continue,
}

fn seal_chunk(
    payload: i64, continuing: bool,
    call: impl Fn(SealChunk, i64) -> Option<i64>,
    encode: impl Fn(i32) -> Option<i32>,
) -> Option<()> {
    use SealChunk::*;
    let effect = |step| call(step, 0);
    effect(Guard)?;
    if payload <= 0 {
        effect(Close)?;
        effect(DropEmpty)?;
        return Some(());
    }
    let checksum = effect(Prepare)? as i32;
    let ok = if effect(SlotPin)? == 0 {
        false
    } else {
        let slot = encode(checksum)?;
        if slot < 0 {
            effect(EncodeFailed)?;
            false
        } else {
            call(SlotWrite, i64::from(slot))? != 0
        }
    };
    effect(Close)?;
    effect(Clear)?;
    if !ok {
        effect(Poison)?;
        return None;
    }
    // A distinct terminal close error is returned to the owner; the sealed
    // chunk itself did persist and can authorize a contiguous next capture.
    if continuing { effect(Continue)?; }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_sealChunk"]
unsafe extern "system" fn seal_chunk_jni(
    env: Env, _: Object, bytes: Object, previous: i64, payload: i64, frames: i64,
    continuing: u8, owner: Object,
) -> u8 {
    let Some(io) = Effects::new(env, owner) else { return 0 };
    u8::from(seal_chunk(payload, continuing != 0, |step, arg| io.send(step as i64, arg), |checksum| {
        let slot = advance(env, core::ptr::null_mut(), bytes, previous, 2, checksum, payload, frames);
        (((**env).exception_check)(env) == 0).then_some(slot)
    }).is_some())
}

// A live row may leave the timeline only after its exact identity-bound
// retirement marker is visible. A failed parent sync changes admission, not
// membership. In contrast, a failed tail identity check rolls back the marker.
#[repr(i64)]
enum RetireLive {
    Tail,
    Verify,
    HasActivePayload,
    Seal,
    Marker,
    Close,
    Remove,
    Rollback,
    RollbackFailed,
    CloseFailure,
    Pending,
    KeepBarrier,
    ClearBarrier,
    HasLease,
    Remember,
    Delete,
    Report,
}

fn retire_live(kind: i32, call: impl Fn(RetireLive) -> Option<i64>) -> Option<i32> {
    use RetireLive::*;
    let tail = match kind {
        0 | 1 => false,
        2 => true,
        _ => return None,
    };
    if tail && call(Tail)? == 0 { return Some(0); }
    if kind != 0 { call(Verify)?; }
    if !tail && call(HasActivePayload)? != 0 {
        // Preserve any active seal exception until marker admission resolves.
        call(Seal)?;
    }
    let durable = call(Marker)? != 0;
    call(Close)?;
    if call(Remove)? == 0 {
        if !tail { return None; }
        if call(Rollback)? == 0 {
            call(RollbackFailed)?;
            return None;
        }
        call(CloseFailure)?;
        return Some(0);
    }
    call(Pending)?;
    if durable {
        call(ClearBarrier)?;
        if call(HasLease)? == 0 { call(Delete)?; } else { call(Remember)?; }
    } else {
        call(KeepBarrier)?;
        call(Remember)?;
    }
    call(Report)?;
    Some(1)
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_retireLive"]
unsafe extern "system" fn retire_live_jni(env: Env, _: Object, kind: i32, owner: Object) -> i32 {
    let Some(io) = Effects::new(env, owner) else { return -1 };
    retire_live(kind, |stage| io.send(stage as i64, 0)).unwrap_or(-1)
}

#[repr(i64)]
enum RetryMarker { WorkerOwned, Remove }

fn retry_markers(
    ids: &[i32], preserve_worker: bool, call: &impl Fn(RetryMarker, i64) -> Option<i64>,
) -> Option<()> {
    for &bits in ids {
        let id = i64::from(bits as u32);
        // Failed maintenance keeps its exact retired owner. Normal
        // checkpoint/seal may retry only independent stale-id obligations.
        if (!preserve_worker || call(RetryMarker::WorkerOwned, id)? == 0)
            && call(RetryMarker::Remove, id)? != 1
        {
            return None;
        }
    }
    Some(())
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_retryMarkers"]
unsafe extern "system" fn retry_markers_jni(
    env: Env, _: Object, pending: Object, count: i32, preserve_worker: u8, owner: Object,
) -> u8 {
    let j = &**env;
    if pending.is_null() || count < 0 || count > (j.get_array_length)(env, pending) { return 0; }
    if count == 0 { return 1; }
    let Some(io) = Effects::new(env, owner) else { return 0 };
    u8::from((|| {
        let mut tile = [0i32; 64];
        let call = |step: RetryMarker, id| io.send(step as i64, id);
        for first in (0..count).step_by(tile.len()) {
            let rows = i32::min(count - first, tile.len() as i32);
            (j.get_int_region)(env, pending, first, rows, tile.as_mut_ptr());
            if (j.exception_check)(env) != 0 { return None; }
            retry_markers(&tile[..rows as usize], preserve_worker != 0, &call)?;
        }
        Some(())
    })().is_some())
}

//! Worker-owned FIR storage. JNI copies only complete windows and output blocks;
//! no Java array is pinned during DSP, admission checks or nested reads.
use crate::jni::{Env, Object, Value};
use core::{ffi::CStr, mem::size_of, ptr::{null, null_mut}};

const MAX_FRAMES: i32 = 6913;
const MAX_RADIUS: usize = 214;
const TABLE: usize = 32769;
const TILE: i32 = 128;
// One 24 ms stereo grain at 96 kHz, including independently rounded endpoints.
const BLOCK: i32 = 2305;

struct Scratch {
    pcm: [i16; (MAX_FRAMES as usize + 2 * MAX_RADIUS) * 2],
    table: [f32; TABLE],
    output: [f32; BLOCK as usize * 2],
}

extern "C" {
    fn malloc(size: usize) -> Object;
    fn free(ptr: Object);
}

unsafe fn throw(env: Env, name: &CStr, message: &CStr) {
    let class = ((**env).find_class)(env, name.as_ptr());
    if !class.is_null() {
        ((**env).throw_new)(env, class, message.as_ptr());
    }
}

unsafe fn checkpoint_method(env: Env, checkpoint: Object) -> Object {
    let class = ((**env).get_object_class)(env, checkpoint);
    if class.is_null() { return null_mut(); }
    ((**env).get_method_id)(env, class, c"run".as_ptr(), c"()V".as_ptr())
}

unsafe fn admitted(env: Env, checkpoint: Object, run: Object) -> bool {
    ((**env).call_void_a)(env, checkpoint, run, null());
    ((**env).exception_check)(env) == 0
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_createScratchNative(
    env: Env, _this: Object, table: Object, checkpoint: Object,
) -> i64 {
    if table.is_null() || checkpoint.is_null() || ((**env).get_array_length)(env, table) != TABLE as i32 {
        throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle FIR scratch inputs");
        return 0;
    }
    let run = checkpoint_method(env, checkpoint);
    if run.is_null() || !admitted(env, checkpoint, run) { return 0; }
    let scratch = malloc(size_of::<Scratch>()).cast::<Scratch>();
    if scratch.is_null() {
        throw(env, c"java/lang/OutOfMemoryError", c"Cannot allocate bounded shuttle FIR scratch");
        return 0;
    }
    // Only borrow the initialized kernel table after a successful region copy.
    ((**env).get_float_region)(env, table, 0, TABLE as i32, (&raw mut (*scratch).table).cast());
    if ((**env).exception_check)(env) != 0 {
        free(scratch.cast());
        return 0;
    }
    scratch as i64
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_releaseScratchNative(
    _env: Env, _this: Object, handle: i64,
) {
    free(handle as Object);
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_filterWithScratchNative(
    env: Env, _this: Object, handle: i64, input: Object, start: i32, frames: i32, channels: i32,
    reverse: u8, outputs: i32, count: i32, step: f64, checkpoint: Object, output: Object,
) -> Object {
    filter(env, handle, input, start, frames, channels, reverse, outputs, count, step, checkpoint, output, None)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_coherentWithScratchNative(
    env: Env, _this: Object, handle: i64, input: Object, start: i32, frames: i32, channels: i32,
    reverse: u8, outputs: i32, count: i32, step: f64, checkpoint: Object, tail: Object,
) -> u8 {
    let mut accepted = false;
    filter(env, handle, input, start, frames, channels, reverse, outputs, count, step,
        checkpoint, null_mut(), Some((tail, &mut accepted)));
    accepted as u8
}

unsafe fn filter(
    env: Env, handle: i64, input: Object, start: i32, frames: i32, channels: i32,
    reverse: u8, outputs: i32, count: i32, step: f64, checkpoint: Object, output: Object,
    verification: Option<(Object, &mut bool)>,
) -> Object {
    if let Some((tail, _)) = &verification {
        if tail.is_null() || !(1..=2).contains(&channels) || !(16..=BLOCK).contains(&count)
            || count > outputs / 3 || ((**env).get_array_length)(env, *tail) < count * channels * 2
        {
            throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle phase overlap");
            return null_mut();
        }
    }
    if handle == 0 || input.is_null() || checkpoint.is_null() || !(1..=2).contains(&channels)
        || start < 0 || !(1..=MAX_FRAMES).contains(&frames) || !(1..=frames).contains(&outputs)
        || !(1..=outputs).contains(&count)
        || (!output.is_null() && ((**env).get_array_length)(env, output) != count * channels * 2)
        || !(1.0..=6.0).contains(&step)
        || (outputs > 1 && step != (frames - 1) as f64 / (outputs - 1) as f64)
    {
        throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle FIR geometry");
        return null_mut();
    }
    let first_byte = i64::from(start) * i64::from(channels * 2);
    let len = frames * channels * 2;
    if first_byte + i64::from(len) > i64::from(((**env).get_array_length)(env, input)) {
        throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle FIR input bounds");
        return null_mut();
    }
    let run = checkpoint_method(env, checkpoint);
    let cancelled = || !admitted(env, checkpoint, run);
    if run.is_null() || cancelled() { return null_mut(); }

    // Handle ownership is exclusive to Scratch.render. Creation initialized the table;
    // PCM and output are uninitialized until each region copy or tile writes them.
    let scratch = handle as *mut Scratch;
    let radius = if step > 1.0 {
        let support = 32.0 * step / 0.9;
        support as i32 + (support > support as i32 as f64) as i32
    } else { 0 };
    let pcm = (&raw mut (*scratch).pcm).cast::<i16>().add((radius * channels) as usize);
    ((**env).get_byte_region)(env, input, first_byte as i32, len, pcm.cast());
    if ((**env).exception_check)(env) != 0 { return null_mut(); }
    let out = (&raw mut (*scratch).output).cast::<f32>();
    let mut result: Object = null_mut();
    let mut block = 0;
    let mut first = 0;
    while first < count {
        if first % TILE == 0 && cancelled() { return null_mut(); }
        let end = (first + TILE - first % TILE).min(block + BLOCK).min(count);
        let offset = ((first - block) * channels) as usize;
        let packed = if output.is_null() && verification.is_none() { null_mut() } else { out.cast::<[u8; 2]>().add(offset) };
        super::shuttle_tile(pcm, &(*scratch).table, out.add(offset), frames, channels,
            reverse.into(), outputs, step, radius, first, end, packed);
        first = end;
        if end == count && cancelled() { return null_mut(); }
        if end < count && end - block < BLOCK { continue; }

        let samples = (end - block) * channels;
        if let Some((tail, accepted)) = verification {
            // The overlap fits one block. Filtering is complete, so reuse the input
            // scratch for the tail. Neither Java array is pinned during callbacks.
            let prior = (&raw mut (*scratch).pcm).cast::<[u8; 2]>();
            ((**env).get_byte_region)(env, tail, 0, samples * 2, prior.cast());
            if ((**env).exception_check)(env) != 0 { return null_mut(); }
            *accepted = crate::phase::coherent_prefix(
                core::slice::from_raw_parts(prior, samples as usize),
                core::slice::from_raw_parts(out.cast::<[u8; 2]>(), samples as usize),
                channels as usize, || !cancelled(),
            );
            return null_mut();
        }
        if output.is_null() {
            if result.is_null() {
                result = ((**env).new_float_array)(env, count * channels);
                if result.is_null() { return null_mut(); }
            }
            ((**env).set_float_region)(env, result, block * channels, samples, out);
        } else {
            ((**env).set_byte_region)(env, output, block * channels * 2, samples * 2, out.cast());
        }
        if ((**env).exception_check)(env) != 0 { return null_mut(); }
        block = end;
    }
    result
}

/// One unity admission, in whole frames. The low bit signals a fresh prime.
/// The high bits give a signed length from the target (fresh) or prior cursor
/// (steady). This keeps absolute frame positions 64-bit without JNI scratch.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_unityStep(
    _: Env, _: Object, rate: i32, reverse: u8, anchored: u8, previous: i64, target: i64,
    lower: i64, upper: i64, extra: i32,
) -> i32 {
    let reverse = reverse != 0;
    let frames = |ms: i64| (i64::from(rate) * ms + 500) / 1_000;
    let hop = frames(16).max(1);
    let advance = if reverse { previous.saturating_sub(target) } else { target.saturating_sub(previous) };
    let fresh = anchored == 0 || advance > frames(64).max(1);
    let anchor = if fresh { target } else { previous };
    // An edited edge is auditioned from the admitted side once. Subsequent
    // expansions append only the newly admitted frames.
    let endpoint = fresh && anchor == if reverse { lower } else { upper };
    let backwards = reverse ^ endpoint;
    let available = if backwards { anchor.saturating_sub(lower) } else { upper.saturating_sub(anchor) };
    if available <= 0 { return 0; }
    let block = if fresh { frames(24).max(1) } else { hop };
    // Leave room for a full terminal taper, except on the inward prime.
    let length = if !endpoint && available <= block + frames(2) { available } else { block.min(available) };
    // Both the leading edge and the end must stay within gesture lookahead.
    let lead_limit = i64::from((hop as i32).wrapping_add(extra));
    let end_limit = 2 * hop + i64::from(extra);
    if !fresh && (advance < -lead_limit || advance < length - end_limit) { return 0; }
    // At most 26 ms, even at i32::MAX Hz. Zero is reserved for a wait.
    let span = if backwards { -length } else { length };
    ((span as i32) << 1) | i32::from(fresh)
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_grainStep(
    env: Env, _this: Object, target: f64, lower: f64, upper: f64, rate: f32, pitch: f32,
    continuous: u8, age: i64, since_write: i64, primed: u8,
    previous: f64, handoff: f64, settled: f64, hz: i32, native_rate: u8,
    cached_start: f64, cached_end: f64, tail: f64, reply: Object,
) -> i32 {
    let (flags, interval) = crate::grain::plan(target, lower, upper, rate, pitch,
        continuous != 0, age, since_write, primed != 0, previous, handoff, settled);
    if flags & crate::grain::WAIT == 0 {
        if hz <= 0 || reply.is_null() || ((**env).get_array_length)(env, reply) != 7 {
            throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle admission reply");
            return crate::grain::WAIT;
        }
        // RESET drains the old tail before rendering, but retains this source cache.
        let tail = if flags & crate::grain::RESET != 0 { f64::NAN } else { tail };
        let (from, to, shift) = crate::grain::window(interval, lower, upper, hz, native_rate != 0,
            cached_start, cached_end, rate, pitch, continuous != 0, tail);
        let [anchor, start, end, completed] = interval;
        let mut bits = [anchor, start, end, completed, from, to, 0.0].map(|v| v.to_bits() as i64);
        bits[6] = i64::from(shift);
        ((**env).set_long_region)(env, reply, 0, 7, bits.as_ptr());
    }
    flags
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_pressure(
    env: Env, _this: Object, state: Object, rate: i32, event: i32,
    now: i64, age: i64, queued: i64, sample: i64,
) -> u8 {
    if state.is_null() || ((**env).get_array_length)(env, state) != 6 {
        throw(env, c"java/lang/IllegalArgumentException", c"Invalid shuttle pressure history");
        return 0;
    }
    crate::jni::critical(env, state, true, |ptr| {
        let ptr = ptr.cast::<[i64; 6]>();
        let mut history = ptr.read_unaligned();
        let changed = crate::grain::pressure(&mut history, rate, event, now, age, queued, sample);
        ptr.write_unaligned(history);
        changed as u8
    }).unwrap_or(0)
}

#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_commandStep(
    _: Env, _: Object, rate: f32, bounded: u8, start: f64, end: f64,
    old_start: f64, old_end: f64, direction: i32,
) -> i64 {
    crate::grain::command(rate, bounded != 0, start, end, old_start, old_end, direction)
}

/// This boundary is cold: only a new physical shuttle track drives the
/// ladder. A successful owner, local Throwable, or callback never outlives it.
#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_createTrack(
    env: Env, _: Object, preferred_min: i32, source_rate: i32, ordinary: u8, session: u8, factory: Object,
) -> Object {
    let j = &**env;
    if factory.is_null() {
        throw(env, c"java/lang/IllegalArgumentException", c"Missing shuttle track factory");
        return null_mut();
    }
    macro_rules! require {
        ($call:expr) => {{
            let result = $call;
            if (j.exception_check)(env) != 0 || result.is_null() { return null_mut(); }
            result
        }};
    }
    let class = require!((j.get_object_class)(env, factory));
    let create = require!((j.get_method_id)(env, class, c"apply".as_ptr(), c"(J)Ljava/lang/Object;".as_ptr()));
    let exception = require!((j.find_class)(env, c"java/lang/Exception".as_ptr()));
    let throwable = require!((j.find_class)(env, c"java/lang/Throwable".as_ptr()));
    let suppress = require!((j.get_method_id)(env, throwable, c"addSuppressed".as_ptr(), c"(Ljava/lang/Throwable;)V".as_ptr()));

    let mut plan = crate::grain::track_plan(preferred_min, source_rate, ordinary != 0, session != 0) as u64;
    let mut previous: Object = null_mut();
    while plan != 0 {
        let request = plan & 0xffff;
        let bits = ((request & 0x3fff) * 10) | ((request >> 14) << 32);
        let owner = (j.call_object_method_a)(env, factory, create, &Value { long: bits as i64 });
        if (j.exception_check)(env) == 0 {
            if owner.is_null() { throw(env, c"java/lang/IllegalStateException", c"Missing shuttle track receipt"); }
            return owner;
        }

        // The Android factory released its partially configured owner before throwing.
        // Clear only long enough to classify and chain the exact throwable objects.
        let error = (j.exception_occurred)(env);
        if error.is_null() { return null_mut(); }
        (j.exception_clear)(env);
        if (j.is_instance_of)(env, error, exception) == 0 {
            (j.throw)(env, error);
            return null_mut();
        }
        // Match Kotlin's addSuppressed extension, which skips self by
        // identity. Equality of JNI local-reference handles is not identity.
        if !previous.is_null() && (j.is_same_object)(env, error, previous) == 0 {
            (j.call_void_a)(env, error, suppress, &Value { object: previous });
            if (j.exception_check)(env) != 0 { return null_mut(); }
        }
        previous = error;
        plan >>= 16;
    }
    if previous.is_null() {
        throw(env, c"java/io/IOException", c"No shuttle sample rate is available");
    } else {
        (j.throw)(env, previous);
    }
    null_mut()
}

// The coordinator monitor serializes this ledger and the matching ticket.
// [31 retiring | 31 unsafe | 2 current verdict]. Registration adds one
// pending proof; a rejection remains unsafe until *that* ticket proves quiet.
// Returning the unchanged word rejects the transition without advancing its ticket.
#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_ShuttlePcmNative_retirement(
    _: Env, _: Object, ledger: i64, phase: i32, proof: i32,
) -> i64 {
    const QUIET: i32 = 0;
    const PENDING: i32 = 1;
    const UNSAFE: i32 = 2;
    let mut live = (ledger as u64 >> 33) as i32;
    let mut failed = (ledger >> 2) as i32 & i32::MAX;
    let verdict = |live: i32, failed: i32| {
        if failed > 0 { UNSAFE } else if live > 0 { PENDING } else { QUIET }
    };
    if failed > live || ledger as i32 & 3 != verdict(live, failed) {
        return ledger;
    }
    match (phase, proof) {
        (-1, PENDING) if live < i32::MAX => live += 1,
        (PENDING, UNSAFE) if live > failed => failed += 1,
        (PENDING, QUIET) if live > failed => live -= 1,
        (UNSAFE, QUIET) if failed > 0 => {
            live -= 1;
            failed -= 1;
        }
        _ => return ledger,
    }
    (i64::from(live) << 33) | (i64::from(failed) << 2) | i64::from(verdict(live, failed))
}

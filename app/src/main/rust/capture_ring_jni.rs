//! Each input has one private direct buffer. Android keeps that buffer strongly
//! reachable through every call, including a late return after forced teardown.
//! No Rust pointers, JNI references or PCM survive the call.
use crate::jni::{Env, Object};
use core::mem;

#[path = "../../../../native/capture/ring.rs"]
mod ring;

#[repr(C)]
struct Owner {
    // The JVM reads only this fixed native-endian prefix. No callback or JNI
    // region copy is needed to expose status or the result of the last step.
    reply: [i64; 13],
    slot: i64,
    state: ring::Ring,
}

const _: () = {
    assert!(!mem::needs_drop::<Owner>());
    assert!(mem::size_of::<Owner>() < 4096);
};

const BYTES: usize = mem::size_of::<Owner>() + mem::align_of::<Owner>() - 1;
const MAGIC: i64 = 0x5265_7665_7262_5031;

#[export_name = "Java_app_smallthingz_reverb_CapturePcmRing_nativeBytes"]
extern "system" fn storage_bytes(_: Env, _: Object) -> i32 {
    BYTES as i32
}

// Only the private constructor-created buffer is valid. Its first 14 words
// must be accessible to ByteBuffer.getLong even on a non-aligned VM.
unsafe fn owner(env: Env, storage: Object) -> Option<(*mut Owner, i32)> {
    let table = &**env;
    if storage.is_null() || (table.direct_capacity)(env, storage) != BYTES as i64 {
        return None;
    }
    let ptr = (table.direct_address)(env, storage).cast::<u8>();
    if ptr.is_null() {
        return None;
    }
    let offset = ptr.align_offset(mem::align_of::<Owner>());
    (offset < mem::align_of::<Owner>()).then(|| (ptr.add(offset).cast(), offset as i32))
}

#[export_name = "Java_app_smallthingz_reverb_CapturePcmRing_nativeInit"]
unsafe extern "system" fn initialize(
    env: Env, _: Object, storage: Object, frame: i32, max: i32, capacity: i32, slots: i32,
) -> i32 {
    let Some((ptr, offset)) = owner(env, storage) else { return -1 };
    let Some(mut state) = ring::Ring::new(MAGIC, frame, max, capacity, slots) else { return -1 };
    let reply = state.step(0, 0, 0);
    ptr.write(Owner { reply, slot: 0, state });
    offset
}

#[export_name = "Java_app_smallthingz_reverb_CapturePcmRing_nativeStep"]
unsafe extern "system" fn step(
    env: Env, _: Object, storage: Object, op: i32, a: i64, b: i64,
) -> i64 {
    let Some((ptr, _)) = owner(env, storage) else { return -1 };
    // The JVM calls this private method only under the ring monitor, always
    // after initialize. No reference is held across a Java call.
    if core::ptr::addr_of!((*ptr).state.epoch).read() != MAGIC {
        return -1;
    }
    let owner = &mut *ptr;
    owner.slot = owner.state.event_slot(op) as i64;
    owner.reply = owner.state.step(op, a, b);
    if op == ring::RESERVE && owner.reply[0] == 0 {
        if let Some((bytes, packets)) = owner.state.exhaustion() {
            owner.reply[1] = bytes;
            owner.reply[2] = packets;
        }
    }
    owner.reply[0]
}

#[export_name = "Java_app_smallthingz_reverb_CapturePcmBudget_nativeTotal"]
extern "system" fn total(
    _: Env, _: Object, frame: i32, max: i32, capacity: i32, slots: i32,
) -> i64 {
    ring::budget_bytes(frame, max, capacity, slots).unwrap_or(0)
}

// Once per format, never per read. Keep the original 8 ms descriptor ceiling
// and room for two seconds of backlog plus two full background reads.
#[export_name = "Java_app_smallthingz_reverb_CapturePcmBudget_nativeFormat"]
unsafe extern "system" fn format(
    env: Env, _: Object, rate: i32, channels: i32, width: i32,
) -> Object {
    if !(7_350..=96_000).contains(&rate)
        || !(1..=2).contains(&channels)
        || !matches!(width, 1 | 2 | 4)
    {
        return core::ptr::null_mut();
    }
    let frame = channels * width;
    let max_frames = rate.min(ring::MAX_READ / frame);
    let shortest = rate * 8 / 1000;
    let frames = 2 * rate + 2 * max_frames;
    let slots = (frames + shortest - 1) / shortest + 2;
    let values = [frame, max_frames * frame, frames * frame, slots];
    let out = ((**env).new_int_array)(env, 4);
    if !out.is_null() {
        ((**env).set_int_region)(env, out, 0, 4, values.as_ptr());
    }
    out
}

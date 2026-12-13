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
    owner.slot = owner.state.vm_step(op, a, b, &mut owner.reply);
    owner.reply[0]
}

// With both monitors held in mailbox -> ring order, settle a positive read
// and grant posts as a unit. In the other direction, enter a writer only for
// a ready, unfenced packet. Otherwise leave its grant for control dispatch.
// Return a nonzero 10-bit slot + 1, scatter bit, then ACK post grants or the
// TAKE sequence. Very large sequences use the full-width reply word instead.
#[export_name = "Java_app_smallthingz_reverb_CapturePcmRing_nativePump"]
unsafe extern "system" fn pump(
    env: Env, _: Object, storage: Object, mailbox: Object, op: i32, a: i64, b: i64,
) -> i64 {
    let Some((ptr, _)) = owner(env, storage) else { return -1 };
    let Some(commands) = crate::capture_mailbox::storage_ptr(env, mailbox) else { return -1 };
    if core::ptr::addr_of!((*ptr).state.epoch).read() != MAGIC {
        return -1;
    }
    // Separate VM allocations of different sizes, owned by the input and
    // service respectively. No JNI calls or callbacks inside either borrow.
    let owner = &mut *ptr;
    let commands = &mut *commands;
    match op {
        ring::ACK if b > 0 => {}
        ring::TAKE => {
            if !owner.state.ready_packet() || !commands.enter_idle_writer() {
                return 0;
            }
        }
        _ => return -1,
    }
    let slot = owner.state.vm_step(op, a, b, &mut owner.reply);
    let result = owner.reply[0];
    if result <= 0 {
        return result;
    }
    let plan = (slot + 1) | (i64::from(owner.reply[1] >= 0) << 10);
    if op == ring::TAKE {
        let sequence = if result <= i64::MAX >> 11 { result << 11 } else { 0 };
        return plan | sequence;
    }
    let wake = commands.request_writer();
    let retry = wake != 0 && owner.state.claim_after_audio();
    plan | (i64::from(wake == 2) << 11) | (i64::from(retry) << 12)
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

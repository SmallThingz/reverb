use crate::visualization::Analyzer;
use core::{mem, slice};

use crate::jni::{Env, Object};

fn state_bytes() -> i32 {
    (mem::size_of::<Analyzer>() + mem::align_of::<Analyzer>() - 1) as i32
}

// A single audio owner supplies two disjoint, private direct buffers. The
// first call initializes state; Analyzer owns no cleanup resources.
unsafe fn analyze(
    storage: *mut u8, pcm: &[u8], width: i32, channels: i32, rate: i32, init: bool, reset: bool,
) -> Option<[f32; 9]> {
    let offset = storage.align_offset(mem::align_of::<Analyzer>());
    if offset == usize::MAX {
        return None;
    }
    let state = storage.add(offset).cast::<Analyzer>();
    if init {
        state.write(Analyzer::default());
    } else if reset {
        (*state).reset();
    }
    (*state).analyze(pcm, width as usize, channels, rate)
}

#[no_mangle]
extern "system" fn Java_app_smallthingz_reverb_RustVisualization_stateBytes(_env: Env, _this: Object) -> i32 {
    state_bytes()
}

#[no_mangle]
unsafe extern "system" fn Java_app_smallthingz_reverb_RustVisualization_read(
    env: Env, _this: Object, storage: Object, scratch: Object, bytes: Object,
    offset: i32, count: i32, width: i32, channels: i32, rate: i32, init: u8, reset: u8, bins: Object,
) -> f32 {
    let table = &**env;
    let state_bytes = state_bytes();
    if storage.is_null() || scratch.is_null() || bytes.is_null() || bins.is_null() || offset < 0 || count <= 0
        || offset > (table.get_array_length)(env, bytes) - count
        || (table.get_array_length)(env, bins) != 8
        || (table.direct_capacity)(env, storage) < i64::from(state_bytes)
        || (table.direct_capacity)(env, scratch) < i64::from(count)
    {
        return -1.0;
    }
    let state = (table.direct_address)(env, storage).cast::<u8>();
    let pcm = (table.direct_address)(env, scratch).cast::<u8>();
    let (a, b) = (state as usize, pcm as usize);
    if state.is_null() || pcm.is_null()
        || (a <= b && b - a < state_bytes as usize) || (b < a && a - b < count as usize)
    {
        return -1.0;
    }
    // Copy only this buffer window; do not pin the backing array during DSP.
    (table.get_byte_region)(env, bytes, offset, count, pcm.cast());
    if (table.exception_check)(env) != 0 {
        return -1.0;
    }
    let frame = analyze(state, slice::from_raw_parts(pcm, count as usize),
        width, channels, rate, init != 0, reset != 0);
    pcm.write_bytes(0, count as usize);
    let Some(frame) = frame else { return -1.0 };
    (table.set_float_region)(env, bins, 0, 8, frame.as_ptr().add(1));
    frame[0]
}

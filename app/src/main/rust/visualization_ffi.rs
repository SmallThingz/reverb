use crate::visualization::Analyzer;
use core::{mem, slice};

#[no_mangle]
extern "C" fn reverb_visual_bytes() -> i32 {
    (mem::size_of::<Analyzer>() + mem::align_of::<Analyzer>() - 1) as i32
}

// Safety: disjoint private direct buffers owned exclusively by one audio owner.
// First call initializes state. C checks capacities and supplies 9 writable floats.
// No references escape this call; Analyzer owns no resources requiring Drop.
#[no_mangle]
unsafe extern "C" fn reverb_visual_read(
    storage: *mut u8, pcm: *const u8, len: i32, width: i32,
    channels: i32, rate: i32, init: i32, reset: i32, out: *mut f32,
) -> i32 {
    let offset = storage.align_offset(mem::align_of::<Analyzer>());
    if offset == usize::MAX { return 0; }
    let state = storage.add(offset).cast::<Analyzer>();
    if init != 0 {
        state.write(Analyzer::default());
    } else if reset != 0 {
        (*state).reset();
    }
    let bytes = slice::from_raw_parts(pcm, len as usize);
    let Some(frame) = (*state).analyze(bytes, width as usize, channels, rate) else {
        return 0;
    };
    out.copy_from_nonoverlapping(frame.as_ptr(), frame.len());
    1
}

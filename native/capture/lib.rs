#![no_std]
//! Prototype FFI boundary. See capture.h for the caller's lifetime and locking contract.
mod ring;
use core::{mem, ptr};
use ring::Ring;

extern "C" {
    fn malloc(size: usize) -> *mut core::ffi::c_void;
    fn free(handle: *mut core::ffi::c_void);
    fn abort() -> !;
}

#[panic_handler]
fn panic(_: &core::panic::PanicInfo) -> ! {
    unsafe { abort() }
}

#[no_mangle]
pub extern "C" fn capture_open(
    epoch: i64,
    frame: i32,
    max_read: i32,
    capacity: i32,
    slots: i32,
) -> *mut Ring {
    let Some(state) = Ring::new(epoch, frame, max_read, capacity, slots) else {
        return ptr::null_mut();
    };
    // Ring has no owning heap fields. Allocate only once, before starting the input.
    unsafe {
        let p = malloc(mem::size_of::<Ring>()).cast::<Ring>();
        if !p.is_null() {
            p.write(state);
        }
        p
    }
}

/// # Safety
/// The live handle must be exclusively locked, output must hold 13 disjoint, aligned i64s.
#[no_mangle]
pub unsafe extern "C" fn capture_apply(
    handle: *mut Ring,
    epoch: i64,
    op: i32,
    a: i64,
    b: i64,
    output: *mut i64,
) -> i32 {
    if handle.is_null() || output.is_null() || (*handle).epoch != epoch {
        return 0;
    }
    let reply = (*handle).step(op, a, b);
    ptr::copy_nonoverlapping(reply.as_ptr(), output, reply.len());
    1
}

/// # Safety
/// Locked live handle, not accessible to any worker after successful close.
#[no_mangle]
pub unsafe extern "C" fn capture_close(handle: *mut Ring, epoch: i64) -> i32 {
    if handle.is_null() || (*handle).epoch != epoch || !(*handle).can_close() {
        return 0;
    }
    ptr::drop_in_place(handle);
    free(handle.cast());
    1
}

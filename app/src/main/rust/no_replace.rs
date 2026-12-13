//! Same-parent, no-replace publication. The caller retains responsibility
//! for stable object identity, digest, journal and parent directory sync.
use core::ffi::{c_char, CStr};

// Asserted against each NDK target's headers by no_replace_file_move.c.
const EINVAL: i32 = 22;
const ENAMETOOLONG: i32 = 36;
const ENOSYS: i32 = 38;
const EOPNOTSUPP: i32 = 95;
const NAME_REJECTED: i32 = 65536;

extern "C" {
    fn reverb_open_parent(parent: *const c_char) -> i32;
    fn reverb_regular_at(fd: i32, name: *const c_char) -> i32;
    fn reverb_rename_at(fd: i32, from: *const c_char, to: *const c_char) -> i32;
    fn reverb_close_parent(fd: i32) -> i32;
}

fn before_close(error: i32) -> i32 {
    if error == ENAMETOOLONG {
        NAME_REJECTED
    } else {
        error
    }
}

fn basename(name: &CStr) -> bool {
    let bytes = name.to_bytes();
    !matches!(bytes, b"" | b"." | b"..") && bytes.iter().all(|&byte| byte != b'/')
}

fn publish(parent: &CStr, from: &CStr, to: &CStr) -> i32 {
    if parent.to_bytes().first() != Some(&b'/') || !basename(from) || !basename(to) {
        return EINVAL;
    }
    // All strings remain live throughout. Open returns an owned descriptor
    // or negative errno; the other platform calls return zero or positive errno.
    let fd = unsafe { reverb_open_parent(parent.as_ptr()) };
    if fd < 0 {
        return before_close(-fd);
    }
    let stat = unsafe { reverb_regular_at(fd, from.as_ptr()) };
    let result = if stat != 0 {
        before_close(stat)
    } else {
        // Only this fixed-flag operation can admit the owned-copy protocol.
        match unsafe { reverb_rename_at(fd, from.as_ptr(), to.as_ptr()) } {
            error @ (ENOSYS | EOPNOTSUPP | EINVAL) => -error,
            error => before_close(error),
        }
    };
    // Never retry close. A failed close after success is ambiguous; after
    // unsupported it blocks copying. Do not translate a close ENAMETOOLONG.
    let close = unsafe { reverb_close_parent(fd) };
    if result <= 0 && close != 0 {
        close
    } else {
        result
    }
}

/// # Safety
/// JNI owns three non-null, immutable, NUL-terminated strings until return.
#[no_mangle]
pub unsafe extern "C" fn reverb_publish(
    parent: *const c_char,
    from: *const c_char,
    to: *const c_char,
) -> i32 {
    unsafe {
        publish(
            CStr::from_ptr(parent),
            CStr::from_ptr(from),
            CStr::from_ptr(to),
        )
    }
}

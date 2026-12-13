//! Same-parent, no-replace publication. The caller retains responsibility
//! for stable object identity, digest, journal and parent directory sync.
use crate::jni::{Env, Object};
use core::ffi::{c_char, c_void, CStr};

// Asserted against each NDK target's headers by no_replace_file_move.c.
const ENOMEM: i32 = 12;
const EFAULT: i32 = 14;
const EINVAL: i32 = 22;
const ENAMETOOLONG: i32 = 36;
const ENOSYS: i32 = 38;
const EOPNOTSUPP: i32 = 95;
const NAME_REJECTED: i32 = 65536;

extern "C" {
    fn malloc(len: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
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

// Kotlin already encoded standard UTF-8; JNI strings would use modified UTF-8.
// Hold each allocation across subsequent copies, including exception cleanup.
struct Path(*mut u8);

impl Drop for Path {
    fn drop(&mut self) {
        unsafe { free(self.0.cast()) }
    }
}

impl Path {
    unsafe fn copy(env: Env, input: Object) -> Result<Self, i32> {
        if input.is_null() {
            return Err(EINVAL);
        }
        let table = *env;
        let len = ((*table).get_array_length)(env, input);
        if len <= 0 {
            return Err(EINVAL);
        }
        let n = len as usize;
        if n >= isize::MAX as usize {
            return Err(ENOMEM);
        }
        let bytes = malloc(n + 1).cast::<u8>();
        if bytes.is_null() {
            return Err(ENOMEM);
        }
        let path = Path(bytes);
        ((*table).get_byte_region)(env, input, 0, len, bytes.cast());
        // A failed copy may leave uninitialized memory. Keep the exception pending.
        if ((*table).exception_check)(env) != 0 {
            return Err(EFAULT);
        }
        if core::slice::from_raw_parts(bytes, n)
            .iter()
            .any(|&b| b == 0)
        {
            return Err(EINVAL);
        }
        bytes.add(n).write(0);
        Ok(path)
    }

    fn name(&self) -> &CStr {
        // Successful copy guaranteed a terminator within this allocation.
        unsafe { CStr::from_ptr(self.0.cast()) }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_app_smallthingz_reverb_NoReplaceMoveNative_renameNoReplace(
    env: Env,
    _: Object,
    parent: Object,
    from: Object,
    to: Object,
) -> i32 {
    let run = || -> Result<i32, i32> {
        let parent = Path::copy(env, parent)?;
        let from = Path::copy(env, from)?;
        let to = Path::copy(env, to)?;
        Ok(publish(parent.name(), from.name(), to.name()))
    };
    run().unwrap_or_else(|error| error)
}

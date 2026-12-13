//! Same-parent, no-replace publication. The caller retains responsibility
//! for stable object identity, digest, journal and parent directory sync.
use crate::jni::{Env, Object};
use core::ffi::{c_char, c_long, c_void, CStr};
use core::mem::MaybeUninit;

// Asserted against each NDK target's headers by ndk_abi_checks.c.
const ENOMEM: i32 = 12;
const EFAULT: i32 = 14;
const EINVAL: i32 = 22;
const ENAMETOOLONG: i32 = 36;
const ENOSYS: i32 = 38;
const EOPNOTSUPP: i32 = 95;
const NAME_REJECTED: i32 = 65536;

// NDK r29 cross-compiler probes (API 28, 35 on riscv64), checked again
// against each SDK in ndk_abi_checks.c. Order: stat size, alignment,
// st_mode offset, O_DIRECTORY, O_NOFOLLOW, SYS_renameat2.
type Layout = (usize, usize, usize, i32, i32, c_long);
#[cfg(all(target_arch = "arm", target_os = "android"))]
const ABI: Layout = (104, 8, 16, 0x4000, 0x8000, 382);
#[cfg(target_arch = "aarch64")]
const ABI: Layout = (128, 8, 16, 0x4000, 0x8000, 276);
#[cfg(all(target_arch = "x86", target_os = "android"))]
const ABI: Layout = (96, 4, 16, 0x10000, 0x20000, 353);
#[cfg(target_arch = "x86_64")]
const ABI: Layout = (144, 8, 24, 0x10000, 0x20000, 316);
#[cfg(target_arch = "riscv64")]
const ABI: Layout = (128, 8, 16, 0x10000, 0x20000, 276);

#[repr(C)]
#[cfg_attr(not(target_arch = "x86"), repr(align(8)))]
struct Stat {
    prefix: [u8; ABI.2],
    mode: u32, // Even on Android targets with 16-bit mode_t.
    tail: [u8; ABI.0 - ABI.2 - 4],
}
const _: () = {
    assert!(size_of::<Stat>() == ABI.0);
    assert!(align_of::<Stat>() == ABI.1);
    assert!(core::mem::offset_of!(Stat, mode) == ABI.2);
};

const OPEN_DIRECTORY: i32 = ABI.3 | ABI.4 | 0x80000; // read-only, nofollow, cloexec
const AT_SYMLINK_NOFOLLOW: i32 = 256;
const RENAME_NOREPLACE: u32 = 1;

extern "C" {
    fn malloc(len: usize) -> *mut c_void;
    fn free(ptr: *mut c_void);
    fn open(parent: *const c_char, flags: i32, ...) -> i32;
    fn fstatat(fd: i32, path: *const c_char, stat: *mut Stat, flags: i32) -> i32;
    fn syscall(number: c_long, ...) -> c_long;
    fn close(fd: i32) -> i32;
    #[cfg_attr(target_os = "android", link_name = "__errno")]
    #[cfg_attr(target_os = "linux", link_name = "__errno_location")]
    fn errno_location() -> *const i32;
}

fn errno() -> i32 {
    // Read thread-local errno immediately after the failing libc call.
    unsafe { *errno_location() }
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
    // All paths remain live until the transaction returns. Only this descriptor
    // is used; libc renameat2 starts at API 30, so keep the API 28 syscall.
    let fd = unsafe { open(parent.as_ptr(), OPEN_DIRECTORY) };
    if fd < 0 {
        return before_close(errno());
    }
    let mut stat = MaybeUninit::<Stat>::uninit();
    let result = if unsafe { fstatat(fd, from.as_ptr(), stat.as_mut_ptr(), AT_SYMLINK_NOFOLLOW) }
        != 0
    {
        before_close(errno())
    } else if unsafe { (*stat.as_ptr()).mode } & 0xf000 != 0x8000 {
        // A successful fstatat initialized st_mode, but not necessarily padding.
        EINVAL
    } else if unsafe { syscall(ABI.5, fd, from.as_ptr(), fd, to.as_ptr(), RENAME_NOREPLACE) } != 0 {
        // Only this fixed-flag operation can admit the owned-copy protocol.
        match errno() {
            error @ (ENOSYS | EOPNOTSUPP | EINVAL) => -error,
            error => before_close(error),
        }
    } else {
        0
    };
    // Never retry close. A failed close after success is ambiguous; after
    // unsupported it blocks copying. Do not translate a close ENAMETOOLONG.
    if unsafe { close(fd) } != 0 && result <= 0 {
        errno()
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

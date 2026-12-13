#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
#include <stddef.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef SYS_renameat2
#error "The selected Android ABI must expose SYS_renameat2"
#endif

_Static_assert(ENOMEM == 12 && EFAULT == 14 && EINVAL == 22 && ENAMETOOLONG == 36 && ENOSYS == 38 && EOPNOTSUPP == 95,
               "no_replace.rs requires Linux Android errno values");

/* Build-only ABI proof. There are no runtime symbols in this translation unit.
 * Snapshot: NDK r29, API 28 (35 on riscv64), from sizeof, _Alignof, offsetof
 * and the platform headers above. Reject unqualified symbol redirects.
 * r29 bionic aliases fstatat64 even on ILP32; qualify any opt-in separately. */
#if defined(__USE_FILE_OFFSET64) || (!defined(__LP64__) && defined(__USE_TIME_BITS64)) || defined(fstatat) || \
    defined(open) || defined(_FILE_OFFSET_BITS) || defined(_TIME_BITS)
#error "Recheck no_replace.rs libc symbol bindings for redirected file/time APIs"
#endif
_Static_assert(sizeof(int) == 4 && sizeof(long) == sizeof(void *), "Linux C widths");
_Static_assert(O_RDONLY == 0 && O_CLOEXEC == 0x80000 && AT_SYMLINK_NOFOLLOW == 256 &&
               RENAME_NOREPLACE == 1 && S_IFMT == 0xf000 && S_IFREG == 0x8000, "Linux flags");
/* Public two-argument open is valid for this fixed mask (no mode argument). */
#define PARENT_FLAGS (O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW)
_Static_assert(!(PARENT_FLAGS & O_CREAT) && (PARENT_FLAGS & O_TMPFILE) != O_TMPFILE, "open needs mode");
#undef PARENT_FLAGS
_Static_assert(sizeof(((struct stat *)0)->st_mode) == 4, "stat mode is not necessarily mode_t");
#define LAYOUT(bytes, alignment, offset, directory, nofollow, number) \
    _Static_assert(sizeof(struct stat) == (bytes) && _Alignof(struct stat) == (alignment) && \
                   offsetof(struct stat, st_mode) == (offset) && O_DIRECTORY == (directory) && \
                   O_NOFOLLOW == (nofollow) && SYS_renameat2 == (number), "no_replace.rs ABI mismatch")
#if defined(__arm__) && defined(__ANDROID__)
LAYOUT(104, 8, 16, 0x4000, 0x8000, 382);
#elif defined(__aarch64__)
LAYOUT(128, 8, 16, 0x4000, 0x8000, 276);
#elif defined(__i386__) && defined(__ANDROID__)
LAYOUT(96, 4, 16, 0x10000, 0x20000, 353);
#elif defined(__x86_64__)
LAYOUT(144, 8, 24, 0x10000, 0x20000, 316);
#elif defined(__riscv) && __riscv_xlen == 64
LAYOUT(128, 8, 16, 0x10000, 0x20000, 276);
#else
#error "Unverified no-replace ABI"
#endif
#undef LAYOUT
#define CHECK(name, signature) _Static_assert(_Generic(&(name), signature: 1, default: 0), #name)
/* Fortify adds overloads. Redeclare the real variadic symbol to check its type. */
extern int open(const char *, int, ...);
CHECK(fstatat, int (*)(int, const char *, struct stat *, int));
CHECK(syscall, long (*)(long, ...));
CHECK(close, int (*)(int));
#ifdef __ANDROID__
CHECK(__errno, int *(*)(void));
#else
CHECK(__errno_location, int *(*)(void));
#endif
#undef CHECK

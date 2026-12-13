#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <errno.h>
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

/* Keep the typed platform ABI here, especially 32-bit stat layouts. */
int reverb_open_parent(const char *parent) {
    int fd = open(parent, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    return fd < 0 ? -errno : fd;
}

int reverb_regular_at(int fd, const char *source) {
    struct stat info;
    if (fstatat(fd, source, &info, AT_SYMLINK_NOFOLLOW) != 0) return errno;
    return S_ISREG(info.st_mode) ? 0 : EINVAL;
}

int reverb_rename_at(int fd, const char *source, const char *destination) {
    /* libc renameat2 starts at API 30; the syscall works at minSdk 28. */
    return syscall(SYS_renameat2, fd, source, fd, destination, RENAME_NOREPLACE) == 0 ? 0 : errno;
}

int reverb_close_parent(int fd) {
    return close(fd) == 0 ? 0 : errno;
}

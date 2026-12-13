#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef SYS_renameat2
#error "The selected Android ABI must expose SYS_renameat2"
#endif

_Static_assert(EINVAL == 22 && ENAMETOOLONG == 36 && ENOSYS == 38 && EOPNOTSUPP == 95,
               "no_replace.rs requires Linux Android errno values");
extern int reverb_publish(const char *, const char *, const char *);

/* JNI strings use modified UTF-8; receive strictly encoded standard UTF-8 bytes instead. */
static char *path_bytes(JNIEnv *env, jbyteArray input, int *error) {
    if (input == NULL) { *error = EINVAL; return NULL; }
    jsize length = (*env)->GetArrayLength(env, input);
    if (length == 0) { *error = EINVAL; return NULL; }
    char *result = malloc((size_t)length + 1);
    if (result == NULL) { *error = ENOMEM; return NULL; }
    (*env)->GetByteArrayRegion(env, input, 0, length, (jbyte *)result);
    if ((*env)->ExceptionCheck(env)) { free(result); *error = EFAULT; return NULL; }
    if (memchr(result, '\0', (size_t)length) != NULL) {
        free(result); *error = EINVAL; return NULL;
    }
    result[length] = '\0';
    return result;
}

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

JNIEXPORT jint JNICALL
Java_app_smallthingz_reverb_NoReplaceMoveNative_renameNoReplace(
        JNIEnv *env, jobject receiver, jbyteArray parent_bytes,
        jbyteArray source_bytes, jbyteArray destination_bytes) {
    (void)receiver;
    int result = 0;
    char *parent = NULL, *source = NULL, *destination = NULL;
    parent = path_bytes(env, parent_bytes, &result);
    if (parent == NULL) goto done;
    source = path_bytes(env, source_bytes, &result);
    if (source == NULL) goto done;
    destination = path_bytes(env, destination_bytes, &result);
    if (destination == NULL) goto done;
    result = reverb_publish(parent, source, destination);
done:
    free(destination);
    free(source);
    free(parent);
    return result;
}

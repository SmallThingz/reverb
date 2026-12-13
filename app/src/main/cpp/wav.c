#include <jni.h>
#include <stdint.h>
#include <stdbool.h>

extern int32_t reverb_wav_header(int32_t, int32_t, int32_t, int64_t, uint8_t[58]);

JNIEXPORT jbyteArray JNICALL Java_app_smallthingz_reverb_WavHeader_encode(
        JNIEnv *env, jobject receiver, jint rate, jint channels, jint format, jlong bytes) {
    (void)receiver;
    uint8_t header[58] = {0};
    jint len = reverb_wav_header(rate, channels, format, bytes, header);
    if (len <= 0 || len > (jint)sizeof header) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, len);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, len, (const jbyte *)header);
    return out;
}

typedef bool (*wav_source)(void *, int32_t, int64_t, int64_t, uint8_t *);
extern int32_t reverb_wav_scan(int64_t, wav_source, void *, int64_t[7]);

typedef struct {
    JNIEnv *env;
    jobject owner;
    jmethodID transfer;
    jbyteArray bytes;
} WavIo;

static bool wav_read(void *context, int32_t mode, int64_t offset, int64_t count, uint8_t *into) {
    WavIo *io = context;
    JNIEnv *env = io->env;
    if (mode == 0 && (count < 0 || count > 16)) return false;
    jboolean ok = (*env)->CallBooleanMethod(env, io->owner, io->transfer, (jlong)offset, (jlong)count, (jint)mode);
    if ((*env)->ExceptionCheck(env) || !ok) return false;
    if (mode == 0) {
        (*env)->GetByteArrayRegion(env, io->bytes, 0, (jsize)count, (jbyte *)into);
        if ((*env)->ExceptionCheck(env)) return false;
    }
    return true;
}

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_WavReader_scan(
        JNIEnv *env, jobject self, jlong size, jobject owner, jbyteArray bytes, jlongArray out) {
    (void)self;
    jclass cls = (*env)->GetObjectClass(env, owner);
    if (!cls) return 1;
    jmethodID transfer = (*env)->GetMethodID(env, cls, "transfer", "(JJI)Z");
    if (!transfer) return 1;
    WavIo io = {env, owner, transfer, bytes};
    int64_t layout[7] = {0};
    jint result = reverb_wav_scan(size, wav_read, &io, layout);
    if (!result) {
        jlong values[7];
        for (int i = 0; i < 7; i++) values[i] = (jlong)layout[i];
        (*env)->SetLongArrayRegion(env, out, 0, 7, values);
    }
    return result;
}

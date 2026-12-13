#include <jni.h>
#include <stdint.h>
#include <string.h>

extern int32_t reverb_visual_bytes(void);
extern int32_t reverb_visual_read(void *, const void *, int32_t, int32_t,
                                 int32_t, int32_t, int32_t, int32_t, float *);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_RustVisualization_stateBytes(
        JNIEnv *env, jobject self) {
    (void)env;
    (void)self;
    return reverb_visual_bytes();
}

JNIEXPORT jfloat JNICALL Java_app_smallthingz_reverb_RustVisualization_read(
        JNIEnv *env, jobject self, jobject storage, jobject scratch, jbyteArray bytes,
        jint offset, jint count, jint width, jint channels, jint rate,
        jboolean init, jboolean reset, jfloatArray bins) {
    (void)self;
    if (!storage || !scratch || !bytes || !bins || offset < 0 || count <= 0 ||
        offset > (*env)->GetArrayLength(env, bytes) - count ||
        (*env)->GetArrayLength(env, bins) != 8 ||
        (*env)->GetDirectBufferCapacity(env, storage) < reverb_visual_bytes() ||
        (*env)->GetDirectBufferCapacity(env, scratch) < count) return -1;
    void *state = (*env)->GetDirectBufferAddress(env, storage);
    jbyte *pcm = (*env)->GetDirectBufferAddress(env, scratch);
    if (!state || !pcm || state == (void *)pcm) return -1;
    // The writer array can dwarf the admitted read. Never pin it through FFT/libm.
    (*env)->GetByteArrayRegion(env, bytes, offset, count, pcm);
    if ((*env)->ExceptionCheck(env)) return -1;
    float frame[9];
    int ok = reverb_visual_read(state, pcm, count, width, channels, rate, init, reset, frame);
    memset(pcm, 0, (size_t)count);
    if (!ok) return -1;
    (*env)->SetFloatArrayRegion(env, bins, 0, 8, frame + 1);
    return frame[0];
}

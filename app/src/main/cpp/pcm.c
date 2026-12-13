#include <jni.h>
#include <stdint.h>

extern int32_t reverb_pcm_tile(void *, int32_t, int32_t, const float *, uint8_t *,
        int32_t, int32_t, int32_t, int32_t, int64_t, int64_t, int64_t, int64_t,
        int32_t, double, double, int32_t, int32_t);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_PcmTile_convert(
        JNIEnv *env, jobject self, jobject scratch, jint kept, jint size, jfloatArray table,
        jbyteArray output, jint offset, jint width, jint channels, jint out_width, jint out_channels,
        jlong low, jlong first, jlong source_frames, jlong target_frames, jint before,
        jdouble step, jdouble grid_start, jint radius, jint count) {
    (void)self;
    if (!output || offset < 0 || (table && (*env)->GetArrayLength(env, table) != 32769)) return 0;
    if (!scratch || radius < 0 || radius > 4096 ||
            (*env)->GetDirectBufferCapacity(env, scratch) < (radius * 4 + 516) * 8) return 0;
    void *tile = (*env)->GetDirectBufferAddress(env, scratch);
    if (!tile || ((uintptr_t)tile & 7u)) return 0;
    jint available = (*env)->GetArrayLength(env, output) - offset;
    uint8_t encoded[256 * 8] = {0};
    // The optional read-only kernel is released before writing the JVM batch. No callbacks.
    const float *kernel = table ? (*env)->GetPrimitiveArrayCritical(env, table, NULL) : NULL;
    if (table && !kernel) return 0;
    int32_t n = reverb_pcm_tile(tile, kept, size, kernel, encoded, width, channels, out_width, out_channels,
            low, first, source_frames, target_frames, before, step, grid_start, radius, count);
    if (kernel) (*env)->ReleasePrimitiveArrayCritical(env, table, (void *)kernel, JNI_ABORT);
    if (n <= 0 || n > available || n > (int32_t)sizeof encoded) return 0;
    (*env)->SetByteArrayRegion(env, output, offset, n, (const jbyte *)encoded);
    return n;
}

extern void reverb_pcm_playback(uint8_t *, int32_t, int32_t);

JNIEXPORT jboolean JNICALL Java_app_smallthingz_reverb_PcmTile_playback(
        JNIEnv *env, jobject self, jobject scratch, jint samples, jint width) {
    (void)self;
    if (!scratch || (width != 1 && width != 4) || samples <= 0 || samples > 8192 ||
        (*env)->GetDirectBufferCapacity(env, scratch) < samples * (width == 1 ? 2 : 4)) return JNI_FALSE;
    uint8_t *bytes = (*env)->GetDirectBufferAddress(env, scratch);
    if (!bytes) return JNI_FALSE;
    reverb_pcm_playback(bytes, samples, width);
    return JNI_TRUE;
}

extern float reverb_pcm_peak(const uint8_t *, int32_t, int32_t);

JNIEXPORT jfloat JNICALL Java_app_smallthingz_reverb_PcmTile_peak(
        JNIEnv *env, jobject self, jbyteArray pcm, jint length, jint width) {
    (void)self;
    if (!pcm || length > (*env)->GetArrayLength(env, pcm)) return -1.0f;
    const uint8_t *bytes = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (!bytes) return -1.0f;
    float peak = reverb_pcm_peak(bytes, length, width);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, (void *)bytes, JNI_ABORT);
    return peak;
}

extern int32_t reverb_pcm_edges(uint8_t *, int32_t, const uint8_t *, int32_t,
        int32_t, int32_t, int32_t);

JNIEXPORT jboolean JNICALL Java_app_smallthingz_reverb_ShuttlePcmNative_edges(
        JNIEnv *env, jobject self, jbyteArray pcm, jbyteArray previous,
        jint channels, jint requested, jint mode) {
    (void)self;
    if (!pcm) return JNI_FALSE;
    jint bytes = (*env)->GetArrayLength(env, pcm);
    jint prior = previous ? (*env)->GetArrayLength(env, previous) : 0;
    if (!bytes) return JNI_TRUE;
    if (prior && (*env)->IsSameObject(env, pcm, previous)) return JNI_FALSE;
    /* One worker grain; neither array remains pinned over admission or playback. */
    uint8_t *out = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (!out) return JNI_FALSE;
    const uint8_t *old = prior ? (*env)->GetPrimitiveArrayCritical(env, previous, NULL) : NULL;
    int ok = (!prior || old) && reverb_pcm_edges(out, bytes, old, prior, channels, requested, mode);
    if (old) (*env)->ReleasePrimitiveArrayCritical(env, previous, (void *)old, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, out, 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern int32_t reverb_phase_candidate(const uint8_t *, int32_t, const uint8_t *, int32_t,
        int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_ShuttlePcmNative_candidate(
        JNIEnv *env, jobject self, jbyteArray window, jbyteArray tail, jint channels, jint nominal,
        jint first, jint last, jint grain, jint outputs, jint overlap, jboolean reverse, jint stride) {
    (void)self;
    if (!window || !tail) return -1;
    jint bytes = (*env)->GetArrayLength(env, window);
    jint prior = (*env)->GetArrayLength(env, tail);
    const uint8_t *src = (*env)->GetPrimitiveArrayCritical(env, window, NULL);
    if (!src) return -1;
    const uint8_t *prev = (*env)->GetPrimitiveArrayCritical(env, tail, NULL);
    int32_t best = prev ? reverb_phase_candidate(src, bytes, prev, prior, channels, nominal,
            first, last, grain, outputs, overlap, reverse, stride) : -1;
    if (prev) (*env)->ReleasePrimitiveArrayCritical(env, tail, (void *)prev, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, window, (void *)src, JNI_ABORT);
    return best;
}

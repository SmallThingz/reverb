#include <jni.h>
#include <stdint.h>

#define WRITER(name) Java_app_smallthingz_reverb_CaptureWriter_##name
extern int64_t reverb_writer_available(int32_t, int64_t, int64_t, double, int32_t, int32_t);
extern int64_t reverb_writer_limit(int32_t, int64_t, int32_t, int32_t);
extern int64_t reverb_writer_trim(int32_t, int64_t, int64_t, double, int64_t, int32_t, int32_t);
extern int32_t reverb_writer_prefix(int64_t, int64_t, int32_t, int32_t);
extern int32_t reverb_writer_plan(int32_t, int32_t, int64_t, int64_t, double, int32_t, int32_t, int64_t);

JNIEXPORT jint JNICALL WRITER(plan)(JNIEnv *env, jobject self, jint count, jint mode, jlong limit,
        jlong used, jdouble seconds, jint rate, jint frame, jlong payload) {
    (void)env; (void)self;
    return reverb_writer_plan(count, mode, limit, used, seconds, rate, frame, payload);
}
JNIEXPORT jlong JNICALL WRITER(available)(JNIEnv *env, jobject self, jint mode, jlong limit,
        jlong used, jdouble seconds, jint rate, jint frame) {
    (void)env; (void)self;
    return reverb_writer_available(mode, limit, used, seconds, rate, frame);
}
JNIEXPORT jlong JNICALL WRITER(limit)(JNIEnv *env, jobject self, jint mode, jlong limit, jint rate, jint frame) {
    (void)env; (void)self;
    return reverb_writer_limit(mode, limit, rate, frame);
}
JNIEXPORT jlong JNICALL WRITER(trim)(JNIEnv *env, jobject self, jint mode, jlong limit, jlong used,
        jdouble seconds, jlong units, jint rate, jint frame) {
    (void)env; (void)self;
    return reverb_writer_trim(mode, limit, used, seconds, units, rate, frame);
}
JNIEXPORT jint JNICALL WRITER(prefix)(JNIEnv *env, jobject self, jlong start, jlong end, jint requested, jint frame) {
    (void)env; (void)self;
    return reverb_writer_prefix(start, end, requested, frame);
}

extern int32_t reverb_writer_checkpoint(const uint8_t (*)[128]);
extern int64_t reverb_writer_recover(int64_t, int32_t, int32_t, int64_t, int64_t);

JNIEXPORT jint JNICALL WRITER(checkpoint)(JNIEnv *env, jobject self, jbyteArray bytes) {
    (void)self;
    if (!bytes || (*env)->GetArrayLength(env, bytes) != 128) return 0;
    void *header = (*env)->GetPrimitiveArrayCritical(env, bytes, NULL);
    if (!header) return -1; // Never classify VM failure as a damaged chunk.
    jint slot = reverb_writer_checkpoint(header);
    (*env)->ReleasePrimitiveArrayCritical(env, bytes, header, JNI_ABORT);
    return slot;
}

JNIEXPORT jlong JNICALL WRITER(recover)(JNIEnv *env, jobject self, jlong actual, jint frame,
        jboolean finalized, jlong payload, jlong frames) {
    (void)env; (void)self;
    return reverb_writer_recover(actual, frame, finalized, payload, frames);
}

extern int64_t reverb_writer_index(const uint8_t *, int32_t, int32_t, int64_t, int64_t);

JNIEXPORT jlong JNICALL WRITER(indexSpan)(JNIEnv *env, jobject self, jbyteArray bytes,
        jint length, jlong previous, jlong next) {
    (void)self;
    if (!bytes) return -1;
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size <= 0 || size > 65536) return -1;
    void *block = (*env)->GetPrimitiveArrayCritical(env, bytes, NULL);
    if (!block) return -2; // VM failure is not a damaged index.
    jlong result = reverb_writer_index(block, size, length, previous, next);
    (*env)->ReleasePrimitiveArrayCritical(env, bytes, block, JNI_ABORT);
    return result;
}

extern int32_t reverb_writer_encode(uint8_t *, int32_t, int32_t, int32_t, int64_t, uint32_t);

JNIEXPORT jint JNICALL WRITER(encodeIndex)(JNIEnv *env, jobject self, jbyteArray bytes,
        jint first, jint count, jlong generation, jint next) {
    (void)self;
    if (!bytes) return -1;
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size <= 0 || size > 65536) return -1;
    void *block = (*env)->GetPrimitiveArrayCritical(env, bytes, NULL);
    if (!block) return -1;
    jint n = reverb_writer_encode(block, size, first, count, generation, (uint32_t)next);
    (*env)->ReleasePrimitiveArrayCritical(env, bytes, block, 0);
    return n;
}

extern int32_t reverb_writer_window(int64_t *, int32_t, int32_t, int32_t, int32_t, double, double, int64_t);

JNIEXPORT jboolean JNICALL WRITER(window)(JNIEnv *env, jobject self, jlongArray data, jint rows,
        jint mode, jint clock, jdouble start, jdouble end, jlong end_cap) {
    (void)self;
    if (!data) return JNI_FALSE;
    jsize size = (*env)->GetArrayLength(env, data);
    if (size > 6 + 32 * 6) return JNI_FALSE;
    void *tile = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (!tile) return JNI_FALSE;
    int ok = reverb_writer_window(tile, size, rows, mode, clock, start, end, end_cap);
    (*env)->ReleasePrimitiveArrayCritical(env, data, tile, 0);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern int32_t reverb_writer_suffix(int64_t *, int32_t, int32_t, int32_t, int64_t, int32_t);

JNIEXPORT jint JNICALL WRITER(oneShotSuffix)(JNIEnv *env, jobject self, jlongArray data,
        jint remaining, jint mode, jlong limit, jboolean deferred) {
    (void)self;
    if (!data) return -2;
    jsize size = (*env)->GetArrayLength(env, data);
    if (size > 6 + 48 * 4) return -2;
    void *tile = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (!tile) return -2;
    jint result = reverb_writer_suffix(tile, size, remaining, mode, limit, deferred);
    (*env)->ReleasePrimitiveArrayCritical(env, data, tile, 0);
    return result;
}

extern int64_t reverb_writer_loop_cut(int32_t, int64_t, int64_t, double, int64_t,
        int32_t, int32_t, uint8_t, uint8_t);
JNIEXPORT jlong JNICALL WRITER(loopCut)(JNIEnv *env, jobject self, jint mode, jlong limit,
        jlong used, jdouble seconds, jlong frames, jint rate, jint frame, jboolean active, jboolean exact) {
    (void)env; (void)self;
    return reverb_writer_loop_cut(mode, limit, used, seconds, frames, rate, frame, active, exact);
}

extern int32_t reverb_writer_order(uint32_t *, int32_t, int64_t);
JNIEXPORT jint JNICALL WRITER(orderRecovered)(JNIEnv *env, jobject self, jintArray ids, jlong next) {
    (void)self;
    if (!ids) return -1;
    jsize count = (*env)->GetArrayLength(env, ids);
    if (!count) return 0;
    // A full sort is not a bounded critical section. Permit the VM to copy.
    jint *data = (*env)->GetIntArrayElements(env, ids, NULL);
    if (!data) return -1;
    jint live = reverb_writer_order((uint32_t *)data, count, next);
    (*env)->ReleaseIntArrayElements(env, ids, data, 0);
    return live;
}

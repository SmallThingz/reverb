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

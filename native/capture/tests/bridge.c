/* Host test bridge only. No Java-visible pointer. Calls serialized by the test driver. */
#include "../capture.h"
#include <jni.h>
#include <stddef.h>

static Capture *current;
#define TEST(name) Java_app_smallthingz_reverb_Probe_##name

JNIEXPORT jboolean JNICALL TEST(open)(JNIEnv *env, jobject self, jlong epoch, jint frame,
                                    jint max, jint capacity, jint slots) {
    (void)env; (void)self;
    if (current) return JNI_FALSE;
    current = capture_open(epoch, frame, max, capacity, slots);
    return current != NULL;
}

JNIEXPORT jboolean JNICALL TEST(step)(JNIEnv *env, jobject self, jlong epoch, jint op,
                                    jlong a, jlong b, jlongArray reply) {
    (void)self;
    int64_t values[13];
    if (!reply || (*env)->GetArrayLength(env, reply) != 13 ||
            !capture_apply(current, epoch, op, a, b, values)) return JNI_FALSE;
    jlong longs[13];
    for (int i = 0; i < 13; i++) longs[i] = values[i];
    (*env)->SetLongArrayRegion(env, reply, 0, 13, longs);
    return !(*env)->ExceptionCheck(env);
}

JNIEXPORT jboolean JNICALL TEST(close)(JNIEnv *env, jobject self, jlong epoch) {
    (void)env; (void)self;
    if (!capture_close(current, epoch)) return JNI_FALSE;
    current = NULL;
    return JNI_TRUE;
}

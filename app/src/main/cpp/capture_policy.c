#include <jni.h>

#define POLICY(name) Java_app_smallthingz_reverb_CapturePolicy_##name
extern jint reverb_input_buffer(jint);
extern jboolean reverb_input_supported(jboolean, jboolean, jint, jint);
extern jint reverb_read_bytes(jint, jint, jint, jboolean, jboolean);
extern jint reverb_order_rates(jint *, jint, jint);

JNIEXPORT jint JNICALL POLICY(bufferBytes)(JNIEnv *env, jobject self, jint minimum) {
    (void)env; (void)self;
    return reverb_input_buffer(minimum);
}

JNIEXPORT jboolean JNICALL POLICY(supports)(JNIEnv *env, jobject self, jboolean flac,
        jboolean pcm16, jint rate, jint channels) {
    (void)env; (void)self;
    return reverb_input_supported(flac, pcm16, rate, channels);
}

JNIEXPORT jint JNICALL POLICY(readBytes)(JNIEnv *env, jobject self, jint rate,
        jint frame, jint capacity, jboolean visual, jboolean foreground) {
    (void)env; (void)self;
    return reverb_read_bytes(rate, frame, capacity, visual, foreground);
}

JNIEXPORT jint JNICALL POLICY(order)(JNIEnv *env, jobject self, jintArray rates, jint requested) {
    (void)self;
    if (!rates) return 0;
    const jsize count = (*env)->GetArrayLength(env, rates);
    if (!count) return 0;
    jint *values = (*env)->GetIntArrayElements(env, rates, NULL);
    if (!values) return 0;
    jint used = reverb_order_rates(values, count, requested);
    (*env)->ReleaseIntArrayElements(env, rates, values, 0);
    return used;
}

extern jint reverb_capture_slot(jint, jint, jboolean, jboolean, jboolean);
extern jint reverb_capture_tap(jint, jboolean, jint, jboolean, jboolean, jboolean);

JNIEXPORT jint JNICALL POLICY(slot)(JNIEnv *env, jobject self, jint mode, jint preferred,
        jboolean enabled, jboolean full, jboolean looping) {
    (void)env; (void)self;
    return reverb_capture_slot(mode, preferred, enabled, full, looping);
}

JNIEXPORT jint JNICALL POLICY(tap)(JNIEnv *env, jobject self, jint requested, jboolean listening,
        jint active, jboolean enabled, jboolean full, jboolean looping) {
    (void)env; (void)self;
    return reverb_capture_tap(requested, listening, active, enabled, full, looping);
}

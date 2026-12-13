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

extern jint reverb_settings_plan(jboolean, jint, jint, jint, jint, jint, jint, jint, jint, jint, jint);
extern jboolean reverb_settings_resume(jboolean, jlong, jlong, jlong, jlong, jint,
        jboolean, jboolean, jboolean, jboolean, jboolean, jboolean);
extern const jbyte REVERB_CAPTURE_LIFETIME[128];

JNIEXPORT jint JNICALL POLICY(settingsPlan)(JNIEnv *env, jobject self, jboolean known,
        jint old_rate, jint old_format, jint old_source, jint old_channels, jint old_route,
        jint rate, jint format, jint source, jint channels, jint route) {
    (void)env; (void)self;
    return reverb_settings_plan(known, old_rate, old_format, old_source, old_channels, old_route,
            rate, format, source, channels, route);
}

JNIEXPORT jboolean JNICALL POLICY(resumeLoop)(JNIEnv *env, jobject self, jboolean size,
        jlong loop_seconds, jlong loop_bytes, jlong one_seconds, jlong one_bytes, jint frame_bytes,
        jboolean looping, jboolean one, jboolean hold, jboolean gate, jboolean recording, jboolean unchanged) {
    (void)env; (void)self;
    return reverb_settings_resume(size, loop_seconds, loop_bytes, one_seconds, one_bytes, frame_bytes,
            looping, one, hold, gate, recording, unchanged);
}

static jbyteArray copy_policy(JNIEnv *env, const jbyte *data, jsize length) {
    jbyteArray table = (*env)->NewByteArray(env, length);
    if (table) (*env)->SetByteArrayRegion(env, table, 0, length, data);
    return table;
}

JNIEXPORT jbyteArray JNICALL POLICY(lifetimeTable)(JNIEnv *env, jobject self) {
    (void)self;
    return copy_policy(env, REVERB_CAPTURE_LIFETIME, sizeof REVERB_CAPTURE_LIFETIME);
}

extern const jbyte REVERB_RECORDING_TILES[344];

JNIEXPORT jbyteArray JNICALL POLICY(recordingTiles)(JNIEnv *env, jobject self) {
    (void)self;
    return copy_policy(env, REVERB_RECORDING_TILES, sizeof REVERB_RECORDING_TILES);
}

extern const jbyte REVERB_FOREGROUND[96];

JNIEXPORT jbyteArray JNICALL POLICY(foregroundTable)(JNIEnv *env, jobject self) {
    (void)self;
    return copy_policy(env, REVERB_FOREGROUND, sizeof REVERB_FOREGROUND);
}

extern jint reverb_retention_transition(jlong *, jint, jlong, jboolean);

JNIEXPORT jint JNICALL POLICY(retentionTransition)(JNIEnv *env, jobject self, jlongArray state,
        jint event, jlong id, jboolean flag) {
    (void)self;
    // The service monitor owns this fixed state. No pinned arrays or native handles.
    if (!state || (*env)->GetArrayLength(env, state) != 5) return -1;
    jlong words[5];
    (*env)->GetLongArrayRegion(env, state, 0, 5, words);
    if ((*env)->ExceptionCheck(env)) return -1;
    const jint result = reverb_retention_transition(words, event, id, flag);
    (*env)->SetLongArrayRegion(env, state, 0, 5, words);
    return result;
}

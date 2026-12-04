#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

typedef struct range_playhead range_playhead;
typedef struct { float x, top, bottom, stroke_width; uint32_t argb; } range_line;

extern range_playhead *reverb_range_open(void);
extern void reverb_range_close(range_playhead *);
extern void reverb_range_bind(range_playhead *, float, bool, bool, bool, uint64_t, int64_t,
                             int32_t, int64_t, bool, int32_t, int32_t);
extern bool reverb_range_line(const range_playhead *, int64_t, uint32_t, uint32_t, float, uint32_t, range_line *);
extern bool reverb_range_needs_frame(const range_playhead *, int64_t, bool);

#define JNI_METHOD(name) Java_app_smallthingz_reverb_nativeui_RangePlayheadJni_##name
#define MODEL(handle) ((range_playhead *)(uintptr_t)(handle))

JNIEXPORT jlong JNICALL JNI_METHOD(open)(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    return (jlong)(uintptr_t)reverb_range_open();
}

JNIEXPORT void JNICALL JNI_METHOD(close)(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    reverb_range_close(MODEL(handle));
}

JNIEXPORT void JNICALL JNI_METHOD(bind)(JNIEnv *env, jclass cls, jlong handle, jfloat duration,
        jboolean snapshot_ready, jboolean interaction_ready, jboolean has_anchor, jlong identity,
        jlong epoch, jint position, jlong sampled_at, jboolean playing, jint start, jint end) {
    (void)env; (void)cls;
    reverb_range_bind(MODEL(handle), duration, snapshot_ready, interaction_ready, has_anchor,
                      (uint64_t)identity, epoch, position, sampled_at, playing, start, end);
}

JNIEXPORT jboolean JNICALL JNI_METHOD(lineAt)(JNIEnv *env, jclass cls, jlong handle, jlong now,
        jint width, jint height, jfloat density, jint marker, jintArray output) {
    (void)cls;
    if (!output || (*env)->GetArrayLength(env, output) != 5 || width <= 0 || height <= 0) return JNI_FALSE;
    range_line line;
    if (!reverb_range_line(MODEL(handle), now, (uint32_t)width, (uint32_t)height,
                           density, (uint32_t)marker, &line)) return JNI_FALSE;
    jint words[5];
    _Static_assert(sizeof(words) == sizeof(line), "four f32 coordinates and one ARGB word");
    memcpy(words, &line, sizeof(words));
    (*env)->SetIntArrayRegion(env, output, 0, 5, words);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL JNI_METHOD(needsFrameAt)(JNIEnv *env, jclass cls, jlong handle, jlong now, jboolean visible) {
    (void)env; (void)cls;
    return reverb_range_needs_frame(MODEL(handle), now, visible);
}

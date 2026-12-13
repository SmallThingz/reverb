#include <jni.h>
#include <stdint.h>

extern int32_t reverb_library_route(int32_t gesture, int32_t flags);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_route(
        JNIEnv *env, jobject receiver, jint gesture, jint flags) {
    (void)env;
    (void)receiver;
    return reverb_library_route(gesture, flags);
}

extern int32_t reverb_library_placement(int32_t count, int32_t keyed, int32_t index);
extern int64_t reverb_library_save(int32_t keyed, int32_t index, int32_t offset,
                                   int32_t actual_index, int32_t actual_offset);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_placement(
        JNIEnv *env, jobject receiver, jint count, jboolean keyed, jint index) {
    (void)env;
    (void)receiver;
    return reverb_library_placement(count, keyed, index);
}

JNIEXPORT jlong JNICALL Java_app_smallthingz_reverb_LibraryRouter_save(
        JNIEnv *env, jobject receiver, jboolean keyed, jint index, jint offset,
        jint actual_index, jint actual_offset) {
    (void)env;
    (void)receiver;
    return reverb_library_save(keyed, index, offset, actual_index, actual_offset);
}

extern int32_t reverb_library_reveal(uint8_t begin, uint8_t matches, uint8_t current, uint8_t suppressed);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_reveal(
        JNIEnv *env, jobject receiver, jboolean begin, jboolean matches, jboolean current, jboolean suppressed) {
    (void)env;
    (void)receiver;
    return reverb_library_reveal(begin, matches, current, suppressed);
}

extern int64_t reverb_main_navigate(int64_t state, int32_t event, int32_t target, float a, float b);

JNIEXPORT jlong JNICALL Java_app_smallthingz_reverb_LibraryRouter_navigate(
        JNIEnv *env, jobject receiver, jlong state, jint event, jint target, jfloat a, jfloat b) {
    (void)env;
    (void)receiver;
    return reverb_main_navigate(state, event, target, a, b);
}

extern int32_t reverb_settings_duration(int32_t event, int32_t value, int32_t maximum, int32_t flags);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_duration(
        JNIEnv *env, jobject receiver, jint event, jint value, jint maximum, jint flags) {
    (void)env;
    (void)receiver;
    return reverb_settings_duration(event, value, maximum, flags);
}

extern int32_t reverb_settings_draft(int32_t state, int32_t event, uint8_t dirty, uint8_t edited, uint8_t output_changed);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_draft(
        JNIEnv *env, jobject receiver, jint state, jint event, jboolean dirty, jboolean edited, jboolean output_changed) {
    (void)env;
    (void)receiver;
    return reverb_settings_draft(state, event, dirty, edited, output_changed);
}

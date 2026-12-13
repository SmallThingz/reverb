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

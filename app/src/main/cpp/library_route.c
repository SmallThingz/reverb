#include <jni.h>
#include <stdint.h>

extern int32_t reverb_library_route(int32_t gesture, int32_t flags);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_LibraryRouter_route(
        JNIEnv *env, jobject receiver, jint gesture, jint flags) {
    (void)env;
    (void)receiver;
    return reverb_library_route(gesture, flags);
}

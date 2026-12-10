#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>
#include "smallthingz_ui.h"

enum { TILE_SIDE = 1024, STRIP_HEIGHT = 16, STRIP_PIXELS = TILE_SIDE * STRIP_HEIGHT };

static jboolean fail_bitmap(JNIEnv *env, const char *message) {
    if (!(*env)->ExceptionCheck(env)) {
        jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (type != NULL) (*env)->ThrowNew(env, type, message);
    }
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_app_smallthingz_reverb_nativeui_ReverbGrainJni_fill(JNIEnv *env, jclass type, jobject bitmap) {
    (void)type;
    AndroidBitmapInfo info = {0};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS)
        return fail_bitmap(env, "Unable to inspect the grain bitmap");
    // Each Rust call requires exactly 16 contiguous, aligned rows. Decline padded layouts.
    if (info.width != TILE_SIDE || info.height != TILE_SIDE || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.stride != TILE_SIDE * sizeof(uint32_t) ||
        (info.flags & ANDROID_BITMAP_FLAGS_ALPHA_MASK) != ANDROID_BITMAP_FLAGS_ALPHA_PREMUL)
        return JNI_FALSE;

    void *address = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &address) != ANDROID_BITMAP_RESULT_SUCCESS)
        return fail_bitmap(env, "Unable to lock the grain bitmap");
    const int aligned = address != NULL && (uintptr_t)address % _Alignof(uint32_t) == 0;
    uint32_t state = UINT32_C(0x52455642);
    if (aligned) {
        for (int y = 0; y < TILE_SIDE; y += STRIP_HEIGHT) {
            uint32_t *strip = (uint32_t *)address + y * TILE_SIDE;
            state = stui_v1_grain_strip(state, strip, STRIP_PIXELS);
            if (state == 0) break;
            // Rust emits straight ARGB words. Android stores premultiplied R,G,B,A bytes.
            // For the black/white palette each color component is exactly zero or alpha.
            for (int i = 0; i < STRIP_PIXELS; ++i) {
                const uint32_t argb = strip[i];
                const uint8_t alpha = (uint8_t)(argb >> 24);
                const uint8_t gray = (argb & 255u) ? alpha : 0;
                uint8_t *rgba = (uint8_t *)&strip[i];
                rgba[0] = gray;
                rgba[1] = gray;
                rgba[2] = gray;
                rgba[3] = alpha;
            }
        }
    }
    if (AndroidBitmap_unlockPixels(env, bitmap) != ANDROID_BITMAP_RESULT_SUCCESS)
        return fail_bitmap(env, "Unable to unlock the grain bitmap");
    if (state == 0) return fail_bitmap(env, "Native grain strip rejected the tile");
    return aligned ? JNI_TRUE : JNI_FALSE;
}

#include <jni.h>
#include <float.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>

/* Kotlin Float/Double expressions require these exact evaluation formats. */
_Static_assert(FLT_RADIX == 2 && FLT_MANT_DIG == 24 && DBL_MANT_DIG == 53,
               "Shuttle FIR requires IEEE binary32/binary64");
_Static_assert(sizeof(float) == 4 && sizeof(double) == 8 && FLT_EVAL_METHOD == 0,
               "Shuttle FIR must not use excess intermediate precision");
_Static_assert(sizeof(intptr_t) <= sizeof(jlong), "Shuttle FIR handle must fit in a JNI long");

#define SHUTTLE_MAX_SOURCE_FRAMES 6913
#define SHUTTLE_MAX_CHANNELS 2
#define SHUTTLE_MAX_RADIUS 214
#define SHUTTLE_TABLE_COUNT 32769
/* A 24 ms grain at 96 kHz including endpoint rounding. Larger JNI requests flush in blocks. */
#define SHUTTLE_OUTPUT_BLOCK_FRAMES 2305
#define SHUTTLE_TILE_FRAMES 128

typedef struct {
#ifdef REVERB_RUST_SHUTTLE
    int16_t pcm[(SHUTTLE_MAX_SOURCE_FRAMES + 2 * SHUTTLE_MAX_RADIUS) * SHUTTLE_MAX_CHANNELS];
#else
    uint8_t pcm[SHUTTLE_MAX_SOURCE_FRAMES * SHUTTLE_MAX_CHANNELS * 2];
    double weights[SHUTTLE_MAX_RADIUS * 2 + 1];
#endif
    float table[SHUTTLE_TABLE_COUNT];
    float output[SHUTTLE_OUTPUT_BLOCK_FRAMES * SHUTTLE_MAX_CHANNELS];
} ShuttleScratch;

static void throw_named(JNIEnv *env, const char *name, const char *message) {
    jclass type = (*env)->FindClass(env, name);
    if (type != NULL) (*env)->ThrowNew(env, type, message);
}

static jmethodID checkpoint_method(JNIEnv *env, jobject checkpoint) {
    jclass type = (*env)->GetObjectClass(env, checkpoint);
    return type == NULL ? NULL : (*env)->GetMethodID(env, type, "run", "()V");
}

static int admitted(JNIEnv *env, jobject checkpoint, jmethodID run) {
    (*env)->CallVoidMethod(env, checkpoint, run);
    return !(*env)->ExceptionCheck(env);
}

#ifdef REVERB_RUST_SHUTTLE
/* Geometry was checked at JNI admission. Rust owns the entire DSP tile, not JNI lifetimes. */
extern void reverb_shuttle_tile(int16_t *pcm, const float *table, float *output,
        int source_frames, int channels, int reverse, int output_frames, double step,
        int radius, int first, int end);

#else
#include "shuttle_compat.h"
#endif

JNIEXPORT jlong JNICALL
Java_app_smallthingz_reverb_ShuttlePcmNative_createScratchNative(
        JNIEnv *env, jobject receiver, jfloatArray table, jobject checkpoint) {
    (void)receiver;
    if (table == NULL || checkpoint == NULL ||
            (*env)->GetArrayLength(env, table) != SHUTTLE_TABLE_COUNT) {
        throw_named(env, "java/lang/IllegalArgumentException", "Invalid shuttle FIR scratch inputs");
        return 0;
    }
    jmethodID run = checkpoint_method(env, checkpoint);
    if (run == NULL || !admitted(env, checkpoint, run)) return 0;
    ShuttleScratch *scratch = malloc(sizeof(*scratch));
    if (scratch == NULL) {
        throw_named(env, "java/lang/OutOfMemoryError", "Cannot allocate bounded shuttle FIR scratch");
        return 0;
    }
    (*env)->GetFloatArrayRegion(env, table, 0, SHUTTLE_TABLE_COUNT, scratch->table);
    if ((*env)->ExceptionCheck(env)) {
        free(scratch);
        return 0;
    }
    return (jlong)(intptr_t)scratch;
}

JNIEXPORT void JNICALL
Java_app_smallthingz_reverb_ShuttlePcmNative_releaseScratchNative(
        JNIEnv *env, jobject receiver, jlong handle) {
    (void)env;
    (void)receiver;
    free((ShuttleScratch *)(intptr_t)handle);
}

JNIEXPORT jfloatArray JNICALL
Java_app_smallthingz_reverb_ShuttlePcmNative_filterWithScratchNative(
        JNIEnv *env, jobject receiver, jlong handle, jbyteArray input, jint first_source_frame,
        jint source_frames, jint channels, jboolean reverse, jint output_frames,
        jint sample_frames, jdouble source_step, jobject checkpoint) {
    (void)receiver;
    if (handle == 0 || input == NULL || checkpoint == NULL ||
            channels < 1 || channels > SHUTTLE_MAX_CHANNELS || first_source_frame < 0 ||
            source_frames < 1 || source_frames > SHUTTLE_MAX_SOURCE_FRAMES ||
            output_frames < 1 || output_frames > source_frames ||
            sample_frames < 1 || sample_frames > output_frames ||
            !isfinite(source_step) || source_step < 1.0 || source_step > 6.0 ||
            (output_frames > 1 && source_step != (double)(source_frames - 1) / (output_frames - 1))) {
        throw_named(env, "java/lang/IllegalArgumentException", "Invalid shuttle FIR geometry");
        return NULL;
    }
    int64_t first_byte = (int64_t)first_source_frame * channels * 2;
    int byte_count = source_frames * channels * 2;
    if (first_byte + byte_count > (*env)->GetArrayLength(env, input)) {
        throw_named(env, "java/lang/IllegalArgumentException", "Invalid shuttle FIR input bounds");
        return NULL;
    }
    jmethodID run = checkpoint_method(env, checkpoint);
    if (run == NULL || !admitted(env, checkpoint, run)) return NULL;

    /* The Kotlin worker owns scratch exclusively. No array stays pinned across a callback. */
    ShuttleScratch *scratch = (ShuttleScratch *)(intptr_t)handle;
    int radius = source_step > 1.0 ? (int)ceil(32.0 * source_step / 0.9) : 0;
#ifdef REVERB_RUST_SHUTTLE
    int16_t *pcm = scratch->pcm + radius * channels;
#else
    uint8_t *pcm = scratch->pcm;
#endif
    (*env)->GetByteArrayRegion(env, input, (jsize)first_byte, byte_count, (jbyte *)pcm);
    if ((*env)->ExceptionCheck(env)) return NULL;
    jfloatArray result = NULL;
    int block = 0;
    for (int first = 0; first < sample_frames;) {
        if (first % SHUTTLE_TILE_FRAMES == 0 && !admitted(env, checkpoint, run)) return NULL;
        int end = first + SHUTTLE_TILE_FRAMES - first % SHUTTLE_TILE_FRAMES;
        if (end > block + SHUTTLE_OUTPUT_BLOCK_FRAMES) end = block + SHUTTLE_OUTPUT_BLOCK_FRAMES;
        if (end > sample_frames) end = sample_frames;
#ifdef REVERB_RUST_SHUTTLE
        reverb_shuttle_tile(pcm, scratch->table, scratch->output + (first - block) * channels,
                source_frames, channels, reverse, output_frames, source_step, radius, first, end);
#else
        compatibility_tile(scratch, source_frames, channels, reverse, output_frames,
                           source_step, radius, first, end, block);
#endif
        first = end;
        if (end == sample_frames && !admitted(env, checkpoint, run)) return NULL;
        if (end < sample_frames && end - block < SHUTTLE_OUTPUT_BLOCK_FRAMES) continue;
        if (result == NULL) {
            result = (*env)->NewFloatArray(env, sample_frames * channels);
            if (result == NULL) return NULL;
        }
        (*env)->SetFloatArrayRegion(env, result, block * channels, (end - block) * channels, scratch->output);
        if ((*env)->ExceptionCheck(env)) return NULL;
        block = end;
    }
    return result;
}

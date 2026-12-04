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
    uint8_t pcm[SHUTTLE_MAX_SOURCE_FRAMES * SHUTTLE_MAX_CHANNELS * 2];
    float table[SHUTTLE_TABLE_COUNT];
    double weights[SHUTTLE_MAX_RADIUS * 2 + 1];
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

static float read_pcm(const ShuttleScratch *scratch, int frame, int channel,
                      int source_frames, int channels, jboolean reverse) {
    int oriented = reverse ? source_frames - 1 - frame : frame;
    int index = (oriented * channels + channel) * 2;
    unsigned int bits = scratch->pcm[index] | ((unsigned int)scratch->pcm[index + 1] << 8);
    int value = bits >= 32768 ? (int)bits - 65536 : (int)bits;
    return (float)value;
}

static double kernel(const float *table, double distance) {
    double position = fabs(distance) * 1024.0;
    if (position >= 32768.0) return 0.0;
    int first = (int)position;
    double fraction = position - first;
    /* The Kotlin table subtraction happens in Float BEFORE promotion to Double. */
    float difference = table[first + 1] - table[first];
    return (double)table[first] + (double)difference * fraction;
}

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
    (*env)->GetByteArrayRegion(env, input, (jsize)first_byte, byte_count, (jbyte *)scratch->pcm);
    if ((*env)->ExceptionCheck(env)) return NULL;

    int radius = source_step > 1.0 ? (int)ceil(32.0 * source_step / 0.9) : 0;
    double cutoff = radius > 0 ? 0.9 / source_step : 1.0;
    double previous_fraction = NAN;
    double weight_sum = 1.0;
    jfloatArray result = NULL;
    int block_start = 0;
    for (int frame = 0; frame < sample_frames; ++frame) {
        if (frame % SHUTTLE_TILE_FRAMES == 0 && !admitted(env, checkpoint, run)) return NULL;
        if (frame - block_start == SHUTTLE_OUTPUT_BLOCK_FRAMES) {
            if (result == NULL) {
                result = (*env)->NewFloatArray(env, sample_frames * channels);
                if (result == NULL) return NULL;
            }
            (*env)->SetFloatArrayRegion(env, result, block_start * channels,
                    SHUTTLE_OUTPUT_BLOCK_FRAMES * channels, scratch->output);
            if ((*env)->ExceptionCheck(env)) return NULL;
            block_start = frame;
        }
        /* Prefix length never changes full-grain output geometry or source endpoint support. */
        double position = output_frames == 1 ? (double)(source_frames / 2) :
                (double)frame * (double)(source_frames - 1) / (double)(output_frames - 1);
        /* Admitted frame counts bound position to [0, source_frames - 1].
           The integer numerator is at most 6912 squared, exactly representable. */
        int base = (int)position;
        double fraction = position - base;
        if (radius == 0) {
            int second = base + 1 < source_frames ? base + 1 : source_frames - 1;
            for (int channel = 0; channel < channels; ++channel) {
                float first = read_pcm(scratch, base, channel, source_frames, channels, reverse);
                float next = read_pcm(scratch, second, channel, source_frames, channels, reverse);
                scratch->output[(frame - block_start) * channels + channel] =
                        first + (next - first) * (float)fraction;
            }
            continue;
        }
        int count = radius * 2 + 1;
        if (fraction != previous_fraction) {
            weight_sum = 0.0;
            for (int tap = 0; tap < count; ++tap) {
                double value = kernel(scratch->table, (tap - radius - fraction) * cutoff);
                scratch->weights[tap] = value;
                weight_sum += value;
            }
            previous_fraction = fraction;
        }
        /* Clamp the two wings once per output frame. In the interior every
           tap then advances by one source frame, without a bounds check. */
        int first = base - radius;
        int left = first < 0 ? -first : 0;
        int right = source_frames - first;
        if (right > count) right = count;
        double sums[2] = {0.0, 0.0};
        if (left > 0) {
            for (int channel = 0; channel < channels; ++channel) {
                float edge = read_pcm(scratch, 0, channel, source_frames, channels, reverse);
                for (int tap = 0; tap < left; ++tap) sums[channel] += edge * scratch->weights[tap];
            }
        }
        if (channels == 2) {
            for (int tap = left; tap < right; ++tap) {
                double weight = scratch->weights[tap];
                sums[0] += read_pcm(scratch, first + tap, 0, source_frames, 2, reverse) * weight;
                sums[1] += read_pcm(scratch, first + tap, 1, source_frames, 2, reverse) * weight;
            }
        } else {
            for (int tap = left; tap < right; ++tap) {
                sums[0] += read_pcm(scratch, first + tap, 0, source_frames, 1, reverse) * scratch->weights[tap];
            }
        }
        for (int channel = 0; channel < channels; ++channel) {
            if (right < count) {
                float edge = read_pcm(scratch, source_frames - 1, channel, source_frames, channels, reverse);
                for (int tap = right; tap < count; ++tap) sums[channel] += edge * scratch->weights[tap];
            }
            scratch->output[(frame - block_start) * channels + channel] = (float)(sums[channel] / weight_sum);
        }
    }
    if (!admitted(env, checkpoint, run)) return NULL;
    if (result == NULL) {
        result = (*env)->NewFloatArray(env, sample_frames * channels);
        if (result == NULL) return NULL;
    }
    (*env)->SetFloatArrayRegion(env, result, block_start * channels,
            (sample_frames - block_start) * channels, scratch->output);
    return (*env)->ExceptionCheck(env) ? NULL : result;
}

#include <jni.h>
#include <stdint.h>
#include <string.h>

extern int32_t reverb_silence_words(int32_t, int32_t);
extern int32_t reverb_silence_analyze(double *, uint8_t *, int32_t, int32_t,
                                      int32_t, int32_t, int32_t, int32_t, int32_t);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_scratchBytes(
        JNIEnv *env, jobject self, jint size, jint channels) {
    (void)env;
    (void)self;
    int words = reverb_silence_words(size, channels);
    return words ? words * 8 : 0;
}

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_analyzeNative(
        JNIEnv *env, jobject self, jobject scratch, jbyteArray bytes, jint frames,
        jint size, jint channels, jint width, jint rate, jint observe, jint hop) {
    (void)self;
    const int words = reverb_silence_words(size, channels);
    if (!words || frames < 1 || frames > size || (width != 1 && width != 2 && width != 4))
        return -1;
    const int count = frames * channels * width;
    const int used = hop < 0 ? size * channels * width : count;
    if (!scratch || !bytes ||
        (*env)->GetDirectBufferCapacity(env, scratch) < words * 8 + used ||
        (*env)->GetArrayLength(env, bytes) < count) return -1;
    double *data = (*env)->GetDirectBufferAddress(env, scratch);
    if (!data || (uintptr_t)data % _Alignof(double) != 0) return -1;
    uint8_t *pcm = (uint8_t *)(data + words);
    // Do not pin the recorder's array during the FFT or the bounded edge fit.
    (*env)->GetByteArrayRegion(env, bytes, 0, count, (jbyte *)pcm);
    if ((*env)->ExceptionCheck(env)) return -1;
    int status = reverb_silence_analyze(data, pcm, size, channels, width, frames, rate, observe, hop);
    memset(pcm, 0, (size_t)used);
    return status;
}

extern int32_t reverb_silence_config(double *, int32_t, int32_t, int32_t, int32_t, const int32_t *, int32_t);
extern int32_t reverb_silence_probe(const double *, int32_t, int32_t, int32_t, int32_t, int32_t,
                                    const double *, const int32_t *, int32_t, double);

static double *workspace(JNIEnv *env, jobject scratch, int size, int channels) {
    const int words = reverb_silence_words(size, channels);
    if (!scratch || !words || (*env)->GetDirectBufferCapacity(env, scratch) < words * 8) return NULL;
    double *p = (*env)->GetDirectBufferAddress(env, scratch);
    return (uintptr_t)p % _Alignof(double) == 0 ? p : NULL;
}

static int read_curve(JNIEnv *env, jintArray points, jint *curve) {
    if (!points) return 0;
    int len = (*env)->GetArrayLength(env, points);
    if (len < 4 || len > 32 || len % 2) return -1;
    (*env)->GetIntArrayRegion(env, points, 0, len, curve);
    return (*env)->ExceptionCheck(env) ? -1 : len;
}

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_configureNative(
        JNIEnv *env, jobject self, jobject scratch, jint size, jint channels,
        jint rate, jboolean enabled, jintArray points) {
    (void)self;
    double *p = workspace(env, scratch, size, channels);
    jint curve[32];
    int len = read_curve(env, points, curve);
    if (!p || len <= 0) return -1;
    return reverb_silence_config(p, size, channels, rate, enabled, curve, len);
}

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_probeNative(
        JNIEnv *env, jobject self, jobject scratch, jint size, jint channels,
        jint rate, jint frames, jboolean invalid, jdoubleArray thresholds, jintArray points,
        jdouble scale, jboolean start) {
    (void)self;
    double *p = workspace(env, scratch, size, channels);
    if (!p) return -1;
    if (!thresholds) return reverb_silence_probe(p, size, channels, rate, frames,
            invalid, NULL, NULL, start ? -1 : -2, scale);
    jint curve[32];
    int len = read_curve(env, points, curve);
    if (len < 0 || (*env)->GetArrayLength(env, thresholds) != size / 2 + 1) return -1;
    jdouble *values = (*env)->GetDoubleArrayElements(env, thresholds, NULL);
    if (!values) return -1;
    int result = reverb_silence_probe(p, size, channels, rate, frames, invalid, values, curve, len, scale);
    (*env)->ReleaseDoubleArrayElements(env, thresholds, values, JNI_ABORT);
    return result;
}

extern void reverb_silence_calibrate(const float *, const int32_t *, int32_t, float, int32_t *);

JNIEXPORT jintArray JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_calibrateNative(
        JNIEnv *env, jclass type, jfloatArray peaks, jintArray knots, jint limit, jfloat clearance) {
    (void)type;
    if (!peaks || !knots || (*env)->GetArrayLength(env, peaks) != 96 ||
            (*env)->GetArrayLength(env, knots) != 11) return NULL;
    jfloat input[96];
    jint hz[11], db[11] = {0};
    (*env)->GetFloatArrayRegion(env, peaks, 0, 96, input);
    if ((*env)->ExceptionCheck(env)) return NULL;
    (*env)->GetIntArrayRegion(env, knots, 0, 11, hz);
    if ((*env)->ExceptionCheck(env)) return NULL;
    reverb_silence_calibrate(input, hz, limit, clearance, db);
    jintArray result = (*env)->NewIntArray(env, 11);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, 11, db);
    return result;
}

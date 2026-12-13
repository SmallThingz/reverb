#include <jni.h>
#include <stdint.h>
#include <string.h>

extern int32_t reverb_silence_words(int32_t, int32_t);
extern int32_t reverb_silence_analyze(double *, const uint8_t *, int32_t, int32_t,
                                      int32_t, int32_t, int32_t, int32_t);

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_scratchBytes(
        JNIEnv *env, jobject self, jint size, jint channels) {
    (void)env;
    (void)self;
    int words = reverb_silence_words(size, channels);
    return words ? words * 8 : 0;
}

JNIEXPORT jint JNICALL Java_app_smallthingz_reverb_SilenceSpectrum_analyzeNative(
        JNIEnv *env, jobject self, jobject scratch, jbyteArray bytes, jint frames,
        jint size, jint channels, jint width, jint rate, jboolean observe) {
    (void)self;
    const int words = reverb_silence_words(size, channels);
    if (!words || frames < 1 || frames > size || (width != 1 && width != 2 && width != 4))
        return -1;
    const int count = frames * channels * width;
    if (!scratch || !bytes ||
        (*env)->GetDirectBufferCapacity(env, scratch) < words * 8 + count ||
        (*env)->GetArrayLength(env, bytes) < count) return -1;
    double *data = (*env)->GetDirectBufferAddress(env, scratch);
    if (!data || (uintptr_t)data % _Alignof(double) != 0) return -1;
    uint8_t *pcm = (uint8_t *)(data + words);
    // Do not pin the recorder's array during the FFT or the bounded edge fit.
    (*env)->GetByteArrayRegion(env, bytes, 0, count, (jbyte *)pcm);
    if ((*env)->ExceptionCheck(env)) return -1;
    int status = reverb_silence_analyze(data, pcm, size, channels, width, frames, rate, observe);
    memset(pcm, 0, (size_t)count);
    return status;
}

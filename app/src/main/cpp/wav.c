#include <jni.h>
#include <stdint.h>

extern int32_t reverb_wav_header(int32_t, int32_t, int32_t, int64_t, uint8_t[58]);

JNIEXPORT jbyteArray JNICALL Java_app_smallthingz_reverb_WavHeader_encode(
        JNIEnv *env, jobject receiver, jint rate, jint channels, jint format, jlong bytes) {
    (void)receiver;
    uint8_t header[58] = {0};
    jint len = reverb_wav_header(rate, channels, format, bytes, header);
    if (len <= 0 || len > (jint)sizeof header) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, len);
    if (out) (*env)->SetByteArrayRegion(env, out, 0, len, (const jbyte *)header);
    return out;
}

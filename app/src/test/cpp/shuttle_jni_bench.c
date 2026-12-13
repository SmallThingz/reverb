/* Exercise the same JNI entry, PCM copies and cancellation checks as the host suite. */
#define _POSIX_C_SOURCE 200809L
#define main shuttle_safety_cases
#include "shuttle_jni_harness.c"
#undef main
#include <time.h>

static double now_us(void) {
    struct timespec t;
    clock_gettime(CLOCK_PROCESS_CPUTIME_ID, &t);
    return t.tv_sec * 1.0e6 + t.tv_nsec * 1.0e-3;
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    FILE *output = fopen(argv[1], "wb");
    if (!output) return 2;
    const double pi = acos(-1.0);
    float weights[32769];
    for (int i = 0; i <= 32768; ++i) {
        const double a = pi * (i / 1024.0);
        weights[i] = i == 0 ? 1 : (float)(sin(a) / a *
            (0.42 + 0.5 * cos(a / 32.0) + 0.08 * cos(2 * a / 32.0)));
    }
    FakeArray table = float_array(weights, 32769);
    int token = 0;
    jobject checkpoint = (jobject)&token;
    jlong handle = create_scratch(&table, checkpoint);
    if (!handle) return 3;
    jbyte bytes[(6913 + 13) * 4];
    uint32_t random = 0x52455642;
    for (size_t i = 0; i < sizeof(bytes); ++i) {
        random = random * 1664525u + 1013904223u;
        bytes[i] = (jbyte)(random >> 24);
    }
    FakeArray input = byte_array(bytes, sizeof(bytes));
    const int cases[][2] = {{1,1},{4,1},{6,1},{7,2},{257,234},{2534,2304},{6912,2304},
        {6913,1153},{6913,2305},{4609,2305},{5001,2501},{2443,2305},{6913,6913},{3457,2305}};
    for (int channels = 1; channels <= 2; ++channels)
    for (int reverse = 0; reverse <= 1; ++reverse)
    for (size_t i=0; i<sizeof(cases)/sizeof(cases[0]); ++i) {
        int src = cases[i][0], dst = cases[i][1];
        double step = dst == 1 ? (src == 4 ? 3.0 : 1.0) : (double)(src-1) / (dst-1);
        int lengths[] = {1,17,127,128,129,2305,2306,dst};
        for (size_t l=0; l<sizeof(lengths)/sizeof(lengths[0]); ++l) {
            int n=lengths[l];
            if (n > dst) continue;
            const int reps = l==7 && dst>=2304 ? (step>1.0 ? 20 : 500) : 1;
            double t = now_us();
            for (int repeat=0; repeat<reps; ++repeat) {
                reset_mock();
                JNIEnv env = &jni_functions;
                jfloatArray result = Java_app_smallthingz_reverb_ShuttlePcmNative_filterWithScratchNative(
                    &env, NULL, handle, (jbyteArray)&input, 13, src, channels, reverse, dst, n, step, checkpoint);
                if (!result || mock.pending || mock.native_mallocs || mock.native_frees ||
                    mock.byte_copies != 1 || mock.float_copies || mock.result_allocations != 1 ||
                    mock.result_writes != (n + 2304) / 2305 || mock.callback_calls != 2 + (n + 127) / 128)
                    return 4;
            }
            double elapsed = (now_us()-t)/reps;
            if (reps > 1) printf("%d %d %d %d %.3f\n", channels, reverse, src, dst, elapsed);
            size_t count = (size_t)n * channels;
            if (fwrite(mock.last_result->result, sizeof(float), count, output) != count) return 5;
        }
    }
    reset_mock();
    release_scratch(handle);
    return fclose(output) != 0;
}

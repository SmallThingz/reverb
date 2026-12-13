/* Toolchain-free backend until Rust has passed on-device qualification. This file
   is never built into the Rust variant. JNI and lifetime policy live in shuttle_pcm.c. */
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

static void compatibility_tile(ShuttleScratch *scratch, int source_frames, int channels, jboolean reverse,
        int output_frames, double source_step, int radius, int start, int end, int block_start) {
    double cutoff = radius > 0 ? 0.9 / source_step : 1.0;
    double previous_fraction = NAN;
    double weight_sum = 1.0;
    for (int frame = start; frame < end; ++frame) {
        /* Prefix length never changes full-grain output geometry or source endpoint support. */
        double position = output_frames == 1 ? (double)(source_frames / 2) :
                (double)frame * (double)(source_frames - 1) / (double)(output_frames - 1);
        /* Validated geometry gives 0 <= position <= source_frames - 1.
           At unity every position is integral, including the single-frame midpoint. */
        int base = (int)position;
        double fraction = position - base;
        if (radius == 0) {
            for (int channel = 0; channel < channels; ++channel) {
                scratch->output[(frame - block_start) * channels + channel] =
                        read_pcm(scratch, base, channel, source_frames, channels, reverse);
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
        double sums[SHUTTLE_MAX_CHANNELS] = {0.0, 0.0};
        for (int tap = 0; tap < count; ++tap) {
            int source = base + tap - radius;
            if (source < 0) source = 0;
            if (source >= source_frames) source = source_frames - 1;
            double weight = scratch->weights[tap];
            sums[0] += read_pcm(scratch, source, 0, source_frames, channels, reverse) * weight;
            if (channels == 2) sums[1] += read_pcm(scratch, source, 1, source_frames, channels, reverse) * weight;
        }
        for (int channel = 0; channel < channels; ++channel) {
            scratch->output[(frame - block_start) * channels + channel] = (float)(sums[channel] / weight_sum);
        }
    }
}

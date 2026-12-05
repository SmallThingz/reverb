package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.ReverbSwitchNative;

/** Analytic unit-mass spring in logical track pixels: Material FastSpatial, k=1400, zeta=.9. */
final class ReverbSwitchSpring {
    double position, velocity, target;
    private double offset, sine, elapsed;
    private long durationMillis;
    private boolean needsCoefficients;
    boolean running;

    ReverbSwitchSpring(double position) { snap(position); }

    void snap(double end) {
        target = position = end;
        velocity = 0;
        running = false;
    }

    void retarget(double end) {
        if (target == end) return;
        target = end;
        offset = position - end;
        needsCoefficients = true;
        elapsed = 0;
        running = true;
    }

    void advance(double seconds) {
        if (!running) return;
        if (needsCoefficients) {
            sine = ReverbSwitchNative.sineCoefficient(offset, velocity);
            durationMillis = ReverbSwitchNative.durationMillis(offset, sine);
            needsCoefficients = false;
        }
        elapsed += seconds;
        long millis = Math.round(elapsed * 1e9) / 1_000_000;
        if (millis >= durationMillis) {
            snap(target);
            return;
        }
        long sample = ReverbSwitchNative.sampleSpring(target, offset, sine, millis);
        position = Float.intBitsToFloat((int) (sample >>> 32));
        velocity = Float.intBitsToFloat((int) sample);
    }

    static double playNanos(long elapsed, float scale) {
        return scale > 0 ? Math.max(0L, elapsed) / (double) scale : Double.POSITIVE_INFINITY;
    }

    static int thumbPixels(float density) { return (int) (24 * density); }

    static int thumbLeft(int travel, double position, boolean rtl) {
        int logical = Math.max(0, Math.min(travel, (int) position));
        return rtl ? travel - logical : logical;
    }
}

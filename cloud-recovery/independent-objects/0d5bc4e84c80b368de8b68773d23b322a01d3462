package app.smallthingz.reverb;

/** Analytic unit-mass spring in logical track pixels: Material FastSpatial, k=1400, zeta=.9. */
final class ReverbSwitchSpring {
    private static final double DECAY = .9f * Math.sqrt(1400);
    private static final double OMEGA = Math.sqrt(1400 - DECAY * DECAY);
    double position, velocity, target;
    private double offset, sine, elapsed;
    private long durationMillis;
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
        sine = (velocity + DECAY * offset) / OMEGA;
        durationMillis = (long) (1000 * Math.log(Math.hypot(offset, sine) / .01) / DECAY);
        elapsed = 0;
        running = true;
    }

    void advance(double seconds) {
        if (!running) return;
        elapsed += seconds;
        long millis = Math.round(elapsed * 1e9) / 1_000_000;
        if (millis >= durationMillis) {
            snap(target);
            return;
        }
        double secondsAtSample = millis / 1000.0;
        double envelope = Math.exp(-DECAY * secondsAtSample);
        double angle = OMEGA * secondsAtSample;
        double c = Math.cos(angle), s = Math.sin(angle);
        double displacement = envelope * (offset * c + sine * s);
        position = (float) (target + displacement);
        velocity = (float) (envelope * OMEGA * (sine * c - offset * s) - DECAY * displacement);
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

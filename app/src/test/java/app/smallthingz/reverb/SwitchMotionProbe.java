package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.ReverbSwitchNative;

/** Drives the shipped bounded reducer. No spring integration or color interpolation in the test. */
final class SwitchMotionProbe {
    private final long[] q = new long[18];
    SwitchMotionProbe(double start) { snap(start); }
    double position() { return Double.longBitsToDouble(q[0]); }
    double velocity() { return Double.longBitsToDouble(q[1]); }
    double target() { return Double.longBitsToDouble(q[2]); }
    boolean running() { return (q[7] & 1) != 0; }
    long playedNs() { return Math.round(Double.longBitsToDouble(q[5]) * 1e9); }
    void snap(double end) { ReverbSwitchNative.bindActive(q, end, 0, 0, 0, true); }
    void retarget(double end) { ReverbSwitchNative.bindActive(q, end, 0, 0, 0, false); }
    void advance(double seconds) { tick(Math.round(seconds * 1e9), 1f); }
    void tick(long nanos, float scale) { ReverbSwitchNative.advance(q, nanos, scale); }
}

package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;
import static org.junit.Assert.*;

public final class CalibrationProgressTintTest {
    @Test public void interruptedTargetStartsAtTheSampleTakenAtRebindNotThePreviousDraw() {
        long[] call = new long[4];
        CalibrationProgressTint tint = new CalibrationProgressTint(21, (from, to, ns) -> {
            call[0]++; call[1] = from; call[2] = to; call[3] = ns;
            return (int)(ns / 1_000_000);
        });
        tint.retarget(121, 10_000_000, 1);
        assertEquals(21, tint.color());
        tint.frame(30_000_000, 1);
        assertArrayEquals(new long[] {1, 21, 121, 20_000_000}, call);
        tint.retarget(7, 70_000_000, .5f);
        assertEquals(100, tint.color());
        assertArrayEquals(new long[] {2, 21, 121, 100_000_000}, call);
        tint.retarget(7, 60_000_000, 1);
        assertEquals(2, call[0]);
        tint.frame(100_000_000, 2);
        assertArrayEquals(new long[] {3, 100, 7, 15_000_000}, call);
        tint.retarget(7, 130_000_000, .5f);
        assertArrayEquals(new long[] {4, 100, 7, 75_000_000}, call);
        tint.frame(215_000_000, 1);
        assertFalse(tint.running());
        assertEquals(7, tint.color());
        assertEquals(4, call[0]);
    }

    @Test public void invisibleOrZeroScaleSnapsAndStaleFramesCannotSample() {
        CalibrationProgressTint tint = new CalibrationProgressTint(13, (a,b,n) -> { throw new AssertionError(); });
        tint.retarget(13, 1, 1);
        assertFalse(tint.running());
        tint.retarget(14, 10, 1);
        assertTrue(tint.running());
        tint.frame(11, 0f);
        assertEquals(14, tint.color());
        assertFalse(tint.running());
        tint.retarget(15, 15, 1);
        tint.snap(tint.target());
        tint.frame(99, 1);
        assertFalse(tint.running());
        assertEquals(15, tint.color());
        tint.retarget(16, 100, 0f);
        assertEquals(16, tint.color());
    }

    @Test public void slowFramesAccumulateSubNanosecondRemaindersBeforeCallingTheSampler() {
        long[] last = {-1};
        CalibrationProgressTint tint = new CalibrationProgressTint(1, (a,b,ns) -> { last[0] = ns; return a; });
        tint.retarget(2, 123, 8);
        for (int n = 1; n <= 16; n++) tint.frame(123+n, 8);
        assertEquals(2, last[0]);
        tint.frame(150, Float.NaN);
        assertEquals(13, last[0]);
        tint.frame(149, 1);
        assertEquals(13, last[0]);
    }
}

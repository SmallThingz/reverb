package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;
import static org.junit.Assert.*;

public final class CalibrationColorsTest {
    @Test public void changingOnlyFillRebasesBothRolesUsingSampleAtRebind() {
        long initial = CalibrationColors.pair(0xff102030, 0xffefefef);
        long dark = CalibrationColors.pair(0xff222222, 0xffdddddd);
        long edited = CalibrationColors.pair(0xff444444, 0xffdddddd);
        long shown = CalibrationColors.pair(0xff333333, 0x80777777);
        long[] args = new long[3];
        CalibrationColors motion = new CalibrationColors(initial, (from,to,ns) -> {
            args[0]=from; args[1]=to; args[2]=Math.round(ns);
            return ns == 50_000_000 ? shown : from;
        });
        motion.retarget(dark, 10, 1);
        assertFalse(motion.interpolating());
        motion.frame(20_000_010, 1);
        motion.retarget(edited, 35_000_010, .5f);
        assertArrayEquals(new long[]{initial,dark,50_000_000}, args);
        assertEquals(shown,motion.value());
        assertFalse(motion.interpolating());
        motion.frame(55_000_010, 2);
        assertTrue(motion.interpolating());
        assertArrayEquals(new long[]{shown,edited,10_000_000}, args);
        motion.retarget(edited, 95_000_010, 1);
        assertArrayEquals(new long[]{shown,edited,50_000_000}, args);
        motion.frame(205_000_010, 1);
        assertEquals(edited, motion.value());
        assertFalse(motion.running());
    }

    @Test public void immediateSecondBindSamplesTheRawPairAtZeroAndCarriesFractionalPlay() {
        double[] time = {-1};
        long[] origin = {-1};
        CalibrationColors motion = new CalibrationColors(1, (from,to,ns) -> {
            time[0]=ns; origin[0]=from;
            return ns == 0 ? 23 : 42;
        });
        motion.retarget(2, 4, 1);
        motion.retarget(3, 4, 1);
        assertEquals(0, time[0], 0);
        assertFalse(motion.interpolating());
        assertEquals(23, motion.value());
        motion.frame(5, 8);
        assertEquals(.125, time[0], 0);
        assertEquals(23, origin[0]);
    }

    @Test public void pairPreservesAlphaAndUnchangedFillWithoutSplittingTime() {
        long start = CalibrationColors.pair(0x80123456, 0x01234567);
        long end = CalibrationColors.pair(0x80123456, 0x89000000);
        assertEquals(0x8012345601234567L, start);
        assertEquals(0x8012345689000000L, end);
        long[] calls = {0};
        CalibrationColors motion = new CalibrationColors(start, (from,to,ns) -> {
            calls[0]++;
            assertEquals(start, from); assertEquals(end,to);
            return CalibrationColors.pair(0x80123456,0x45000000);
        });
        motion.retarget(end, 0, 1);
        motion.frame(4, 1);
        assertEquals(0x8012345645000000L,motion.value());
        motion.frame(5,0);
        motion.frame(6,1);
        assertEquals(end,motion.value()); assertFalse(motion.interpolating());
        assertEquals(1,calls[0]);
    }
}

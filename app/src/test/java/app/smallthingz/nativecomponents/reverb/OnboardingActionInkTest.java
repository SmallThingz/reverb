package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;
import static org.junit.Assert.*;

public final class OnboardingActionInkTest {
    private static final long QUIET = CalibrationColors.pair(0xff101010, 0xffeeeeee);
    private static final long ACCENT = CalibrationColors.pair(0xffdcc0ef, 0xff351755);
    private static final long MID = CalibrationColors.pair(0xff888888, 0xff666666);

    @Test public void contrastChangesOnlyTheLabelAndInterruptionsUseTheDisplayedRawPair() {
        int[] lookups = {0};
        long[] lastFrom = {0};
        OnboardingButtonColors.Paint paint = new OnboardingButtonColors.Paint(QUIET,
                (fill, ink, moving) -> { lookups[0]++; return moving ? 0xff000000 : ink; },
                (from, to, elapsed) -> { lastFrom[0] = from; return MID; });
        assertEquals((int)QUIET, paint.label());
        paint.retarget(ACCENT, 10, 1f);
        assertEquals((int)(QUIET >>> 32), paint.fill());
        assertEquals((int)QUIET, paint.label());
        assertEquals(1, lookups[0]);
        paint.frame(20, 1f);
        assertEquals((int)(MID >>> 32), paint.fill());
        assertEquals(0xff000000, paint.label());
        paint.frame(25, 1f);
        assertEquals(0xff000000, paint.label());
        assertEquals(2, lookups[0]);
        paint.retarget(QUIET, 30, 1f);
        // Same RGB values now form the new origin. Transient ink correction ends at time zero.
        assertEquals((int)MID, paint.label());
        assertEquals(3, lookups[0]);
        paint.frame(31, 1f);
        assertEquals(MID, lastFrom[0]);
        paint.frame(160_000_030L, 1f);
        assertEquals(QUIET, paint.value());
        assertEquals((int)QUIET, paint.label());
    }

    @Test public void disabledInkAndTransparentBackKeepTheirRequestedAlpha() {
        long disabled = CalibrationColors.pair(0x1affffff, 0x61eeeeee);
        long back = CalibrationColors.pair(0, 0xff9988aa);
        long translucentInk = CalibrationColors.pair(0xffffffff, 0x61333333);
        OnboardingButtonColors.Paint paint = new OnboardingButtonColors.Paint(disabled,
                (fill, ink, moving) -> { throw new AssertionError("Unexpected contrast lookup"); },
                (from, to, elapsed) -> { throw new AssertionError("Unexpected sample"); });
        for (long request : new long[]{disabled, back, translucentInk}) {
            paint.retarget(request, 40, 0f);
            assertFalse(paint.running());
            assertEquals((int)(request >>> 32), paint.fill());
            assertEquals((int)request, paint.label());
        }
    }
}

package app.smallthingz.nativecomponents.reverb;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public class OnboardingPagerVelocityTest {
    private static final float UNBOUNDED = Float.MAX_VALUE;

    @Test public void quadraticMotionUsesTheDerivativeAtTheLatestSample() {
        for (int count : new int[]{3, 20}) {
            for (int sign : new int[]{-1, 1}) {
                OnboardingPagerVelocity motion = new OnboardingPagerVelocity();
                motion.atOrigin(0f, true);
                for (int i = 0; i < count; i++) motion.add(100 + i * 4L, sign * (i * i + 2 * i + 3));
                assertEquals(sign * count * 500f, motion.estimate(UNBOUNDED), .5f);
                assertEquals(sign * 250f, motion.estimate(250f), 0f);
            }
        }
    }

    @Test public void oneSampleFromReplacementCompletesTheOriginalContactsCurve() {
        OnboardingPagerVelocity motion = new OnboardingPagerVelocity();
        motion.atOrigin(25f, true);
        motion.add(100, 90f);
        motion.atOrigin(25f, true); // The over-slop sample starts the drag.
        motion.add(110, 70f);
        motion.atOrigin(25f, false);
        motion.add(120, 20f); // First sample delivered by the new owner.
        // Quadratic through (0,90), (10,70), (20,20) has final slope -6.5 px/ms.
        assertEquals(-6500f, motion.estimate(UNBOUNDED), .1f);
        motion.reset();
        motion.atOrigin(25f, true);
        motion.add(120, 20f);
        assertEquals(0f, motion.estimate(UNBOUNDED), 0f);
    }

    @Test public void originChangesAreCumulativeAndApplyToHistoryAndCurrentSamples() {
        OnboardingPagerVelocity moved = new OnboardingPagerVelocity();
        OnboardingPagerVelocity fixed = new OnboardingPagerVelocity();
        moved.atOrigin(50f, true);
        fixed.atOrigin(0f, true);
        moved.add(0, 50f);
        fixed.add(0, 50f);
        moved.atOrigin(90f, true); // Layout before slop does not offset the trigger.
        moved.add(5, 51f);
        fixed.add(5, 51f);
        moved.atOrigin(96f, false);
        moved.add(10, 49f);
        moved.add(12, 52f);
        fixed.add(10, 55f);
        fixed.add(12, 58f);
        moved.atOrigin(92f, false);
        moved.add(18, 64f);
        fixed.add(18, 66f);
        assertEquals(Float.floatToRawIntBits(fixed.estimate(UNBOUNDED)),
                Float.floatToRawIntBits(moved.estimate(UNBOUNDED)));
    }

    @Test public void onlyTheNewestTwentyContinuousSamplesReachTheFit() {
        OnboardingPagerVelocity wrapped = new OnboardingPagerVelocity();
        OnboardingPagerVelocity last = new OnboardingPagerVelocity();
        for (int i = 0; i < 57; i++) {
            float x = (i % 13) * 2f - i;
            wrapped.add(5L * i, x);
            if (i >= 37) last.add(5L * i, x);
        }
        assertEquals(Float.floatToRawIntBits(last.estimate(UNBOUNDED)),
                Float.floatToRawIntBits(wrapped.estimate(UNBOUNDED)));
        wrapped.add(321, 200f); // 41ms since the previous point.
        wrapped.add(330, 100f);
        assertEquals(0f, wrapped.estimate(UNBOUNDED), 0f);
        wrapped.reset();
        for (int i = 0; i < 4; i++) wrapped.add(100, i * 10f);
        assertEquals(0, Float.floatToRawIntBits(wrapped.estimate(UNBOUNDED)));
    }

    @Test public void horizonIncludesOneHundredMillisecondsAndGapIncludesForty() {
        OnboardingPagerVelocity full = new OnboardingPagerVelocity();
        OnboardingPagerVelocity reference = new OnboardingPagerVelocity();
        full.add(-1, 20000f);
        for (int time : new int[]{0, 30, 70, 100}) {
            float x = time * time * .25f;
            full.add(time, x);
            reference.add(time, x);
        }
        assertEquals(50000f, full.estimate(UNBOUNDED), 1f);
        assertEquals(Float.floatToRawIntBits(reference.estimate(UNBOUNDED)),
                Float.floatToRawIntBits(full.estimate(UNBOUNDED)));
        // Moving the oldest included point changes the result even though it is exactly 100ms old.
        full.reset();
        full.add(0, 777f);
        for (int time : new int[]{30, 70, 100}) full.add(time, time * time * .25f);
        org.junit.Assert.assertTrue(Math.abs(full.estimate(UNBOUNDED) - reference.estimate(UNBOUNDED)) > 100f);
    }
}

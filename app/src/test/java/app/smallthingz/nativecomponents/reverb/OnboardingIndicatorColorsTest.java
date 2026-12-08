package app.smallthingz.nativecomponents.reverb;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public final class OnboardingIndicatorColorsTest {
    // Deliberately distinguish the packed-color round trip from the two raw endpoints.
    // This witness observes the inputs to the real clock; native color accuracy is separate.
    private static final class Samples implements CalibrationColors.Sample {
        final List<Long> starts = new ArrayList<>();
        final List<Long> targets = new ArrayList<>();
        final List<Double> times = new ArrayList<>();

        private int shown(int from, int to) {
            return from == to ? from + 1 : (from + to) / 2;
        }

        @Override public long at(long from, long to, double nanos) {
            starts.add(from);
            targets.add(to);
            times.add(nanos);
            return CalibrationColors.pair(shown((int)(from >>> 32), (int)(to >>> 32)),
                    shown((int)from, (int)to));
        }
    }

    @Test public void pageSwitchPairsChangingRolesAndConvertsTheUnchangedDotOnce() {
        Samples samples = new Samples();
        OnboardingIndicatorColors colors = new OnboardingIndicatorColors(3, 0, 100, 20, samples);
        assertTrue(colors.hasTarget(0, 100, 20));
        assertFalse(colors.running());
        colors.retarget(1, 100, 20, 40, 1f);
        assertEquals(100, colors.color(0));
        assertEquals(20, colors.color(1));
        assertTrue(samples.times.isEmpty());

        colors.frame(40, 1f);
        assertEquals(2, samples.times.size());
        assertEquals(CalibrationColors.pair(100, 20), samples.starts.get(0).longValue());
        assertEquals(CalibrationColors.pair(20, 100), samples.targets.get(0).longValue());
        assertEquals(60, colors.color(0));
        assertEquals(60, colors.color(1));
        assertEquals(21, colors.color(2));
        colors.frame(41, 8f);
        assertEquals(3, samples.times.size());
        assertEquals(.125, samples.times.get(2), 0);
        assertEquals(21, colors.color(2));

        colors.frame(160_000_041L, 1f);
        assertFalse(colors.running());
        assertEquals(3, samples.times.size());
        assertEquals(20, colors.color(0));
        assertEquals(100, colors.color(1));
        assertEquals(20, colors.color(2));
    }

    @Test public void interruptionRebasesEveryDotAtOneSampleTime() {
        Samples samples = new Samples();
        OnboardingIndicatorColors colors = new OnboardingIndicatorColors(3, 0, 100, 20, samples);
        colors.retarget(1, 100, 20, 10, 1f);
        colors.frame(30, 2f);
        colors.retarget(2, 100, 20, 50, 4f);
        assertEquals(15.0, samples.times.get(2), 0);
        colors.frame(45, 1f);
        assertEquals(0.0, samples.times.get(3), 0);
        assertEquals(0.0, samples.times.get(4), 0);
        assertEquals(CalibrationColors.pair(60, 60), samples.starts.get(3).longValue());
        assertEquals(CalibrationColors.pair(21, 21), samples.starts.get(4).longValue());
        assertEquals(CalibrationColors.pair(100, 100), samples.targets.get(4).longValue());
        colors.retarget(2, 100, 20, 70, 2f);
        colors.frame(90, 1f);
        assertEquals(30.0, samples.times.get(samples.times.size() - 1), 0);
        int calls = samples.times.size();
        colors.settle();
        colors.frame(200, 1f);
        assertEquals(calls, samples.times.size());
        assertEquals(100, colors.color(2));
    }

    @Test public void disabledMotionSnapsAndANewPageCountStartsWithRawColors() {
        Samples samples = new Samples();
        OnboardingIndicatorColors colors = new OnboardingIndicatorColors(5, 0, 100, 20, samples);
        colors.retarget(4, 100, 20, 0, 1f);
        colors.retarget(2, 200, 30, 25, 0f);
        assertTrue(samples.times.isEmpty());
        for (int i = 0; i < colors.size(); i++) assertEquals(i == 2 ? 200 : 30, colors.color(i));
        assertFalse(colors.running());

        OnboardingIndicatorColors single = new OnboardingIndicatorColors(1, 0, 7, 3, samples);
        single.retarget(0, 7, 5, 100, 1f);
        assertFalse(single.running());
        single.retarget(0, 17, 5, 101, 1f);
        single.frame(102, Float.NaN);
        assertEquals(1.0, samples.times.get(0), 0);
        assertEquals(12, single.color(0));
    }
}

package app.smallthingz.nativecomponents.reverb;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Scalar inputs to the framework drawable; no Android View or animation is exercised here. */
public class CalibrationRippleTest {
    @Test public void pressTintReplacesAlphaWithoutChangingRgb() {
        for (int alpha = 0; alpha < 256; ++alpha) {
            int rgb = (alpha << 16) | ((alpha ^ 0x5a) << 8) | (alpha ^ 0xff);
            assertEquals(0x1a000000 | rgb, CalibrationRipple.pressTint((alpha << 24) | rgb));
        }
    }

    @Test public void measuresRadiusInPixelsWithoutIntermediateIntegerRounding() {
        assertEquals(13, CalibrationRipple.measuredRadius(3, 4, 1f));
        assertEquals(13, CalibrationRipple.measuredRadius(0, 0, 1.25f));
        assertEquals(50020, CalibrationRipple.measuredRadius(60000, 80000, 2f));
    }
}

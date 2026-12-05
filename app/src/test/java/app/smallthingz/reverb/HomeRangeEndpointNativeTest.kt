package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath as Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRangeEndpointNativeTest {
    private fun exact(expected: Double, actual: Double) =
        assertEquals("expected $expected, got $actual", expected.toRawBits(), actual.toRawBits())

    @Test fun terminalFloatIdentifiesThePinnedEndButItsNeighborDoesNot() {
        // Both recordings display 131072f. At 16384 Hz the first ends 32 frames
        // before that label and the second ends 64 frames after it.
        for ((pinned, length) in listOf(131071.998046875 to 0.998046875, 131072.00390625 to 1.00390625)) {
            exact(pinned, Range.rangeSnapshotEndSeconds(pinned, 131071f, 131072f))
            exact(pinned, Range.rangeSnapshotStartSeconds(pinned, 131072f, 131072f))
            exact(pinned, Range.snapshotLength(pinned, 0f, 131072f))
            exact(length, Range.snapshotLength(pinned, 131071f, 131072f))
            exact(131071.9921875, Range.rangeSnapshotEndSeconds(pinned, 131071f, 131071.9921875f))
            exact(pinned, Range.resizedEndpoint(pinned, 131071f, 131072f, true, length, 10.0))
        }
    }

    @Test fun signedZeroSurvivesProjectionAndAnEndTiePrefersPositiveZero() {
        exact(-0.0, Range.rangeSnapshotStartSeconds(1.0, -0.0f, 0f))
        exact(0.0, Range.rangeSnapshotEndSeconds(1.0, 0f, -0.0f))
        exact(-0.0, Range.rangeSnapshotEndSeconds(1.0, -0.0f, -0.0f))
    }

    @Test fun minimumGapUsesFloatArithmeticAndShrinksForShortAudio() {
        val out = DoubleArray(2)
        Range.limits(10.0, true, out)
        exact(.05f.toDouble(), out[0])
        exact(10.0, out[1])
        Range.limits(10.0, false, out)
        exact(0.0, out[0])
        exact(9.95f.toDouble(), out[1])
        // 1.05f - 1f is slightly less than .05 in Double but legal on the slider.
        assertTrue(Range.homeRangeEndpointsValid(10.0, 1.0, 1.05f.toDouble()))
        assertFalse(Range.homeRangeEndpointsValid(10.0, 1.0, Math.nextDown(1.05f).toDouble()))
        Range.limits(.03125, true, out)
        exact(.03125, out[0])
        exact(.03125, out[1])
        assertTrue(Range.homeRangeEndpointsValid(.03125, 0.0, .03125))
    }

    @Test fun crossingPushesTheOtherEndpointButAnInteriorMoveLeavesItExact() {
        val out = doubleArrayOf(Double.NaN, Double.NaN, -123.0)
        Range.moved(10.0, false, 4.0, 1.0, 2.0, out)
        exact(4.0, out[0])
        exact(4.05f.toDouble(), out[1])
        Range.moved(10.0, true, 1.0, 2.0, 3.0, out)
        exact(.95f.toDouble(), out[0])
        exact(1.0, out[1])
        val pinned = 131072.00390625
        Range.moved(pinned, false, 1.0, 0.0, pinned, out)
        exact(1.0, out[0])
        exact(pinned, out[1])
        exact(-123.0, out[2])
    }

    @Test fun aGapSmallerThanOneFloatStepStillRequiresDistinctPositions() {
        // Around 2^21 one Float step toward zero is .125s. Subtracting .05f alone does nothing.
        val pinned = 2097152.03125
        val out = DoubleArray(2)
        Range.limits(pinned, false, out)
        exact(0.0, out[0])
        exact(2097151.875, out[1])
        Range.moved(pinned, false, pinned, 0.0, 1.0, out)
        exact(2097151.875, out[0])
        exact(pinned, out[1])
        assertFalse(Range.homeRangeEndpointsValid(pinned, 2097152.0, pinned))
    }

    @Test fun oversizedResizeStepsInwardWhenTheRoundedEndpointWouldExceedTheCap() {
        // Float spacing here is 1/64s. The .105s cap rounds outward to 7 steps
        // from either anchor, so only 6 steps (.09375s) can be published.
        exact(131072.09375, Range.resizedEndpoint(131076.0, 131072f, 131074f, true, .105, 4.0))
        exact(131073.90625, Range.resizedEndpoint(131076.0, 131072f, 131074f, false, .105, 4.0))
        for (end in listOf(false, true)) {
            assertTrue(Range.resizedEndpoint(131076.0, 131072f, 131074f, end, .001, 4.0).isNaN())
        }
    }

    @Test fun invalidBoundsAndNonfiniteRequestsCannotYieldAResize() {
        for (end in listOf(false, true)) {
            for (bad in listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) {
                assertTrue(Range.resizedEndpoint(10.0, 1f, 3f, end, 3.0, bad).isNaN())
            }
            for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.0)) {
                assertTrue(Range.resizedEndpoint(10.0, 1f, 3f, end, bad, 2.0).isNaN())
            }
        }
        assertFalse(Range.homeRangeEndpointsValid(10.0, Double.NaN, 1.0))
        assertFalse(Range.homeRangeEndpointsValid(10.0, 1.0, 11.0))
        exact(0.0, Range.rangeSnapshotStartSeconds(10.0, 1f, Float.NaN))
        exact(0.0, Range.rangeSnapshotEndSeconds(10.0, Float.NaN, 1f))
        exact(0.0, Range.snapshotLength(Double.NaN, 1f, 2f))
        exact(0.0, Range.snapshotLength(10.0, 2f, 1f))
    }

    @Test fun outputBuffersAreRejectedBeforeEitherSlotIsWritten() {
        val short = doubleArrayOf(42.0)
        assertThrows(IllegalArgumentException::class.java) { Range.limits(10.0, true, short) }
        exact(42.0, short[0])
        assertThrows(IllegalArgumentException::class.java) { Range.moved(10.0, true, 1.0, 0.0, 2.0, short) }
        exact(42.0, short[0])
        assertThrows(NullPointerException::class.java) { Range.limits(10.0, true, null) }
        assertThrows(NullPointerException::class.java) { Range.moved(10.0, true, 1.0, 0.0, 2.0, null) }
    }
}

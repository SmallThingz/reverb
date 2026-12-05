package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeHomeDurationBoundsTest {
    private fun assertExact(expected: Double, actual: Double?) {
        assertEquals(expected.toRawBits(), requireNotNull(actual).toRawBits())
    }

    @Test fun terminalFloatDenotesTheExactSnapshotEnd() {
        for (available in listOf(Math.nextDown(10.0), Math.nextUp(10.0))) {
            val end = NativeHomeDurationBounds(available, 2f, 10f, true, 20.0)
            assertExact(available - 2.0, end.seconds)
            assertExact(available - 2.0, end.maximum)
            assertExact(available, end.resizedEndpoint(20.0))

            val start = NativeHomeDurationBounds(available, 2f, 10f, false, 20.0)
            assertExact(available - 2.0, start.seconds)
            assertExact(available, start.maximum)
            assertExact(0.0, start.resizedEndpoint(20.0))
        }
    }

    @Test fun roundedResizeStaysOnTheRepresentableSideOfTheCap() {
        val first = 1_123_200f // Float spacing is .125 seconds.
        val last = first + 1f
        val cap = Math.nextDown(.25)
        for (editingEnd in listOf(false, true)) {
            fun bounds(limit: Double) =
                NativeHomeDurationBounds(last.toDouble(), first, last, editingEnd, limit)
            val expected = (if (editingEnd) Math.nextUp(first) else Math.nextDown(last)).toDouble()
            val bounded = bounds(cap)
            assertExact(cap, bounded.maximum)
            assertExact(expected, bounded.resizedEndpoint(cap))
            assertExact(expected, bounded.resizedEndpoint(-1.0))
            assertNull(bounds(Math.nextDown(.125)).resizedEndpoint(1.0))
        }
    }

    @Test fun finiteRequestIsNotReplacedByMaximumAndNonfiniteRequestsAreUnavailable() {
        for (editingEnd in listOf(false, true)) {
            val bounds = NativeHomeDurationBounds(100.0, 20f, 80f, editingEnd, 50.5)
            assertExact(60.0, bounds.seconds)
            assertExact(50.5, bounds.maximum)
            assertExact(if (editingEnd) 45.0 else 55.0, bounds.resizedEndpoint(25.0))
            for (request in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))
                assertNull(bounds.resizedEndpoint(request))
            for (cap in listOf(-1.0, 0.0, Double.NaN))
                assertNull(NativeHomeDurationBounds(100.0, 20f, 80f, editingEnd, cap).resizedEndpoint(1.0))
        }
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath.DurationBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import android.app.Application
import android.view.KeyEvent
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class RangePositiveDurationTest : HomeEndpointFixture() {
    private val longDuration = 1_123_200f

    private fun assertPositive(values: RangeEditValues, duration: Float) {
        assertTrue(values.startSeconds.isFinite())
        assertTrue(values.endSeconds.isFinite())
        assertTrue(values.startSeconds >= 0f)
        assertTrue(values.startSeconds < values.endSeconds)
        assertTrue(values.endSeconds <= duration)
    }

    @Test
    fun advertisedEndpointEndRemainsNonemptyAcrossFloatPrecisionBoundary() {
        for (duration in listOf(
            java.lang.Math.nextDown(1_048_576f),
            1_048_576f,
            java.lang.Math.nextUp(1_048_576f),
            longDuration,
            31_536_000f,
        )) {
            openRange(duration.toDouble())
            for (end in listOf(false, true)) {
                setValues(0f, duration)
                select(end)
                val last = if (end) duration else minOf(duration - .05f, Math.nextDown(duration))
                assertEquals(last, marker.createAccessibilityNodeInfo().rangeInfo.max, 0f)
                assertTrue(key(KeyEvent.KEYCODE_MOVE_END))
                assertPositive(values(), duration)
                assertEquals(last, endpoint(end).toFloat(), 0f)
            }
            select(false)
            assertTrue(moveTo(duration))
            assertPositive(values(), duration)
            assertTrue(screen.back())
        }
    }

    @Test
    fun cornerPushingPreservesTheRequestedEndpointWhenItsNeighbourExists() {
        val point = longDuration
        val duration = point + 10f
        openRange(duration.toDouble())
        setValues(point - 1f, point)
        select(false)
        assertTrue(moveTo(point))
        assertEquals(RangeEditValues(point, Math.nextUp(point)), values())
        assertPositive(values(), duration)
        setValues(point, point + 1f)
        select(true)
        assertTrue(moveTo(point))
        assertEquals(RangeEditValues(Math.nextDown(point), point), values())
        assertPositive(values(), duration)
    }

    @Test
    fun zeroAndNegativeDurationRequestsKeepTheOppositeBoundaryAtLongOffsets() {
        openRange(longDuration.toDouble())
        val start = longDuration - 1f
        for (requested in listOf(0f, -1f, Float.MIN_VALUE, .05f)) {
            for (end in listOf(false, true)) {
                setValues(start, longDuration)
                select(end)
                resize(requested.toDouble())
                val expected = if (end) RangeEditValues(start, Math.nextUp(start))
                    else RangeEditValues(Math.nextDown(longDuration), longDuration)
                assertEquals(expected, values())
                assertPositive(values(), longDuration)
            }
        }
    }

    @Test
    fun discreteDurationActionRetainsItsPinnedTargetAndPositiveExactCap() {
        openRange(longDuration.toDouble())
        for (end in listOf(false, true)) {
            val start = longDuration - 1f
            setValues(start, longDuration)
            select(end)
            val bounds = DurationBounds(longDuration.toDouble(), start, longDuration, end, .125)
            val expected = requireNotNull(bounds.resizedEndpoint(0.0))
            val edit = requireNotNull(requireNotNull(wheel()).begin())
            select(!end)
            edit.finish(0.0)
            assertEquals(expected, endpoint(end), 0.0)
            assertPositive(values(), longDuration)
            assertTrue(rangeExportSelectionWithinLimit(endpoint(true) - endpoint(false), bounds.maximum))
            assertEquals(if (end) start else longDuration, endpoint(!end).toFloat(), 0f)
            requireNotNull(requireNotNull(wheel()).begin()).finish(null)
        }
    }

    @Test
    fun anAlreadyCollapsedSelectionIsNormalizedByEitherEditPath() {
        val duration = longDuration + 10f
        openRange(duration.toDouble())
        for (point in listOf(0f, longDuration, duration)) {
            for (end in listOf(false, true)) {
                setValues(0f, duration)
                setValues(point, point)
                select(end)
                assertFalse(screen.page().items.single { it.id == "range.submit" }.enabled)
                assertTrue(wheel() == null)
                resize(0.0)
                assertEquals(RangeEditValues(point, point), values())
                assertTrue(moveTo(point))
                assertPositive(values(), duration)
                assertEquals(endpoint(true) - endpoint(false), requireNotNull(wheel()).seconds, 0.0)

                // At the two terminal corners a positive selection requires moving the opposite
                // boundary. Check the pair published by Home before exercising its valid wheel.
                if (!end && point == 0f) assertEquals(RangeEditValues(0f, .05f), values())
                if (end && point == duration) assertEquals(RangeEditValues(Math.nextDown(duration), duration), values())
                select(end)
                val fixed = endpoint(!end)
                resize(0.0)
                assertEquals(fixed, endpoint(!end), 0.0)
                assertPositive(values(), duration)
            }
        }
    }

    @Test
    fun longTimelineDoesNotIncreaseTheGapNearItsOrigin() {
        openRange(longDuration.toDouble())
        setValues(0f, .05f)
        select(false)
        assertTrue(moveTo(1f))
        assertEquals(RangeEditValues(1f, 1.05f), values())
        setValues(1f, 2f)
        resize(0.0)
        assertEquals(RangeEditValues(1f, 1.05f), values())
        setValues(0f, .05f)
        select(false)
        resize(-1.0)
        assertEquals(RangeEditValues(0f, .05f), values())
    }

    @Test
    fun minusculePositiveSourcesRemainSelectableAndExportable() {
        for (duration in listOf(Float.MIN_VALUE, Math.nextUp(Float.MIN_VALUE), 1e-30f, .02f)) {
            openRange(duration.toDouble())
            val full = RangeEditValues(0f, duration)
            for (end in listOf(false, true)) {
                select(end)
                assertTrue(moveTo(duration))
                assertEquals(full, values())
                resize(0.0)
                assertEquals(full, values())
                assertTrue(screen.page().items.single { it.id == "range.submit" }.enabled)
            }
            assertTrue(rangeExportSelectionWithinLimit(endpoint(true) - endpoint(false), duration.toDouble()))
            assertTrue(screen.back())
        }
    }

    @Test
    fun saveAdmissionRejectsEmptyReversedAndNonfiniteSelectionsWithoutLosingExactCaps() {
        for (selected in listOf(0.0, -0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFalse(rangeExportSelectionWithinLimit(selected, 60.0))
        }
        for (values in listOf(
            RangeEditValues(longDuration, longDuration),
            RangeEditValues(2f, 1f),
            RangeEditValues(Float.NaN, 1f),
            RangeEditValues(0f, Float.POSITIVE_INFINITY),
        )) {
            assertFalse(rangeExportSelectionWithinLimit(
                rangeSelectionDurationExactSeconds(values.startSeconds, values.endSeconds), 60.0,
            ))
        }
        assertTrue(rangeExportSelectionWithinLimit(0.125, 0.125))
        assertFalse(rangeExportSelectionWithinLimit(java.lang.Math.nextUp(0.125), 0.125))
        for (maximum in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertFalse(rangeExportSelectionWithinLimit(0.125, maximum))
        }
    }
}

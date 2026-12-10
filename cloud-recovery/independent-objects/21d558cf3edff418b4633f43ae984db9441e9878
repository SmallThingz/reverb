package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Access the published Home draft and its actual mounted endpoint input. */
abstract class HomeEndpointFixture : HomeDurationFixture() {
    internal val marker: View get() = requireNotNull(activity.window.decorView.findViewWithTag(content().id))
    internal fun values() = RangeEditValues(endpoint(false).toFloat(), endpoint(true).toFloat())
    internal fun setValues(start: Float, end: Float) {
        select(false, start.toDouble())
        select(true, end.toDouble())
    }
    internal fun moveTo(value: Float) = marker.performAccessibilityAction(
        android.R.id.accessibilityActionSetProgress,
        Bundle().apply { putFloat(Node.ACTION_ARGUMENT_PROGRESS_VALUE, value) })
    internal fun toggle() = marker.performAccessibilityAction(Node.ACTION_CLICK, null)
    internal fun key(code: Int, repeat: Int = 0, up: Boolean = false): Boolean =
        marker.dispatchKeyEvent(KeyEvent(1L, 1L + repeat, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN, code, repeat))
    internal fun wheel() = screen.page().items.single { it.id == "range.duration" }.durationWheel
    internal val selectedEnd get() = marker.createAccessibilityNodeInfo().contentDescription ==
        activity.getString(R.string.range_end_accessibility)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class RangeEndpointActionTest : HomeEndpointFixture() {
    private val right = KeyEvent.KEYCODE_DPAD_RIGHT
    private val left = KeyEvent.KEYCODE_DPAD_LEFT
    private var pauses = 0
    private fun observePauses() {
        val owner = content()
        val original = owner.onGestureStart
        owner.onGestureStart = { pauses++; original?.invoke() }
    }

    @Test fun eitherMarkerCanSelectAndSetAnArbitraryIntervalWithoutDurationWheel() {
        openRange(60.0)
        observePauses()
        assertTrue(toggle())
        assertTrue(selectedEnd)
        assertEquals(RangeEditValues(0f, 60f), values())
        assertEquals(1, pauses)
        assertTrue(moveTo(20f))
        assertTrue(toggle())
        assertTrue(moveTo(10f))
        assertEquals(RangeEditValues(10f, 20f), values())
        assertFalse(selectedEnd)
        requireNotNull(requireNotNull(wheel()).begin()).finish(null)
    }

    @Test fun endpointActionsKeepFractionalValuesAndPushCollapsedCornersLikeMarkers() {
        openRange(60.0)
        setValues(0f, .05f)
        select(false)
        assertTrue(moveTo(1f))
        assertEquals(RangeEditValues(1f, 1.05f), values())
        setValues(59.95f, 60f)
        assertTrue(moveTo(59f))
        assertEquals(RangeEditValues(58.95f, 59f), values())
        select(false)
        assertTrue(moveTo(12.345f))
        assertEquals(RangeEditValues(12.345f, 59f), values())
    }

    @Test fun advertisedHomeEndBoundsMatchPointerBoundsAndShortClipsRemainUsable() {
        for (duration in listOf(.025f, 60f, 172_800.5f)) {
            openRange(duration.toDouble())
            for (end in listOf(false, true)) {
                setValues(0f, duration)
                select(end)
                val gap = minOf(.05f, duration)
                val low = if (end) gap else 0f
                val high = if (end) duration else duration - gap
                val bounds = marker.createAccessibilityNodeInfo().rangeInfo
                assertEquals(low, bounds.min, 0f)
                assertEquals(high, bounds.max, 0f)
                assertTrue(key(KeyEvent.KEYCODE_MOVE_HOME))
                assertEquals(low, endpoint(end).toFloat(), 0f)
                assertTrue(key(KeyEvent.KEYCODE_MOVE_END))
                assertEquals(high, endpoint(end).toFloat(), 0f)
                assertTrue(endpoint(false) >= 0 && endpoint(false) < endpoint(true) && endpoint(true) <= duration)
            }
            assertTrue(screen.back())
        }
    }

    @Test fun multiDayEndpointsDoNotAcquireADayCapOrRelaxExactExportLimit() {
        openRange(400_000.0)
        select(true)
        assertTrue(moveTo(172_800.5f))
        select(false)
        assertTrue(moveTo(100_001.25f))
        assertEquals(RangeEditValues(100_001.25f, 172_800.5f), values())
        val cap = exportDurationLimitExactSeconds(ExportFormat.WAV, ExportCodec.PCM_16, 8000, 1, PcmSampleFormat.PCM_16)
        val rounded = cap.toFloat()
        val below = if (rounded.toDouble() > cap) Math.nextDown(rounded) else rounded
        assertTrue(moveTo(0f))
        select(true)
        for (end in listOf(Math.nextUp(below), below)) {
            assertTrue(moveTo(end))
            assertEquals(RangeEditValues(0f, end), values())
            assertEquals(end == below, rangeExportSelectionWithinLimit(endpoint(true) - endpoint(false), cap))
        }
    }

    @Test fun pendingWheelRejectsSelectionProgressAndKeysWithoutInvalidatingItsCommit() {
        openRange(60.0)
        val edit = requireNotNull(requireNotNull(wheel()).begin())
        observePauses()
        assertFalse(toggle())
        assertFalse(moveTo(20f))
        assertFalse(key(right))
        assertFalse(selectedEnd)
        assertEquals(RangeEditValues(0f, 60f), values())
        assertEquals(0, pauses)
        edit.finish(50.0)
        assertEquals(RangeEditValues(10f, 60f), values())
        assertFalse(key(right, 1))
        assertTrue(toggle())
        assertTrue(moveTo(20f))
        assertEquals(RangeEditValues(10f, 20f), values())
    }

    @Test fun repeatsWorkUntilACompleteWheelTransactionRetiresTheHeldKeyAndFreshKeysWork() {
        for (change in listOf(false, true)) {
            openRange(60.0)
            observePauses()
            for (repeat in 0..2) assertTrue(key(right, repeat))
            assertEquals(3f, values().startSeconds, 0f)
            select(true)
            requireNotNull(requireNotNull(wheel()).begin()).finish(if (change) 37.0 else null)
            val before = values()
            val count = pauses
            assertFalse(key(right, 3))
            assertFalse(key(right, 4))
            key(right, up = true)
            assertEquals(before, values())
            assertEquals(count, pauses)
            assertTrue(key(left))
            assertEquals(before.endSeconds - 1f, values().endSeconds, 0f)
            assertTrue(selectedEnd)
            assertTrue(pauses > count)
            assertTrue(screen.back())
        }
    }

    @Test fun liveReadinessLossRetiresAKeyWithoutPausingAndFreshActionsRecover() {
        openRange(60.0)
        observePauses()
        assertTrue(key(right))
        val count = pauses
        val owner = content()
        val admission = owner.admitsInput
        owner.admitsInput = { false }
        assertFalse(moveTo(20f))
        assertFalse(toggle())
        assertFalse(key(right, 1))
        assertEquals(RangeEditValues(1f, 60f), values())
        assertEquals(count, pauses)
        owner.admitsInput = admission
        assertFalse(key(right, 2))
        assertEquals(count, pauses)
        assertTrue(key(right))
        assertTrue(toggle())
        assertTrue(moveTo(20f))
        assertEquals(RangeEditValues(2f, 20f), values())
    }

    @Test fun focusLossAndKeyReleaseCannotCleanUpNewAudioOrTurnOrphanRepeatsIntoFreshInput() {
        openRange(60.0)
        observePauses()
        assertTrue(key(right))
        requireNotNull(requireNotNull(wheel()).begin()).finish(null)
        controller.windowFocusChanged(false)
        key(right, up = true)
        controller.windowFocusChanged(true)
        val count = pauses
        assertFalse(key(right, 1))
        assertEquals(count, pauses)
        assertEquals(1f, values().startSeconds, 0f)
        assertTrue(key(right))
        key(right, up = true)
        assertFalse(key(right, 1))
        assertTrue(key(right))
        assertEquals(3f, values().startSeconds, 0f)
    }

    @Test fun malformedRequestsAndTimelinesNeverPauseOrEdit() {
        openRange(60.0)
        observePauses()
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) assertFalse(moveTo(bad))
        assertEquals(RangeEditValues(0f, 60f), values())
        assertEquals(0, pauses)
        assertTrue(screen.back())
        for (duration in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            openRange(duration)
            screen.action("range.end", "20")
            assertFalse(screen.page().items.any { it.id == "range.end" || it.id == "range.submit" })
            assertEquals(0, pauses)
        }
    }
}

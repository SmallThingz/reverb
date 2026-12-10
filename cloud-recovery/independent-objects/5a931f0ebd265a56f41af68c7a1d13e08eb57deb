package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.NativeLibraryRefreshPull
import app.smallthingz.reverb.NativeLibraryRefreshViewport
import app.smallthingz.reverb.NativePullRefreshDrag
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
class NativeLibraryPullRefreshTest {
    @Test fun exactThresholdDoesNotRefresh_andFirstGreaterFloatDoes() {
        val drag = NativePullRefreshDrag(80)
        assertEquals(160f, drag.consume(160f, refreshing = false), 0f)
        assertEquals(80f, drag.verticalOffset, 0f)
        assertFalse(drag.shouldRefresh)
        drag.consume(Math.ulp(160f), refreshing = false)
        assertTrue(drag.shouldRefresh)
    }

    @Test fun upwardConsumptionReleasesOnlyTheHeldDistance() {
        val drag = NativePullRefreshDrag(80)
        drag.consume(60f, false)
        assertEquals(-25f, drag.consume(-25f, false), 0f)
        assertEquals(17.5f, drag.verticalOffset, 0f)
        assertEquals(-35f, drag.consume(-90f, false), 0f)
        assertEquals(0f, drag.distancePulled, 0f)
        assertEquals(0f, drag.consume(-10f, false), 0f)
    }

    @Test fun tensionCapsVisibleOffsetButPreservesAllConsumedPull() {
        val drag = NativePullRefreshDrag(80)
        drag.consume(320f, false) // adjusted160 -> overshoot1 -> tension.75.
        assertEquals(140f, drag.verticalOffset, 0f)
        assertEquals(680f, drag.consume(680f, false), 0f)
        assertEquals(160f, drag.verticalOffset, 0f)
        assertEquals(1000f, drag.distancePulled, 0f)
    }

    @Test fun refreshingDoesNotConsume_andReleasePreservesUpwardFling() {
        val drag = NativePullRefreshDrag(80)
        assertEquals(0f, drag.consumedReleaseVelocity(400f), 0f)
        drag.consume(25f, false)
        assertEquals(0f, drag.consume(20f, true), 0f)
        assertEquals(25f, drag.distancePulled, 0f)
        assertEquals(0f, drag.consumedReleaseVelocity(-400f), 0f)
        assertEquals(400f, drag.consumedReleaseVelocity(400f), 0f)
        drag.atThreshold()
        // Source finally stores threshold (not twice threshold) in the raw accumulator.
        assertEquals(80f, drag.distancePulled, 0f)
        assertEquals(80f, drag.verticalOffset, 0f)
    }

    @Test fun nestedOrder_parentPreBeforeLocal_andLocalPostBeforeParent() {
        val owner = NativeLibraryRefreshPull(80) {}
        owner.bind(false) {}
        val calls = mutableListOf<String>()
        assertEquals(30f, owner.post(7f, 30f, true) { used, left ->
            calls += "post:$used:$left"; 0f
        }, 0f)
        assertEquals("post:37.0:0.0", calls.last())
        assertEquals(-40f, owner.pre(-50f, true) { calls += "pre:$it"; -10f }, 0f)
        assertEquals("pre:-50.0", calls.last())
        assertEquals(0f, owner.post(0f, 90f, false) { used, left ->
            calls += "post:$used:$left"; 0f
        }, 0f)
        assertEquals("post:0.0:90.0", calls.last())
    }

    @Test fun releaseInvokesLatestCallback_thenWaitsForHiddenSpringBeforeVelocityReturn() {
        val owner = NativeLibraryRefreshPull(80) {}
        var oldCalls = 0
        var currentCalls = 0
        owner.bind(false) { oldCalls++ }
        owner.bind(false) { currentCalls++ }
        owner.post(0f, 200f, true) { _, _ -> 0f }
        assertTrue(owner.fraction > 1f)
        var returned: Float? = null
        owner.release(500f) { returned = it }
        assertEquals(0, oldCalls)
        assertEquals(1, currentCalls)
        assertNull(returned)
        assertEquals(0f, owner.post(0f, 30f, true) { _, _ -> 0f }, 0f)
        val start = SystemClock.uptimeMillis()
        repeat(240) { owner.frame(start + it * 16L) }
        assertEquals(500f, requireNotNull(returned), 0f)
        assertEquals(0f, owner.fraction, 0f)
    }

    @Test fun alreadyRefreshingNeverRequestsAgainOrConsumesFling() {
        val owner = NativeLibraryRefreshPull(80) {}
        var calls = 0
        owner.bind(true) { calls++ }
        assertEquals(1f, owner.fraction, 0f)
        assertEquals(0f, owner.post(0f, 200f, true) { _, _ -> 0f }, 0f)
        var returned: Float? = null
        owner.release(500f) { returned = it }
        assertEquals(0f, requireNotNull(returned), 0f)
        assertEquals(0, calls)
        owner.bind(false, null)
        assertEquals(0f, owner.post(0f, 200f, true) { _, _ -> 0f }, 0f)
    }

    @Test fun mountedLibraryViewportRefreshesFromBodyAndCancelsRevokedOrInterruptedPull() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val context = controller.get()
            val viewport = NativeLibraryRefreshViewport(context, { true }, { fail("Unexpected edge dismissal") })
            viewport.addView(View(context).apply { minimumHeight = 1600 }, FrameLayout.LayoutParams(400, 1600))
            context.setContentView(viewport)
            val spec = View.MeasureSpec.EXACTLY
            viewport.measure(View.MeasureSpec.makeMeasureSpec(400, spec), View.MeasureSpec.makeMeasureSpec(700, spec))
            viewport.layout(0, 0, 400, 700)
            var requests = 0
            fun bind() = viewport.bindRefresh(false) { requests++ }
            fun send(action: Int, y: Float) {
                val time = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(time, time, action, 200f, y, 0)
                try { viewport.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            fun pull() { send(MotionEvent.ACTION_DOWN, 100f); send(MotionEvent.ACTION_MOVE, 350f) }
            bind()
            pull()
            send(MotionEvent.ACTION_CANCEL, 350f)
            pull()
            viewport.bindRefresh(false, null)
            send(MotionEvent.ACTION_UP, 350f)
            bind()
            viewport.scrollTo(0, 500)
            pull()
            send(MotionEvent.ACTION_UP, 350f)
            assertEquals(0, requests)
            viewport.scrollTo(0, 0)
            pull()
            send(MotionEvent.ACTION_UP, 350f)
            assertEquals(1, requests)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}

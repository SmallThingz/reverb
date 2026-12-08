package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.R
import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.HomeClearServiceShadow
import app.smallthingz.reverb.HomeDurationFixture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.reverb.NativeFineSeekPhaseProbe
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi",
    shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeRangeFineSeekStateTest : HomeDurationFixture() {
    @Test fun initialDownOwnsTapBeforeChildMainAndUpHasOneTerminalOwner() = withPuck {
        val down = touch(MotionEvent.ACTION_DOWN)
        assertFalse(down.initial.incoming)
        assertTrue(down.initial.consumed)
        assertFalse(down.initial.dragging)
        assertTrue(down.main.incoming)
        assertEquals(0, down.main.effects)
        assertTrue(events.isEmpty())
        val up = touch(MotionEvent.ACTION_UP)
        assertTrue(up.main.consumed)
        assertEquals(listOf("old:toggle"), events)
        touch(MotionEvent.ACTION_CANCEL)
        assertEquals(listOf("old:toggle"), events)
    }

    @Test fun rejectedRangeDownIsConsumedAndNeverFallsThroughToChildClick() = withPuck {
        allowed = false
        touch(MotionEvent.ACTION_DOWN)
        assertEquals(listOf("old:cancel"), events)
        assertTrue(underlyingEvents.isEmpty())
        touch(MotionEvent.ACTION_UP)
        assertEquals(listOf("old:cancel"), events)
        assertTrue(underlyingEvents.isEmpty())
    }

    @Test fun outsidePuckDragStartsAfterTheDownFinalPass() = withPuck {
        val down = touch(MotionEvent.ACTION_DOWN, 260f)
        assertFalse(down.initial.dragging)
        assertFalse(down.main.dragging)
        assertEquals(0, down.initial.effects)
        assertEquals(0, down.main.effects)
        assertTrue(down.final.dragging)
        assertTrue(down.final.effects > 0)
        assertEquals(listOf("old:start", "old:begin"), events)
        touch(MotionEvent.ACTION_UP, 260f)
        assertEquals(listOf("old:start", "old:begin", "old:end"), events)
    }

    @Test fun completedWheelGenerationInvalidatesOldTapWithoutPausingNewPreview() {
        openRange(100.0)
        select(true)
        val model = checkNotNull(screen.page().items.single { it.id == content().id + ".fine-seek" }.fineSeek)
        withPuck {
            bind(binding("old").copy(captureAdmission = model.captureAdmission))
            touch(MotionEvent.ACTION_DOWN)
            val wheel = checkNotNull(screen.page().items.single { it.id == "range.duration" }.durationWheel)
            checkNotNull(wheel.begin()).finish(null)
            touch(MotionEvent.ACTION_UP)
            assertTrue(events.isEmpty())
            assertFalse(dragging)
        }
    }

    @Test fun outOfBoundsThenReturnCannotRestoreTapAdmission() = withPuck(slop = 100f) {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_MOVE, 183f)
        touch(MotionEvent.ACTION_MOVE)
        touch(MotionEvent.ACTION_UP)
        assertTrue(events.isEmpty())
        assertFalse(dragging)
    }

    @Test fun consumedMovementKeepsTapCancelledEvenWhenReleaseIsUnconsumed() = withPuck(slop = 100f) {
        touch(MotionEvent.ACTION_DOWN)
        assertTrue(touch(MotionEvent.ACTION_MOVE, 151f, consumed = true).main.incoming)
        assertFalse(touch(MotionEvent.ACTION_UP).main.incoming)
        assertTrue(events.isEmpty())
    }

    @Test fun sameKeyRebindKeepsAcceptedTapCallbackAndReadsLatestCancellationCallback() = withPuck {
        touch(MotionEvent.ACTION_DOWN)
        bind(binding("new"))
        touch(MotionEvent.ACTION_UP)
        assertEquals(listOf("old:toggle"), events)
        touch(MotionEvent.ACTION_DOWN)
        bind(binding("latest"))
        touch(MotionEvent.ACTION_CANCEL)
        assertEquals(listOf("old:toggle", "latest:cancel"), events)
    }

    @Test fun disabledRangeWithoutPointerOwnerDoesNotInventPreviewCancellation() = withPuck(enabled = false) {
        assertTrue(events.isEmpty())
        bind(binding("new", enabled = false))
        assertTrue(events.isEmpty())
        bind(binding("ready"))
        touch(MotionEvent.ACTION_DOWN)
        bind(binding("disabled", enabled = false))
        assertEquals(listOf("disabled:cancel"), events)
    }

    private class Pass(val incoming: Boolean, val consumed: Boolean, val dragging: Boolean, val effects: Int)
    private class Trace(words: FloatArray) {
        private val passes = words.asList().chunked(9).associate { record ->
            check(record.size == 9 && record[1] == 0f)
            record[0].toInt() to Pass(record[2] != 0f, record[3] != 0f, record[4] != 0f, record[7].toInt())
        }
        val initial get() = passes.getValue(0)
        val main get() = passes.getValue(1)
        val final get() = passes.getValue(2)
    }

    private fun withPuck(slop: Float = 10f, enabled: Boolean = true, block: Harness.() -> Unit) {
        val h = Harness()
        try {
            h.mount(slop, enabled)
            h.block()
        } finally { h.close() }
    }

    private inner class Harness : AutoCloseable {
        val events = mutableListOf<String>()
        val underlyingEvents = mutableListOf<Int>()
        var allowed = true
        private val host = FrameLayout(activity)
        private val puck = NativeFineSeekPuck(activity, R.string.player_play, R.string.player_pause)
        private val parent = activity.findViewById<FrameLayout>(android.R.id.content)
        private val handle: Long get() = ReflectionHelpers.getField(puck, "handle")
        val dragging get() = NativeFineSeekPhaseProbe.snapshot(handle)[2] != 0f
        private var downTime = 0L

        fun mount(slop: Float, enabled: Boolean) {
            val behind = View(activity).apply {
                isClickable = true
                setOnTouchListener { _, event -> underlyingEvents += event.actionMasked; false }
            }
            parent.addView(host, FrameLayout.LayoutParams(300, 120))
            host.addView(behind, FrameLayout.LayoutParams(300, 120))
            host.addView(puck, FrameLayout.LayoutParams(300, 120))
            host.measure(exact(300), exact(120))
            host.layout(0, 0, 300, 120)
            assertTrue(puck.isAttachedToWindow && puck.hasWindowFocus())
            assertEquals(1f, puck.resources.displayMetrics.density, 0f)
            ReflectionHelpers.setField(puck, "slop", slop)
            bind(binding("old", enabled))
        }

        fun bind(model: NativeFineSeekModel) = puck.bind(model, dark = false)

        fun binding(label: String, enabled: Boolean = true) = NativeFineSeekModel(
            "range-start", 100f, false, enabled, compact = false,
            begin = {
                events += "$label:begin"
                object : NativeFineSeekGesture {
                    override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
                        events += "$label:commit"
                        return true
                    }
                    override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                        events += "$label:shuttle"
                        return true
                    }
                    override fun finish(): Boolean { events += "$label:end"; return true }
                    override fun cancel() {}
                }
            },
            toggle = { events += "$label:toggle" },
            captureAdmission = { { allowed } },
            interactionStart = { events += "$label:start" },
            cancelInput = { events += "$label:cancel" },
        )

        fun touch(action: Int, x: Float = 150f, consumed: Boolean = false): Trace {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) downTime = now
            val event = MotionEvent.obtain(downTime, now, action, x, 60f, 0)
            try {
                NativeFineSeekPhaseProbe.arm(handle, if (consumed) 0L else -1L)
                // Also deliver an explicit cancellation after UP to the former owner.
                // Android's parent has already forgotten the touch target at that point.
                if (action == MotionEvent.ACTION_CANCEL) assertTrue(puck.dispatchTouchEvent(event))
                else assertTrue(host.dispatchTouchEvent(event))
                return Trace(NativeFineSeekPhaseProbe.read(handle))
            } finally { event.recycle() }
        }

        private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)

        override fun close() {
            try {
                if (handle != 0L) NativeFineSeekPhaseProbe.clear(handle)
                puck.close()
            } finally { parent.removeView(host) }
        }
    }
}

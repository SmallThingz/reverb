package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.R
import android.app.Activity
import android.app.Application
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.view.Choreographer
import app.smallthingz.nativecomponents.reverb.NativeFineSeekClock
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekModel
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.reverb.PreviewFixtureCleanup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
/** Recorded handset input through Android child dispatch and the mounted native puck. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "421dpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RangeFineSeekScreenCoordinatesTest {
    @Test fun recordedForwardScreenGestureReportsUnsaturatedRate() =
        gesture(screenMoveX = 769f, expectedLocalMoveX = 722f, expectedRate = .9903736f)

    @Test fun mirroredReverseScreenGestureReportsSameUnsaturatedMagnitude() =
        gesture(screenMoveX = 311f, expectedLocalMoveX = 264f, expectedRate = -.9903736f)

    private fun gesture(screenMoveX: Float, expectedLocalMoveX: Float, expectedRate: Float) {
        val activity = Robolectric.buildActivity(Activity::class.java)
        activity.get().setTheme(android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        val frames = FrameClock()
        val cleanup = PreviewFixtureCleanup()
        var fine: NativeFineSeekPuck? = null
        try {
            // The non-graphics Robolectric WindowSession reads this flag at registration.
            val visibilityOption = "robolectric.areWindowsMarkedVisible"
            val previousVisibility = System.getProperty(visibilityOption)
            try {
                System.setProperty(visibilityOption, "true")
                activity.setup().visible()
            } finally {
                if (previousVisibility == null) System.clearProperty(visibilityOption)
                else System.setProperty(visibilityOption, previousVisibility)
            }
            val context = activity.get()
            val host = FrameLayout(context)
            val input = FrameLayout(context)
            val control = NativeFineSeekPuck(context, R.string.player_play, R.string.player_pause, frames).also { fine = it }
            val beginRates = mutableListOf<Float>()
            val shuttleRates = mutableListOf<Float>()
            val commits = mutableListOf<Float>()
            val delivered = mutableListOf<Pair<Float, Float>>()
            var ended = 0
            var cancelled = 0
            var toggled = 0
            control.bind(NativeFineSeekModel("range-start", 30f, playing = false, enabled = true,
                compact = false, begin = { initialRate ->
                    beginRates += initialRate
                    object : NativeFineSeekGesture {
                        override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
                            commits += deltaSeconds
                            return true
                        }
                        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                            shuttleRates += rate
                            return true
                        }
                        override fun finish(): Boolean { ended++; return true }
                        override fun cancel() { cancelled++ }
                    }
                }, toggle = { toggled++ }), dark = false)
            val field = object : FrameLayout(context) {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                    delivered += event.x to event.y
                    return super.dispatchTouchEvent(event)
                }
            }
            field.addView(control, FrameLayout.LayoutParams(-1, -1))
            input.addView(field, FrameLayout.LayoutParams(986, 347).apply {
                leftMargin = 47
                topMargin = 1493 // 1593 screen Y minus the root's 100 px inset.
            })
            host.addView(input, FrameLayout.LayoutParams(1080, 2300).apply { topMargin = 100 })
            context.setContentView(host)
            host.measure(exact(1080), exact(2400))
            host.layout(0, 0, 1080, 2400)
            activity.windowFocusChanged(true)
            assertTrue("Puck must have window focus", control.hasWindowFocus())
            assertEquals("Registered window must be visible", View.VISIBLE, control.windowVisibility)
            assertTrue("Mounted puck must be shown and enabled", control.isShown && control.isEnabled)
            assertTrue("Real root must be attached", input.isAttachedToWindow)
            assertTrue("Real fine View must be attached", control.isAttachedToWindow)
            assertArrayEquals("Fixture must represent the recorded root inset", intArrayOf(0, 100), location(input))
            assertArrayEquals("Fixture must represent the recorded field origin", intArrayOf(47, 1593), location(control))
            assertEquals(986, control.width)
            assertEquals(347, control.height)

            val downTime = SystemClock.uptimeMillis()
            fun send(action: Int, screenX: Float, eventTime: Long) {
                val properties = arrayOf(MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                })
                val points = arrayOf(MotionEvent.PointerCoords().apply {
                    x = screenX
                    y = 1767f
                    pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                    size = 1f
                })
                val event = MotionEvent.obtain(downTime, eventTime, action, 1, properties, points,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    // Android delivers root-local x/y while retaining raw screen coordinates.
                    // This offsets only the root inset, NEVER the fine View's 47 px origin.
                    event.offsetLocation(0f, -100f)
                    assertEquals(screenX, event.rawX, 0f)
                    assertEquals(1767f, event.rawY, 0f)
                    assertEquals(1667f, event.y, 0f)
                    val handled = input.dispatchTouchEvent(event)
                    assertTrue("${MotionEvent.actionToString(action)} field deliveries=$delivered " +
                        "window=${control.windowVisibility} focused=${control.hasWindowFocus()}", handled)
                } finally {
                    event.recycle()
                }
            }
            send(MotionEvent.ACTION_DOWN, 540f, downTime)
            assertEquals(listOf(493f to 174f), delivered)
            assertTrue("Center DOWN must remain a tap until MOVE", beginRates.isEmpty())
            send(MotionEvent.ACTION_MOVE, screenMoveX, downTime + 16L)
            assertEquals(expectedLocalMoveX to 174f, delivered.last())
            assertEquals("Exactly one accepted fine gesture", 1, beginRates.size)
            assertEquals("Actual begin callback must not saturate", expectedRate, beginRates.single(), .0002f)

            // Deliver the three registered display callbacks to the mounted control.
            frames.at(1000L)
            frames.at(1020L)
            frames.at(1040L)
            assertEquals(2, shuttleRates.size)
            shuttleRates.forEach { assertEquals(expectedRate, it, .0002f) }
            assertEquals("40 ms integrates once through the real accumulator", 1, commits.size)
            assertEquals(expectedRate * .04f, commits.single(), .00002f)
            send(MotionEvent.ACTION_UP, screenMoveX, downTime + 56L)
            assertEquals(1, ended)
            assertEquals(0, cancelled)
            assertEquals(0, toggled)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            cleanup.attempt { fine?.close() }
            cleanup.attempt { activity.pause().stop().destroy() }
        }
        cleanup.throwIfFailed()
    }

    private fun location(view: View) = IntArray(2).also(view::getLocationOnScreen)
    private fun exact(pixels: Int) = View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY)

    private class FrameClock : NativeFineSeekClock {
        private val pending = linkedSetOf<Choreographer.FrameCallback>()
        override fun post(frame: Choreographer.FrameCallback) { pending += frame }
        override fun remove(frame: Choreographer.FrameCallback) { pending -= frame }
        fun at(millis: Long) {
            val batch = pending.toList()
            pending.clear()
            batch.forEach { it.doFrame(millis * 1_000_000L) }
        }
    }
}

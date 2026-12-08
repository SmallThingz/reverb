package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeWindowFineSeek
import android.app.Application
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeFineSeekCompactReentryTest {
    @Test fun compactToggleStartingAnotherDownPreservesItsMovesAndNormalEnd() {
        val slot = NativeWindowFineSeek(R.string.player_play, R.string.player_pause)
        NativeFineSeekRateFixture(100f, windowSlot = slot).use { f ->
            val puck = checkNotNull(slot.view)
            val tapDown = SystemClock.uptimeMillis()
            val dragDown = tapDown + 16L

            fun touch(id: Int, down: Long, time: Long, action: Int, x: Float) {
                val properties = MotionEvent.PointerProperties().also {
                    it.id = id
                    it.toolType = MotionEvent.TOOL_TYPE_FINGER
                }
                val coords = MotionEvent.PointerCoords().also {
                    it.x = x
                    it.y = 60f
                    it.pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                }
                val event = MotionEvent.obtain(down, time, action, 1, arrayOf(properties), arrayOf(coords),
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    val description = "${MotionEvent.actionToString(action)} id=$id"
                    f.assertMounted(puck, description)
                    assertTrue("mounted puck rejected $description", puck.dispatchTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }

            val binding = f.binding("compact")
            f.bind(binding.copy(
                toggle = {
                    f.events += "compact:toggle"
                    touch(2, dragDown, dragDown, MotionEvent.ACTION_DOWN, 266f)
                },
                begin = { rate ->
                    val gesture = checkNotNull(binding.begin(rate))
                    object : NativeFineSeekGesture by gesture {
                        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                            f.events += "compact:shuttle"
                            return gesture.shuttle(rate, pendingSeconds)
                        }
                    }
                },
            ))
            assertSame(puck, slot.view)
            touch(1, tapDown, tapDown, MotionEvent.ACTION_DOWN, 150f)
            assertTrue(f.events.isEmpty())
            touch(1, tapDown, dragDown, MotionEvent.ACTION_UP, 150f)
            assertEquals(listOf("compact:toggle", "compact:start", "compact:begin"), f.events)
            assertTrue(f.dragging)
            assertEquals(releasedFineSeekDisplayDelta(1f, 0f, 100f, 1f), f.beginRates.single(), .00001f)

            touch(2, dragDown, dragDown + 8L, MotionEvent.ACTION_MOVE, 208f)
            assertEquals(.5f, f.horizontalPull, 0f)
            f.frame((dragDown + 8L) * 1_000_000L)
            f.frame((dragDown + 28L) * 1_000_000L)
            val forward = releasedFineSeekDisplayDelta(.5f, 0f, 100f, 1f)
            assertEquals(forward, f.shuttleRates.single(), .00001f)
            assertEquals(forward * .020f, f.pending.single(), .000001f)

            touch(2, dragDown, dragDown + 29L, MotionEvent.ACTION_MOVE, 92f)
            assertEquals(-.5f, f.horizontalPull, 0f)
            f.frame((dragDown + 38L) * 1_000_000L)
            assertEquals(2, f.shuttleRates.size)
            assertEquals(-forward, f.shuttleRates.last(), .00001f)
            val pending = f.pending.last()
            assertEquals(forward * .020f - forward * .010f, pending, .000001f)
            assertTrue(f.commits.isEmpty())

            touch(2, dragDown, dragDown + 40L, MotionEvent.ACTION_UP, 92f)
            assertFalse(f.dragging)
            assertEquals(listOf(pending), f.commits)
            assertEquals(listOf("compact:toggle", "compact:start", "compact:begin",
                "compact:shuttle", "compact:shuttle", "compact:commit", "compact:end"), f.events)
            assertTrue(f.resourceCancels.isEmpty())
        }
    }
}

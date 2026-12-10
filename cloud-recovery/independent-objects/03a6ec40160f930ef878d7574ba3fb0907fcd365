package app.smallthingz.reverb

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativePagerDragChannelTest {
    @Test fun queuedDeltasCompleteUnderOneDragBeforeNormalSettling() = checkTerminal(cancel = false)

    @Test fun cancellationKeepsAppliedDragButSettlesWithZeroVelocityAfterReleasingOwnership() =
        checkTerminal(cancel = true)

    private fun checkTerminal(cancel: Boolean) {
        for (rtl in listOf(false, true)) withOnboardingPager(1, 320, 420, rtl) {
            runOnDeviceMain {
                val body = pageScroll()
                val vertical = body.scrollY
                val slop = ViewConfiguration.get(activity).scaledTouchSlop
                val x = pager.width * .5f
                val y = pager.height * .25f
                val direction = if (rtl) 1 else -1
                val down = SystemClock.uptimeMillis() - 20
                fun send(action: Int, time: Long, dx: Int, dy: Float) {
                    val e = MotionEvent.obtain(down, down + time, action, x + direction * dx, y + dy, 0)
                    try {
                        e.source = InputDevice.SOURCE_TOUCHSCREEN
                        assertTrue(pager.dispatchTouchEvent(e))
                    } finally { e.recycle() }
                }
                fun checkApplied(distance: Int) {
                    assertEquals(1, pager.settledPage)
                    assertFalse(pager.admitsActions)
                    assertEquals(distance, (pager.currentPageOffsetFraction * pager.width).roundToInt())
                    assertEquals(direction * distance, body.translationX.roundToInt())
                    assertEquals(vertical, body.scrollY)
                    assertTrue(actions.isEmpty())
                }

                // All moves and the terminal arrive in one main-loop turn. Slop is charged once.
                send(MotionEvent.ACTION_DOWN, 0, 0, 0f)
                send(MotionEvent.ACTION_MOVE, 3, slop, 0f)
                send(MotionEvent.ACTION_MOVE, 6, slop + 20, .1f)
                checkApplied(20)
                if (cancel) {
                    send(MotionEvent.ACTION_CANCEL, 8, slop + 20, .1f)
                } else {
                    send(MotionEvent.ACTION_MOVE, 9, slop + 50, .2f)
                    checkApplied(50)
                    send(MotionEvent.ACTION_UP, 11, slop + 50, .2f)
                }
            }
            // Both displacements are below half a page. Only the normal X velocity can
            // reach the next page; cancellation releases the child and settles without it.
            val destination = if (cancel) 1 else 2
            await("drag terminal settled on page $destination") {
                step == destination && pager.settledPage == destination &&
                    pager.currentPageOffsetFraction == 0f && pager.admitsActions
            }
            runOnDeviceMain {
                assertEquals(0f, pager.getChildAt(destination).translationX, 0f)
                assertTrue(actions.isEmpty())
            }
        }
    }
}

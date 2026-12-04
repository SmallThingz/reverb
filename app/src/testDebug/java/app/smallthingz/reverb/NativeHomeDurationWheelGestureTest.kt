package app.smallthingz.reverb

import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class,
    shadows = [HomeClearServiceShadow::class], instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeDurationWheelGestureTest : HomeDurationFixture() {
    private fun withWheel(action: (NativeHomeDurationWheel) -> Unit) {
        openRange(600.0)
        select(true, 10.0)
        val item = screen.page().items.single { it.id == "range.duration" }
        val parent = activity.findViewById<FrameLayout>(android.R.id.content)
        val wheel = NativeHomeDurationWheel(activity)
        parent.addView(wheel, FrameLayout.LayoutParams(320, 160))
        try {
            wheel.bind(requireNotNull(item.durationWheel), item.label, item.enabled, false)
            wheel.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY))
            wheel.layout(0, 0, 320, 160)
            assertTrue(wheel.hasWindowFocus() && wheel.isAttachedToWindow)
            action(wheel)
        } finally {
            wheel.release()
            parent.removeView(wheel)
        }
    }

    private fun touch(view: View, action: Int, down: Long, offset: Long, y: Float): Boolean {
        val event = MotionEvent.obtain(down, down + offset, action, view.width * .5f, y, 0)
        return try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun releaseCoordinateAdvancesBeyondTheLastMoveBeforeSettlement() = withWheel { wheel ->
        val seconds = wheel.getChildAt(2)
        val down = SystemClock.uptimeMillis()
        assertTrue(touch(seconds, MotionEvent.ACTION_DOWN, down, 0, 120f))
        assertTrue(touch(seconds, MotionEvent.ACTION_MOVE, down, 10, 88f))
        assertEquals(10.0, endpoint(true), 0.0)
        assertTrue(touch(seconds, MotionEvent.ACTION_UP, down, 20, 56f))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(12.0, endpoint(true), 0.0)
    }

    @Test fun lateCancelFromRetiredMinutesCannotWithdrawNewSecondsGesture() = withWheel { wheel ->
        val minutes = wheel.getChildAt(1)
        val seconds = wheel.getChildAt(2)
        val first = SystemClock.uptimeMillis()
        assertTrue(touch(minutes, MotionEvent.ACTION_DOWN, first, 0, 100f))
        assertTrue(touch(minutes, MotionEvent.ACTION_MOVE, first, 5, 68f))
        val next = first + 10
        assertTrue(touch(seconds, MotionEvent.ACTION_DOWN, next, 0, 100f))
        touch(minutes, MotionEvent.ACTION_CANCEL, first, 15, 68f)
        assertTrue(touch(seconds, MotionEvent.ACTION_UP, next, 15, 68f))
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(11.0, endpoint(true), 0.0)
    }
}

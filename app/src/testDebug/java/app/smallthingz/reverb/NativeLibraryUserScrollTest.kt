package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import android.app.Activity
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeLibraryUserScrollTest {
    private val controller = Robolectric.buildActivity(Activity::class.java).setup()
    private val activity = controller.get()
    private var gestures = 0
    private val viewport = NativeCatalogScrollView(activity).apply {
        catalogThumb = true
        onUserScroll = { gestures++ }
        isSmoothScrollingEnabled = false
        addView(View(activity).apply { minimumHeight = 12_000; isClickable = true },
            FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(this)
        measure(View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        layout(0, 0, 480, 600)
    }

    @After fun close() { controller.pause().stop().destroy() }

    @Test fun restoreTapAndProgrammaticPageLeaveTheOpeningIntentAlone() {
        viewport.scrollTo(0, 30)
        viewport.pageScroll(View.FOCUS_DOWN)
        touch(170f, 340f, MotionEvent.ACTION_DOWN)
        touch(170f, 340f, MotionEvent.ACTION_UP)
        assertEquals(0, gestures)
    }

    @Test fun verticalDragAndThumbGrabEachCancelOnce() {
        touch(170f, 400f, MotionEvent.ACTION_DOWN)
        touch(170f, 280f, MotionEvent.ACTION_MOVE)
        touch(170f, 170f, MotionEvent.ACTION_MOVE)
        touch(170f, 170f, MotionEvent.ACTION_UP)
        assertEquals(1, gestures)
        viewport.scrollTo(0, 0)
        touch(479f, 2f, MotionEvent.ACTION_DOWN)
        touch(479f, 250f, MotionEvent.ACTION_MOVE)
        touch(479f, 250f, MotionEvent.ACTION_UP)
        assertEquals(2, gestures)
    }

    @Test fun scrollKeyAccessibilityAndMouseWheelReportUserInput() {
        viewport.executeKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE))
        assertEquals(1, gestures)
        assertTrue(viewport.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(2, gestures)
        val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coordinates = MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_VSCROLL, -1f) }
        val now = SystemClock.uptimeMillis()
        val wheel = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(pointer),
            arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try { assertTrue(viewport.onGenericMotionEvent(wheel)) } finally { wheel.recycle() }
        assertEquals(3, gestures)
    }

    private var down = 0L
    private fun touch(x: Float, y: Float, action: Int) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) down = now
        val event = MotionEvent.obtain(down, now, action, x, y, 0)
        try { viewport.dispatchTouchEvent(event) } finally { event.recycle() }
    }
}

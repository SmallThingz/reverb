package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.ReverbCalibrationFaceIds

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton

import android.app.Activity
import android.app.Application
import android.view.MotionEvent
import android.view.ViewConfiguration
import app.smallthingz.reverb.NativeItem
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsCalibrationGestureTest {
    private val events = mutableListOf<String>()
    private val item = NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration")
    private val button: NativeCalibrationPressButton = NativeCalibrationPressButton(RuntimeEnvironment.getApplication(), ReverbCalibrationFaceIds.press) { action ->
        events += action
        if (action == "tap") bind("timed")
    }.apply { layout(0, 0, 300, 100); bind(item) }

    private fun bind(state: String) { button.bind(item.copy(value = state)) }

    private fun send(action: Int, elapsed: Long = 0, vararg ids: Int) {
        val pointers = if (ids.isEmpty()) intArrayOf(0) else ids
        val properties = Array(pointers.size) { i ->
            MotionEvent.PointerProperties().apply { id = pointers[i]; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(pointers.size) { MotionEvent.PointerCoords().apply { x = 20f; y = 20f } }
        val event = MotionEvent.obtain(100, 100 + elapsed, action, pointers.size, properties,
            coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try { assertTrue(button.dispatchTouchEvent(event)) } finally { event.recycle() }
    }


    @Test fun releaseBoundaryAndSynchronousTimedPublication() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            controller.get().setContentView(button)
            button.layout(0, 0, 300, 100)
            assertTrue(button.isAttachedToWindow && button.isShown)
            val timeout = ViewConfiguration.getLongPressTimeout().toLong()
            send(MotionEvent.ACTION_DOWN)
            bind("holding")
            send(MotionEvent.ACTION_UP, timeout - 1)
            assertEquals(listOf("down", "tap"), events)
            send(MotionEvent.ACTION_DOWN)
            send(MotionEvent.ACTION_UP, 50)
            assertEquals(listOf("down", "tap", "click"), events)
            bind("idle")
            send(MotionEvent.ACTION_DOWN)
            bind("holding")
            send(MotionEvent.ACTION_UP, timeout)
            assertEquals(listOf("down", "tap", "click", "down", "release"), events)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun parentInterceptionAndFocusLossCancelOnlyOnce() {
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_CANCEL)
        button.onWindowFocusChanged(false)
        send(MotionEvent.ACTION_UP)
        send(MotionEvent.ACTION_DOWN)
        button.onWindowFocusChanged(false)
        send(MotionEvent.ACTION_CANCEL)
        assertEquals(listOf("down", "cancel", "down", "cancel"), events)
    }

    @Test fun removingThePressedButtonCancelsOnceAndAllowsFreshInputAfterReattach() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val layer = android.widget.FrameLayout(controller.get())
            controller.get().setContentView(layer)
            layer.addView(button)
            send(MotionEvent.ACTION_DOWN)
            layer.removeView(button)
            button.onWindowFocusChanged(false)
            assertEquals(listOf("down", "cancel"), events)
            layer.addView(button)
            button.layout(0, 0, 300, 100)
            send(MotionEvent.ACTION_DOWN)
            send(MotionEvent.ACTION_UP, 50)
            assertEquals(listOf("down", "cancel", "down", "tap"), events)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun extraPointersCannotRestartSampleUntilFreshDown() {
        send(MotionEvent.ACTION_DOWN)
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_POINTER_DOWN or second, 10, 0, 1)
        send(MotionEvent.ACTION_POINTER_UP, 20, 0, 1)
        send(MotionEvent.ACTION_POINTER_DOWN or second, 30, 1, 2)
        send(MotionEvent.ACTION_POINTER_UP or second, 40, 1, 2)
        send(MotionEvent.ACTION_UP, 50, 1)
        send(MotionEvent.ACTION_DOWN)
        assertEquals(listOf("down", "cancel", "down"), events)
    }

    @Test fun timedCancelCannotTakeOwnershipOfNewIdleOrTimedBinding() {
        bind("timed")
        send(MotionEvent.ACTION_DOWN)
        bind("idle")
        bind("timed")
        send(MotionEvent.ACTION_UP, 50)
        assertTrue(events.isEmpty())
        bind("idle")
        send(MotionEvent.ACTION_DOWN)
        assertEquals(listOf("down"), events)
    }

    @Test fun alreadyHeldSampleIsNeverAcquiredByAnotherPress() {
        bind("holding")
        send(MotionEvent.ACTION_DOWN)
        send(MotionEvent.ACTION_UP, 50)
        send(MotionEvent.ACTION_CANCEL)
        assertTrue(events.isEmpty())
    }
}

package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeConfirmationWindowTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun awaitFocus(dialog: ComponentDialog) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var focused = false
            runOnDeviceMain { focused = dialog.window?.decorView?.hasWindowFocus() == true }
            if (focused) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Dialog did not acquire window focus")
    }

    @Test
    fun bottomWindowRequiresFocusAndRetriesRejectedActionsBeforeDismissal() {
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val calls = mutableListOf<String>()
        var accept = false
        lateinit var shown: ComponentDialog
        var duringDispatch: (() -> Unit)? = null
        val owner = NativeConfirmationWindow(activity) { id ->
            calls += id
            // Back during the synchronous owner callback cannot dispatch again.
            shown.onBackPressedDispatcher.onBackPressed()
            duringDispatch?.invoke()
            accept
        }
        val clear = NativeItem("clear", "Clear buffer")
        val cancel = NativeItem("cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Clear loop?", "All loop audio will be cleared.",
            listOf(cancel, clear), cancel.id, clear.id)
        fun currentDialog() = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
            isAccessible = true
            get(owner) as ComponentDialog
        }
        fun open() {
            runOnDeviceMain {
                owner.bind(sheet, false)
                shown = currentDialog()
            }
            awaitFocus(shown)
        }
        fun outside() {
            val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -32f, -32f, 0)
            try { shown.dispatchTouchEvent(touch) } finally { touch.recycle() }
        }
        var cover: ComponentDialog? = null
        try {
            open()
            lateinit var positive: Button
            runOnDeviceMain {
                val window = requireNotNull(shown.window)
                assertNotSame(activity.window, window)
                assertEquals(Gravity.BOTTOM, window.attributes.gravity and Gravity.VERTICAL_GRAVITY_MASK)
                assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, window.attributes.height)
                assertEquals(.32f, window.attributes.dimAmount, .01f)
                positive = requireNotNull(shown.findViewById<FrameLayout>(R.id.confirm_actions)).getChildAt(1) as Button
                assertEquals(clear.label, positive.text.toString())
                cover = ComponentDialog(activity).also { it.show() }
            }
            awaitFocus(requireNotNull(cover))
            runOnDeviceMain {
                assertFalse(shown.window!!.decorView.hasWindowFocus())
                positive.performClick()
                shown.cancel()
                assertTrue(calls.isEmpty())
                cover?.dismiss()
            }
            awaitFocus(shown)
            runOnDeviceMain {
                positive.performClick()
                assertEquals(listOf("clear"), calls)
                assertTrue(shown.isShowing)
                accept = true
                positive.performClick()
                assertFalse(shown.isShowing)
                positive.performClick()
                shown.cancel()
                assertEquals(listOf("clear", "clear"), calls)
            }
            open()
            runOnDeviceMain {
                positive.performClick()
                assertEquals(2, calls.size)
                accept = false
                outside()
                assertTrue(shown.isShowing)
                assertEquals(listOf("clear", "clear", "cancel"), calls)
                shown.onBackPressedDispatcher.onBackPressed()
                assertTrue(shown.isShowing)
                accept = true
                outside()
                assertFalse(shown.isShowing)
                shown.cancel()
                assertEquals(listOf("clear", "clear", "cancel", "cancel", "cancel"), calls)
            }
            open()
            runOnDeviceMain {
                shown.onBackPressedDispatcher.onBackPressed()
                assertFalse(shown.isShowing)
                assertEquals(6, calls.size)
            }
            open()
            val original = shown
            lateinit var originalButton: Button
            runOnDeviceMain {
                owner.bind(sheet.copy(), false)
                assertSame(original, currentDialog())
                originalButton = requireNotNull(shown.findViewById<FrameLayout>(R.id.confirm_actions)).getChildAt(1) as Button
                duringDispatch = { owner.bind(sheet.copy(message = "Another loop"), false) }
                originalButton.performClick()
                duringDispatch = null
                shown = currentDialog()
                assertNotSame(original, shown)
                assertFalse(original.isShowing)
                assertTrue(shown.isShowing)
            }
            awaitFocus(shown)
            runOnDeviceMain {
                originalButton.performClick()
                original.cancel()
                assertEquals(7, calls.size)
                accept = false
                shown.cancel()
                assertTrue(shown.isShowing)
                assertTrue(shown.window!!.decorView.hasWindowFocus())
                accept = true
                shown.cancel()
                assertFalse(shown.isShowing)
                assertEquals(listOf("clear", "cancel", "cancel"), calls.takeLast(3))
            }
        } finally {
            runOnDeviceMain { cover?.dismiss(); owner.close(); activity.finish() }
        }
    }
}

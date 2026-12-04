package app.smallthingz.reverb

import android.content.Intent
import android.test.InstrumentationTestCase
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentDialog

@Suppress("DEPRECATION")
class NativeConfirmationWindowTest : InstrumentationTestCase() {
    fun testBottomWindowAndStaleEvents() {
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val calls = mutableListOf<String>()
        val owner = NativeConfirmationWindow(activity) { calls += it }
        fun dialog() = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
            isAccessible = true
            get(owner) as ComponentDialog
        }
        val clear = NativeItem("clear", "Clear buffer")
        val cancel = NativeItem("cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Clear loop?", "All loop audio will be cleared.",
            listOf(cancel, clear), cancel.id, clear.id)
        try {
            runTestOnUiThread {
                owner.bind(sheet, false)
                val first = dialog()
                val window = requireNotNull(first.window)
                assertNotSame(activity.window, window)
                assertEquals(Gravity.BOTTOM, window.attributes.gravity and Gravity.VERTICAL_GRAVITY_MASK)
                assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, window.attributes.height)
                assertEquals(.32f, window.attributes.dimAmount, .01f)
                val footer = requireNotNull(first.findViewById<FrameLayout>(R.id.confirm_actions))
                val stale = footer.getChildAt(1) as Button
                assertEquals(clear.label, stale.text.toString())
                stale.performClick()
                stale.performClick()
                assertEquals(listOf("clear"), calls)
                owner.bind(sheet.copy(title = "Updated"), true)
                stale.performClick()
                assertEquals(listOf("clear"), calls)
                dialog().onBackPressedDispatcher.onBackPressed()
            }
            instrumentation.waitForIdleSync()
            runTestOnUiThread {
                assertEquals(listOf("clear", "cancel"), calls)
                owner.bind(null, false)
                owner.bind(sheet, true)
                val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -32f, -32f, 0)
                try { dialog().dispatchTouchEvent(touch) } finally { touch.recycle() }
            }
            instrumentation.waitForIdleSync()
            runTestOnUiThread { assertEquals(listOf("clear", "cancel", "cancel"), calls) }
        } finally {
            runTestOnUiThread { owner.close(); activity.finish() }
        }
    }
}

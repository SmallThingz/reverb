package app.smallthingz.reverb

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.widget.FrameLayout
import org.robolectric.Robolectric
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.junit.After

@RunWith(RobolectricTestRunner::class)
class NativeLibraryRecordingRowsTest {
    private val controller = Robolectric.buildActivity(Activity::class.java).setup()
    private val activity = controller.get()

    @After fun destroyActivity() { controller.pause().stop().destroy() }

    @Test fun selectedRecordingExposesCaptionAndIndependentSelectionAction() {
        val rows = NativeLibraryRecordingRows()
        val button = Button(activity).apply { text = "تسجيل\n1:24" }
        activity.setContentView(button)
        assertTrue(button.isAttachedToWindow)
        val events = mutableListOf<Pair<String, String>>()
        rows.bind(button, "row.open", true, "Deselect recording") { id, value -> events.add(id to value) }
        val node = button.createAccessibilityNodeInfo()
        assertTrue(node.isSelected)
        assertEquals(button.text.toString(), node.text.toString())
        val action = node.actionList.single { it.label == "Deselect recording" }
        assertTrue(button.performAccessibilityAction(action.id, null))
        assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        assertEquals(listOf("row.open" to "select", "row.open" to "long-press"), events)
        rows.clear()
        assertFalse(button.isSelected)
        assertFalse(button.isLongClickable)
        assertFalse(button.createAccessibilityNodeInfo().actionList.any { it.label == "Deselect recording" })
    }

    @Test fun leadingLongPressMirrorsWithLayoutDirection() {
        val info = activity.applicationInfo
        val flags = info.flags
        try {
            // A standalone runner may omit the app manifest's android:supportsRtl.
            info.flags = flags or ApplicationInfo.FLAG_SUPPORTS_RTL
            for (rtl in listOf(false, true)) {
                val rows = NativeLibraryRecordingRows()
                val direction = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                val root = FrameLayout(activity).apply { layoutDirection = direction }
                activity.setContentView(root)
                val button = Button(activity)
                root.addView(button)
                root.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, 600, 64)
                assertTrue(button.isAttachedToWindow)
                assertEquals(direction, button.layoutDirection)
                button.layout(0, 0, 600, 64)
                val events = mutableListOf<String>()
                rows.bind(button, "row.open", false, "Select recording") { _, value -> events.add(value) }
                for (x in if (rtl) listOf(599f, 1f) else listOf(1f, 599f)) {
                    fun touch(action: Int) {
                        val event = MotionEvent.obtain(0, 0, action, x, 16f, 0)
                        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    touch(MotionEvent.ACTION_DOWN)
                    assertTrue(button.performLongClick())
                    touch(MotionEvent.ACTION_CANCEL)
                }
                assertEquals(listOf("select", "long-press"), events)
                rows.clear()
            }
        } finally {
            info.flags = flags
        }
    }
}

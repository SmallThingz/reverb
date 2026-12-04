package app.smallthingz.reverb

import android.app.Activity
import android.graphics.Color
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NativeLibraryRetainedRowTest {
    @Test fun heldLeadingPressSurvivesRebindWhileRetiredAndDisabledActionsAreRevoked() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = owner.get()
        val rows = NativeLibraryRecordingRows()
        try {
            val keep = Button(activity)
            val retire = Button(activity)
            activity.setContentView(LinearLayout(activity).apply {
                addView(keep)
                addView(retire)
            })
            keep.layout(0, 0, 600, 64)
            val events = mutableListOf<String>()
            rows.begin()
            rows.bind(keep, "a", false, "Select A", Color.BLUE) { _, event -> events += "old.$event" }
            rows.bind(retire, "b", false, "Select B", Color.BLUE) { _, event -> events += "retired.$event" }
            rows.end()
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 16f, 0)
            try { keep.dispatchTouchEvent(down) } finally { down.recycle() }

            rows.begin()
            rows.bind(keep, "a", true, "Deselect A", Color.BLUE) { id, event -> events += "$id.$event" }
            rows.end()
            assertTrue(keep.isSelected)
            assertTrue(keep.createAccessibilityNodeInfo().actionList.any { it.label == "Deselect A" })
            assertTrue(keep.performLongClick())
            assertTrue(keep.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            assertFalse(retire.isLongClickable)
            assertFalse(retire.performLongClick())
            assertEquals(listOf("a.select", "a.select"), events)

            keep.isEnabled = false
            rows.begin()
            rows.bind(keep, "a", false, "Select A", Color.BLUE) { _, event -> events += "disabled.$event" }
            rows.end()
            assertFalse(keep.isSelected)
            assertFalse(keep.isLongClickable)
            assertFalse(keep.performLongClick())
            assertFalse(keep.createAccessibilityNodeInfo().actionList.any { it.label == "Select A" })

            keep.isEnabled = true
            rows.begin()
            rows.bind(keep, "c", false, "Select C", Color.BLUE) { id, event ->
                events += "$id.$event"
                rows.clear() // Synchronous action can retire its own button.
            }
            rows.end()
            assertTrue(keep.performLongClick())
            assertEquals(listOf("a.select", "a.select", "c.long-press"), events)
            assertFalse(keep.isLongClickable)
        } finally {
            rows.clear()
            owner.pause().stop().destroy()
        }
    }
}

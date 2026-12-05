package app.smallthingz.reverb

import android.app.Application
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRetainedRowTest {
    @Test fun heldLeadingPressSurvivesRebindWhileRetiredAndDisabledActionsAreRevoked() {
        MountedRecordingButtons().use { m ->
            val a = NativeItem("a", "First", kind = "library-recording")
            val b = a.copy(id = "b", label = "Second")
            m.present(a, b)
            val keep = m.row(a.label)
            val retire = m.row(b.label)
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 16f, 0)
            try { assertTrue(keep.dispatchTouchEvent(down)) } finally { down.recycle() }

            m.present(a.copy(kind = "library-recording-selected"))
            assertSame(keep, m.row(a.label))
            assertTrue(keep.isSelected)
            val deselect = m.activity.getString(R.string.recording_deselect)
            assertTrue(keep.createAccessibilityNodeInfo().actionList.any { it.label == deselect })
            assertTrue(keep.performLongClick())
            assertTrue(keep.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            assertFalse(retire.isAttachedToWindow)
            assertFalse(retire.isLongClickable)
            assertFalse(retire.performLongClick())
            assertEquals(listOf("a" to "select", "a" to "select"), m.events)

            val old = checkNotNull(keep.accessibilityDelegate)
            m.present(a.copy(enabled = false))
            assertSame(keep, m.row(a.label))
            assertFalse(keep.isEnabled)
            assertFalse(keep.isSelected)
            assertFalse(keep.isLongClickable)
            assertFalse(keep.performLongClick())
            val select = m.activity.getString(R.string.recording_select)
            assertFalse(keep.createAccessibilityNodeInfo().actionList.any { it.label == select })

            m.present(a)
            assertSame(keep, m.row(a.label))
            assertFalse(old.performAccessibilityAction(keep, AccessibilityNodeInfo.ACTION_SELECT, null))
            val c = a.copy(id = "c", label = "Third")
            m.present(c)
            val fresh = m.row(c.label)
            assertNotSame(keep, fresh)
            m.afterAction = { m.present() } // The real callback retires its own row synchronously.
            assertTrue(fresh.performLongClick())
            assertEquals(listOf("a" to "select", "a" to "select", "c" to "long-press"), m.events)
            assertFalse(fresh.isLongClickable)
            assertFalse(fresh.isAttachedToWindow)
        }
    }
}

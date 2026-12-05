package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.os.Looper
import java.time.Duration
import org.robolectric.Shadows.shadowOf
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

// Only override the system palette input. The renderer resolves this color through the real
// backdrop Context; Row.apply owns both RippleDrawable creation and recoloring.
@Implements(Context::class)
class RecordingInkShadow {
    @RealObject private lateinit var context: Context
    @Implementation protected fun getColor(id: Int): Int =
        if (id == android.R.color.system_on_surface_light) ink else context.resources.getColor(id, context.theme)
    companion object { var ink = Color.RED }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-notnight-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryRecordingRowsTest {
    @Test fun selectedRecordingExposesCaptionAndIndependentSelectionAction() = MountedRecordingButtons().use { m ->
        val item = NativeItem("row.open", "تسجيل", "1:24", kind = "library-recording-selected")
        m.present(item)
        val button = m.row(item.label)
        assertTrue(button.isAttachedToWindow)
        assertTrue(button.text.contains("تسجيل") && button.text.contains("1:24"))
        val deselect = m.activity.getString(R.string.recording_deselect)
        val node = button.createAccessibilityNodeInfo()
        assertTrue(node.isSelected)
        assertEquals(button.text.toString(), node.text.toString())
        val action = node.actionList.single { it.label == deselect }
        assertTrue(button.performAccessibilityAction(action.id, null))
        assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, null))
        assertEquals(listOf("row.open" to "select", "row.open" to "long-press"), m.events)
        m.present()
        assertFalse(button.isSelected)
        assertFalse(button.isLongClickable)
        assertFalse(button.createAccessibilityNodeInfo().actionList.any { it.label == deselect })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(shadows = [RecordingInkShadow::class])
    fun retainedRippleRecolorsTheSameMaskWithoutRevivingRetiredActions() = MountedRecordingButtons().use { m ->
        val item = NativeItem("original", "Recording", kind = "library-recording")
        RecordingInkShadow.ink = Color.RED
        m.present(item)
        val button = m.row(item.label)
        button.isFocusableInTouchMode = true
        assertTrue(button.requestFocus())
        val ripple = button.background as RippleDrawable
        val mask = ripple.findDrawableByLayerId(android.R.id.mask)
        assertNotNull(mask)
        fun focusedPixel(): Int {
            ripple.setBounds(0, 0, 64, 64)
            assertTrue(button.isFocused)
            assertTrue(android.R.attr.state_focused in ripple.state)
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            return try {
                val canvas = Canvas(bitmap)
                // The patterned drawable starts its focus animator on its first draw.
                ripple.draw(canvas)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
                bitmap.eraseColor(Color.TRANSPARENT)
                ripple.draw(canvas)
                bitmap.getPixel(32, 32)
            } finally { bitmap.recycle() }
        }
        val red = focusedPixel()
        assertTrue("Expected red focused ripple", Color.red(red) > Color.blue(red))
        val oldDelegate = button.accessibilityDelegate
        RecordingInkShadow.ink = Color.BLUE
        m.present(item.copy(value = "updated"))
        assertSame(ripple, button.background)
        assertSame(mask, ripple.findDrawableByLayerId(android.R.id.mask))
        val blue = focusedPixel()
        assertTrue("Expected blue focused ripple", Color.blue(blue) > Color.red(blue))
        button.isPressed = true
        m.present(item.copy(value = "updated again"))
        assertSame(ripple, button.background)
        assertTrue(button.isPressed)
        assertTrue(android.R.attr.state_pressed in ripple.state)
        button.isPressed = false
        m.present(item.copy(id = "replacement"))
        val fresh = m.row(item.label)
        assertNotSame(button, fresh)
        assertNotSame(ripple, fresh.background)
        assertFalse(checkNotNull(oldDelegate).performAccessibilityAction(button, AccessibilityNodeInfo.ACTION_SELECT, null))
        assertFalse("Retired delegate selected the replacement view", fresh.isSelected)
        assertFalse(checkNotNull(oldDelegate).performAccessibilityAction(fresh, AccessibilityNodeInfo.ACTION_SELECT, null))
        assertTrue(fresh.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
        assertEquals(listOf("replacement" to "select"), m.events)
    }

    @Test fun leadingLongPressMirrorsWithLayoutDirection() {
        val info = org.robolectric.RuntimeEnvironment.getApplication().applicationInfo
        val flags = info.flags
        try {
            info.flags = flags or ApplicationInfo.FLAG_SUPPORTS_RTL
            for (rtl in listOf(false, true)) {
                val direction = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                MountedRecordingButtons(direction).use { m ->
                    m.present(NativeItem("row.open", "Recording", kind = "library-recording"))
                    val button = m.row("Recording")
                    assertEquals(direction, button.layoutDirection)
                    for (x in if (rtl) listOf(button.width - 1f, 1f) else listOf(1f, button.width - 1f)) {
                        fun touch(action: Int) {
                            val event = MotionEvent.obtain(0, 0, action, x, 16f, 0)
                            try { button.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        touch(MotionEvent.ACTION_DOWN)
                        assertTrue(button.performLongClick())
                        touch(MotionEvent.ACTION_CANCEL)
                    }
                    assertEquals(listOf("row.open" to "select", "row.open" to "long-press"), m.events)
                }
            }
        } finally {
            info.flags = flags
        }
    }
}

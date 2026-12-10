package app.smallthingz.reverb

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.os.Looper
import java.time.Duration
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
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
        rows.bind(button, "row.open", true, "Deselect recording", 0x1f000000) { id, value -> events.add(id to value) }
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainedRippleRecolorsTheSameMaskWithoutRevivingRetiredActions() {
        val rows = NativeLibraryRecordingRows()
        val button = Button(activity).apply { isFocusableInTouchMode = true }
        val root = FrameLayout(activity)
        root.addView(button, FrameLayout.LayoutParams(64, 64))
        activity.setContentView(root)
        controller.visible().windowFocusChanged(true)
        assertTrue(button.requestFocus())
        val events = mutableListOf<String>()
        fun bind(id: String, color: Int) = rows.bind(button, id, false, "Select recording", color) { key, _ ->
            events.add(key)
        }
        bind("original", Color.RED)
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
        bind("original", Color.BLUE)
        assertSame(ripple, button.background)
        assertSame(mask, ripple.findDrawableByLayerId(android.R.id.mask))
        val blue = focusedPixel()
        assertTrue("Expected blue focused ripple", Color.blue(blue) > Color.red(blue))
        button.isPressed = true
        bind("original", Color.BLUE)
        assertSame(ripple, button.background)
        assertTrue(button.isPressed)
        assertTrue(android.R.attr.state_pressed in ripple.state)
        button.isPressed = false
        bind("replacement", Color.BLUE)
        assertNotSame(ripple, button.background)
        assertFalse(checkNotNull(oldDelegate).performAccessibilityAction(button, AccessibilityNodeInfo.ACTION_SELECT, null))
        assertFalse("Retired delegate selected the replacement view", button.isSelected)
        assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
        assertEquals(listOf("replacement"), events)
        rows.clear()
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
                rows.bind(button, "row.open", false, "Select recording", 0x1f000000) { _, value -> events.add(value) }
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

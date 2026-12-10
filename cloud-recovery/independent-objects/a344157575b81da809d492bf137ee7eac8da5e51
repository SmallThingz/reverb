package app.smallthingz.reverb

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMaterialButtonViewTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun Button.semanticClick() = performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)

    private fun Button.touch(action: Int, x: Float, y: Float, down: Long): Boolean {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        return try { dispatchTouchEvent(event) } finally { event.recycle() }
    }


    private fun SourceFocusWindowFixture.bind(enabled: Boolean, label: String = "Continue") {
        window.present("settings", NativePage("Page", listOf(NativeItem("continue", label, enabled = enabled), field)))
    }

    private fun Button.available() = isAttachedToWindow && createAccessibilityNodeInfo()?.isVisibleToUser == true

    @Test fun standaloneAccessibilityHonorsNativeClippingAndNeverReplacesRetiredSourceGeometry() {
        SourceFocusWindowFixture().exercise {
            fun visibleActionCount(label: String): Int {
                instrumentation.waitForIdleSync()
                val root = instrumentation.uiAutomation.rootInActiveWindow ?: return 0
                try {
                    val matches = root.findAccessibilityNodeInfosByText(label)
                    try {
                        return matches.count { it.isVisibleToUser && it.isClickable &&
                            (it.contentDescription ?: it.text)?.toString() == label }
                    } finally { matches.forEach { it.recycle() } }
                } finally { root.recycle() }
            }
            fun awaitVisible(label: String) {
                val deadline = SystemClock.uptimeMillis() + 5000
                while (visibleActionCount(label) != 1 && SystemClock.uptimeMillis() < deadline) {
                    SystemClock.sleep(16)
                }
                assertEquals(1, visibleActionCount(label))
            }
            awaitVisible("Continue")
            runOnDeviceMain {
                val cancel = NativeItem("cancel", "Cancel")
                val save = NativeItem("save", "Save")
                val sheet = NativeConfirmationSheet("Save?", "Save the copy?", listOf(cancel, save), cancel.id, save.id)
                window.present("settings", NativePage("Page", listOf(NativeItem("continue", "Continue"), field), sheet = sheet))
            }
            awaitVisible("Save")
            assertEquals(0, visibleActionCount("Continue"))
            present()
            awaitVisible("Continue")
            lateinit var retired: Button
            runOnDeviceMain {
                retired = button
                val node = retired.createAccessibilityNodeInfo()
                assertEquals("android.widget.Button", node.className.toString())
                assertEquals("Continue", (node.contentDescription ?: node.text).toString())
                assertEquals(0, node.childCount)
                assertTrue(retired.available())
                assertTrue(retired.semanticClick())
                retired.contentDescription = "Save recording copy"
                assertEquals("Save recording copy", retired.createAccessibilityNodeInfo().contentDescription)
                val layer = retired.parent as ViewGroup
                layer.alpha = 0f
                assertFalse(retired.available())
                assertFalse(retired.semanticClick())
                layer.alpha = 1f
                retired.translationX = retired.rootView.width.toFloat() + retired.width
                assertFalse(retired.available())
                assertFalse(retired.semanticClick())
                retired.translationX = 0f
                assertTrue(retired.available())
                window.setStarted(false)
                assertFalse(retired.available())
                assertFalse(retired.semanticClick())
                window.setStarted(true)
            }
            present()
            runOnDeviceMain {
                val fresh = button
                assertNotSame(retired, fresh)
                val layer = fresh.parent as ViewGroup
                (retired.parent as? ViewGroup)?.removeView(retired)
                layer.addView(retired)
                try {
                    retired.layout(fresh.left, fresh.top, fresh.right, fresh.bottom)
                    assertFalse(retired.available())
                    assertFalse(retired.semanticClick())
                } finally {
                    layer.removeView(retired)
                }
                assertTrue(fresh.available())
                assertTrue(fresh.semanticClick())
                assertEquals(listOf("continue", "continue"), actions)
            }
        }
    }

    @Test fun preferredWidthMatchesNaturalMeasurementAcrossLeadingContentAndLabelModes() {
        SourceFocusWindowFixture().exercise {
            runOnDeviceMain {
                val row = button
                fun width(): Int {
                    row.forceLayout()
                    row.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    return row.measuredWidth
                }
                fun icon(size: Int) = ColorDrawable(Color.WHITE).apply { setBounds(0, 0, size, size) }
                row.text = "A long, visible button label"
                row.setPaddingRelative(24, 0, 24, 0)
                val plain = width()
                assertTrue(requireNotNull(row.layout).getLineWidth(0) > 0f)
                row.compoundDrawablePadding = 7
                row.setCompoundDrawablesRelative(icon(19), null, null, null)
                assertEquals(plain + 26, width())
                assertEquals(0, row.createAccessibilityNodeInfo().childCount)
                row.setPaddingRelative(12, 0, 12, 0)
                assertEquals(plain + 2, width())
                row.text = ""
                row.contentDescription = "Continue"
                row.minWidth = 44
                row.setCompoundDrawablesRelative(null, null, null, null)
                assertEquals(44, width())
                row.compoundDrawablePadding = 0
                row.setCompoundDrawablesRelative(icon(26), null, null, null)
                assertEquals(50, width())
                assertEquals("Continue", row.createAccessibilityNodeInfo().contentDescription)
                // Exercise the same variants through the route publisher, including replacement
                // of leading art by an icon-only action and then by an undecorated action.
                fun routeButton(id: String): Button {
                    window.present("library", NativePage("Library", listOf(NativeItem(id, "Continue"))))
                    return button
                }
                val leading = routeButton("library.selection.confirm")
                val glyph = requireNotNull(leading.compoundDrawablesRelative[0])
                assertTrue(glyph.bounds.width() > 0)
                assertEquals(0, leading.createAccessibilityNodeInfo().childCount)
                val iconOnly = routeButton("library.selection.share")
                assertNull(iconOnly.compoundDrawablesRelative[0])
                assertNotNull(iconOnly.foreground)
                val iconNode = iconOnly.createAccessibilityNodeInfo()
                assertEquals("Continue", (iconNode.contentDescription ?: iconNode.text).toString())
                assertEquals(0, iconNode.childCount)
                val plainButton = routeButton("continue")
                assertNull(plainButton.compoundDrawablesRelative[0])
                assertNull(plainButton.foreground)
            }
        }
    }

    @Test fun realInputAndAccessibilityRespectAvailabilityAndTerminalCloseInBothSizingModes() {
        val failures = listOf(false, true).mapNotNull { assigned ->
            try {
                exerciseSizingMode(assigned)
                null
            } catch (failure: AssertionError) {
                AssertionError("assigned=$assigned", failure)
            }
        }
        org.junit.runners.model.MultipleFailureException.assertEmpty(failures)
    }

    private fun exerciseSizingMode(assigned: Boolean) {
        SourceFocusWindowFixture().exercise {
            lateinit var row: Button
            lateinit var content: ViewGroup
            var heldAt = 0L
            fun Button.key(action: Int): Boolean {
                val now = SystemClock.uptimeMillis()
                if (action == KeyEvent.ACTION_DOWN) heldAt = now
                return dispatchKeyEvent(KeyEvent(heldAt, now, action, KeyEvent.KEYCODE_ENTER, 0))
            }
            fun settle() = instrumentation.waitForIdleSync()
            fun count(expected: Int) {
                settle()
                runOnDeviceMain { assertEquals("assigned=$assigned", List(expected) { "continue" }, actions) }
            }
            runOnDeviceMain {
                row = button
                content = row.rootView.findViewById(android.R.id.content)
                row.measure(View.MeasureSpec.makeMeasureSpec(220, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(if (assigned) 64 else 0,
                        if (assigned) View.MeasureSpec.EXACTLY else View.MeasureSpec.UNSPECIFIED))
                row.layout(row.left, row.top, row.left + row.measuredWidth, row.top + row.measuredHeight)
                assertEquals(220, row.width)
                if (assigned) assertEquals(64, row.height) else assertTrue(row.height >= 40)
                assertTrue(requireNotNull(row.layout).getLineWidth(0) > 0 && requireNotNull(row.layout).height > 0)
                assertTrue(row.available())
                val down = SystemClock.uptimeMillis()
                if (assigned) assertFalse(row.touch(MotionEvent.ACTION_DOWN, 0f, 0f, down))
                assertTrue(row.touch(MotionEvent.ACTION_DOWN, row.width / 2f, row.height / 2f, down))
                assertTrue(row.touch(MotionEvent.ACTION_UP, row.width / 2f, row.height / 2f, down))
            }
            count(1)
            runOnDeviceMain {
                assertTrue(row.performClick())
                assertTrue(row.semanticClick())
                assertTrue(row.key(KeyEvent.ACTION_DOWN))
                assertTrue(row.key(KeyEvent.ACTION_UP))
            }
            count(4)
            runOnDeviceMain {
                row.visibility = View.INVISIBLE
                assertFalse(row.performClick())
                assertFalse(row.semanticClick())
                row.visibility = View.VISIBLE
                assertTrue(row.key(KeyEvent.ACTION_DOWN))
                bind(false)
                assertFalse(button.createAccessibilityNodeInfo().isEnabled)
                assertFalse(button.performClick())
                assertFalse(button.semanticClick())
                bind(true)
                row.key(KeyEvent.ACTION_UP)
            }
            count(4)
            runOnDeviceMain {
                row = button
                assertTrue(row.performClick())
                assertTrue(row.key(KeyEvent.ACTION_DOWN))
                row.isEnabled = false
                assertFalse(row.performClick())
                assertFalse(row.semanticClick())
                row.isEnabled = true
                row.key(KeyEvent.ACTION_UP)
            }
            count(5)
            runOnDeviceMain {
                window.close()
                val latePresentation = runCatching { bind(true, "Late replacement") }
                assertFalse(row.isEnabled)
                assertFalse(row.performClick())
                assertFalse(row.semanticClick())
                (row.parent as? ViewGroup)?.removeView(row)
                content.addView(row, 220, 64)
                try {
                    assertTrue(row.isAttachedToWindow)
                    row.key(KeyEvent.ACTION_DOWN)
                    row.key(KeyEvent.ACTION_UP)
                    assertFalse(row.performClick())
                    assertFalse(row.semanticClick())
                } finally {
                    content.removeView(row)
                }
                assertTrue("Late presentation must be harmless: ${latePresentation.exceptionOrNull()}",
                    latePresentation.isSuccess)
            }
            count(5)
        }
    }
}

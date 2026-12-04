package app.smallthingz.reverb

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.smallthingz.ui.ChoiceStyle

@RunWith(AndroidJUnit4::class)
class NativeMountedDirectionalFocusTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun await(description: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var ok = false
            runOnDeviceMain { ok = ready() }
            if (ok) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(description)
    }

    private fun mounted(test: (ComponentActivity, FrameLayout) -> Unit) {
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, ComponentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val touchMode = activity.window.decorView.isInTouchMode
        try {
            instrumentation.setInTouchMode(false)
            lateinit var host: FrameLayout
            runOnDeviceMain {
                host = FrameLayout(activity)
                activity.setContentView(host)
            }
            await("Activity must be focused and measured") { host.hasWindowFocus() && host.height > 0 }
            test(activity, host)
        } finally {
            try { runOnDeviceMain { activity.finish() } }
            finally { instrumentation.setInTouchMode(touchMode) }
        }
    }

    @Test fun dropdownRestoresThePriorLeafOrItsAnchorWhenANestedBoundaryNowBlocksEntry() = mounted { activity, host ->
        lateinit var group: FrameLayout
        lateinit var leaf: Button
        lateinit var anchor: View
        var popup: NativeSettingsDropdownWindow? = null
        var hostPolicy = 0
        var accessibilityPolicy = 0
        val model = NativeSettingsDropdownModel(listOf("a", "b"), listOf("First", "Second"), 0)
        val item = NativeItem("choice", "Choice", "First", kind = "settings-dropdown", dropdown = model)
        val dispatches = mutableListOf<String>()
        lateinit var open: () -> Unit
        runOnDeviceMain {
            hostPolicy = host.descendantFocusability
            accessibilityPolicy = host.importantForAccessibility
            val style = ChoiceStyle(activity, android.R.attr.isLightTheme)
            val face = settingsDropdownRow(activity, style)
            anchor = face
            face.bindSettingsAnchor(item)
            // A default traversal can land elsewhere; restoring the anchor must be explicit.
            val other = Button(activity).apply { text = "Other action" }
            host.addView(other, FrameLayout.LayoutParams(-2, style.dp(48), Gravity.BOTTOM))
            host.addView(face, FrameLayout.LayoutParams(-1, style.dp(72), Gravity.CENTER))
            group = FrameLayout(activity).also { host.addView(it, FrameLayout.LayoutParams(-1, style.dp(48))) }
            leaf = Button(activity).also { group.addView(it); it.text = "Prior focus" }
            val content = activity.findViewById<FrameLayout>(android.R.id.content)
            open = {
                popup = NativeSettingsDropdownWindow(face, style, content, item, { dispatches.add(it) }) {}
                checkNotNull(popup).show()
            }
        }
        await("Settings anchor was not laid out") { anchor.isLaidOut && leaf.isLaidOut }
        try {
            for (blockedOnReturn in listOf(false, true)) {
                runOnDeviceMain {
                    assertTrue(leaf.requestFocus())
                    open()
                    assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, host.descendantFocusability)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, host.importantForAccessibility)
                    assertFalse(leaf.requestFocus())
                    if (blockedOnReturn) group.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    checkNotNull(popup).close()
                    assertEquals(accessibilityPolicy, host.importantForAccessibility)
                    assertEquals(hostPolicy, host.descendantFocusability)
                    if (blockedOnReturn) {
                        assertFalse(leaf.requestFocus())
                        assertSame(anchor, host.findFocus())
                    } else {
                        assertSame(leaf, host.findFocus())
                    }
                    assertTrue(dispatches.isEmpty())
                }
            }
        } finally {
            runOnDeviceMain { popup?.close() }
        }
    }

    private fun menu(test: (ScrollView, Button, Button, Button) -> Unit) = mounted { activity, host ->
        lateinit var anchor: Button
        lateinit var popup: NativeAnchoredMenu
        val callbacks = mutableListOf<String>()
        runOnDeviceMain {
            popup = NativeAnchoredMenu(activity)
            anchor = Button(activity).apply { text = "Recording" }
            host.addView(anchor, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        try {
            await("Recording anchor was not laid out") { anchor.isLaidOut }
            runOnDeviceMain {
                val items = listOf("first", "middle", "last").map { NativeItem(it, it) }
                assertTrue(popup.show(anchor, null, NativeAnchoredMenuModel("recording", items),
                    false, { true }, { callbacks.add(it) }))
            }
            await("Menu failed to acquire window focus") { popup.panel?.let { it.isLaidOut && it.hasWindowFocus() } == true }
            runOnDeviceMain {
                val panel = requireNotNull(popup.panel)
                test(panel, requireNotNull(panel.findViewWithTag("first")), requireNotNull(panel.findViewWithTag("middle")),
                    requireNotNull(panel.findViewWithTag("last")))
                assertTrue(callbacks.isEmpty())
            }
        } finally {
            runOnDeviceMain { popup.close() }
        }
    }

    @Test fun menuUsesPreviousRectangleThenRetriesEntryFromTheSameDirectionalEdge() = menu { panel, first, middle, last ->
        fun park() {
            val policy = panel.descendantFocusability
            panel.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            try {
                panel.isFocusableInTouchMode = true
                assertTrue(panel.requestFocus())
                assertTrue(panel.isFocused)
            } finally { panel.descendantFocusability = policy }
        }
        park()
        val rect = Rect().also(first::getDrawingRect)
        panel.offsetDescendantRectToMyCoords(first, rect)
        assertTrue(panel.requestFocus(View.FOCUS_DOWN, rect))
        assertSame(middle, panel.findFocus())

        park()
        rect.set(0, panel.height + 100, 1, panel.height + 101)
        assertNull(FocusFinder.getInstance().findNextFocusFromRect(panel, rect, View.FOCUS_DOWN))
        assertTrue(panel.requestFocus(View.FOCUS_DOWN, rect))
        assertSame(first, panel.findFocus())

        park()
        rect.set(0, -101, 1, -100)
        assertNull(FocusFinder.getInstance().findNextFocusFromRect(panel, rect, View.FOCUS_UP))
        assertTrue(panel.requestFocus(View.FOCUS_UP, rect))
        assertSame(last, panel.findFocus())
    }

    @Test fun menuTabWrapsBothWaysButVerticalArrowsStayAtTheBoundary() = menu { panel, first, middle, last ->
        fun press(code: Int, shift: Boolean = false) {
            val down = SystemClock.uptimeMillis()
            val event = KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0,
                if (shift) KeyEvent.META_SHIFT_ON else 0)
            assertTrue(panel.dispatchKeyEvent(event))
            assertTrue(panel.dispatchKeyEvent(KeyEvent.changeAction(event, KeyEvent.ACTION_UP)))
        }
        assertTrue(last.requestFocus())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertSame(last, panel.findFocus())
        press(KeyEvent.KEYCODE_TAB)
        assertSame(first, panel.findFocus())
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertSame(first, panel.findFocus())
        press(KeyEvent.KEYCODE_TAB, shift = true)
        assertSame(last, panel.findFocus())
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertSame(middle, panel.findFocus())
    }
}

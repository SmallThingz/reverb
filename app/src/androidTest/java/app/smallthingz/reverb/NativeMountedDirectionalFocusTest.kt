package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownWindow
import app.smallthingz.nativecomponents.reverb.bindSettingsAnchor
import app.smallthingz.nativecomponents.reverb.settingsDropdownRow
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

    @Test fun trimUsesPhysicalArrowsLogicalTabAndSeparateNarrowTouchTargets() = mounted { activity, host ->
        // Admission conditions, not a silent skip or mutation of the device configuration.
        runOnDeviceMain {
            assertEquals("This directional fixture requires fontScale=1", 1f,
                activity.resources.configuration.fontScale, .001f)
        }
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density + .5f).toInt()
        runOnDeviceMain { assertTrue("The host must admit the horizontal positive control", host.width >= dp(257)) }
        val cancelId = "r.7.cancel"
        val saveId = "r.7.save"
        val controls = listOf(
            NativeItem("r.name", "Recording", kind = "heading"),
            NativeItem("r.trim-heading", "Trim", kind = "heading"),
            NativeItem("r.trim-heading.interval", "0:02.0", kind = "text"),
            NativeItem("r.4.range", "Range", kind = "library-range"),
            NativeItem("r.4.range.position", "0:00.0", kind = "text"),
            NativeItem("r.4.range.duration", "0:02.0", kind = "text"),
            NativeItem("r.play", "Play", kind = "button", enabled = false),
            NativeItem("r.4.range.fine-seek", "Seek", kind = "fine-seek", enabled = false),
            NativeItem("r.start", "Start", "0.0", kind = "edit", enabled = false),
            NativeItem("r.end", "End", "2.0", kind = "edit", enabled = false),
            NativeItem("r.apply", "Apply", kind = "button", enabled = false),
            NativeItem(cancelId, "Cancel", kind = "library-trim-button"),
            NativeItem(saveId, "Save", kind = "library-trim-button"),
        )
        val catalog = app.smallthingz.nativecomponents.reverb.NativeLibraryWindow(1,
            listOf(app.smallthingz.nativecomponents.reverb.NativeLibrarySlot("r.open", "library-recording")),
            0, 1, controls.associate { it.id to 0 }, { _, _, _ -> })
        val page = NativePage("Library", controls, libraryWindow = catalog)
        val calls = mutableListOf<String>()
        lateinit var body: FrameLayout
        var window: NativeReverbWindow? = null
        fun button(id: String): Button = requireNotNull(body.findViewWithTag<Button>(id))
        fun focus(button: Button) {
            instrumentation.setInTouchMode(false)
            runOnDeviceMain { assertTrue(button.requestFocus()) }
            await("Trim action did not gain focus") { button.isFocused }
        }
        fun press(code: Int, shift: Boolean = false) {
            if (!shift) instrumentation.sendKeyDownUpSync(code) else {
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, KeyEvent.META_SHIFT_ON)
                instrumentation.sendKeySync(down)
                instrumentation.sendKeySync(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
            instrumentation.waitForIdleSync()
        }
        fun tap(x: Float, y: Float) {
            instrumentation.setInTouchMode(true)
            val now = SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val e = android.view.MotionEvent.obtain(now, now + if (action == android.view.MotionEvent.ACTION_DOWN) 0 else 8,
                    action, x, y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
                try { instrumentation.sendPointerSync(e) } finally { e.recycle() }
            }
            instrumentation.waitForIdleSync()
        }
        try {
            runOnDeviceMain {
                body = FrameLayout(activity)
                host.addView(body, FrameLayout.LayoutParams(dp(257), -1, Gravity.LEFT or Gravity.TOP))
                val current = NativeReverbWindow(activity, body, NativeBlobBinding(activity)) { id, _ -> calls.add(id) }
                window = current
                current.setStarted(true)
                current.present("library", page)
            }
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            val rtl = direction == View.LAYOUT_DIRECTION_RTL
            for ((width, stacked) in listOf(257 to false, 145 to true)) {
                runOnDeviceMain {
                    body.layoutDirection = direction
                    body.layoutParams = (body.layoutParams as FrameLayout.LayoutParams).apply { this.width = dp(width) }
                    body.requestLayout()
                    checkNotNull(window).present("library", page)
                }
                await("Trim pair did not complete the narrow RTL layout") {
                    val cancel = body.findViewWithTag<Button>(cancelId)
                    val save = body.findViewWithTag<Button>(saveId)
                    body.width == dp(width) && cancel?.isLaidOut == true && save?.isLaidOut == true &&
                        !cancel.isLayoutRequested && !save.isLayoutRequested
                }
                lateinit var cancel: Button
                lateinit var save: Button
                runOnDeviceMain {
                    cancel = button(cancelId)
                    save = button(saveId)
                    assertSame(cancel.parent, save.parent)
                    assertTrue(cancel.isEnabled && save.isEnabled)
                    assertTrue(cancel.width >= dp(48) && cancel.height >= dp(48))
                    assertTrue(save.width >= dp(48) && save.height >= dp(48))
                    if (stacked) assertTrue(cancel.bottom < save.top) else {
                        assertEquals(cancel.top, save.top)
                        if (rtl) assertTrue("RTL Cancel must be physically right of Save", save.right < cancel.left)
                        else assertTrue("LTR Cancel must be physically left of Save", cancel.right < save.left)
                    }
                    calls.clear()
                }
                focus(cancel)
                press(if (stacked) KeyEvent.KEYCODE_DPAD_DOWN else if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
                await("Physical direction did not select Save") { save.isFocused }
                press(if (stacked) KeyEvent.KEYCODE_DPAD_UP else if (rtl) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                await("Opposite physical direction did not select Cancel") { cancel.isFocused }
                if (stacked) {
                    press(KeyEvent.KEYCODE_DPAD_LEFT)
                    runOnDeviceMain { assertFalse("Left must not mean next vertical action", save.isFocused) }
                    focus(cancel)
                    press(KeyEvent.KEYCODE_DPAD_RIGHT)
                    runOnDeviceMain { assertFalse("Right must not mean next vertical action", save.isFocused) }
                    focus(cancel)
                }
                press(KeyEvent.KEYCODE_TAB)
                await("Forward Tab must retain logical Cancel then Save order") { save.isFocused }
                press(KeyEvent.KEYCODE_TAB, shift = true)
                await("Backward Tab must return to Cancel") { cancel.isFocused }
                runOnDeviceMain { assertTrue("Navigation must not activate either action", calls.isEmpty()) }

                // Device-dispatched coordinates, not performClick or direct leaf dispatch.
                for ((leaf, id) in listOf(cancel to cancelId, save to saveId)) {
                    runOnDeviceMain { leaf.requestRectangleOnScreen(Rect(0, 0, leaf.width, leaf.height), true) }
                    val visible = Rect()
                    await("Trim touch target must be wholly visible") {
                        leaf.getGlobalVisibleRect(visible) && visible.width() == leaf.width && visible.height() == leaf.height
                    }
                    val hit = Rect()
                    runOnDeviceMain {
                        val location = IntArray(2)
                        leaf.getLocationOnScreen(location)
                        hit.set(location[0], location[1], location[0] + leaf.width, location[1] + leaf.height)
                        calls.clear()
                    }
                    for (x in listOf(hit.left + 1f, hit.exactCenterX(), hit.right - 1f)) tap(x, hit.exactCenterY())
                    runOnDeviceMain { assertEquals(listOf(id, id, id), calls) }
                }
                val first = Rect()
                val second = Rect()
                runOnDeviceMain {
                    fun screenRect(leaf: Button, out: Rect) {
                        assertTrue(leaf.getGlobalVisibleRect(out))
                        assertEquals(leaf.width, out.width())
                        assertEquals(leaf.height, out.height())
                        val xy = IntArray(2)
                        leaf.getLocationOnScreen(xy)
                        out.set(xy[0], xy[1], xy[0] + leaf.width, xy[1] + leaf.height)
                    }
                    screenRect(cancel, first)
                    screenRect(save, second)
                    calls.clear()
                }
                val x = if (stacked) first.exactCenterX() else if (rtl) (second.right + first.left) * .5f else (first.right + second.left) * .5f
                val y = if (stacked) (first.bottom + second.top) * .5f else first.exactCenterY()
                tap(x, y)
                runOnDeviceMain { assertFalse("The gap cannot activate a trim action", calls.any { it == cancelId || it == saveId }) }
            }
            }
        } finally { runOnDeviceMain { window?.close() } }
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
                popup = NativeSettingsDropdownWindow(face, style, content, item,
                    R.string.native_dropdown_previous_option, R.string.native_dropdown_next_option, { dispatches.add(it) }) {}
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

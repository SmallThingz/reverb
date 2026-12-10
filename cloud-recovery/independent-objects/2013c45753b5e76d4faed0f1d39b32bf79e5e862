package app.smallthingz.reverb.nativeui

import android.graphics.Rect
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.NativeDropdownDeviceFixture
import app.smallthingz.reverb.R
import app.smallthingz.reverb.RetentionMode
import app.smallthingz.reverb.runOnDeviceMain
import app.smallthingz.reverb.withNativeDropdownDevice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsRetentionValueAccessibilityTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val decimal = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL

    private fun NativeDropdownDeviceFixture.editor(id: String): EditText =
        requireNotNull(surface.findViewWithTag<EditText>(id)) { "Missing mounted Settings editor $id" }

    private fun NativeDropdownDeviceFixture.mode(mode: RetentionMode) {
        await("Settings retention controls") { screen.page().items.any { it.id == "option.mode.$mode" && it.enabled } }
        runOnDeviceMain { screen.action("option.mode.$mode", "") }
        val id = if (mode == RetentionMode.TIME) "time.one" else "size.one"
        await("mounted $id") { surface.findViewWithTag<EditText>(id)?.isAttachedToWindow == true }
    }

    @Test fun modeSwitchRestoresEachDraftSelectionAndRejectsAnOldKeyboardBatch() = withNativeDropdownDevice {
        mode(RetentionMode.SIZE)
        runOnDeviceMain {
            screen.action("size.one", "384.5")
            editor("size.one").setSelection(0)
        }
        mode(RetentionMode.TIME)
        runOnDeviceMain { screen.action("time.one", "1:23") }
        val timeInput = onMain {
            val field = editor("time.one")
            assertTrue(field.requestFocus())
            requireNotNull(field.onCreateInputConnection(EditorInfo())).also {
                assertTrue(it.setSelection(1, 2))
                assertTrue(it.setComposingRegion(0, 1))
                assertTrue(it.beginBatchEdit())
                assertTrue(it.commitText("late keyboard edit", 1))
            }
        }
        mode(RetentionMode.SIZE)
        runOnDeviceMain {
            val field = editor("size.one")
            assertEquals("384.5", field.text.toString())
            assertEquals(0, field.selectionStart)
            assertFalse(timeInput.endBatchEdit())
            assertFalse(timeInput.commitText("stale", 1))
            assertTrue(field.requestFocus())
            val attrs = EditorInfo()
            val connection = requireNotNull(field.onCreateInputConnection(attrs))
            assertEquals(decimal, attrs.inputType)
            assertTrue(connection.setSelection(3, 5))
        }
        mode(RetentionMode.TIME)
        runOnDeviceMain {
            val field = editor("time.one")
            assertEquals("1:23", field.text.toString())
            assertEquals(1, field.selectionStart)
            assertEquals(2, field.selectionEnd)
            assertEquals(0, BaseInputConnection.getComposingSpanStart(field.editableText))
            assertEquals(1, BaseInputConnection.getComposingSpanEnd(field.editableText))
        }
        mode(RetentionMode.SIZE)
        runOnDeviceMain {
            val field = editor("size.one")
            assertEquals("384.5", field.text.toString())
            assertEquals(3, field.selectionStart)
            assertEquals(5, field.selectionEnd)
            assertEquals(-1, BaseInputConnection.getComposingSpanStart(field.editableText))
        }
    }

    @Test fun sizeEditorsPublishIndependentDecimalDrafts() = withNativeDropdownDevice {
        mode(RetentionMode.SIZE)
        runOnDeviceMain {
            screen.action("size.one", "512")
            screen.action("size.loop", "512")
            val one = editor("size.one")
            one.editableText.replace(0, one.length(), "384.5")
            assertEquals("384.5", item("size.one").value)
            assertEquals("512", item("size.loop").value)
            val loop = editor("size.loop")
            loop.editableText.replace(0, loop.length(), "256.25")
            assertEquals("384.5", item("size.one").value)
            assertEquals("256.25", item("size.loop").value)
        }
    }

    @Test fun sizeEditorsExposeTheirOwnLabelAndKeepNativeDecimalEditing() = withNativeDropdownDevice {
        mode(RetentionMode.SIZE)
        runOnDeviceMain {
            editor("size.loop").id = android.R.id.edit
            screen.action("size.one", "512")
            screen.action("size.loop", "512")
            assertEquals(android.R.id.edit, editor("size.loop").id)
            assertNotEquals(editor("size.loop").id, editor("size.one").id)
        }
        assertLabeledDecimalEditor("size.one", activity.getString(R.string.buffer_one_shot))
        assertLabeledDecimalEditor("size.loop", activity.getString(R.string.retention_loop_label))
    }

    private fun NativeDropdownDeviceFixture.assertLabeledDecimalEditor(id: String, label: String) {
        runOnDeviceMain {
            val field = editor(id)
            assertTrue(field.requestFocus())
            field.requestRectangleOnScreen(Rect(0, 0, field.width, field.height), true)
            val attrs = EditorInfo()
            requireNotNull(field.onCreateInputConnection(attrs))
            assertEquals(decimal, attrs.inputType)
            assertEquals(EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_FULLSCREEN, attrs.imeOptions)
        }
        instrumentation.waitForIdleSync()
        val root = requireNotNull(instrumentation.uiAutomation.rootInActiveWindow)
        try {
            val field = requireNotNull(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
            try {
                assertEquals(EditText::class.java.name, field.className.toString())
                assertEquals("512", field.text.toString())
                assertTrue(field.isEditable)
                assertTrue(field.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT })
                val heading = requireNotNull(field.labeledBy) { "$label editor must refer to its visible heading" }
                try {
                    assertTrue(heading.isVisibleToUser)
                    assertEquals(label, heading.text.toString())
                    assertNotEquals(field, heading)
                    val target = heading.labelFor
                    try { assertEquals("$label heading must refer back to its editor", field, target) }
                    finally { target?.recycle() }
                } finally { heading.recycle() }
            } finally { field.recycle() }
        } finally { root.recycle() }
    }

    private fun <T : Any> onMain(read: () -> T): T {
        var result: T? = null
        runOnDeviceMain { result = read() }
        return requireNotNull(result)
    }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    @Test fun retainedEditorAndReadoutInheritWindowTypographyAndKeepExplicitValueMetrics() = withNativeDropdownDevice {
        mode(RetentionMode.SIZE)
        val field = onMain {
            screen.action("size.one", "512")
            editor("size.one")
        }
        val theme = onMain { field.context.theme }
        val original = onMain { field.resources.newTheme().apply { setTo(theme) } }
        val testContext = instrumentation.context
        fun applyTheme(style: String, family: String) {
            runOnDeviceMain {
                val overlay = testContext.resources.newTheme().apply {
                    setTo(original)
                    applyStyle(testContext.resources.getIdentifier(style, "style", testContext.packageName)
                        .also { assertNotEquals(0, it) }, true)
                }
                theme.setTo(overlay)
                val attributes = theme.obtainStyledAttributes(intArrayOf(android.R.attr.fontFamily, android.R.attr.textSize))
                try {
                    assertEquals("Mounted window font override", family, attributes.getString(0))
                    assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 42f, field.resources.displayMetrics),
                        attributes.getDimension(1, 0f), .01f)
                } finally { attributes.recycle() }
                presentation = { page -> page.copy(title = page.title + style, items = page.items.map {
                    if (it.id == "size.one") it.copy(label = "iii") else it
                }) }
                invalidate()
            }
            instrumentation.waitForIdleSync()
        }
        fun mountedHeading(): View = surface.descendants().single { view ->
            view !== field && view.labelFor != View.NO_ID && view.labelFor == field.id
        }
        try {
            applyTheme("RetentionValueProbe", "sans-serif")
            val heading = onMain { mountedHeading() }
            val width = onMain { heading.measuredWidth }
            val before = onMain { field.paint.measureText("iii") }
            applyTheme("RetentionValueProbe.Monospace", "monospace")
            runOnDeviceMain {
                assertSame(field, editor("size.one"))
                assertSame(heading, mountedHeading())
                assertTrue(heading.measuredWidth > width)
                assertTrue(field.paint.measureText("iii") > before)
                assertEquals(field.paint.measureText("WWW"), field.paint.measureText("iii"), .01f)
                val expected = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 42f, field.resources.displayMetrics)
                assertEquals(expected, field.textSize, .01f)
                assertEquals("512", item("size.one").value)
                assertFalse(actions.any { it.first == "size.one" })
            }
            assertLabeledDecimalEditor("size.one", "iii")
        } finally {
            runOnDeviceMain { theme.setTo(original) }
        }
    }
}

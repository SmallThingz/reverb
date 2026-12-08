package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.reverbTypography

import android.app.Application
import android.content.ContextWrapper
import android.content.res.Resources
import android.widget.EditText
import org.robolectric.RuntimeEnvironment
import app.smallthingz.reverb.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "mdpi")
class SettingsEditorAppearanceBindingTest {
    private val accent = 0xff335577.toInt()

    private class Fixture {
        val app: Application = RuntimeEnvironment.getApplication()
        val reads = mutableListOf<Int>()
        var width: Float? = null
        var alpha: Int? = null
        val port = reverbTypography
        val res = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getDimension(id: Int): Float {
                if (id != R.dimen.native_editor_cursor_width) return super.getDimension(id)
                reads += id
                return width ?: super.getDimension(id)
            }
            override fun getInteger(id: Int): Int {
                if (id != R.integer.native_editor_selection_alpha) return super.getInteger(id)
                reads += id
                return alpha ?: super.getInteger(id)
            }
        }
        val editor = EditText(object : ContextWrapper(app) {
            override fun getResources(): Resources = res
        }).apply { setText("08"); setSelection(1) }
        fun bind(color: Int) {
            reads.clear()
            port.bindSettingsEditor(editor, color)
            assertEquals(listOf(R.dimen.native_editor_cursor_width, R.integer.native_editor_selection_alpha), reads)
        }
    }

    @Test @Config(sdk = [28])
    fun preQReadsBothResourcesAndUpdatesOnlySelectionAppearance() = Fixture().run {
        val buffer = editor.text
        alpha = 0x80
        bind(accent)
        assertEquals(0x80335577.toInt(), editor.highlightColor)
        assertSame(buffer, editor.text)
        assertEquals("08", buffer.toString())
        assertEquals(1, editor.selectionStart)
    }

    @Test @Config(sdk = [29, 35])
    fun currentEditorResourcesAndOwnedCursorGovernReuse() = Fixture().run {
        val buffer = editor.text
        bind(accent)
        assertEquals(2, editor.textCursorDrawable!!.intrinsicWidth)
        assertEquals(0x66335577, editor.highlightColor)
        val first = editor.textCursorDrawable
        width = 5.75f
        alpha = 0x80
        bind(accent)
        val wide = editor.textCursorDrawable
        assertNotSame(first, wide)
        assertEquals(5, wide!!.intrinsicWidth)
        assertEquals(0x80335577.toInt(), editor.highlightColor)
        width = 5.125f
        alpha = 0x44
        bind(accent)
        assertSame(wide, editor.textCursorDrawable)
        assertEquals(0x44335577, editor.highlightColor)
        bind(accent + 1)
        assertNotSame(wide, editor.textCursorDrawable)
        val foreign = android.graphics.drawable.GradientDrawable().apply { setSize(5, -1) }
        editor.textCursorDrawable = foreign
        bind(accent + 1)
        assertNotSame(foreign, editor.textCursorDrawable)
        width = 0.5f
        bind(accent)
        assertEquals(1, editor.textCursorDrawable!!.intrinsicWidth)
        assertSame(buffer, editor.text)
        assertEquals("08", buffer.toString())
        assertEquals(1, editor.selectionStart)
    }
}

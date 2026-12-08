package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.reverbTypography

import android.app.Application
import android.graphics.Paint
import android.text.Selection
import android.text.Spannable
import android.text.Spanned
import android.text.style.LineHeightSpan
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.nativecomponents.reverb.RendererBridge
import app.smallthingz.nativecomponents.reverb.ReverbWindowBindings
import app.smallthingz.nativecomponents.reverb.SwitchBinding
import app.smallthingz.nativecomponents.reverb.TextViewTypography
import app.smallthingz.nativecomponents.reverb.TypographyJni
import app.smallthingz.reverb.ReverbAndroidRuntime
import app.smallthingz.reverb.R
import app.smallthingz.reverb.clearanceDialResources
import app.smallthingz.reverb.reverbButtonPresentation
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class ReverbTextStyleTest {
    // The old Java Role tuples are the golden. Only their original scalar
    // conversion is shared; don't derive the expected words from the new recipe.
    private data class OldRole(val size: Float, val height: Float, val weight: Int,
                               val tracking: Float, val family: Int, val centered: Boolean)
    private val roles = listOf(
        OldRole(24f,32f,400,0f,1,true), OldRole(22f,28f,700,0f,0,false),
        OldRole(16f,24f,500,0f,0,false), OldRole(14f,20f,500,.1f,1,true),
        OldRole(16f,24f,400,0f,0,false), OldRole(14f,20f,400,0f,0,false),
        OldRole(12f,16f,400,0f,2,false), OldRole(14f,20f,600,.1f,0,false),
        OldRole(14f,20f,600,.1f,1,true),
    )
    private fun oldWords(r: OldRole, density: Float, scale: Float): IntArray {
        fun px(sp: Float) = TypographyJni.convert(sp, density, scale, false)
        val size = px(r.size)
        val height = if (scale > 1.05f)
            r.height / TypographyJni.convert(size, density, scale, true) * size
        else px(r.height)
        val tracking = if (size == 0f) 0f else px(r.tracking) / size
        return intArrayOf(size.toRawBits(), tracking.toRawBits(), Math.ceil(height.toDouble()).toInt(),
            r.weight or (r.family shl 10) or (if (r.centered) 4096 else 8192))
    }

    @Test
    fun packedStylesMatchOriginalScalingAndOrderedHundredthsCache() {
        ReverbAndroidRuntime.ensureLoaded()
        val scales = listOf(1f, 1.05f, Math.nextUp(1.05f), 1.3f, 2f, 1.374f, 1.378f, 1.42f, 1.374f, 0f)
        data class Case(val token: Int, val density: Float, val scale: Float)
        val cases = scales.flatMap { scale ->
            listOf(1f, 2.625f, 0f).flatMap { density -> roles.indices.map { Case(it+1, density, scale) } }
        }
        // Separate JVM threads get separate native FontScaleFactory TLS, so the
        // original scalar control and batch face the same first-resolution history.
        fun <T> fresh(get: () -> T): T {
            val task = FutureTask<T> { get() }
            Thread(task).start()
            return task.get(8, TimeUnit.SECONDS)
        }
        val expected = fresh { cases.map { c -> oldWords(roles[c.token-1], c.density, c.scale) } }
        val actual = fresh { cases.map { c ->
            IntArray(4).also { words ->
                assertEquals(c.token, TypographyJni.resolve(c.token, null, c.density, c.scale, 0, words))
            }
        } }
        for (i in cases.indices) assertArrayEquals(cases[i].toString(), expected[i], actual[i])
    }

    @Test
    fun kindAliasesAndOddUnknownStringsKeepTheOldDefaultAndWarmPacket() {
        ReverbAndroidRuntime.ensureLoaded()
        val aliases = mapOf("title" to 2, "heading" to 3, "choice" to 4, "text" to 6,
            "button" to 8, "library-recording" to 8, "library-trim-heading" to 8,
            "library-player-time" to 7, "library-trim-interval" to 7, "onboarding-footer" to 9,
            "\uD800" to 5, "button\u0000" to 5, "button".repeat(1024) to 5, "" to 5,
            "library-recording-selected" to 5)
        for ((kind, token) in aliases) {
            val words = IntArray(4) { -197 }
            assertEquals(token, TypographyJni.resolve(0, kind, 1f, 1f, 0, words))
            assertArrayEquals(oldWords(roles[token-1], 1f, 1f), words)
            val warm = IntArray(4) { -197 }
            assertEquals(token, TypographyJni.resolve(0, kind, 1f, 1f, token, warm))
            assertArrayEquals(IntArray(4) { -197 }, warm)
        }
    }

    @Test
    fun retainedHomeReadoutRestoresLineOrPixelMaximumWithoutOverwritingNewOwner() {
        ReverbAndroidRuntime.ensureLoaded()
        val app = RuntimeEnvironment.getApplication()
        val initial = android.content.res.Configuration(app.resources.configuration).apply { fontScale = 1f }
        val context = app.createConfigurationContext(initial)
        val view = TextView(context).apply { text = "00:42" }
        val port = reverbTypography

        fun measuredHeight(): Int {
            view.measure(android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED))
            return view.measuredHeight
        }

        view.maxLines = 4
        port.bindKind(view, "text")
        val ordinaryOneLine = measuredHeight()
        view.text = "00:42\n00:43"
        port.bindKind(view, "text")
        val ordinaryTwoLines = measuredHeight()
        assertTrue(ordinaryTwoLines > ordinaryOneLine)
        port.bindRole(view, 15)
        port.bindRole(view, 15)
        assertEquals(1, view.maxLines)
        val capped = measuredHeight()
        assertTrue(capped > 0)
        assertTrue(capped < ordinaryTwoLines)
        port.bindKind(view, "text")
        assertEquals(4, view.maxLines)
        assertEquals(-1, view.maxHeight)
        assertEquals(ordinaryTwoLines, measuredHeight())

        view.text = "00:42"
        view.maxHeight = 73
        port.bindRole(view, 16)
        assertEquals(1, view.maxLines)
        val originalSize = view.textSize
        val resources = context.resources
        try {
            @Suppress("DEPRECATION")
            resources.updateConfiguration(android.content.res.Configuration(initial).apply { fontScale = 1.5f },
                resources.displayMetrics)
            port.bindRole(view, 16)
            assertTrue(view.textSize > originalSize)
            assertEquals(1, view.maxLines)
            port.bindRole(view, 15)
            port.bindKind(view, "text")
            assertEquals(-1, view.maxLines)
            assertEquals(73, view.maxHeight)

            port.bindRole(view, 15)
            view.maxLines = 3
            port.bindKind(view, "text")
            assertEquals(3, view.maxLines)
            assertEquals(-1, view.maxHeight)
        } finally {
            @Suppress("DEPRECATION")
            resources.updateConfiguration(initial, resources.displayMetrics)
        }
    }

    @Test
    fun oversizedUnknownKindRetainsCanonicalSpanButNotTheString() {
        ReverbAndroidRuntime.ensureLoaded()
        val app = RuntimeEnvironment.getApplication()
        val port = reverbTypography
        val view = TextView(app)
        view.text = "body"
        port.bindKind(view, "unknown")
        val retained = view.getTag(R.id.native_text_binding)
        fun span() = (view.text as Spanned).getSpans(0, view.text.length, LineHeightSpan::class.java).single()
        val original = span()
        val field = retained.javaClass.getDeclaredField("lastKind").apply { isAccessible = true }
        assertEquals("unknown", field.get(retained))
        port.bindKind(view, "unknown".repeat(4096))
        assertSame(retained, view.getTag(R.id.native_text_binding))
        assertSame(original, span())
        assertNull(field.get(retained))

        val firstBind = TextView(app)
        port.bindKind(firstBind, "unknown".repeat(4096))
        assertNull(field.get(firstBind.getTag(R.id.native_text_binding)))
    }

    @Test
    fun explicitOwnerTagIdsStayIndependentAndBadConstructorsReject() {
        ReverbAndroidRuntime.ensureLoaded()
        val binding = R.id.native_text_binding
        val timestamp = R.id.native_timestamp_measure
        fun port(bindingId: Int, timestampId: Int) = TextViewTypography(bindingId, timestampId,
            R.dimen.native_editor_cursor_width, R.integer.native_editor_selection_alpha)
        assertThrows(IllegalArgumentException::class.java) { port(0, timestamp) }
        assertThrows(IllegalArgumentException::class.java) { port(binding, binding) }
        assertThrows(IllegalArgumentException::class.java) { port(android.R.id.text1, timestamp) }
        assertThrows(IllegalArgumentException::class.java) {
            TextViewTypography(binding, timestamp, 0, R.integer.native_editor_selection_alpha)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TextViewTypography(binding, timestamp, R.dimen.native_editor_cursor_width, 0)
        }
        val first = port(binding, timestamp)
        val second = port(timestamp, binding)
        val context = RuntimeEnvironment.getApplication()
        val a = TextView(context)
        val b = TextView(context)
        first.bindRole(a, 6)
        second.bindRole(b, 7)
        assertNotNull(a.getTag(binding))
        assertNull(a.getTag(timestamp))
        assertNotNull(b.getTag(timestamp))
        assertNull(b.getTag(binding))
        val switches = SwitchBinding(R.string.switch_role, R.string.state_on, R.string.state_off)
        val missingTypography = assertThrows(NullPointerException::class.java) {
            ReverbWindowBindings(null, switches, clearanceDialResources, reverbButtonPresentation, R.id.native_settings_selectors)
        }
        assertTrue(missingTypography.message.orEmpty().contains("configured typography port is required"))
        val missingSwitch = assertThrows(NullPointerException::class.java) {
            ReverbWindowBindings(first, null, clearanceDialResources, reverbButtonPresentation, R.id.native_settings_selectors)
        }
        assertTrue(missingSwitch.message.orEmpty().contains("configured switch binding is required"))
        val missingClearance = assertThrows(NullPointerException::class.java) {
            ReverbWindowBindings(first, switches, null, reverbButtonPresentation, R.id.native_settings_selectors)
        }
        assertTrue(missingClearance.message.orEmpty().contains("Configured clearance resources are required"))
        val missingButtons = assertThrows(NullPointerException::class.java) {
            ReverbWindowBindings(first, switches, clearanceDialResources, null, R.id.native_settings_selectors)
        }
        assertTrue(missingButtons.message.orEmpty().contains("A configured button presentation is required"))
        val frame = FrameLayout(context)
        val rejected = assertThrows(RuntimeException::class.java) {
            RendererBridge.openConfigured(Any(), frame, frame, frame, javaClass.classLoader, null)
        }
        assertTrue(rejected.message.orEmpty().contains("Configured window bindings are required"))
        assertEquals(0, frame.childCount)
    }

    @Test
    fun warmAliasAndRealTimestampRefreshRepairOnlyOwnedSpan() {
        ReverbAndroidRuntime.ensureLoaded()
        val port = reverbTypography
        val context = RuntimeEnvironment.getApplication()
        val editor = EditText(context)
        editor.setText("abcd", TextView.BufferType.EDITABLE)
        val edit = editor.text
        val composing = Any()
        edit.setSpan(composing, 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE or Spanned.SPAN_COMPOSING)
        Selection.setSelection(edit, 3, 1)
        fun span(view: TextView): LineHeightSpan =
            (view.text as Spanned).getSpans(0, view.text.length, LineHeightSpan::class.java).single()
        port.bindKind(editor, "button")
        val leading = span(editor)
        port.bindKind(editor, "library-recording")
        assertSame(leading, span(editor))
        port.bindKind(editor, "heading")
        assertSame(edit, editor.text)
        assertEquals(0, edit.getSpanStart(composing))
        assertEquals(2, edit.getSpanEnd(composing))
        assertEquals(3, Selection.getSelectionStart(edit))
        assertEquals(1, Selection.getSelectionEnd(edit))
        assertEquals(-1, edit.getSpanStart(leading))

        val readout = TextView(context)
        readout.text = "0:00"
        port.bindKind(readout, "library-player-time")
        val same = span(readout)
        readout.text = "2:34:56"
        reverbTypography.refreshPlayerTimestamp(readout)
        assertSame(same, span(readout))
        assertEquals(readout.text.length, (readout.text as Spannable).getSpanEnd(same))
        port.bindKind(readout, "text")
        readout.text = "Other"
        reverbTypography.refreshPlayerTimestamp(readout)
        assertEquals("Other", readout.text.toString())
        val plain = readout.text as? Spanned
        assertEquals(0, plain?.let { it.getSpans(0, it.length, LineHeightSpan::class.java).size } ?: 0)
    }

    @Test
    fun proportionalLeadingKeepsOuterMetricsWhileChangingInteriorBaselines() {
        assertEquals(
            listOf(-13, -18, 6, 4),
            leading(24f, false, true),
        )
    }

    @Test
    fun centeredLeadingUsesCeilingForFractionalPhysicalHeight() {
        assertEquals(
            listOf(-17, -17, 8, 8),
            leading(24.01f, true, false),
        )
    }

    @Test
    fun fixedTrimmedHeightRetainsFirstAndLastGlyphExtentsWhenRequestedHeightIsSmaller() {
        assertEquals(
            listOf(-13, -9, 1, 4),
            leading(10f, true, true),
        )
    }
    private fun leading(height: Float, centered: Boolean, trim: Boolean): List<Int> {
        val ctor = TextViewTypography::class.java.declaredClasses.single { it.simpleName == "Leading" }
            .getDeclaredConstructor(Int::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!,
                Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
        val span = ctor.newInstance(Math.ceil(height.toDouble()).toInt(), centered, trim) as LineHeightSpan
        val lines = (0..2).map { index ->
            Paint.FontMetricsInt().apply {
                ascent = -13
                descent = 4
                span.chooseHeight("abc", index, index + 1, 0, 0, this)
            }
        }
        return listOf(lines.first().ascent, lines[1].ascent, lines[1].descent, lines.last().descent)
    }
}

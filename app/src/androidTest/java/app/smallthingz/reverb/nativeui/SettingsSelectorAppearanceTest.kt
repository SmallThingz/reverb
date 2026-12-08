package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeSettingsSelectorRecipe
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.reverb.*
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The released renderer's independent pixel and alternate-recipe oracles live in testReliability. */
@RunWith(AndroidJUnit4::class)
class SettingsSelectorAppearanceTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun NativeDropdownDeviceFixture.row(id: String): TextView {
        // Looking up a mounted row must not republish the Settings form and replace action handlers.
        val resource = when {
            id == "audio.title" -> R.string.recording_settings_title
            id == "theme" -> R.string.native_theme_title
            id == "choice.mode" -> R.string.retention_mode_title
            id.startsWith("option.theme.") -> settingsThemeLabel(AppThemeMode.valueOf(id.substringAfterLast('.')))
            id.startsWith("option.mode.") -> settingsRetentionLabel(RetentionMode.valueOf(id.substringAfterLast('.')))
            else -> error("Unknown selector row $id")
        }
        val label = activity.getString(resource)
        return descendants(surface).filterIsInstance<TextView>().single {
            it.text.toString() == label && (if (id.startsWith("option.")) it is CheckedTextView else it.isAccessibilityHeading)
        }
    }

    private fun NativeDropdownDeviceFixture.bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
        surface.offsetDescendantRectToMyCoords(view, this)
    }

    private fun NativeDropdownDeviceFixture.paintedSurfaceContaining(controls: List<View>): Rect {
        val capsule = controls.first().parent as? FrameLayout
        if (capsule != null && (capsule.tag == "theme.capsule" || capsule.tag == "choice.mode.capsule")) {
            assertTrue(controls.all { it.parent === capsule })
            return bounds(capsule)
        }
        val children = controls.map { bounds(it) }
        return descendants(surface).filterIsInstance<FrameLayout>()
            .filter { it.background != null && it.childCount == 0 }
            .map { bounds(it) }.filter { outer -> children.all { outer.contains(it) } }
            .minByOrNull { it.width().toLong() * it.height() }
            ?: throw AssertionError("No painted selector surface contains the complete option row")
    }

    private fun NativeDropdownDeviceFixture.dp(value: Int) = (surface.resources.displayMetrics.density * value).roundToInt()

    private fun NativeDropdownDeviceFixture.width(widthDp: Int) {
        runOnDeviceMain {
            surface.layoutParams = surface.layoutParams.apply { width = dp(widthDp) }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        await("Settings width of ${widthDp}dp") { surface.width == dp(widthDp) }
    }

    private fun exercise(
        geometry: NativeSettingsGeometry = NativeSettingsGeometry(),
        test: NativeDropdownDeviceFixture.() -> Unit,
    ) = withNativeDropdownDevice(geometry) {
        await("published and measured Theme choices") {
            descendants(surface).filterIsInstance<CheckedTextView>().any {
                it.text.toString() == activity.getString(R.string.native_theme_light) && it.height > 0 && it.hasWindowFocus()
            }
        }
        test()
    }

    // Change resources only in the instrumented process; restore even on assertion failure.
    @Suppress("DEPRECATION")
    private fun NativeDropdownDeviceFixture.configured(locale: Locale, scale: Float, block: () -> Unit) {
        val resources = activity.resources
        val previous = Configuration(resources.configuration)
        val direction = surface.layoutDirection
        fun apply(configuration: Configuration, layoutDirection: Int) {
            runOnDeviceMain {
                resources.updateConfiguration(configuration, resources.displayMetrics)
                surface.layoutDirection = layoutDirection
                invalidate()
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
        val next = Configuration(previous).apply { setLocale(locale); fontScale = scale }
        try {
            apply(next, next.layoutDirection)
            block()
        } finally { apply(previous, direction) }
    }

    private fun NativeDropdownDeviceFixture.assertCapsule(choices: List<CheckedTextView>, radius: Int, fill: Int) {
        val capsule = choices.first().parent as FrameLayout
        assertTrue(choices.all { it.parent === capsule })
        val field = (capsule.background as LayerDrawable).getDrawable(0) as GradientDrawable
        assertEquals(fill, requireNotNull(field.color).defaultColor)
        assertEquals(dp(radius).toFloat(), field.cornerRadius, 0f)
        val bitmap = Bitmap.createBitmap(capsule.width, capsule.height, Bitmap.Config.ARGB_8888)
        try {
            capsule.background.draw(Canvas(bitmap))
            assertEquals(if (radius == 0) 255 else 0, Color.alpha(bitmap.getPixel(1, 1)))
        } finally { bitmap.recycle() }
        val selected = choices.single { it.isChecked }
        val indicator = (selected.background as RippleDrawable).getDrawable(0) as GradientDrawable
        assertEquals(dp(22).toFloat(), indicator.cornerRadius, 0f)
    }

    @Test fun themeTitleGutterChipHeightAndSelectedInkUseTheWindowPalette() = exercise {
        width(480)
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ar"))) configured(locale, 1f) {
            for (dark in listOf(false, true)) {
                runOnDeviceMain { renderer.setDark(dark) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                runOnDeviceMain {
                    val title = row("theme")
                    val choices = AppThemeMode.entries.map { row("option.theme.$it") as CheckedTextView }
                    val selected = choices.single { it.isChecked }
                    val titleBounds = bounds(title)
                    val rtl = surface.layoutDirection == View.LAYOUT_DIRECTION_RTL
                    assertEquals(dp(16), if (rtl) surface.width - titleBounds.right else titleBounds.left)
                    assertEquals(dp(19).toFloat(), title.textSize, 0.51f)
                    assertEquals(dp(26), title.lineHeight)
                    assertEquals(500, title.typeface.weight)
                    val capsule = paintedSurfaceContaining(choices)
                    assertEquals(dp(16), if (rtl) capsule.left else surface.width - capsule.right)
                    val gap = if (rtl) titleBounds.left - capsule.right else capsule.left - titleBounds.right
                    assertEquals(dp(16), gap)
                    assertTrue(kotlin.math.abs(titleBounds.centerY() - capsule.centerY()) <= 1)
                    assertEquals(surface.width - 3 * dp(16) - title.width, capsule.width())
                    assertEquals(dp(42), capsule.height())
                    assertEquals(dp(34), selected.height)
                    assertEquals(dp(4), bounds(selected).top - capsule.top)
                    assertEquals(dp(14).toFloat(), selected.textSize, 0.51f)
                    assertEquals(dp(20), selected.lineHeight)
                    assertEquals(dp(16), requireNotNull(selected.compoundDrawablesRelative[0]).bounds.width())
                    val field = if (dark) 0xff0e0e0e.toInt() else 0xfffcfcfc.toInt()
                    assertCapsule(choices, 30, field)
                    assertArrayEquals("Mounted theme selector", releasedMaterialStrip(field, if (dark) 128 else 51),
                        materialStrip((choices.first().parent as FrameLayout).background))
                    if (Build.VERSION.SDK_INT >= 34) {
                        val fill = activity.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
                        val ink = activity.getColor(if (dark) android.R.color.system_on_primary_dark else android.R.color.system_on_primary_light)
                        assertEquals(ink, selected.currentTextColor)
                        val bitmap = Bitmap.createBitmap(selected.width, selected.height, Bitmap.Config.ARGB_8888)
                        try {
                            selected.draw(Canvas(bitmap))
                            val pixels = IntArray(bitmap.width * bitmap.height)
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            assertTrue("Selected segment paints the resolved primary", fill in pixels)
                        } finally { bitmap.recycle() }
                    }
                    assertTrue(actions.isEmpty())
                }
            }
        }
    }

    @Test fun bothSettingsCallersKeepTheirMeasuredRecipeAndSelectionOnRebind() = exercise {
        width(480)
        lateinit var theme: CheckedTextView
        lateinit var size: CheckedTextView
        runOnDeviceMain {
            theme = row("option.theme.DARK") as CheckedTextView
            size = row("option.mode.SIZE") as CheckedTextView
            screen.action("option.theme.DARK", "")
            screen.action("option.mode.SIZE", "")
            invalidate()
        }
        await("measured size editors") { (surface.findViewWithTag<EditText>("size.one")?.width ?: 0) > 0 }
        runOnDeviceMain {
            assertSame(theme, row("option.theme.DARK"))
            assertSame(size, row("option.mode.SIZE"))
            assertTrue(theme.isChecked && size.isChecked)
            val capsule = paintedSurfaceContaining(listOf(row("option.mode.TIME"), size))
            assertEquals(dp(126), capsule.width())
            assertEquals(dp(42), capsule.height())
            assertEquals(surface.width - dp(16), capsule.right)
            val title = bounds(row("choice.mode"))
            assertEquals(dp(16), title.left)
            val editors = listOf("size.one", "size.loop").map { requireNotNull(surface.findViewWithTag<EditText>(it)) }
            val body = paintedSurfaceContaining(editors)
            assertEquals(dp(16), body.left)
            assertEquals(maxOf(capsule.bottom, title.bottom) + dp(14), body.top)
            assertEquals(surface.width - dp(16), body.right)
            assertEquals(dp(12) + dp(12), bounds(row("audio.title")).top - body.bottom)
            assertEquals(dp(34), size.height)
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun alternateAppearanceRestylesBothMountedSelectorsAndRejectsInactiveInput() {
        val color = 0xffd4e2ef.toInt()
        val recipe = NativeSettingsSelectorRecipe(
            surfaceRadiusDp = 0, insetDp = 8, chipHeightDp = 48, titleSp = 23, titleLineSp = 30,
            retentionGutterDp = 24, retentionWidthDp = 144, bodyGapDp = 18, trailingInsetDp = 15,
            fieldColor = color,
        )
        exercise(NativeSettingsGeometry(selectors = recipe)) {
            configured(Locale.ENGLISH, 1f) {
                width(480)
                lateinit var dark: CheckedTextView
                lateinit var size: CheckedTextView
                lateinit var heading: TextView
                runOnDeviceMain {
                    screen.action("option.theme.SYSTEM", "")
                    screen.action("option.mode.TIME", "")
                }
                await("alternate recipe fields placed") { (surface.findViewWithTag<EditText>("time.one")?.width ?: 0) > 0 }
                runOnDeviceMain {
                    heading = row("choice.mode")
                    dark = row("option.theme.DARK") as CheckedTextView
                    size = row("option.mode.SIZE") as CheckedTextView
                    val theme = AppThemeMode.entries.map { row("option.theme.$it") as CheckedTextView }
                    val retention = listOf(row("option.mode.TIME") as CheckedTextView, size)
                    for (choice in listOf(theme, retention)) {
                        assertCapsule(choice, 0, color)
                        val capsule = bounds(choice.first().parent as View)
                        assertEquals(dp(64), capsule.height())
                        assertEquals(dp(8), bounds(choice.first()).top - capsule.top)
                        assertTrue(choice.all { it.height == dp(48) })
                    }
                    for (title in listOf(row("theme"), heading)) {
                        assertEquals(dp(23).toFloat(), title.textSize, 0.51f)
                        assertEquals(dp(30), title.lineHeight)
                        assertEquals(500, title.typeface.weight)
                    }
                    val themeCapsule = paintedSurfaceContaining(theme)
                    assertEquals(dp(16), bounds(row("theme")).left)
                    assertEquals(surface.width - dp(16), themeCapsule.right)
                    val retCapsule = paintedSurfaceContaining(retention)
                    assertEquals(dp(24), bounds(heading).left)
                    assertEquals(surface.width - dp(24), retCapsule.right)
                    assertEquals(dp(144), retCapsule.width())
                    val fields = listOf("time.one", "time.loop").map { requireNotNull(surface.findViewWithTag<EditText>(it)) }
                    val body = paintedSurfaceContaining(fields)
                    assertEquals(dp(24), body.left)
                    assertEquals(surface.width - dp(24), body.right)
                    assertEquals(maxOf(bounds(heading).bottom, retCapsule.bottom) + dp(18), body.top)
                    assertEquals(dp(15) + dp(12), bounds(row("audio.title")).top - body.bottom)
                    renderer.setFeedbackSuppressed(true)
                    try {
                        for (control in listOf(dark, size)) {
                            assertTrue(control.hasWindowFocus())
                            assertFalse(control.performClick())
                            assertFalse(control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                            assertFalse(control.isChecked)
                        }
                    } finally { renderer.setFeedbackSuppressed(false) }
                    assertTrue(actions.isEmpty())
                    renderer.setDark(true)
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                lateinit var cover: ComponentDialog
                runOnDeviceMain {
                    assertSame(heading, row("choice.mode"))
                    assertEquals(dp(30), heading.lineHeight)
                    cover = ComponentDialog(activity).also { it.show() }
                }
                try {
                    await("cover owns window focus") { cover.window?.decorView?.hasWindowFocus() == true }
                    runOnDeviceMain {
                        val revision = settingsOwner.state.editRevision
                        for (control in listOf(dark, size)) {
                            assertFalse(control.hasWindowFocus())
                            assertFalse(control.performClick())
                            assertFalse(control.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                            screen.action(control.tag.toString(), "")
                            assertFalse(control.isChecked)
                        }
                        assertEquals(revision, settingsOwner.state.editRevision)
                        assertTrue(actions.isEmpty())
                    }
                } finally { runOnDeviceMain { cover.dismiss() } }
                await("original controls regain window focus") { dark.hasWindowFocus() && size.hasWindowFocus() }
                runOnDeviceMain {
                    assertSame(dark, row("option.theme.DARK"))
                    assertSame(size, row("option.mode.SIZE"))
                    assertTrue(dark.performClick())
                    assertTrue(size.performClick())
                    assertTrue(dark.isChecked && size.isChecked)
                    assertSame(heading, row("choice.mode"))
                    assertEquals(listOf("option.theme.DARK" to "", "option.mode.SIZE" to ""), actions)
                }
            }
        }
    }

    @Test fun paletteUpdatePreservesParagraphIdentityMetricsAndText() {
        var defaultHeight = 0
        // This window styles actual selector headings. The pinned paragraph test uses BODY_MEDIUM.
        for (custom in listOf(false, true)) {
            val recipe = if (custom) NativeSettingsSelectorRecipe(titleSp = 26, titleLineSp = 34)
                else NativeSettingsSelectorRecipe()
            exercise(NativeSettingsGeometry(selectors = recipe)) {
                configured(Locale.ENGLISH, 1f) {
                    width(480)
                    runOnDeviceMain { renderer.setDark(false) }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    lateinit var title: TextView
                    lateinit var font: android.graphics.Typeface
                    var height = 0
                    var ink = 0
                    var label = ""
                    runOnDeviceMain {
                        title = row("choice.mode")
                        height = title.measuredHeight
                        if (custom) assertTrue(height > defaultHeight) else defaultHeight = height
                        label = title.text.toString()
                        font = title.typeface
                        ink = title.currentTextColor
                        renderer.setDark(true)
                    }
                    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                    runOnDeviceMain {
                        val rebound = row("choice.mode")
                        assertSame(title, rebound)
                        assertEquals(height, rebound.measuredHeight)
                        assertEquals(dp(if (custom) 26 else 19).toFloat(), rebound.textSize, 0.51f)
                        assertEquals(dp(if (custom) 34 else 26), rebound.lineHeight)
                        assertSame(font, rebound.typeface)
                        assertEquals(label, rebound.text.toString())
                        assertNotEquals(ink, rebound.currentTextColor)
                        assertTrue(actions.isEmpty())
                    }
                }
            }
        }
    }

    @Test fun retainedRetentionSelectorRebindsTranslatedLabelsWithoutReplacingOptions() = exercise {
        configured(Locale.ENGLISH, 1f) {
            lateinit var time: TextView
            lateinit var size: CheckedTextView
            runOnDeviceMain {
                screen.action("option.mode.SIZE", "")
                invalidate()
                time = row("option.mode.TIME")
                size = row("option.mode.SIZE") as CheckedTextView
                assertEquals("Time", time.text.toString())
            }
            configured(Locale.GERMAN, 1f) {
                runOnDeviceMain {
                    assertSame(time, row("option.mode.TIME"))
                    assertSame(size, row("option.mode.SIZE"))
                    assertEquals("Zeit", time.text.toString())
                    assertEquals("Size", size.text.toString())
                    assertEquals("Aufbewahrung", row("choice.mode").text.toString())
                    assertTrue(size.isChecked)
                    assertTrue(actions.isEmpty())
                }
            }
        }
    }

    @Test fun retentionStacksAtLargeLocalizedFontsAndKeepsEditors() = exercise {
        configured(Locale.GERMAN, 2f) {
            runOnDeviceMain { screen.action("option.mode.SIZE", ""); invalidate() }
            width(150)
            lateinit var size: CheckedTextView
            lateinit var fields: List<EditText>
            lateinit var parents: List<android.view.ViewParent>
            runOnDeviceMain {
                size = row("option.mode.SIZE") as CheckedTextView
                fields = listOf("size.one", "size.loop").map { requireNotNull(surface.findViewWithTag<EditText>(it)) }
                parents = fields.map { it.parent }
                assertEquals(2f, size.resources.configuration.fontScale, 0f)
                assertTrue(size.width > 0 && size.height > 0)
                assertTrue(bounds(row("option.mode.TIME")).top >= bounds(row("choice.mode")).bottom)
                assertTrue(fields.all { bounds(it).top >= bounds(size).bottom })
            }
            width(480)
            runOnDeviceMain {
                assertSame(size, row("option.mode.SIZE"))
                for ((i, id) in listOf("size.one", "size.loop").withIndex()) {
                    assertSame(fields[i], surface.findViewWithTag<EditText>(id))
                    assertSame(parents[i], fields[i].parent)
                }
                assertTrue(size.isChecked)
                assertTrue(actions.isEmpty())
            }
        }
    }

    @Test fun sameResolvedCapsuleWidthRestoresTheRetainedChipMeasurements() = exercise {
        configured(Locale.ENGLISH, 1f) {
            runOnDeviceMain { screen.action("option.mode.SIZE", ""); invalidate() }
            width(360)
            lateinit var chips: List<CheckedTextView>
            lateinit var widths: List<Int>
            runOnDeviceMain {
                chips = listOf("TIME", "SIZE").map { row("option.mode.$it") as CheckedTextView }
                widths = chips.map { it.width }
            }
            for (force in listOf(false, true)) {
                if (force) runOnDeviceMain { surface.forceLayout(); surface.requestLayout() }
                width(400)
                runOnDeviceMain {
                    for ((i, id) in listOf("TIME", "SIZE").withIndex()) {
                        val chip = row("option.mode.$id") as CheckedTextView
                        assertSame(chips[i], chip)
                        assertEquals(widths[i], chip.measuredWidth)
                        assertEquals(chip.width, chip.measuredWidth)
                        assertEquals(dp(34), chip.measuredHeight)
                        val lines = requireNotNull(chip.layout)
                        assertEquals(chip.text.length, lines.getLineEnd(lines.lineCount - 1))
                        assertTrue(lines.height <= chip.height - chip.compoundPaddingTop - chip.compoundPaddingBottom)
                    }
                    assertTrue(chips.last().isChecked)
                    assertTrue(actions.isEmpty())
                }
            }
        }
    }
}

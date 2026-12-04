package app.smallthingz.reverb.nativeui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import android.widget.EditText
import android.widget.TextView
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
        val children = controls.map { bounds(it) }
        return descendants(surface).filterIsInstance<android.widget.FrameLayout>()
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

    private fun NativeDropdownDeviceFixture.window() = NativeDropdownDeviceFixture::class.java
        .getDeclaredField("renderer").apply { isAccessible = true }.get(this) as NativeReverbWindow

    private fun exercise(test: NativeDropdownDeviceFixture.() -> Unit) = withNativeDropdownDevice {
        await("published and measured Theme choices") {
            descendants(surface).filterIsInstance<CheckedTextView>().any {
                it.text.toString() == activity.getString(R.string.native_theme_light) && it.height > 0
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

    @Test fun themeTitleGutterChipHeightAndSelectedInkUseTheWindowPalette() = exercise {
        width(480)
        for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("ar"))) configured(locale, 1f) {
            for (dark in listOf(false, true)) {
                runOnDeviceMain { window().setDark(dark) }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                runOnDeviceMain {
                    val title = row("theme")
                    val choices = AppThemeMode.entries.map { row("option.theme.$it") as CheckedTextView }
                    val selected = choices.single { it.isChecked }
                    val titleBounds = bounds(title)
                    assertEquals(dp(16), titleBounds.left)
                    assertEquals(surface.width - dp(16), titleBounds.right)
                    assertEquals(dp(19).toFloat(), title.textSize, 0.51f)
                    assertEquals(500, title.typeface.weight)
                    val capsule = paintedSurfaceContaining(choices)
                    assertEquals(dp(16), capsule.left)
                    assertEquals(surface.width - dp(16), capsule.right)
                    assertEquals(dp(42), capsule.height())
                    assertEquals(dp(34), selected.height)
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
        runOnDeviceMain {
            val theme = row("option.theme.DARK") as CheckedTextView
            val size = row("option.mode.SIZE") as CheckedTextView
            screen.action("option.theme.DARK", "")
            screen.action("option.mode.SIZE", "")
            invalidate()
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
            assertEquals(dp(34), size.height)
            assertTrue(actions.isEmpty())
        }
    }

    @Test fun paletteUpdatePreservesParagraphIdentityMetricsAndText() = exercise {
        runOnDeviceMain { window().setDark(false) }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        lateinit var title: TextView
        var height = 0
        var ink = 0
        var label = ""
        runOnDeviceMain {
            title = row("choice.mode")
            height = title.measuredHeight
            ink = title.currentTextColor
            label = title.text.toString()
            window().setDark(true)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain {
            val rebound = row("choice.mode")
            assertSame(title, rebound)
            assertEquals(height, rebound.measuredHeight)
            assertEquals(label, rebound.text.toString())
            assertNotEquals(ink, rebound.currentTextColor)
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

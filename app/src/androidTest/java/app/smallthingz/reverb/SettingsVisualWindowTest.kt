package app.smallthingz.reverb

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsVisualWindowTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun withWindow(items: List<NativeItem>, width: Int, rtl: Boolean = false,
                           recipe: NativeSettingsGeometry = NativeSettingsGeometry(), height: Int = 80,
                           verify: (FrameLayout, NativeReverbWindow) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            ComponentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        var window: NativeReverbWindow? = null
        try {
            runOnDeviceMain {
                host = FrameLayout(activity).apply {
                    layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }
                activity.setContentView(FrameLayout(activity).apply { addView(host, host.dp(width), host.dp(height)) })
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity), recipe) { id, _ ->
                    error("Measuring Settings dispatched $id")
                }.also {
                    it.setStarted(true)
                    it.present("settings", NativePage("", items))
                }
            }
            val deadline = SystemClock.uptimeMillis() + 5000
            var ready = false
            while (!ready && SystemClock.uptimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                runOnDeviceMain { ready = descendants(host).filterIsInstance<TextView>().any { it.height > 0 } }
                if (!ready) SystemClock.sleep(16)
            }
            assertTrue("The native Settings rows must mount", ready)
            runOnDeviceMain { verify(host, checkNotNull(window)) }
        } finally {
            runOnDeviceMain { window?.close(); activity.finish() }
        }
    }

    private fun View.dp(dp: Int) = (resources.displayMetrics.density * dp).roundToInt()

    private fun FrameLayout.bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
        offsetDescendantRectToMyCoords(view, this)
    }

    private fun FrameLayout.label(value: String) =
        descendants(this).filterIsInstance<TextView>().single { it.text.toString() == value }

    @Test fun tileEditorPlacesTheSharedCapsuleAboveTheWheelAndBothActionsAtTheBottom() {
        val items = listOf(
            NativeItem("tile.buffer.ONE_SHOT", "One-shot", kind = "toggle"),
            NativeItem("tile.buffer.LOOPING", "Looping", kind = "toggle", checked = true),
            NativeItem("tile.seconds", "Duration", "30", kind = "edit"),
            NativeItem("tile.message", "Duration warning", kind = "text"),
            NativeItem("tile.save", "Save"), NativeItem("tile.cancel", "Cancel"),
        )
        for (height in listOf(80, 640)) withWindow(items, 360, height = height) { host, renderer ->
            val one = host.bounds(host.label("One-shot"))
            val looping = host.bounds(host.label("Looping"))
            val duration = host.bounds(host.findViewWithTag<EditText>("tile.seconds"))
            val cancel = host.bounds(host.label("Cancel"))
            val save = host.bounds(host.label("Save"))
            val content = descendants(host).filterIsInstance<ScrollView>().single().getChildAt(0)
            val page = host.bounds(content)
            val origin = page.top + host.dp(8) // Native scene's outer page inset.
            val editorBackground = descendants(content).filterIsInstance<FrameLayout>()
                .filter { it.childCount == 0 && it.background != null }
                .map { host.bounds(it) }.single { it.left == one.left && it.right == looping.right && it.bottom >= save.bottom }
            assertEquals(origin, editorBackground.top)
            assertEquals(host.dp(8), one.top - editorBackground.top)
            assertEquals(one.top, looping.top)
            assertTrue(maxOf(one.bottom, looping.bottom) < duration.top)
            assertTrue(duration.bottom < minOf(cancel.top, save.top))
            assertEquals(cancel.top, save.top)
            assertTrue(cancel.right <= save.left)
            val intrinsic = requireNotNull(renderer.settingsIntrinsicBottom)
            assertEquals(intrinsic, maxOf(cancel.bottom, save.bottom) - page.top + host.dp(6))
            assertEquals(page.top + intrinsic, editorBackground.bottom)
            assertEquals(maxOf(host.height, intrinsic), content.height)
        }
    }

    @Test fun sectionGuttersAndStorageInnerPaddingMirrorIndependently() {
        val items = listOf(
            NativeItem("restart.warning", "Warning", kind = "text"),
            NativeItem("tiles.title", "Tiles", kind = "heading"),
            NativeItem("tile.create", "Create"),
            NativeItem("storage.title", "Storage", kind = "heading"),
            NativeItem("directory", "Recording directory", "Music/Reverb", kind = "text"),
        )
        for (recipe in listOf(NativeSettingsGeometry(), NativeSettingsGeometry(78, 24)))
            for (rtl in listOf(false, true)) withWindow(items, 360, rtl, recipe) { host, _ ->
            for (label in listOf("Warning", "Tiles", "Create", "Storage")) {
                val row = host.bounds(host.label(label))
                val inset = host.dp(if (label == "Tiles" || label == "Create") recipe.tileGutterDp else 16)
                assertEquals(inset, row.left)
                assertEquals(host.width - inset, row.right)
                assertEquals(host.width - 2 * inset, row.width())
            }
            val path = host.label("Recording directory\nMusic/Reverb")
            val row = host.bounds(path)
            val start = if (rtl) host.width - row.right else row.left
            assertEquals("Directory row outer gutter", host.dp(16), start)
            assertEquals("Directory text inner start inset", host.dp(16), path.paddingStart)
        }
    }

    @Test fun motionPreviewUsesTheSameWindowTileGutterAsItsMountedPage() {
        val items = listOf(NativeItem("tile.loading", "", kind = "text"))
        fun scan(recipe: NativeSettingsGeometry): IntArray {
            var pixels = intArrayOf()
            withWindow(items, 360, recipe = recipe) { host, renderer ->
                val picture = requireNotNull(renderer.motionPreview("settings", NativePage("", items)))
                val bitmap = android.graphics.Bitmap.createBitmap(picture.width, picture.height,
                    android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    picture.draw(android.graphics.Canvas(bitmap))
                    pixels = IntArray(host.dp(39))
                    bitmap.getPixels(pixels, 0, pixels.size, 0, host.dp(36), pixels.size, 1)
                    val row = descendants(host).filterIsInstance<TextView>().single()
                    assertEquals(host.dp(recipe.tileGutterDp), host.bounds(row).left)
                } finally { bitmap.recycle() }
            }
            return pixels
        }
        val default = scan(NativeSettingsGeometry())
        val alternate = scan(NativeSettingsGeometry(78, 24))
        assertEquals(default.size, alternate.size)
        // Compare corresponding pixels: the page and group share the same window grain phase.
        val density = InstrumentationRegistry.getInstrumentation().targetContext.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).roundToInt()
        assertTrue((0 until px(14)).all { default[it] == alternate[it] })
        assertTrue((px(16) until px(24)).any { default[it] != alternate[it] })
    }

    @Test fun clearanceHasMeasuredWidthAndButtonsCarryTheNativeTextRecipe() {
        val items = listOf(
            NativeItem("curve.graph", "Cutoff", kind = "settings-curve",
                curve = NativeSettingsCurveModel(SilenceGateConfig().points, 0, null, 20000, 1)),
            NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration"),
            NativeItem("clearance", "Clearance", "8", "edit"),
            NativeItem("test.button", "Two\nlines"),
        )
        for (recipe in listOf(NativeSettingsGeometry(), NativeSettingsGeometry(78, 24))) withWindow(items, 480, recipe = recipe) { host, _ ->
            val graph = descendants(host).filterIsInstance<NativeSettingsCurve>().single()
            val content = descendants(host).filterIsInstance<ScrollView>().single().getChildAt(0)
            assertEquals(host.bounds(content).top + host.dp(8), host.bounds(graph).top)
            val field = host.findViewWithTag<EditText>("clearance")
            assertTrue(host.bounds(graph).bottom < host.bounds(field).top)
            assertEquals(host.dp(recipe.clearanceWidthDp), field.width)
            assertEquals(field.width, field.measuredWidth)
            val button = host.label("Two\nlines")
            assertEquals(600, button.typeface.weight)
            assertFalse(button.includeFontPadding)
            assertTrue(button.letterSpacing > 0f)
            val styled = button.text as android.text.Spanned
            val spans = styled.getSpans(0, styled.length, android.text.style.LineHeightSpan::class.java)
            assertEquals(1, spans.size)
            assertEquals(0, styled.getSpanStart(spans.single()))
            assertEquals(styled.length, styled.getSpanEnd(spans.single()))
        }
    }
}

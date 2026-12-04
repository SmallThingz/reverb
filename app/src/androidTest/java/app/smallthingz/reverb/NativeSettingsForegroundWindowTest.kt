package app.smallthingz.reverb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/** Sample the published screen, including controls above the decoration plane. */
@RunWith(AndroidJUnit4::class)
class NativeSettingsForegroundWindowTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun NativeDropdownDeviceFixture.scene() =
        descendants(surface).filterIsInstance<ScrollView>().first().getChildAt(0) as ViewGroup

    private fun bounds(scene: ViewGroup, view: View) = Rect(0, 0, view.width, view.height).apply {
        scene.offsetDescendantRectToMyCoords(view, this)
    }

    private fun NativeDropdownDeviceFixture.groupFor(control: View): View {
        val scene = scene()
        val row = bounds(scene, control)
        return descendants(scene).single {
            it is ViewGroup && it.childCount == 0 && it.background is ReverbMaterialBinding && bounds(scene, it).contains(row)
        }
    }

    private fun NativeDropdownDeviceFixture.theme(dark: Boolean, ready: () -> Boolean) {
        runOnDeviceMain {
            val renderer = NativeDropdownDeviceFixture::class.java.getDeclaredField("renderer").run {
                isAccessible = true; get(this@theme) as NativeReverbWindow
            }
            renderer.setDark(dark)
        }
        await("laid-out current Settings surface", ready)
    }

    private fun pixels(scene: View, patch: Rect): IntArray {
        val bitmap = Bitmap.createBitmap(patch.width(), patch.height(), Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-patch.left.toFloat(), -patch.top.toFloat())
            scene.draw(canvas)
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }

    private fun checkGrain(scene: View, target: View, patch: Rect, ink: Int? = null): IntArray {
        val material = target.background as? LayerDrawable ?: error("Missing layered foreground on ${target.javaClass.name}")
        val grain = (0 until material.numberOfLayers).map { material.getDrawable(it) }
            .filterIsInstance<ShapeDrawable>().single { it.paint.shader != null }
        val alpha = grain.paint.alpha
        assertTrue(alpha > 0)
        val actual = pixels(scene, patch)
        val flat = try { grain.paint.alpha = 0; pixels(scene, patch) } finally { grain.paint.alpha = alpha }
        assertEquals("Patch must contain only the target fill when its grain is removed", 1, flat.toSet().size)
        val base = material.getDrawable(0) as GradientDrawable
        assertEquals(requireNotNull(base.color).defaultColor, flat.first())
        assertTrue("The actual control plane must reveal this material", actual.indices.count { actual[it] != flat[it] } > actual.size / 20)
        if (ink != null) assertTrue(actual.all { ColorUtils.calculateContrast(ink, it) >= 4.5 })
        assertArrayEquals(actual, pixels(scene, patch))
        return actual
    }

    private fun NativeDropdownDeviceFixture.roundTrip(ready: () -> Boolean, sample: () -> IntArray) {
        val samples = mutableListOf<IntArray>()
        for (dark in listOf(true, false, true)) {
            theme(dark, ready)
            runOnDeviceMain { samples += sample() }
        }
        assertFalse(samples[0].contentEquals(samples[1]))
        assertArrayEquals(samples[0], samples[2])
    }

    @Test fun notificationAndRestartShareMountedRecordingSurfaceAndMeetAtTheirBoundary() =
        withNativeDropdownDevice {
            await("notification control") { screen.page().items.any { it.id == "quick.save" && it.enabled } }
            runOnDeviceMain { if (!item("quick.save").checked) screen.action("quick.save", "") }
            await("mounted notification duration") { surface.findViewWithTag<EditText>("quick.duration")?.height?.let { it > 0 } == true }
            runOnDeviceMain {
                val duration = surface.findViewWithTag<EditText>("quick.duration")
                val restart = requireNotNull(surface.findViewWithTag<View>("restart.auto"))
                assertSame(groupFor(duration), groupFor(restart))
                val scene = scene()
                assertEquals("No intervening row or spacer", bounds(scene, duration).bottom, bounds(scene, restart).top)
                invalidate()
                assertSame(duration, surface.findViewWithTag<EditText>("quick.duration"))
                assertSame(restart, surface.findViewWithTag<View>("restart.auto"))
            }
        }

    @Test fun bothAppRetentionEditorsShareVisibleForegroundGrainAndSurviveThemeAndModeChanges() =
        withNativeDropdownDevice {
            await("hydrated Settings") { settingsOwner.state.interactionReady }
            for (mode in listOf(RetentionMode.TIME, RetentionMode.SIZE)) {
                runOnDeviceMain { screen.page(); screen.action("option.mode.$mode", "") }
                val prefix = if (mode == RetentionMode.TIME) "time" else "size"
                val snapshot = run { var value: SettingsSnapshot? = null
                    runOnDeviceMain { value = settingsOwner.snapshot }; requireNotNull(value) }
                var values: List<String>? = null
                roundTrip({ surface.findViewWithTag<View>("$prefix.loop")?.width?.let { it > 0 } == true }) {
                    val editors = listOf("one", "loop").map { surface.findViewWithTag<EditText>("$prefix.$it") }
                    val group = groupFor(editors.first())
                    assertSame(group, groupFor(editors.last()))
                    val current = editors.map { it.text.toString() }
                    if (values == null) values = current else assertEquals(values, current)
                    assertEquals(snapshot, settingsOwner.snapshot)
                    val scene = scene()
                    val rects = editors.map { bounds(scene, it) }.sortedBy { it.left }
                    val x = (rects[0].right + rects[1].left) / 2
                    val y = rects[0].centerY()
                    assertTrue(rects[0].right < x && x < rects[1].left)
                    checkGrain(scene, group, Rect(x - 1, y - 10, x + 2, y + 10), editors.first().currentTextColor)
                }
            }
        }

    @Test fun appConfiguredCalibrationProgressButtonPaintsItsOwnGrainAndRetainsItsVisual() =
        withNativeDropdownDevice {
            await("silence toggle") { screen.page().items.any { it.id == "silence" && it.enabled } }
            runOnDeviceMain { if (!item("silence").checked) screen.action("silence", "") }
            fun button() = descendants(surface).filterIsInstance<NativeCalibrationPressButton>().single()
            roundTrip({ descendants(surface).filterIsInstance<NativeCalibrationPressButton>().any { it.width > 0 && it.isEnabled } }) {
                val button = button()
                assertFalse(settingsOwner.calibration.running)
                val x = (8 * button.resources.displayMetrics.density).roundToInt()
                val y = button.height / 2
                // Render the button alone. A textured backdrop cannot satisfy this assertion.
                val result = checkGrain(button, button, Rect(x, y - 8, x + 3, y + 8), button.currentTextColor)
                invalidate()
                assertSame(button, button())
                result
            }
        }

    @Test fun actualCreateTileActionAndExpandedDurationRevealTheQuickSaveGroupGrain() =
        withNativeDropdownDevice {
            fun create() = descendants(surface).filterIsInstance<Button>().single {
                it.text.toString() == activity.getString(R.string.tiles_ui_create)
            }
            await("enabled create action") { screen.page().items.any { it.id == "tile.create" && it.enabled } }
            fun sample(control: View): IntArray {
                val scene = scene()
                val group = groupFor(control)
                val rect = bounds(scene, control)
                val x = rect.left + (4 * control.resources.displayMetrics.density).roundToInt()
                return checkGrain(scene, group, Rect(x, rect.centerY() - 8, x + 3, rect.centerY() + 8))
            }
            roundTrip({ descendants(surface).filterIsInstance<Button>().any {
                it.text.toString() == activity.getString(R.string.tiles_ui_create) && it.width > 0
            } }) { sample(create()) }
            runOnDeviceMain { assertTrue(create().performClick()) }
            await("real child editor capacity") { surface.findViewWithTag<EditText>("tile.seconds")?.width?.let { it > 0 } == true }
            val target = run { var value: String? = null
                runOnDeviceMain { value = item("tile.seconds").value }; requireNotNull(value) }
            roundTrip({ surface.findViewWithTag<View>("tile.seconds")?.width?.let { it > 0 } == true }) {
                val editor = surface.findViewWithTag<EditText>("tile.seconds")
                assertTrue(settingsOwner.quickTileEditorState.editorOpen)
                assertEquals(target, editor.text.toString())
                sample(editor)
            }
        }
}

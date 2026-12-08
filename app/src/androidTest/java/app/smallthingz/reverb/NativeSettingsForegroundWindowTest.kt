package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton

import app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.smallthingz.ui.NativeSurfaceMaterial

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

    private fun checkGrain(scene: View, target: View, patch: Rect, ink: Int? = null, expectedFill: Int? = null): IntArray {
        val (grain, fill) = if (target is NativeSettingsTileSection) {
            fun paint(name: String) = NativeSettingsTileSection::class.java.getDeclaredField(name).run {
                isAccessible = true
                get(target) as android.graphics.Paint
            }
            paint("grain") to paint("fill").color
        } else {
            val material = target.background as? LayerDrawable ?: error("Missing layered foreground on ${target.javaClass.name}")
            val layer = (0 until material.numberOfLayers).map { material.getDrawable(it) }
                .filterIsInstance<ShapeDrawable>().single { it.paint.shader != null }
            layer.paint to requireNotNull((material.getDrawable(0) as GradientDrawable).color).defaultColor
        }
        assertNotNull(grain.shader)
        val alpha = grain.alpha
        assertTrue(alpha > 0)
        val actual = pixels(scene, patch)
        val flat = try { grain.alpha = 0; pixels(scene, patch) } finally { grain.alpha = alpha }
        assertEquals("Patch must contain only the target fill when its grain is removed", 1, flat.toSet().size)
        if (expectedFill != null) assertEquals("Released calibration fill", expectedFill, flat.first())
        assertEquals(fill, flat.first())
        assertTrue("The actual control plane must reveal this material", actual.indices.count { actual[it] != flat[it] } > actual.size / 20)
        if (ink != null) assertTrue(actual.all { ColorUtils.calculateContrast(ink, it) >= 4.5 })
        assertArrayEquals(actual, pixels(scene, patch))
        return actual
    }

    private fun NativeDropdownDeviceFixture.roundTrip(ready: () -> Boolean, sample: (Boolean) -> IntArray) {
        val samples = mutableListOf<IntArray>()
        for (dark in listOf(true, false, true)) {
            theme(dark, ready)
            runOnDeviceMain { samples += sample(dark) }
        }
        assertFalse(samples[0].contentEquals(samples[1]))
        assertArrayEquals(samples[0], samples[2])
    }

    @Test fun notificationAndRestartShareMountedRecordingSurfaceAndMeetAtTheirBoundary() =
        withNativeDropdownDevice {
            await("notification control") { screen.page().items.any { it.id == "quick.save" && it.enabled } }
            runOnDeviceMain { if (!item("quick.save").checked) screen.action("quick.save", "") }
            await("mounted notification duration") { surface.findViewWithTag<NativeSettingsDurationWheel>("quick.duration")?.height?.let { it > 0 } == true }
            runOnDeviceMain {
                val duration = surface.findViewWithTag<NativeSettingsDurationWheel>("quick.duration")
                val restart = requireNotNull(surface.findViewWithTag<View>("restart.auto"))
                assertSame(groupFor(duration), groupFor(restart))
                val scene = scene()
                val density = duration.resources.displayMetrics.density
                assertEquals((160 * density).roundToInt(), duration.height)
                assertEquals("Notification ends after its wheel's bottom inset",
                    bounds(scene, duration).bottom + (8 * density).roundToInt(), bounds(scene, restart).top)
                val group = bounds(scene, groupFor(duration))
                assertEquals(group.left + (14 * density).roundToInt(), bounds(scene, duration).left)
                assertEquals(group.right - (14 * density).roundToInt(), bounds(scene, duration).right)
                invalidate()
                assertSame(duration, surface.findViewWithTag<NativeSettingsDurationWheel>("quick.duration"))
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
            roundTrip({ descendants(surface).filterIsInstance<NativeCalibrationPressButton>().any { it.width > 0 && it.isEnabled } }) { dark ->
                val button = button()
                assertFalse(settingsOwner.calibration.running)
                val x = (8 * button.resources.displayMetrics.density).roundToInt()
                val y = button.height / 2
                // Render the button alone. A textured backdrop cannot satisfy this assertion.
                val primary = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.FILLED_FILL)
                val field = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.NEUTRAL_FILL)
                // Released CalibrationAppearance.actionOpacity is .12, packed into sRGB alpha.
                val opacity = (.12f * 255).roundToInt() / 255f
                fun channel(top: Int, bottom: Int) = (bottom + (top - bottom) * opacity).roundToInt()
                val fill = Color.rgb(channel(Color.red(primary), Color.red(field)),
                    channel(Color.green(primary), Color.green(field)), channel(Color.blue(primary), Color.blue(field)))
                val result = checkGrain(button, button, Rect(x, y - 8, x + 3, y + 8), button.currentTextColor, fill)
                invalidate()
                assertSame(button, button())
                result
            }
        }

    @Test fun mountedCalibrationPlateUsesReleasedCapsuleAtPublishedHeight() = withNativeDropdownDevice {
        await("silence toggle") { screen.page().items.any { it.id == "silence" && it.enabled } }
        runOnDeviceMain { if (!item("silence").checked) screen.action("silence", "") }
        await("laid-out material") {
            descendants(surface).filterIsInstance<NativeCalibrationPressButton>().singleOrNull()?.let {
                it.isAttachedToWindow && it.width > 0 && it.height > 0 && it.background is ReverbMaterialBinding
            } == true
        }
        runOnDeviceMain {
            val face = descendants(surface).filterIsInstance<NativeCalibrationPressButton>().single()
            val w = face.width
            val h = face.height
            val base = (face.background as ReverbMaterialBinding).getDrawable(0) as GradientDrawable
            assertEquals(Rect(0, 0, w, h), base.bounds)
            val plate = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val whole = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                // Isolate actual fill, then exercise the whole control's software path, not HW clipping.
                base.draw(Canvas(plate))
                face.draw(Canvas(whole))
                val r = minOf(w, h) / 2.0
                val old = 12.0 * face.resources.displayMetrics.density
                fun margin(radius: Double, x: Int, y: Int) = radius - Math.hypot(
                    maxOf(0.0, radius - x - .5), maxOf(0.0, radius - y - .5))
                var shoulder = 0
                var interior = 0
                for (y in 1 until r.toInt()) for (x in 1 until r.toInt()) {
                    val released = margin(r, x, y)
                    if (margin(old, x, y) > 1.5 && released < -1.5) {
                        for (side in 0..1) {
                            val px = if (side == 0) x else w - x - 1
                            assertEquals("base shoulder ($px,$y)", 0, Color.alpha(plate.getPixel(px, y)))
                            assertEquals("face shoulder ($px,$y)", 0, Color.alpha(whole.getPixel(px, y)))
                        }
                        shoulder++
                    } else if (released > 2.0) {
                        assertTrue(Color.alpha(plate.getPixel(x, y)) > 0)
                        assertTrue(Color.alpha(whole.getPixel(x, y)) > 0)
                        interior++
                    }
                }
                assertTrue("no AA-safe 12dp-only shoulder at published ${w}x${h}", shoulder > 0)
                assertTrue("no painted interior", interior > 0)
            } finally {
                plate.recycle()
                whole.recycle()
            }
        }
    }

    @Test fun calibrationProgressReusesMaterialAndRetiredPressCannotCancelAnotherSample() =
        withNativeDropdownDevice {
            await("silence toggle") { screen.page().items.any { it.id == "silence" && it.enabled } }
            runOnDeviceMain { if (!item("silence").checked) screen.action("silence", "") }
            fun button() = descendants(surface).filterIsInstance<NativeCalibrationPressButton>().single()
            await("mounted calibration") { descendants(surface).any { it is NativeCalibrationPressButton && it.width > 0 } }
            var sample = 7L
            lateinit var retained: NativeCalibrationPressButton
            lateinit var patch: Rect
            lateinit var before: IntArray
            val frame = CountDownLatch(1)
            runOnDeviceMain {
                // Replace only sampler readings; no microphone or durable Settings write.
                var fraction = .25f
                presentation = { page -> page.copy(items = page.items.map {
                    if (it.id == "calibration.press") it.copy(value = "timed", calibrationSampleId = sample,
                        calibrationProgress = fraction) else it
                }) }
                invalidate()
                retained = button()
                val material = retained.background
                val ripple = retained.foreground
                assertTrue(ripple is android.graphics.drawable.RippleDrawable)
                assertEquals(.25f, retained.createAccessibilityNodeInfo().rangeInfo.current, 0f)
                val y = retained.height / 2
                patch = Rect(retained.width * 5 / 8, y - 6, retained.width * 5 / 8 + 3, y + 6)
                before = pixels(retained, patch)
                fraction = .85f
                invalidate()
                assertSame(retained, button())
                assertSame(material, retained.background)
                assertSame(ripple, retained.foreground)
                assertEquals(.85f, retained.createAccessibilityNodeInfo().rangeInfo.current, 0f)
                retained.postOnAnimation { frame.countDown() }
            }
            assertTrue("No display frame after calibration retarget", frame.await(5, TimeUnit.SECONDS))
            await("calibration fill crossed the sampled patch") { !before.contentEquals(pixels(retained, patch)) }

            runOnDeviceMain {
                val y = retained.height / 2
                val start = android.os.SystemClock.uptimeMillis()
                fun touch(action: Int, elapsed: Long) {
                    val event = android.view.MotionEvent.obtain(start, start + elapsed, action, 8f, y.toFloat(), 0)
                    try { retained.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                val calls = actions.size
                touch(android.view.MotionEvent.ACTION_DOWN, 0)
                sample++
                invalidate()
                touch(android.view.MotionEvent.ACTION_UP, 48)
                assertEquals(calls, actions.size)
                presentation = { page -> page.copy(items = page.items.filterNot {
                    it.kind == "settings-curve" || it.kind == "settings-calibration"
                }) }
                invalidate()
                assertFalse(retained.isAttachedToWindow)
                assertFalse(retained.performClick())
                assertEquals(calls, actions.size)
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
                val parents = generateSequence(control.parent) { it.parent }.toList()
                val group = parents.filterIsInstance<NativeSettingsTileSection>().single()
                assertTrue(parents.any { it === if (control is Button) group.nativePane else group.fieldPane })
                assertTrue(bounds(scene, group).contains(bounds(scene, control)))
                val rect = bounds(scene, control)
                val x = rect.left + (4 * control.resources.displayMetrics.density).roundToInt()
                return checkGrain(scene, group, Rect(x, rect.centerY() - 8, x + 3, rect.centerY() + 8))
            }
            roundTrip({ descendants(surface).filterIsInstance<Button>().any {
                it.text.toString() == activity.getString(R.string.tiles_ui_create) && it.width > 0
            } }) { sample(create()) }
            runOnDeviceMain { assertTrue(create().performClick()) }
            await("real child editor capacity") { surface.findViewWithTag<NativeSettingsDurationWheel>("tile.seconds")?.width?.let { it > 0 } == true }
            fun inlineOwner(): NativeQuickTileInlineOwner {
                val tiles = NativeSettingsScreen::class.java.getDeclaredField("tiles").run {
                    isAccessible = true; get(screen) as NativeQuickSettingsTilesOwner
                }
                return requireNotNull(tiles.inline)
            }
            lateinit var original: NativeQuickTileInlineOwner
            lateinit var draft: QuickSettingsTileEditorTarget
            lateinit var wheel: NativeSettingsDurationWheel
            var seconds = 0
            runOnDeviceMain {
                original = inlineOwner()
                draft = original.target
                wheel = requireNotNull(surface.findViewWithTag("tile.seconds"))
                seconds = draft.seconds
            }
            roundTrip({ surface.findViewWithTag<View>("tile.seconds")?.width?.let { it > 0 } == true }) {
                val editor = surface.findViewWithTag<NativeSettingsDurationWheel>("tile.seconds")
                assertTrue(settingsOwner.quickTileEditorState.editorOpen)
                assertSame(original, inlineOwner())
                assertSame(draft, inlineOwner().target)
                assertSame(wheel, editor)
                assertEquals(seconds, draft.seconds)
                assertEquals(seconds.toFloat(), editor.createAccessibilityNodeInfo().rangeInfo.current, 0f)
                sample(editor)
            }
        }
}

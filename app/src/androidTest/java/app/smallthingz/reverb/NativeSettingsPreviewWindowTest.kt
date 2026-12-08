package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel
import app.smallthingz.nativecomponents.reverb.SilencePoint

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton

import app.smallthingz.nativecomponents.reverb.NativeCompressionSlider
import app.smallthingz.nativecomponents.reverb.NativeSettingsDropdownModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import app.smallthingz.nativecomponents.reverb.NotificationDurationInteractionState
import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.smallthingz.ui.ChoiceRow

@RunWith(AndroidJUnit4::class)
class NativeSettingsPreviewWindowTest {
    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }

    private fun record(view: View) = Picture().apply {
        val canvas = beginRecording(view.width, view.height)
        try { view.draw(canvas) } finally { endRecording() }
    }

    private fun pixels(picture: Picture, bounds: Rect): IntArray {
        val bitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left.toFloat(), -bounds.top.toFloat())
            canvas.drawPicture(picture)
            IntArray(bitmap.width * bitmap.height).also {
                bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun coldHomeSettingsPeekPaintsToolbarAndBackdropBeforeActivation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = getRecorderPreferences(context)
        val pending = isOnboardingPending(context)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        try {
            if (pending) assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = SystemClock.uptimeMillis() + 10_000
                var ready = false
                while (!ready && SystemClock.uptimeMillis() < deadline) {
                    scenario.onActivity { activity ->
                        val decor = activity.window.decorView
                        ready = activity.nativeScreenRoute() == "home" && decor.hasWindowFocus() &&
                            decor.findViewWithTag<View>("nav:settings")?.width?.let { it > 0 } == true
                    }
                    if (!ready) SystemClock.sleep(16)
                }
                assertTrue("Home must be mounted before the first peek", ready)
                scenario.onActivity { activity ->
                    fun member(name: String) = MainActivity::class.java.getDeclaredField(name).run {
                        isAccessible = true
                        get(activity)
                    }
                    val motion = member("motion") as NativeScreenMotion
                    val renderer = member("renderer") as NativeReverbWindow
                    val owners = member("owners") as Map<*, *>
                    assertFalse("settings" in owners)
                    val peek = requireNotNull(motion.preview("settings"))
                    val expected = NativePage(activity.getString(R.string.settings_title), listOf(
                        NativeItem("nav:back", activity.getString(R.string.back), enabled = false),
                        NativeItem("save", activity.getString(R.string.done), enabled = false),
                    ), editorsReady = false)
                    val region = Rect(0, 0, peek.width, minOf(peek.height,
                        (240 * activity.resources.displayMetrics.density).toInt()))
                    val actual = pixels(peek, region)
                    val toolbar = pixels(requireNotNull(renderer.motionPreview("settings", expected)), region)
                    assertArrayEquals("First peek paints the inactive Settings surface", toolbar, actual)
                    val loading = expected.copy(items = expected.items + NativeItem("loading",
                        activity.getString(R.string.tiles_ui_loading), kind = "text"))
                    val pendingSurface = pixels(requireNotNull(renderer.motionPreview("settings", loading)), region)
                    assertFalse("The loading row must be visible to this comparison", actual.contentEquals(pendingSurface))
                    assertEquals("home", activity.nativeScreenRoute())
                    assertFalse("settings" in owners)
                }
            }
        } finally {
            if (pending) assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
        }
    }

    @Test fun retainedAndDetachedSettingsPreviewsPaintMountedFacesWithoutOpeningAnEditor() = withNativeDropdownDevice {
        lateinit var motion: NativeScreenMotion
        runOnDeviceMain {
            motion = NativeScreenMotion(
                activity, R.drawable.reverb_icon_arrow_back, R.drawable.reverb_icon_warning, R.string.back,
            ) { reverbButtonPresentation }.apply {
                preview = { null }
                admitsHome = { _, _ -> false }
                navigate = { error("Preview navigated to $it") }
            }
            (surface.parent as ViewGroup).removeView(surface)
            activity.setContentView(motion)
            motion.content.addView(surface)
        }
        val interaction = NotificationDurationInteractionState()
        val wheel = NativeSettingsDurationModel(interaction, 31, 120, 1L,
            readOwner = { error("Preview requested duration authority") },
            change = { error("Preview committed a duration") },
            interactionChanged = { error("Preview changed duration ownership") })
        val cases = listOf(
            NativeItem("curve.graph", "Silence curve", kind = "settings-curve",
                curve = NativeSettingsCurveModel(listOf(SilencePoint(20, -64), SilencePoint(1000, -40),
                    SilencePoint(20000, -14)), 1, listOf(-80f, -24f, -55f), 8000, 1L)) to NativeSettingsCurve::class.java,
            NativeItem("calibration.press", "Cancel calibration", "timed", "settings-calibration",
                calibrationProgress = .375f, calibrationSampleId = 7L) to NativeCalibrationPressButton::class.java,
            NativeItem("choice.rate", "Sample rate", "48 kHz", "settings-dropdown",
                dropdown = NativeSettingsDropdownModel(listOf("44", "48"), listOf("44.1 kHz", "48 kHz"), 1)) to ChoiceRow::class.java,
            NativeItem("clearance.fit", "Fit", "8.0", "settings-clearance") to ClearanceDial::class.java,
            NativeItem("compression.level.preview-owner", "Compression level", "3", "compression-slider") to
                NativeCompressionSlider::class.java,
            NativeItem("quick.duration", "Duration", "31", "settings-duration", settingsDuration = wheel) to
                NativeSettingsDurationWheel::class.java,
        )
        for (dark in listOf(false, true)) for ((item, type) in cases) {
            val page = NativePage("", listOf(item))
            runOnDeviceMain {
                surface.layoutDirection = if (dark) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                surface.isFocusableInTouchMode = true
                surface.requestFocus()
                presentation = { page }
                renderer.setDark(dark)
                invalidate()
            }
            await("attached and laid-out ${item.id}") {
                descendants(surface).any { type.isInstance(it) && it.isAttachedToWindow && it.width > 0 && it.height > 0 } &&
                    surface.hasWindowFocus() && !surface.isLayoutRequested
            }
            runOnDeviceMain {
                val face = descendants(surface).single { type.isInstance(it) }
                val bounds = Rect(0, 0, face.width, face.height)
                surface.offsetDescendantRectToMyCoords(face, bounds)
                assertTrue(bounds.intersect(0, 0, surface.width, surface.height))
                val live = pixels(record(surface), bounds)
                val background = try {
                    face.alpha = 0f
                    pixels(record(surface), bounds)
                } finally { face.alpha = 1f }
                val retained = pixels(requireNotNull(renderer.motionPreview("settings", page)), bounds)
                assertSame(face, descendants(surface).single { type.isInstance(it) })
                motion.startBack("settings", BackEventCompat.EDGE_LEFT)
                val closing = try {
                    assertTrue(motion.moving)
                    motion.progressBack(.125f)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                        motion.content.importantForAccessibility)
                    pixels(record(motion), bounds)
                } finally { motion.retire() }

                renderer.present("home", NativePage("", emptyList()))
                assertFalse(face.isAttachedToWindow)
                val detached = pixels(requireNotNull(renderer.motionPreview("settings", page)), bounds)
                // On Back, Home slides over the bottom of Settings. Check the unobscured
                // portion against independent pixels drawn by the mounted Android controls.
                val visibleHeight = minOf(bounds.bottom, motion.height * 3 / 4) - bounds.top
                val count = bounds.width() * visibleHeight
                var painted = 0
                for (i in 0 until count) {
                    if (live[i] == background[i]) continue
                    painted++
                    if (live[i] != retained[i] || live[i] != detached[i] || live[i] != closing[i]) {
                        fail("${item.id} at pixel $i dark=$dark: live=${live[i]} " +
                            "mounted=${retained[i]} detached=${detached[i]} closing=${closing[i]}")
                    }
                }
                assertTrue("${item.id} drew only $painted face pixels", painted > 64)
                assertFalse(descendants(surface).any { type.isInstance(it) })
                assertNull(popup())
                assertFalse(interaction.pending)
                assertTrue(actions.isEmpty())
            }
        }
    }
}

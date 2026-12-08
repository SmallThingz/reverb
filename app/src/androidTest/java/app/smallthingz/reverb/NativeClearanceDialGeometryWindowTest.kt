package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Picture
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeClearanceDialGeometryWindowTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun FrameLayout.rect(view: View) = Rect(0, 0, view.width, view.height).apply {
        offsetDescendantRectToMyCoords(view, this)
    }

    private fun Picture.crop(rect: Rect): IntArray {
        val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        return try {
            Canvas(bitmap).apply { translate(-rect.left.toFloat(), -rect.top.toFloat()); drawPicture(this@crop) }
            IntArray(rect.width() * rect.height()).also {
                bitmap.getPixels(it, 0, rect.width(), 0, 0, rect.width(), rect.height())
            }
        } finally { bitmap.recycle() }
    }

    private fun checkMount(route: String, narrow: Boolean, rtl: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val initial = Configuration(activity.resources.configuration)
        val fitWidth = if (narrow) 9 else 104
        val scale = if (narrow) 1.8f else 1f
        var renderer: NativeReverbWindow? = null
        lateinit var host: FrameLayout
        lateinit var page: NativePage
        try {
            runOnDeviceMain {
                val config = Configuration(initial).apply {
                    setLocale(if (rtl) Locale.forLanguageTag("ar") else Locale.FRENCH)
                    fontScale = scale
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
                val density = activity.resources.displayMetrics.density
                host = FrameLayout(activity).apply {
                    layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                }
                activity.setContentView(FrameLayout(activity).apply { addView(host, (360 * density).roundToInt(), -1) })
                val body = NativePage("", listOf(
                    NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration"),
                    NativeItem("clearance.fit", activity.getString(R.string.silence_fit_description), "18.0", "settings-clearance"),
                    NativeItem("after", "Following control"),
                ))
                page = if (route == "settings") body else body.copy(onboardingPager = NativeOnboardingPagerModel<NativePage, NativeItem>(
                    listOf(NativePage("", emptyList()), NativePage("", emptyList()), body), emptyList(),
                    currentPage = 2, settledPage = 2, offsetFraction = 0f, targetPage = null, moving = false,
                    visible = true, vertical = listOf(0, 0, 0), enabled = true,
                    onPosition = { _, _, _, _, _ -> }, onVertical = { _, _ -> }, clearanceSession = Any()))
                renderer = NativeReverbWindow(activity, host, NativeBlobBinding(activity),
                    NativeSettingsGeometry(clearanceWidthDp = fitWidth)) { _, _ -> error("Measuring changed the draft") }
                renderer!!.setStarted(true)
                renderer!!.present(route, page)
            }
            var ready = false
            val deadline = SystemClock.uptimeMillis() + 5000
            do {
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    ready = host.findViewWithTag<ClearanceDial>("clearance.fit")?.let {
                        it.isLaidOut && it.height > 0 && it.getGlobalVisibleRect(Rect()) && it.hasWindowFocus()
                    } == true
                }
                if (!ready) SystemClock.sleep(16)
            } while (!ready && SystemClock.uptimeMillis() < deadline)
            assertTrue("Mounted $route fit", ready)
            runOnDeviceMain {
                val dial = host.findViewWithTag<ClearanceDial>("clearance.fit")
                val label = dial.getChildAt(0) as TextView
                val press = descendants(host).filterIsInstance<TextView>().single { it.text.toString() == "Calibrate" }
                val after = descendants(host).filterIsInstance<TextView>().single { it.text.toString() == "Following control" }
                val density = dial.resources.displayMetrics.density
                assertEquals((fitWidth * density).roundToInt(), dial.width)
                val natural = maxOf((64 * density).roundToInt(), label.measuredHeight + (24 * density).roundToInt())
                val bounds = host.rect(dial)
                val pressBounds = host.rect(press)
                assertEquals(pressBounds.top, bounds.top)
                assertEquals(pressBounds.bottom, bounds.bottom)
                if (rtl) assertTrue(bounds.right <= pressBounds.left) else assertTrue(pressBounds.right <= bounds.left)
                assertTrue(host.rect(after).top >= bounds.bottom)
                assertTrue(bounds.height() >= natural)
                if (narrow) {
                    assertTrue("Fixture must exceed the old font-scaled slot", natural > (72 * scale * density).roundToInt() + 1)
                    assertEquals(natural, bounds.height())
                    assertTrue(label.lineCount > 1)
                }
                assertTrue(label.bottom <= dial.height)
                val last = label.layout.getLineBottom(label.lineCount - 1)
                assertTrue(label.top + label.totalPaddingTop + last <= dial.height)
                val node = dial.createAccessibilityNodeInfo()
                assertEquals(activity.getString(R.string.silence_fit_description), node.contentDescription)
                assertEquals(activity.getString(R.string.silence_fit_value, 18), AccessibilityNodeInfoCompat.wrap(node).stateDescription)

                val window = requireNotNull(renderer)
                val labelBounds = host.rect(label)
                // Use the last line only. A cropped dial can paint its first lines correctly.
                labelBounds.top += label.totalPaddingTop + label.layout.getLineTop(label.lineCount - 1)
                labelBounds.bottom = minOf(labelBounds.bottom, bounds.bottom)
                val ink: IntArray
                val muted: IntArray
                if (route == "settings") {
                    // A following-label change forces a detached preview instead of copying the live plane.
                    val preview = page.copy(items = page.items.dropLast(1) + page.items.last().copy(label = "Preview"))
                    ink = requireNotNull(window.motionPreview(route, preview)).crop(labelBounds)
                    val disabled = preview.copy(items = preview.items.map { if (it.id == "clearance.fit") it.copy(enabled = false) else it })
                    muted = requireNotNull(window.motionPreview(route, disabled)).crop(labelBounds)
                } else {
                    ink = requireNotNull(window.motionPreview(route, page)).crop(labelBounds)
                    muted = try {
                        dial.alpha = 0f
                        requireNotNull(window.motionPreview(route, page)).crop(labelBounds)
                    } finally { dial.alpha = 1f }
                }
                assertTrue("Preview paints the last line of the $route fit label", ink.indices.any { ink[it] != muted[it] })
            }
        } finally {
            runOnDeviceMain {
                try { renderer?.close() } finally {
                    @Suppress("DEPRECATION")
                    activity.resources.updateConfiguration(initial, activity.resources.displayMetrics)
                    activity.finish()
                }
            }
        }
    }

    @Test fun settingsFitUsesItsPlacedWidthForTheLiveAndDetachedLastLine() {
        for (rtl in listOf(false, true)) for (narrow in listOf(false, true)) checkMount("settings", narrow, rtl)
    }

    @Test fun onboardingAudioFitUsesItsPlacedWidthForThePairedPressAndPreview() {
        for (rtl in listOf(false, true)) for (narrow in listOf(false, true)) checkMount("onboarding", narrow, rtl)
    }
}

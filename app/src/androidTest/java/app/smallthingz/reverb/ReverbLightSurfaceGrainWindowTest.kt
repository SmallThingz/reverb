package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.activity.ComponentDialog
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ReverbLightSurfaceGrainWindowTest {
    private fun verifyAboutCorners(window: Window, bounds: Rect, density: Float) {
        val image = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888)
        val copied = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        try {
            PixelCopy.request(window, bounds, image, {
                result = it
                copied.countDown()
            }, Handler(Looper.getMainLooper()))
            assertTrue("About window copy timed out", copied.await(5, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, result)
            val radius = 32f * density
            for (right in listOf(false, true)) {
                fun x(offset: Int) = if (right) image.width - 1 - offset else offset
                assertEquals("Square top corner", 255, Color.alpha(image.getPixel(x(1), 1)))
                // Verify the entire lower arc away from its antialiased boundary.
                for (dy in 0 until radius.toInt()) for (dx in 0 until radius.toInt()) {
                    val distance = kotlin.math.hypot(radius - dx - .5f, radius - dy - .5f)
                    if (kotlin.math.abs(distance - radius) < 2f) continue
                    val alpha = Color.alpha(image.getPixel(x(dx), image.height - 1 - dy))
                    assertEquals("Lower arc at ($dx,$dy)", if (distance < radius) 255 else 0, alpha)
                }
            }
        } finally { image.recycle() }
    }

    // Use the real Rust AndroidTarget link and window. Only the final launch transport is synthetic.
    @Test fun nativeAboutRepositoryLinkAcceptsDeclinesAndRejectsStaleClicks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val host = object : NativeScreenHost {
            override val activity = activity
            override val effectiveDark = false
            override fun navigate(route: String) = error(route)
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        var attempts = 0
        var decline = true
        val about = NativeAboutScreen(host, launchIntent = { intent ->
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://github.com/SmallThingz/reverb", intent.dataString)
            attempts++
            if (decline) throw android.content.ActivityNotFoundException("synthetic decline")
        })
        try {
            runOnDeviceMain {
                fun root() = checkNotNull(about.mountedCloseControl()).rootView
                fun link() = checkNotNull(root().findViewById<ViewGroup>(R.id.about_repository).getChildAt(0))
                about.start()
                val stale = link()
                assertTrue(stale.performClick())
                assertEquals(1, attempts)
                assertEquals(android.view.View.VISIBLE, root().findViewById<android.view.View>(R.id.about_error).visibility)
                assertTrue(about.saveState().getBoolean("link_failed"))
                about.stop(); about.start()
                decline = false
                stale.performClick()
                assertEquals(1, attempts)
                assertTrue(link().performClick())
                assertEquals(2, attempts)
                assertEquals(android.view.View.GONE, root().findViewById<android.view.View>(R.id.about_error).visibility)
            }
        } finally {
            runOnDeviceMain { try { about.close() } finally { activity.finish() } }
        }
    }

    @Test fun aboutAndSheetUseSharedModalRecipesWithLightGrain() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        var dark = false
        val host = object : NativeScreenHost {
            override val activity = activity
            override val effectiveDark get() = dark
            override fun navigate(route: String) = error(route)
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val about = NativeAboutScreen(host)
        val confirmation = NativeConfirmationWindow(activity, confirmationWindowResources) { false }
        val sheet = NativeConfirmationSheet("Confirm", "Message", listOf(NativeItem("cancel", "Cancel")), "cancel")
        fun dialog(owner: Any) = owner.javaClass.getDeclaredField("dialog").let {
            it.isAccessible = true
            it.get(owner) as ComponentDialog
        }
        fun aboutDialog(): ComponentDialog =
            checkNotNull(about.mountedCloseControl()).findViewTreeOnBackPressedDispatcherOwner() as ComponentDialog
        var retained: ScrollView? = null
        var scroll = 0
        val originalBounds = Rect()
        val bounds = Rect()
        lateinit var aboutWindow: Window
        var light: IntArray? = null
        var tile: android.graphics.Bitmap? = null
        try {
            for (step in listOf(false, true, false)) {
                runOnDeviceMain {
                    dark = step
                    if (retained == null) about.start() else about.themeChanged()
                    if (retained == null) {
                        val panel = requireNotNull(aboutDialog().findViewById<ScrollView>(R.id.about_scroll))
                        panel.layoutParams = panel.layoutParams.apply {
                            height = (120 * panel.resources.displayMetrics.density).roundToInt()
                        }
                    }
                    confirmation.bind(sheet, step)
                }
                instrumentation.waitForIdleSync()
                runOnDeviceMain {
                    val panel = requireNotNull(aboutDialog().findViewById<ScrollView>(R.id.about_scroll))
                    aboutWindow = requireNotNull(aboutDialog().window)
                    val origin = IntArray(2)
                    panel.getLocationInWindow(origin)
                    bounds.set(origin[0], origin[1], origin[0] + panel.width, origin[1] + panel.height)
                    val screen = IntArray(2)
                    panel.getLocationOnScreen(screen)
                    val viewport = Rect(screen[0], screen[1], screen[0] + panel.width, screen[1] + panel.height)
                    if (retained == null) {
                        originalBounds.set(viewport)
                        panel.scrollTo(0, (32 * panel.resources.displayMetrics.density).roundToInt())
                        scroll = panel.scrollY
                        assertTrue("Fixture must scroll", scroll > 0)
                    } else {
                        assertEquals("About viewport position and size", originalBounds, viewport)
                        assertEquals("About scroll offset", scroll, panel.scrollY)
                    }
                    val bottom = dialog(confirmation)
                    val handle = requireNotNull(bottom.findViewById<ViewGroup>(R.id.confirm_handle))
                    val sheetPanel = generateSequence(handle.parent) { it.parent }.filterIsInstance<ScrollView>().first()
                    val mark = handle.getChildAt(0)
                    val density = mark.resources.displayMetrics.density
                    assertEquals((2 * density).roundToInt(), mark.height)
                    assertEquals((16 * density).roundToInt(), mark.top)
                    assertEquals(mark.top, handle.height - mark.bottom)
                    val reference = ReverbMaterialBinding.windowEdge(panel, step, false)
                    val pixels = materialStrip(reference)
                    assertTrue("Backdrop texture must be visible", pixels.toSet().size > 1)
                    assertArrayEquals("About must draw the page recipe", pixels, materialStrip(panel.background))
                    assertArrayEquals("Confirmation must draw the page recipe", pixels, materialStrip(sheetPanel.background))
                    for ((surface, label) in listOf(panel to R.id.about_name, sheetPanel to R.id.confirm_title)) {
                        assertTrue(surface.clipToOutline)
                        val ink = surface.findViewById<TextView>(label).currentTextColor
                        for (color in pixels.toSet()) assertTrue(ColorUtils.calculateContrast(ink, color) >= 4.5)
                    }
                    if (retained == null) {
                        retained = panel
                        light = pixels
                        tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
                    } else {
                        assertSame("About keeps the scroll and clip host on theme rebind", retained, panel)
                        assertSame(tile, ReverbMaterialBinding.cachedGrain())
                        if (!step) assertArrayEquals(light, pixels)
                    }
                }
                instrumentation.waitForIdleSync()
                verifyAboutCorners(aboutWindow, bounds, activity.resources.displayMetrics.density)
            }
        } finally {
            runOnDeviceMain { try { confirmation.close() } finally { try { about.close() } finally { activity.finish() } } }
        }
    }
}

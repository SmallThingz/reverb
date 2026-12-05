package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AboutPageMaterialShadow::class, AboutFontUnitsShadow::class],
    instrumentedPackages = ["app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding", "app.smallthingz.nativecomponents.reverb.TypographyJni"])
class NativeAboutScreenTest {
    private var mode = AppThemeMode.SYSTEM
    private var systemDark = false
    private val host = object : NativeScreenHost {
        override val effectiveDark get() = mode.nativeIsDark(systemDark)
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override fun navigate(route: String) = error("Unexpected navigation")
        override fun invalidate() {}
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
    }
    private lateinit var sheet: ComponentDialog
    private var selectedTheme = 0
    private var dialogFontScale = 1f
    private val screen = NativeAboutScreen(host) { theme ->
        selectedTheme = theme
        val context = if (dialogFontScale == 1f) host.activity else ContextThemeWrapper(host.activity, theme).apply {
            applyOverrideConfiguration(Configuration().apply { fontScale = dialogFontScale })
        }
        ComponentDialog(context, theme).apply {
            setContentView(R.layout.native_about_sheet)
            sheet = this
        }
    }

    private fun assertSheetTheme(setting: AppThemeMode, night: Boolean, expected: Int) {
        mode = setting
        systemDark = night
        screen.start()
        try {
            assertEquals(expected, selectedTheme)
            val attributes = sheet.context.obtainStyledAttributes(intArrayOf(
                android.R.attr.textColorPrimary, android.R.attr.textColorSecondary, android.R.attr.colorError))
            try {
                listOf(R.id.about_name, R.id.about_version, R.id.about_error).forEachIndexed { index, id ->
                    val label = requireNotNull(sheet.findViewById<TextView>(id))
                    val colors = requireNotNull(attributes.getColorStateList(index))
                    assertEquals(colors.getColorForState(label.drawableState, colors.defaultColor), label.currentTextColor)
                }
            } finally {
                attributes.recycle()
            }
        } finally {
            screen.close()
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-notnight-mdpi")
    fun aboutSheetMatchesReleasedMarkAndTextAtOddMdpiWidth() {
        assertReleasedSheet(contentWidth = 401, densityDpi = 160)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-night-464dpi")
    fun aboutSheetMatchesReleasedMarkAndTextAt248PhysicalPixels() {
        systemDark = true
        assertReleasedSheet(contentWidth = 248, densityDpi = 464)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "en-notnight-mdpi")
    fun aboutSheetUsesReleasedBaselinesAtEnlargedFontScale() {
        dialogFontScale = 1.3f
        assertReleasedSheet(contentWidth = 92, densityDpi = 160)
    }

    private fun assertReleasedSheet(contentWidth: Int, densityDpi: Int) {
        // Keep the package version deterministic even when a host manifest omits versionName.
        val packages = host.activity.packageManager
        val info = packages.getPackageInfo(host.activity.packageName, 0)
        if (info.versionName != "0.1.4") {
            info.versionName = "0.1.4"
            shadowOf(packages).installPackage(info)
        }
        screen.start()
        try {
            val scroll = requireNotNull(sheet.findViewById<ScrollView>(R.id.about_scroll))
            val mark = requireNotNull(sheet.findViewById<ImageView>(R.id.about_brand))
            val name = requireNotNull(sheet.findViewById<TextView>(R.id.about_name))
            val version = requireNotNull(sheet.findViewById<TextView>(R.id.about_version))
            val repository = requireNotNull(sheet.findViewById<View>(R.id.about_repository))
            val metrics = scroll.resources.displayMetrics
            assertEquals(densityDpi, metrics.densityDpi)
            assertEquals(dialogFontScale, scroll.resources.configuration.fontScale, 0f)
            fun dp(value: Int) = (value * metrics.density).roundToInt()
            val width = contentWidth + 2 * dp(24)
            scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            scroll.layout(0, 0, width, scroll.measuredHeight)
            fun bounds(view: View) = Rect(0, 0, view.width, view.height).also {
                scroll.offsetDescendantRectToMyCoords(view, it)
            }
            val markWidth = minOf(dp(104), contentWidth)
            val markLeft = dp(24) + ((contentWidth - markWidth) / 2f).roundToInt()
            val markBounds = Rect(markLeft, dp(12), markLeft + markWidth, dp(12) + dp(104))
            assertEquals("mounted brand bounds", markBounds, bounds(mark))
            assertTrue(mark.clipToOutline)
            assertFalse(mark.isForceDarkAllowed)
            val outline = Outline().also { requireNotNull(mark.outlineProvider).getOutline(mark, it) }
            val outlineRect = Rect()
            assertTrue(outline.getRect(outlineRect))
            assertEquals(Rect(0, 0, markWidth, dp(104)), outlineRect)
            assertEquals(markWidth / 2f, outline.radius, 0f)

            val nameHeight = ReleasedAboutReference.assertLabel(name, "Reverb", contentWidth, headline = true)
            val versionHeight = ReleasedAboutReference.assertLabel(version, "Version 0.1.4", contentWidth, headline = false)
            if (dialogFontScale == 1.3f) assertTrue("enlarged version must wrap", version.lineCount > 1)
            val nameTop = markBounds.bottom + dp(14)
            val versionTop = nameTop + nameHeight + dp(2)
            for ((label, top) in listOf(name to nameTop, version to versionTop)) {
                val left = ((width - label.measuredWidth) / 2f).roundToInt()
                assertEquals(Rect(left, top, left + label.measuredWidth, top + label.measuredHeight), bounds(label))
            }
            assertEquals("repository top", versionTop + versionHeight + dp(18), bounds(repository).top)

            // Capture the owned sheet after normal parent placement, including all four clipped corners.
            val actual = Bitmap.createBitmap(markWidth, dp(104), Bitmap.Config.ARGB_8888)
            val expected = Bitmap.createBitmap(markWidth, dp(104), Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(actual)
                canvas.translate(-markBounds.left.toFloat(), -markBounds.top.toFloat())
                scroll.draw(canvas)
                ReleasedAboutReference.drawMark(mark.resources, Canvas(expected), markWidth, dp(104))
                val actualPixels = IntArray(markWidth * dp(104))
                val expectedPixels = IntArray(actualPixels.size)
                actual.getPixels(actualPixels, 0, markWidth, 0, 0, markWidth, dp(104))
                expected.getPixels(expectedPixels, 0, markWidth, 0, 0, markWidth, dp(104))
                assertArrayEquals("mounted brand ARGB at ${markWidth}x${dp(104)}", expectedPixels, actualPixels)
            } finally {
                actual.recycle()
                expected.recycle()
            }
        } finally {
            screen.close()
        }
    }

    @Test fun explicitPaletteOverridesTheSystemInBothDirections() {
        assertSheetTheme(AppThemeMode.LIGHT, true, R.style.NativeAboutLight)
        assertSheetTheme(AppThemeMode.DARK, false, R.style.NativeAboutDark)
    }

    @Test fun systemPaletteFollowsTheCurrentModeWhenReopened() {
        assertSheetTheme(AppThemeMode.SYSTEM, false, R.style.NativeAboutLight)
        assertSheetTheme(AppThemeMode.SYSTEM, true, R.style.NativeAboutDark)
    }

    @Test fun liveThemeChangePreservesScrollAndOnlyUserDismissalPopsCaller() {
        var pops = 0
        host.activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { pops++ }
        })
        fun compactViewport(): ScrollView {
            val view = requireNotNull(sheet.findViewById<ScrollView>(R.id.about_scroll))
            view.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(90, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 360, 90)
            return view
        }
        screen.start()
        val viewport = compactViewport()
        viewport.scrollTo(0, 32)
        val position = IntArray(2).also(viewport::getLocationOnScreen)
        val name = requireNotNull(sheet.findViewById<TextView>(R.id.about_name))
        val originalInk = name.currentTextColor
        val original = sheet
        screen.themeChanged()
        assertSame(original, sheet)
        systemDark = true
        screen.themeChanged()
        assertSame(original, sheet)
        assertSame(viewport, sheet.findViewById<ScrollView>(R.id.about_scroll))
        assertEquals(32, viewport.scrollY)
        assertArrayEquals(position, IntArray(2).also(viewport::getLocationOnScreen))
        val colors = ContextThemeWrapper(host.activity, R.style.NativeAboutDark)
            .obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary))
        try {
            val expected = requireNotNull(colors.getColorStateList(0))
            assertEquals(expected.getColorForState(name.drawableState, expected.defaultColor), name.currentTextColor)
            assertNotEquals(originalInk, name.currentTextColor)
        } finally { colors.recycle() }
        systemDark = false
        screen.themeChanged()
        assertSame(original, sheet)
        assertSame(viewport, sheet.findViewById<ScrollView>(R.id.about_scroll))
        assertEquals(originalInk, name.currentTextColor)
        assertEquals(32, viewport.scrollY)
        assertArrayEquals(position, IntArray(2).also(viewport::getLocationOnScreen))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, pops)
        sheet.onBackPressedDispatcher.onBackPressed()
        systemDark = false
        screen.themeChanged()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, pops)
        assertFalse(sheet.isShowing)
    }

    @Test fun repositoryIsAnExplicitFixedAndroidIntent() {
        screen.start()
        val activity = shadowOf(host.activity)
        assertNull(activity.nextStartedActivity)
        screen.action("repository", "https://example.org")
        val intent = activity.nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://github.com/SmallThingz/reverb", intent.dataString)
        screen.stop()
        screen.action("repository", "")
        assertNull(activity.nextStartedActivity)
    }

    @Test fun compactViewportRestoresMigratedScrollAndExpandedViewportClampsIt() {
        screen.restoreState(Bundle().apply { putInt("about_scroll", 42) })
        screen.start()
        val viewport = requireNotNull(sheet.findViewById<ScrollView>(R.id.about_scroll))
        fun resize(height: Int) {
            viewport.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            viewport.layout(0, 0, 360, height)
        }
        resize(90)
        assertEquals(42, viewport.scrollY)
        assertEquals(42, screen.saveState().getInt("about_scroll"))
        resize(2000)
        assertEquals(0, viewport.scrollY)
        screen.close()
    }

    @Test fun restoredCallerRetainsItsScrollAndNonAsciiLabels() {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            fun string(text: String) {
                val encoded = text.toByteArray(Charsets.UTF_8)
                out.writeInt(encoded.size)
                out.write(encoded)
            }
            string("home")
            string("Reverb")
            out.writeInt(1)
            listOf("nav:about", "À propos", "", "button").forEach(::string)
            out.writeBoolean(true)
            out.writeBoolean(false)
        }
        val saved = NativeAboutBackdrop.save(bytes.toByteArray(), 17)
        val caller = requireNotNull(NativeAboutBackdrop.restore(saved))
        assertEquals("home", caller.route)
        assertEquals("À propos", caller.page.items.single().label)
        assertEquals(17, caller.scroll)
        assertNull(NativeAboutBackdrop.restore(NativeAboutBackdrop.save(byteArrayOf(0), 0)))
    }

    @Test fun stoppingAndRestartingDoesNotPopCallerAndSystemBackPopsOnce() {
        var dismissals = 0
        host.activity.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { dismissals++ }
        })
        assertNull(screen.mountedCloseControl())
        screen.start()
        val first = requireNotNull(sheet.findViewById<View>(R.id.about_handle))
        assertSame(first, screen.mountedCloseControl())
        screen.stop()
        assertNull(screen.mountedCloseControl())
        screen.start()
        val current = requireNotNull(sheet.findViewById<View>(R.id.about_handle))
        assertNotSame(first, current)
        assertSame(current, screen.mountedCloseControl())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, dismissals)
        sheet.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, dismissals)
        assertNull(screen.mountedCloseControl())
        assertFalse(screen.back())
    }
}

/** Device coverage exercises the real JNI drawable. Keep dialog layout, theme resources and Back real here. */
@Implements(ReverbMaterialBinding::class, isInAndroidSdk = false)
class AboutPageMaterialShadow {
    companion object {
        @Suppress("UNUSED_PARAMETER")
        @JvmStatic @Implementation fun windowEdge(host: View, dark: Boolean, status: Boolean): Drawable =
            ColorDrawable(android.graphics.Color.TRANSPARENT)
    }
}

// Replace only the unit-conversion JNI crossing. Production role binding and Leading stay active.
// Native-ui's 1.30 table maps the About roles' 14sp and 24sp to 18.8dp and 26.4dp.
@Implements(className = "app.smallthingz.nativecomponents.reverb.TypographyJni", isInAndroidSdk = false)
class AboutFontUnitsShadow {
    companion object {
        @JvmStatic @Implementation fun convert(value: Float, density: Float, fontScale: Float, inverse: Boolean): Float {
            if (fontScale == 1f) return if (inverse) value / density else value * density
            require(fontScale == 1.3f)
            val sp = floatArrayOf(0f, 8f, 10f, 12f, 14f, 18f, 20f, 24f, 30f, 100f)
            val dp = floatArrayOf(0f, 10.4f, 13f, 15.6f, 18.8f, 21.6f, 23.6f, 26.4f, 30f, 100f)
            val from = if (inverse) dp else sp
            val to = if (inverse) sp else dp
            val input = if (inverse) value / density else value
            require(input in 0f..100f)
            val hi = from.indexOfFirst { it >= input }
            val converted = if (hi == 0 || from[hi] == input) to[hi] else {
                val fraction = (input - from[hi - 1]) / (from[hi] - from[hi - 1])
                to[hi - 1] + fraction * (to[hi] - to[hi - 1])
            }
            return if (inverse) converted else converted * density
        }
    }
}

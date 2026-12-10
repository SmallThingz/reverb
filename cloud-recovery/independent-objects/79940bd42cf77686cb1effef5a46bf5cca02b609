package app.smallthingz.reverb

import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.ContextThemeWrapper
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [AboutPageMaterialShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbMaterialBinding"])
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
    private val screen = NativeAboutScreen(host) { theme ->
        selectedTheme = theme
        ComponentDialog(host.activity, theme).apply {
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

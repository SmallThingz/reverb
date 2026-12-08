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
        val about = createNativeAboutScreen(host, launchIntent = { intent ->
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
        val about = createNativeAboutScreen(host)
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

    @Test fun mountedRepositoryKeepsTwoLogicalLabelsAndOnlyTheCurrentRowCanActivate() {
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
        val intents = mutableListOf<Intent>()
        val about = createNativeAboutScreen(host, launchIntent = { intents.add(it) })
        fun row(): ViewGroup {
            val slot = requireNotNull(about.mountedCloseControl()).rootView.findViewById<ViewGroup>(R.id.about_repository)
            assertEquals(1, slot.childCount)
            return slot.getChildAt(0) as ViewGroup
        }
        fun dialogWindow(): Window = requireNotNull((requireNotNull(about.mountedCloseControl())
            .findViewTreeOnBackPressedDispatcherOwner() as ComponentDialog).window)
        lateinit var mountedWindow: Window
        lateinit var first: ViewGroup
        var retainedLabels: List<TextView>? = null
        try {
            runOnDeviceMain { about.start(); first = row() }
            for (rtl in listOf(false, true)) {
                var requestedWidth = 0
                runOnDeviceMain {
                    dark = rtl
                    about.themeChanged()
                    assertSame(first, row())
                    first.layoutDirection = if (rtl) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
                    mountedWindow = dialogWindow()
                    requestedWidth = ((if (rtl) 184 else 312) * first.resources.displayMetrics.density).roundToInt()
                    mountedWindow.setLayout(requestedWidth, -2)
                }
                withReadyRepositoryRow(first, mountedWindow, "layout at width=$requestedWidth rtl=$rtl", {
                    val direction = if (rtl) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
                    val glyph = first.getChildAt(0)
                    val pad = (18 * first.resources.displayMetrics.density).roundToInt()
                    mountedWindow.decorView.width == requestedWidth && first.layoutDirection == direction &&
                        first.width == (first.parent as ViewGroup).width &&
                        (if (rtl) first.width - glyph.right else glyph.left) == pad
                }) {
                    val face = row()
                    assertSame(first, face)
                    assertTrue(face.isAttachedToWindow && face.isShown && face.isClickable && face.isFocusable)
                    val children = (0 until face.childCount).map(face::getChildAt)
                    val labels = children.filterIsInstance<TextView>()
                    assertEquals(listOf(activity.getString(R.string.github_repo), "SmallThingz/reverb"),
                        labels.map { it.text.toString() })
                    retainedLabels?.zip(labels)?.forEach { (previous, current) -> assertSame(previous, current) }
                    retainedLabels = labels
                    val (title, slug) = labels
                    val click = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
                    for (view in children + face) {
                        val node = view.createAccessibilityNodeInfo()
                        try {
                            assertEquals(view === face, node.actionList.contains(click))
                            assertEquals(view === face, view.isClickable)
                            assertEquals(view === face, view.isFocusable)
                        } finally { node.recycle() }
                    }
                    val metrics = face.resources.displayMetrics
                    fun dp(n: Int) = (n * metrics.density).roundToInt()
                    fun sp(n: Float) = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, n, metrics)
                    assertEquals(sp(14f), title.textSize, 1f)
                    assertEquals(sp(12f), slug.textSize, 1f)
                    assertEquals(500, title.typeface.weight)
                    assertEquals(400, slug.typeface.weight)
                    assertEquals(sp(.1f) / sp(14f), title.letterSpacing, .001f)
                    assertEquals(0f, slug.letterSpacing, .0001f)
                    assertFalse(title.includeFontPadding || slug.includeFontPadding)
                    fun color(light: Int, night: Int) = face.context.getColor(if (dark) night else light)
                    val (ink, muted) = when {
                        android.os.Build.VERSION.SDK_INT >= 34 ->
                            color(android.R.color.system_on_surface_light, android.R.color.system_on_surface_dark) to
                                color(android.R.color.system_on_surface_variant_light, android.R.color.system_on_surface_variant_dark)
                        android.os.Build.VERSION.SDK_INT >= 31 ->
                            color(android.R.color.system_neutral2_900, android.R.color.system_neutral2_100) to
                                color(android.R.color.system_neutral2_700, android.R.color.system_neutral2_200)
                        dark -> 0xffe6e0e9.toInt() to 0xffcac4d0.toInt()
                        else -> 0xff1d1b20.toInt() to 0xff49454f.toInt()
                    }
                    assertEquals(ink, title.currentTextColor)
                    assertEquals(muted, slug.currentTextColor)
                    assertNotEquals(title.currentTextColor, slug.currentTextColor)
                    val start = dp(18) + dp(24) + dp(14)
                    for (text in labels) {
                        assertEquals(start, if (rtl) face.width - text.right else text.left)
                        assertTrue(text.width in 1..(face.width - dp(18) - start))
                    }
                    val stack = title.height + slug.height
                    assertEquals(title.bottom, slug.top)
                    assertEquals((face.height - stack + 1) / 2, title.top)
                    assertEquals(maxOf(dp(48), maxOf(dp(24), stack) + 2 * dp(15)), face.height)
                    if (rtl) assertTrue("The narrow dialog must exercise multiline height", labels.any { it.lineCount > 1 })
                }
            }
            lateinit var current: ViewGroup
            runOnDeviceMain {
                about.stop()
                about.start()
                current = row()
                mountedWindow = dialogWindow()
                assertFalse(first.isAttachedToWindow)
                first.performClick()
                assertTrue(intents.isEmpty())
                assertNotSame(first, current)
            }
            withReadyRepositoryRow(current, mountedWindow, "replacement dialog focus", {
                current.hasWindowFocus() && mountedWindow.decorView.hasWindowFocus()
            }) {
                assertSame(current, row())
                assertSame(mountedWindow, dialogWindow())
                assertTrue(current.requestFocusFromTouch())
                assertTrue(current.isFocused && current.hasWindowFocus())
                assertSame(current, mountedWindow.decorView.findFocus())
                val down = android.os.SystemClock.uptimeMillis()
                for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
                    val key = android.view.KeyEvent(down, android.os.SystemClock.uptimeMillis(), action,
                        android.view.KeyEvent.KEYCODE_DPAD_CENTER, 0)
                    assertTrue(mountedWindow.decorView.dispatchKeyEvent(key))
                    if (action == android.view.KeyEvent.ACTION_DOWN) assertTrue(intents.isEmpty())
                }
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val intent = intents.single()
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals("https://github.com/SmallThingz/reverb", intent.dataString)
            }
        } finally { runOnDeviceMain { try { about.close() } finally { activity.finish() } } }
    }

    @Test fun repositoryFactoryMeasuresLocalFontScaleAndClippedGlyph() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        try {
            runOnDeviceMain {
                ReverbAndroidRuntime.ensureLoaded()
                val exact = android.view.View.MeasureSpec.EXACTLY
                val free = android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
                var normalTitle = 0f
                var normalSlug = 0f
                var commonWidth = 0
                for (scale in listOf(1f, 2f)) {
                    val rtl = scale == 2f
                    val theme = if (rtl) R.style.NativeAboutDark else R.style.NativeAboutLight
                    val local = android.view.ContextThemeWrapper(activity, theme)
                    local.applyOverrideConfiguration(android.content.res.Configuration().apply {
                        densityDpi = 420
                        fontScale = scale
                        setLocale(java.util.Locale.ENGLISH)
                        setLayoutDirection(if (rtl) java.util.Locale.forLanguageTag("ar") else java.util.Locale.ENGLISH)
                    })
                    val dialog = app.smallthingz.nativecomponents.reverb.DialogFeedbackJni.createAboutRepositoryDialog(
                        { error("Measurement must never activate the link") }, local, theme, R.layout.native_about_sheet,
                        R.id.about_repository, R.drawable.ic_github, local.getString(R.string.native_about_title),
                        local.getString(R.string.github_repo), "SmallThingz/reverb",
                        reverbTypography)
                    try {
                        val slot = requireNotNull(dialog.findViewById<ViewGroup>(R.id.about_repository))
                        val row = slot.getChildAt(0) as ViewGroup
                        row.layoutDirection = if (rtl) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
                        assertEquals(420, row.resources.displayMetrics.densityDpi)
                        assertEquals(scale, row.resources.configuration.fontScale, 0f)
                        val icon = row.getChildAt(0) as android.widget.ImageView
                        val title = row.getChildAt(1) as TextView
                        val slug = row.getChildAt(2) as TextView
                        assertNotNull(icon.drawable)
                        // Released 18/24/14/15/48dp independently rounded at 420dpi: 47/63/37/39/126px.
                        fun measure(w: Int) {
                            row.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, exact), free)
                            val stack = title.measuredHeight + slug.measuredHeight
                            val h = maxOf(126, maxOf(63, stack) + 78)
                            assertEquals(w, row.measuredWidth)
                            assertEquals(h, row.measuredHeight)
                            fun place(height: Int) {
                                row.layout(0, 0, w, height)
                                val glyphW = (w - 94).coerceIn(0, 63)
                                val glyphX = if (rtl) w - 47 - glyphW else 47
                                assertEquals(Rect(glyphX, (height - 63 + 1) / 2, glyphX + glyphW,
                                    (height - 63 + 1) / 2 + 63), Rect(icon.left, icon.top, icon.right, icon.bottom))
                                val textStart = if (rtl) glyphX - 37 else glyphX + glyphW + 37
                                for (label in listOf(title, slug)) {
                                    assertEquals(textStart, if (rtl) label.right else label.left)
                                    assertTrue(label.width in 0..maxOf(0, w - 94 - glyphW - 37))
                                }
                                assertEquals((height - stack + 1) / 2, title.top)
                                assertEquals(title.bottom, slug.top)
                            }
                            place(h)
                            // One extra physical pixel toggles parity; floor centering cannot pass both layouts.
                            place(h + 1)
                            place(h)
                        }
                        measure(900)
                        if (!rtl) {
                            assertEquals(1, title.lineCount)
                            normalTitle = title.textSize
                            normalSlug = slug.textSize
                            commonWidth = 94 + 63 + 37 + title.measuredWidth
                        } else {
                            assertTrue(title.textSize > normalTitle && slug.textSize > normalSlug)
                            assertTrue(title.measuredWidth > commonWidth - 194)
                        }
                        measure(commonWidth)
                        if (rtl) assertTrue(title.lineCount > 1) else assertEquals(1, title.lineCount)
                        measure(120)
                        assertEquals(26, icon.width)
                        assertEquals(0, title.width)
                        assertEquals(0, slug.width)
                    } finally { dialog.dismiss() }
                }
            }
        } finally { runOnDeviceMain { activity.finish() } }
    }

    private fun withReadyRepositoryRow(row: ViewGroup, window: Window, stage: String,
                                       ready: () -> Boolean, verify: () -> Unit) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val reached = CountDownLatch(1)
        lateinit var decor: android.view.View
        var registered: android.view.ViewTreeObserver? = null
        fun settled() = row.isAttachedToWindow && row.rootView === decor && row.isLaidOut &&
            !decor.isLayoutRequested && !row.isLayoutRequested && row.width > 0 && row.height > 0 &&
            (0 until row.childCount).all { row.getChildAt(it).isLaidOut && !row.getChildAt(it).isLayoutRequested } && ready()
        fun signal() { if (settled()) reached.countDown() }
        val draw = android.view.ViewTreeObserver.OnPreDrawListener { signal(); true }
        val focus = android.view.ViewTreeObserver.OnWindowFocusChangeListener { signal() }
        try {
            runOnDeviceMain {
                decor = window.decorView
                decor.viewTreeObserver.also {
                    registered = it
                    it.addOnPreDrawListener(draw)
                    it.addOnWindowFocusChangeListener(focus)
                }
                signal() // Don't miss a traversal/focus delivery that completed before registration.
            }
            assertTrue("Timed out waiting for $stage", reached.await(5, TimeUnit.SECONDS))
            runOnDeviceMain {
                assertTrue("Lost $stage before verification", settled())
                verify()
            }
        } finally {
            runOnDeviceMain {
                registered?.let { original ->
                    // A floating observer can be merged into the attached decor's observer.
                    val observer = if (original.isAlive) original else decor.viewTreeObserver
                    if (observer.isAlive) {
                        observer.removeOnPreDrawListener(draw)
                        observer.removeOnWindowFocusChangeListener(focus)
                    }
                }
            }
        }
    }
}

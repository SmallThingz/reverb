package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.NativeFeedbackOverlay
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView

@RunWith(AndroidJUnit4::class)
class NativeFeedbackOverlayTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test
    fun testCardStaysInViewportAndClearsWithoutMovingContent() = runOnDeviceMain {
        val context = instrumentation.targetContext
        val host = FrameLayout(context)
        val viewport = ScrollView(context)
        val content = FrameLayout(context).apply { minimumHeight = 6000 }
        viewport.addView(content)
        host.addView(viewport)
        val overlay = NativeFeedbackOverlay<FeedbackEvent>(host, { it.message }, { it.tone.name }, { reverbTypography })
        overlay.bind(null, "library", false)
        assertEquals(1, host.childCount)
        val event = FeedbackEvent(1L, "Saved recording", FeedbackTone.SUCCESS)
        overlay.bind(event, "library", false)
        fun layout() {
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            host.measure(exact(600), exact(1200))
            host.layout(0, 0, 600, 1200)
        }
        layout()
        val card = host.getChildAt(1) as FrameLayout
        val label = card.getChildAt(0) as TextView
        assertEquals(event.message, label.text.toString())
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, label.accessibilityLiveRegion)
        assertFalse(label.isClickable)
        assertTrue(label.height > 1 && card.top >= 0 && card.bottom < host.height)
        fun cardBounds() = android.graphics.Rect().also {
            label.getDrawingRect(it)
            host.offsetDescendantRectToMyCoords(label, it)
        }
        val position = cardBounds()
        viewport.scrollTo(0, 3000)
        assertEquals(3000, viewport.scrollY)
        assertEquals(position, cardBounds())
        overlay.bind(event, "library", false)
        assertSame(card, host.getChildAt(1))
        overlay.bind(event.copy(id = 2, message = "Delete failed", tone = FeedbackTone.ERROR), "library", true)
        assertEquals(2, host.childCount)
        val replacement = (host.getChildAt(1) as FrameLayout).getChildAt(0) as TextView
        assertEquals("Delete failed", replacement.text.toString())
        overlay.bind(null, "library", true)
        assertEquals(1, host.childCount)
        assertSame(viewport, host.getChildAt(0))
        assertEquals(3000, viewport.scrollY)
    }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 30)
    @Test fun retiredInsetDeliveryCannotRepositionTheReplacementCard() {
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val host = FrameLayout(activity)
                activity.setContentView(host)
                val overlay = NativeFeedbackOverlay<FeedbackEvent>(host, { it.message }, { it.tone.name }, { reverbTypography })
                val event = FeedbackEvent(19L, "Saved selection", FeedbackTone.SUCCESS)
                fun layoutHost() {
                    fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
                    host.measure(exact(640), exact(1280))
                    host.layout(0, 0, 640, 1280)
                }
                fun inset(card: View, px: Int) {
                    card.dispatchApplyWindowInsets(android.view.WindowInsets.Builder()
                        .setInsets(android.view.WindowInsets.Type.navigationBars(),
                            android.graphics.Insets.of(0, 0, 0, px)).build())
                }
                fun checkPosition(card: View, dp: Int, extraPx: Int) {
                    layoutHost()
                    val bottom = host.height - java.lang.Math.round(dp * host.resources.displayMetrics.density) - extraPx
                    assertEquals(bottom, card.bottom)
                    val rootXY = IntArray(2).also(host::getLocationOnScreen)
                    val cardXY = IntArray(2).also(card::getLocationOnScreen)
                    // The visibility animation translates the card independently of layout placement.
                    assertEquals(bottom + card.translationY, (cardXY[1] - rootXY[1] + card.height).toFloat(), 1f)
                }
                try {
                    overlay.bind(event, "library", false)
                    val retired = host.getChildAt(0) as FrameLayout
                    assertTrue(retired.isAttachedToWindow)
                    inset(retired, 17)
                    checkPosition(retired, 20, 17)
                    overlay.bind(event, "incidents", true) // Same event; theme change must replace the card.
                    val current = host.getChildAt(0) as FrameLayout
                    assertNotSame(retired, current)
                    assertFalse(retired.isAttachedToWindow)
                    assertTrue(current.isAttachedToWindow)
                    inset(current, 39)
                    checkPosition(current, 20, 39)
                    // Dispatch to the real retired View's listener. An unguarded listener can poison
                    // navigationBottom without immediately moving current; force it to be used again.
                    inset(retired, 83)
                    overlay.bind(event, "home", true)
                    checkPosition(current, 104, 0)
                    overlay.bind(event, "library", true)
                    assertEquals(1, host.childCount)
                    assertSame(current, host.getChildAt(0))
                    checkPosition(current, 20, 39)
                    val label = current.getChildAt(0) as TextView
                    assertEquals(event.message, label.text.toString())
                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, label.accessibilityLiveRegion)
                    assertFalse(label.isClickable)
                } finally {
                    overlay.reset()
                }
            }
        }
    }

    @Test fun shortPassiveFeedbackFillsTheShellBetweenLogicalGutters() {
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                for (dark in listOf(false, true)) {
                    var normalTextPx = 0f
                    for (scale in floatArrayOf(1f, 1.5f)) {
                        val night = if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES
                            else android.content.res.Configuration.UI_MODE_NIGHT_NO
                        val config = android.content.res.Configuration(activity.resources.configuration).apply {
                            fontScale = scale
                            uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                        }
                        val themed = android.view.ContextThemeWrapper(activity.createConfigurationContext(config),
                            activity.applicationInfo.theme)
                        val host = FrameLayout(themed)
                        activity.setContentView(host)
                        val underneath = android.widget.Button(themed)
                        host.addView(underneath, FrameLayout.LayoutParams(-1, -1))
                        val touches = mutableListOf<Int>()
                        underneath.setOnTouchListener { _, event -> touches.add(event.actionMasked); true }
                        val overlay = NativeFeedbackOverlay<FeedbackEvent>(host, { it.message }, { it.tone.name }, { reverbTypography })
                        fun px(dp: Int) = java.lang.Math.round(dp * host.resources.displayMetrics.density)
                        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
                        try {
                            overlay.bind(FeedbackEvent(31L, "OK", FeedbackTone.SUCCESS), "home", dark)
                            val card = host.getChildAt(1) as FrameLayout
                            val label = card.getChildAt(0) as TextView
                            assertEquals(scale, label.resources.configuration.fontScale, 0f)
                            assertEquals(night, label.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                            if (scale == 1f) normalTextPx = label.textSize
                            else assertTrue("Text must actually scale", label.textSize > normalTextPx)
                            for (width in intArrayOf(320, 600)) for (dir in intArrayOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                                host.layoutDirection = dir
                                host.measure(exact(px(width)), exact(px(480)))
                                host.layout(0, 0, px(width), px(480))
                                assertTrue(card.isAttachedToWindow)
                                assertEquals(dir, label.layoutDirection)
                                assertEquals(px(18), card.left)
                                assertEquals(host.width - px(18), card.right)
                                assertEquals(host.width - 2 * px(18), card.measuredWidth)
                                assertEquals(0, label.left)
                                assertEquals(card.width, label.right)
                                assertEquals(px(if (dir == View.LAYOUT_DIRECTION_LTR) 16 else 8), label.paddingLeft)
                                assertEquals(px(if (dir == View.LAYOUT_DIRECTION_LTR) 8 else 16), label.paddingRight)
                                assertEquals(px(8), label.paddingTop)
                                assertEquals(px(8), label.paddingBottom)
                                assertTrue(label.width / 4 > label.paint.measureText("OK") + px(16))
                                val node = label.createAccessibilityNodeInfo()
                                try {
                                    assertEquals("OK", node.text.toString())
                                    assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
                                    assertFalse(node.isClickable)
                                    val bounds = android.graphics.Rect()
                                    node.getBoundsInParent(bounds)
                                    assertEquals(label.width, bounds.width())
                                    assertEquals(label.height, bounds.height())
                                } finally { node.recycle() }

                                // Draw the real card in local space so an entering parent-composited fade
                                // cannot erase the sample. Crop one shell-width scanline through its middle.
                                val strip = android.graphics.Bitmap.createBitmap(host.width, 1, android.graphics.Bitmap.Config.ARGB_8888)
                                try {
                                    val canvas = android.graphics.Canvas(strip)
                                    canvas.translate(card.left.toFloat(), -(card.height / 2).toFloat())
                                    card.draw(canvas)
                                    fun alpha(x: Int) = android.graphics.Color.alpha(strip.getPixel(x, 0))
                                    assertEquals(0, alpha(px(4)))
                                    assertEquals(0, alpha(host.width - px(4)))
                                    assertTrue(alpha(card.left + card.width / 4) > 0)
                                    assertTrue(alpha(card.right - card.width / 4) > 0)
                                } finally { strip.recycle() }
                                val x = px(4).toFloat()
                                val y = card.y + card.height / 2f
                                assertTrue(x < card.x && y > 0 && y < host.height)
                                touches.clear()
                                val down = android.os.SystemClock.uptimeMillis()
                                for (action in intArrayOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                                    val event = android.view.MotionEvent.obtain(down, down, action, x, y, 0)
                                    try { assertTrue(host.dispatchTouchEvent(event)) } finally { event.recycle() }
                                }
                                assertEquals(listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP), touches)
                            }
                        } finally { overlay.reset() }
                    }
                }
            }
        }
    }

    @Test fun multilineFeedbackUsesTheSharedBodyMediumBaselineGrid() {
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val typography = reverbTypography
                var distinguishedLeading = false
                for (scale in floatArrayOf(1f, 1.5f)) {
                    val config = android.content.res.Configuration(activity.resources.configuration).apply {
                        fontScale = scale
                        setLocale(java.util.Locale.US)
                    }
                    val themed = android.view.ContextThemeWrapper(activity.createConfigurationContext(config),
                        activity.applicationInfo.theme)
                    val host = FrameLayout(themed)
                    activity.setContentView(host)
                    val message = themed.getString(R.string.delete_error_catalog)
                    val overlay = NativeFeedbackOverlay<FeedbackEvent>(host, { it.message }, { it.tone.name },
                        { reverbTypography })
                    fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
                    try {
                        overlay.bind(FeedbackEvent(47L, message, FeedbackTone.ERROR), "library", false)
                        val density = themed.resources.displayMetrics.density
                        val w = java.lang.Math.round(192f * density)
                        val h = java.lang.Math.round(560f * density)
                        host.measure(exact(w), exact(h))
                        host.layout(0, 0, w, h)
                        val card = host.getChildAt(0) as FrameLayout
                        val actual = card.getChildAt(0) as TextView
                        assertTrue(actual.isAttachedToWindow)
                        assertEquals(scale, actual.resources.configuration.fontScale, 0f)
                        // Recreate the role on an independent real label, not from the mounted label's metrics.
                        fun reference(withLeading: Boolean) = TextView(actual.context).apply {
                            text = message
                            textDirection = actual.textDirection
                            breakStrategy = actual.breakStrategy
                            hyphenationFrequency = actual.hyphenationFrequency
                            setPadding(actual.paddingLeft, actual.paddingTop, actual.paddingRight, actual.paddingBottom)
                            typography.bindRole(this, app.smallthingz.nativecomponents.reverb.TextViewTypography.BODY_MEDIUM)
                            if (!withLeading) text = message // Strip spans only; retain role size, face and spacing.
                            measure(exact(actual.width), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                            layout(0, 0, measuredWidth, measuredHeight)
                        }
                        val role = reference(true)
                        val noLeading = reference(false)
                        val old16 = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                            16f, actual.resources.displayMetrics)
                        assertTrue("BODY_MEDIUM must distinguish the old direct 16sp setter",
                            kotlin.math.abs(old16 - role.textSize) > .25f)
                        assertEquals(role.textSize, actual.textSize, 0f)
                        assertEquals(role.letterSpacing, actual.letterSpacing, 0f)
                        assertEquals(role.includeFontPadding, actual.includeFontPadding)
                        val expected = requireNotNull(role.layout)
                        val observed = requireNotNull(actual.layout)
                        val bare = requireNotNull(noLeading.layout)
                        assertTrue("exercise real wrapping", expected.lineCount >= 3)
                        assertEquals(expected.lineCount, observed.lineCount)
                        assertEquals(expected.lineCount, bare.lineCount)
                        for (line in 0 until expected.lineCount) {
                            assertEquals(expected.getLineEnd(line), observed.getLineEnd(line))
                            val baseline = expected.getLineBaseline(line) - expected.getLineBaseline(0)
                            assertEquals(baseline, observed.getLineBaseline(line) - observed.getLineBaseline(0))
                            if (baseline != bare.getLineBaseline(line) - bare.getLineBaseline(0)) distinguishedLeading = true
                        }
                        assertEquals(role.measuredHeight, actual.measuredHeight)
                        val node = actual.createAccessibilityNodeInfo()
                        try {
                            assertEquals(message, node.text.toString())
                            assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
                            assertFalse(node.isClickable)
                            assertFalse(node.actionList.contains(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK))
                        } finally { node.recycle() }
                    } finally { overlay.reset() }
                }
                assertTrue("plain text at identical role size must differ on real baselines", distinguishedLeading)
            }
        }
    }

    @Test fun paintedFeedbackOwnsItsPressButCornerAndGutterReachTheButton() {
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var host: FrameLayout
            lateinit var overlay: NativeFeedbackOverlay<FeedbackEvent>
            lateinit var card: FrameLayout
            lateinit var label: TextView
            var clicks = 0
            scenario.onActivity { activity ->
                host = FrameLayout(activity)
                activity.setContentView(host)
                // Keep the native Button elevation inside the content plane, below the overlay.
                val content = FrameLayout(activity)
                host.addView(content, FrameLayout.LayoutParams(-1, -1))
                content.addView(android.widget.Button(activity).apply {
                    text = "Underlying action"
                    setOnClickListener { clicks++ }
                }, FrameLayout.LayoutParams(-1, -1))
                overlay = NativeFeedbackOverlay(host, { it.message }, { it.tone.name },
                    { reverbTypography })
                overlay.bind(FeedbackEvent(51L, "Saved selection", FeedbackTone.SUCCESS), "library", false)
                card = host.getChildAt(1) as FrameLayout
                label = card.getChildAt(0) as TextView
            }
            try {
                instrumentation.waitForIdleSync()
                for (step in 0..4) {
                    scenario.onActivity {
                        val density = host.resources.displayMetrics.density
                        // Hold a visible translated pose during each synchronous input stream.
                        card.translationX = -8f * density
                        card.translationY = -7f * density
                        card.alpha = 1f
                        val left = card.x + label.x
                        val top = card.y + label.y
                        if (step == 0) {
                            assertTrue(label.isAttachedToWindow && label.isShown)
                            val click = android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
                            for (view in listOf(label, card)) {
                                val node = view.createAccessibilityNodeInfo()
                                try {
                                    if (view === label) assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, node.liveRegion)
                                    assertFalse(node.isClickable)
                                    assertFalse(node.isFocusable)
                                    assertFalse(node.actionList.contains(click))
                                } finally { node.recycle() }
                            }
                            assertTrue(label.clipToOutline)
                            val outline = android.graphics.Outline()
                            label.background.getOutline(outline)
                            val bounds = android.graphics.Rect()
                            assertTrue(outline.getRect(bounds))
                            val radius = minOf(outline.radius, minOf(bounds.width(), bounds.height()) / 2f)
                            assertTrue(radius > 0f)
                            val x = .5f - bounds.left
                            val y = .5f - bounds.top
                            assertTrue(x >= 0f && x < radius && y >= 0f && y < radius)
                            assertTrue((radius - x) * (radius - x) + (radius - y) * (radius - y) > radius * radius)
                            val cx = label.width / 2f
                            val cy = label.height / 2f
                            assertTrue(cx >= bounds.left + radius && cx <= bounds.right - radius &&
                                cy > bounds.top && cy < bounds.bottom)
                        }
                        val centerX = left + label.width / 2f
                        val centerY = top + label.height / 2f
                        val gutterX = left / 2f
                        assertTrue(gutterX > 0 && gutterX < left && centerY > 0 && centerY < host.height)
                        if (step == 4) {
                            overlay.reset()
                            assertFalse(card.isAttachedToWindow)
                        }
                        val x = when (step) { 1 -> left + .5f; 2 -> gutterX; else -> centerX }
                        val y = if (step == 1) top + .5f else centerY
                        val down = android.os.SystemClock.uptimeMillis()
                        fun send(action: Int, atX: Float) {
                            val event = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(),
                                action, atX, y, 0)
                            try { assertTrue(host.dispatchTouchEvent(event)) } finally { event.recycle() }
                        }
                        send(android.view.MotionEvent.ACTION_DOWN, x)
                        if (step == 3) send(android.view.MotionEvent.ACTION_MOVE, gutterX)
                        send(android.view.MotionEvent.ACTION_UP, if (step == 3) gutterX else x)
                    }
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { assertEquals(listOf(0, 1, 2, 2, 3)[step], clicks) }
                }
            } finally { scenario.onActivity { overlay.reset() } }
        }
    }

    @Test fun mountedFeedbackUsesReleasedToneRolesAndBorderlessForegroundMaterial() {
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                for (dark in listOf(false, true)) {
                    val night = if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES
                        else android.content.res.Configuration.UI_MODE_NIGHT_NO
                    val config = android.content.res.Configuration(activity.resources.configuration).apply {
                        uiMode = (uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                    }
                    val context = android.view.ContextThemeWrapper(activity.createConfigurationContext(config),
                        if (dark) android.R.style.Theme_Material else android.R.style.Theme_Material_Light)
                    val host = FrameLayout(context)
                    activity.setContentView(host)
                    val overlay = NativeFeedbackOverlay<FeedbackEvent>(host, { it.message }, { it.tone.name },
                        { reverbTypography })
                    val sdk = android.os.Build.VERSION.SDK_INT
                    fun role(light: Int, deep: Int) = context.getColor(if (dark) deep else light)
                    val infoInk = when {
                        sdk >= 34 -> role(android.R.color.system_on_surface_light, android.R.color.system_on_surface_dark)
                        sdk >= 31 -> role(android.R.color.system_neutral2_900, android.R.color.system_neutral2_100)
                        dark -> 0xffe6e0e9.toInt()
                        else -> 0xff1d1b20.toInt()
                    }
                    val success = when {
                        sdk >= 34 -> role(android.R.color.system_primary_container_light, android.R.color.system_primary_container_dark) to
                            role(android.R.color.system_on_primary_container_light, android.R.color.system_on_primary_container_dark)
                        sdk >= 31 -> role(android.R.color.system_accent1_100, android.R.color.system_accent1_700) to
                            role(android.R.color.system_accent1_900, android.R.color.system_accent1_100)
                        dark -> 0xff4f378b.toInt() to 0xffeaddff.toInt()
                        else -> 0xffeaddff.toInt() to 0xff21005d.toInt()
                    }
                    val roles = listOf(FeedbackTone.SUCCESS to success,
                        FeedbackTone.INFO to ((if (dark) 0xff0e0e0e else 0xfffcfcfc).toInt() to infoInk),
                        FeedbackTone.ERROR to (if (dark) 0xff8c1d18.toInt() to 0xfff9dedc.toInt()
                            else 0xfff9dedc.toInt() to 0xff410e0b.toInt()))
                    fun exactly(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
                    try {
                        for ((tone, pair) in roles) {
                            val (fill, ink) = pair
                            val message = "Feedback: ${tone.name}"
                            overlay.bind(FeedbackEvent(tone.ordinal.toLong(), message, tone), "library", dark)
                            val width = (320 * context.resources.displayMetrics.density).toInt()
                            host.measure(exactly(width), exactly(2 * width))
                            host.layout(0, 0, width, 2 * width)
                            val label = (host.getChildAt(0) as FrameLayout).getChildAt(0) as TextView
                            assertTrue(label.isAttachedToWindow && label.isShown)
                            assertEquals(night, label.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                            assertEquals(message, label.text.toString())
                            assertEquals(ink, label.currentTextColor)
                            val layers = label.background as android.graphics.drawable.LayerDrawable
                            val base = layers.getDrawable(0) as android.graphics.drawable.GradientDrawable
                            assertEquals(fill, requireNotNull(base.color).defaultColor)
                            assertEquals(18f * label.resources.displayMetrics.density, base.cornerRadius, .01f)
                            assertTrue(label.clipToOutline)
                            val grain = layers.getDrawable(1) as android.graphics.drawable.ShapeDrawable
                            assertEquals(if (dark) 128 else 51, grain.paint.alpha)
                            assertArrayEquals(releasedMaterialStrip(fill, if (dark) 128 else 51), materialStrip(layers))

                            // Sample a whole column through both straight edges, not a clipped corner.
                            // A visible outline in the base or above the grain must change this column.
                            val x = label.width / 2
                            val image = android.graphics.Bitmap.createBitmap(1, label.height, android.graphics.Bitmap.Config.ARGB_8888)
                            try {
                                val canvas = android.graphics.Canvas(image)
                                canvas.translate(-x.toFloat(), 0f)
                                label.draw(canvas) // Resolve any deferred background bounds through the mounted View.
                                assertEquals(android.graphics.Rect(0, 0, label.width, label.height), layers.bounds)
                                image.eraseColor(android.graphics.Color.TRANSPARENT)
                                base.draw(canvas)
                                assertTrue((0 until label.height).all { image.getPixel(0, it) == fill })
                                grain.draw(canvas)
                                val withoutBorder = IntArray(label.height) { image.getPixel(0, it) }
                                image.eraseColor(android.graphics.Color.TRANSPARENT)
                                layers.draw(canvas)
                                assertArrayEquals(withoutBorder, IntArray(label.height) { image.getPixel(0, it) })
                            } finally { image.recycle() }
                        }
                    } finally { overlay.reset() }
                }
            }
        }
    }
}

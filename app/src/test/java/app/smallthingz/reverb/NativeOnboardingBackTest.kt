package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingFooter
import app.smallthingz.nativecomponents.reverb.OnboardingForwardPaint
import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerHost
import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.NativeOnboardingBack
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackOwner
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackPhase
import app.smallthingz.nativecomponents.reverb.NativeOnboardingBackViewport
import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.Rect
import android.text.BoringLayout
import android.text.Layout
import android.text.TextDirectionHeuristics
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import kotlin.math.ceil
import org.smallthingz.ui.NativeReaderPalette
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeOnboardingBackTest {
    private fun event(progress: Float, edge: Int = BackEventCompat.EDGE_LEFT) =
        BackEventCompat(0f, 0f, progress, edge)

    private class Screen(var step: Int = 2) : NativeOnboardingBackOwner {
        var available = true
        var phase: NativeOnboardingBackPhase? = null
        var onBegin: () -> Unit = {}
        var onEnd: () -> Unit = {}
        val results = mutableListOf<Pair<NativeOnboardingBackPhase, Boolean>>()

        override fun backSource() = step.takeIf { available && it > 0 }
        override fun beginBackPhase(phase: NativeOnboardingBackPhase): Boolean {
            assertNull(this.phase)
            assertEquals(step, phase.source)
            this.phase = phase
            onBegin()
            return true
        }

        override fun ownsBackPhase(phase: NativeOnboardingBackPhase) = available && this.phase === phase

        override fun endBackPhase(phase: NativeOnboardingBackPhase, commit: Boolean) {
            assertSame(this.phase, phase)
            this.phase = null
            results += phase to commit
            step = if (commit) phase.previous else phase.source
            onEnd()
        }
    }

    private class Viewport : NativeOnboardingBackViewport {
        var ready = true
        override fun prepareBack(source: Int) = ready
        var accepts = true
        val frames = mutableListOf<Pair<NativeOnboardingBackPhase, Float>>()
        val ends = mutableListOf<Pair<NativeOnboardingBackPhase, Int>>()
        override fun showBackPhase(phase: NativeOnboardingBackPhase, progress: Float): Boolean {
            if (accepts) frames += phase to progress
            return accepts
        }
        override fun endBackPhase(phase: NativeOnboardingBackPhase, page: Int) {
            ends += phase to page
        }
    }

    private class Scene {
        val screen = Screen()
        val viewport = Viewport()
        var mounted: Viewport? = viewport
        val back = NativeOnboardingBack(screen) { mounted }
        val clock: ValueAnimator get() = NativeOnboardingBack::class.java.getDeclaredField("animator").let {
            it.isAccessible = true
            it.get(back) as ValueAnimator
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun mountedFooterUsesReleasedWeightsRtlAndMinimumPageSpace() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val host = NativeOnboardingPagerHost(activity, rows = ReverbCompressionRows, typography = { reverbTypography },
                createSlot = ::createReverbOnboardingSlot, isCurrentMount = { true },
            open = { _, _, _ -> 1L }, paint = { _, _, _, h, _, _ -> intArrayOf(h) },
            closeScene = {}, action = { _, _ -> })
        try {
            activity.setContentView(host)
            val model = NativeOnboardingPagerModel<NativePage, NativeItem>(List(3) { NativePage("Page $it", emptyList()) },
                listOf(NativeItem("back", "Back", enabled = false), NativeItem("next", "Continue")),
                0, 0f, 0, null, false, true, listOf(0, 0, 0), true, { _, _, _, _, _ -> }, { _, _ -> })
            host.bind(model)
            val footer = requireNotNull(host.findViewWithTag<ViewGroup>("onboarding.footer"))
            assertEquals(2, footer.childCount)
            val back = requireNotNull(footer.findViewWithTag<Button>("back"))
            val next = requireNotNull(footer.findViewWithTag<Button>("next"))
            fun size(width: Int, height: Int, rtl: Boolean = false) {
                host.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                host.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, width, height)
                assertEquals(host.layoutDirection, footer.layoutDirection)
            }
            fun bounds(v: View) = Rect(footer.left + v.left, footer.top + v.top,
                footer.left + v.right, footer.top + v.bottom)
            // Sample the middle of each capsule, away from its antialiased ends.
            fun indicator(first: Int, last: Int) {
                val bitmap = Bitmap.createBitmap(footer.width, footer.height, Bitmap.Config.ARGB_8888)
                try {
                    footer.draw(Canvas(bitmap))
                    assertEquals(first, bitmap.getPixel(137, 20))
                    assertEquals(last, bitmap.getPixel(176, 20))
                } finally {
                    bitmap.recycle()
                }
            }
            val colors = NativeReaderPalette.resolve(activity, false)
            assertEquals(1f, host.resources.displayMetrics.density, 0f)
            size(360, 640)
            assertEquals(Rect(24, 572, 175, 620), bounds(back))
            assertEquals(Rect(185, 572, 336, 620), bounds(next))
            assertEquals(38, back.top)
            indicator(colors.primary, colors.outlineVariant)
            size(361, 640, rtl = true)
            assertEquals(Rect(186, 572, 337, 620), bounds(back))
            assertEquals(Rect(24, 572, 176, 620), bounds(next))
            indicator(colors.outlineVariant, colors.primary)

            host.bind(model.copy(footer = listOf(model.footer.first(), NativeItem("next", "Continue to settings"))))
            // The next layout below is LTR, regardless of the preceding RTL placement.
            fun compactMinimum(button: Button): Int {
                val metrics = BoringLayout.isBoring(button.text, button.paint, TextDirectionHeuristics.LTR, true, null)
                val advance = metrics?.width?.toFloat() ?: ceil(Layout.getDesiredWidth(button.text, button.paint))
                val width = if (advance != 0f && button.letterSpacing != 0f) advance + 0.5f else advance
                return maxOf(48, ceil(width).toInt() + 24)
            }
            val short = compactMinimum(back)
            val long = compactMinimum(next)
            assertTrue(long > short + 2)
            size(48 + 10 + short + long + 2, 640)
            assertEquals(short + 2, back.width)
            assertEquals(long, next.width)
            assertEquals(10, next.left - back.right)
            assertEquals(12, next.paddingLeft)

            val wideLabel = "Wide button label over two lines"
            host.bind(model.copy(footer = listOf(NativeItem("back", wideLabel), NativeItem("next", wideLabel))))
            size(224, 640, rtl = true)
            assertEquals(176, back.width)
            assertEquals(176, next.width)
            assertEquals(0, back.left)
            assertEquals(0, next.left)
            assertEquals(10, next.top - back.bottom)
            assertEquals(back.height, next.height)
            for (button in listOf(back, next)) {
                assertFalse(button.useBoundsForWidth)
                assertFalse(button.shiftDrawingOffsetForStartOverhang)
            }
            val wrapped = requireNotNull(next.layout)
            assertTrue(wrapped.lineCount > 1)
            assertEquals(Layout.Alignment.ALIGN_NORMAL, wrapped.alignment)
            assertEquals(-1, wrapped.getParagraphDirection(0))
            assertEquals(wrapped.width.toFloat(), wrapped.getLineRight(wrapped.lineCount - 1), 1f)
            val requiredHeight = 20 + 38 + 2 * next.height + 10 + 48 + 20
            size(224, requiredHeight)
            val ltr = requireNotNull(next.layout)
            assertEquals(1, ltr.getParagraphDirection(0))
            assertEquals(0f, ltr.getLineLeft(ltr.lineCount - 1), 1f)
            assertEquals(10, next.top - back.bottom)
            size(224, requiredHeight - 1)
            assertEquals(back.top, next.top)
            assertEquals(83, back.width)
            assertEquals(83, next.width)
            assertEquals(10, next.left - back.right)
            assertSame(back, footer.findViewWithTag<Button>("back"))
            assertSame(next, footer.findViewWithTag<Button>("next"))
        } finally {
            host.retire()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pageIndicatorResizesImmediatelyAndFadesItsLogicalColorsInBothThemes() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            setScale.invoke(null, 1f)
            for (dark in listOf(false, true)) {
                val theme = if (dark) R.style.Theme_Reverb_Dark else R.style.Theme_Reverb_Light
                val context = android.view.ContextThemeWrapper(activity, theme)
                val palette = NativeReaderPalette.resolve(context, dark)
                val footer = NativeOnboardingFooter(context, dark, reverbTypography) {}
                val mount = android.widget.FrameLayout(context)
                mount.addView(footer, android.widget.FrameLayout.LayoutParams(160, 120))
                activity.setContentView(mount)
                val bitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                try {
                    val actions = listOf(NativeItem("next", "Continue"))
                    fun bind(page: Int) = footer.bind(actions, page, 3)
                    fun draw() {
                        assertEquals(160, footer.width)
                        bitmap.eraseColor(0)
                        footer.draw(Canvas(bitmap))
                    }
                    bind(0)
                    footer.measure(View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY))
                    footer.layout(0, 0, 160, 120)
                    draw()
                    assertEquals(palette.primary, bitmap.getPixel(60, 20))
                    assertEquals(0, bitmap.getPixel(78, 20))
                    bind(1)
                    draw()
                    // The newly widened second dot already covers x=78 but still has its old ink.
                    assertEquals(palette.primary, bitmap.getPixel(60, 20))
                    assertEquals(palette.outlineVariant, bitmap.getPixel(78, 20))
                    val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    main.idleFor(java.time.Duration.ofMillis(80))
                    draw()
                    val intermediate = bitmap.getPixel(78, 20)
                    assertNotEquals(palette.outlineVariant, intermediate)
                    assertNotEquals(palette.primary, intermediate)
                    bind(2)
                    footer.layoutDirection = View.LAYOUT_DIRECTION_RTL
                    mount.removeView(footer)
                    assertFalse(footer.isAttachedToWindow)
                    mount.addView(footer, android.widget.FrameLayout.LayoutParams(160, 120))
                    footer.layout(0, 0, 160, 120)
                    draw()
                    assertEquals(palette.primary, bitmap.getPixel(60, 20))
                    assertEquals(palette.outlineVariant, bitmap.getPixel(100, 20))
                    main.idleFor(java.time.Duration.ofMillis(200))
                    draw()
                    assertEquals(palette.primary, bitmap.getPixel(60, 20))
                } finally {
                    footer.retire()
                    bitmap.recycle()
                }
            }
        } finally {
            setScale.invoke(null, previousScale)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun footerCancelsDepartedPointersAndReplacedActions() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        try {
            for (dark in listOf(false, true)) {
                val theme = if (dark) R.style.Theme_Reverb_Dark else R.style.Theme_Reverb_Light
                val context = android.view.ContextThemeWrapper(activity, theme)
                val clicks = mutableListOf<String>()
                val footer = NativeOnboardingFooter(context, dark, reverbTypography) { clicks.add(it) }
                activity.setContentView(footer)
                try {
                    fun bind(id: String) = footer.bind(listOf(NativeItem(id, id)), 0, 3)
                    fun size(width: Int) {
                        footer.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.AT_MOST))
                        footer.layout(0, 0, width, footer.measuredHeight)
                    }
                    bind("next")
                    size(151)
                    val button = requireNotNull(footer.findViewWithTag<Button>("next"))
                    assertFalse(button.defaultFocusHighlightEnabled)
                    var downTime = 0L
                    fun send(action: Int, vararg xs: Float) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (action == MotionEvent.ACTION_DOWN) downTime = now
                        val properties = Array(xs.size) { i -> MotionEvent.PointerProperties().apply {
                            id = i
                            toolType = MotionEvent.TOOL_TYPE_FINGER
                        } }
                        val points = Array(xs.size) { i -> MotionEvent.PointerCoords().apply {
                            x = xs[i]
                            y = button.height / 2f
                            pressure = 1f
                            size = 1f
                        } }
                        val event = MotionEvent.obtain(downTime, now, action, xs.size, properties, points,
                            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                        try { assertTrue(button.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                    fun release(x: Float) {
                        send(MotionEvent.ACTION_UP, x)
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    }
                    val middle = button.width / 2f
                    send(MotionEvent.ACTION_DOWN, middle)
                    send(MotionEvent.ACTION_MOVE, -1f)
                    send(MotionEvent.ACTION_MOVE, middle)
                    release(middle)
                    assertTrue(clicks.isEmpty())

                    send(MotionEvent.ACTION_DOWN, middle)
                    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                    send(MotionEvent.ACTION_POINTER_DOWN or second, middle, button.width + 1f)
                    send(MotionEvent.ACTION_POINTER_UP or second, middle, middle)
                    release(middle)
                    assertTrue(clicks.isEmpty())

                    send(MotionEvent.ACTION_DOWN, middle)
                    send(MotionEvent.ACTION_MOVE, button.width.toFloat())
                    release(middle)
                    assertEquals(listOf("next"), clicks)

                    send(MotionEvent.ACTION_DOWN, middle)
                    bind("finish")
                    assertSame(button, footer.findViewWithTag<Button>("finish"))
                    release(middle)
                    assertEquals(listOf("next"), clicks)

                    size(24)
                    send(MotionEvent.ACTION_DOWN, 12f)
                    send(MotionEvent.ACTION_MOVE, -12f)
                    release(12f)
                    assertEquals(listOf("next", "finish"), clicks)

                    val accessibilityClick = android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
                    fun assertUnavailable() {
                        assertFalse(button.performClick())
                        assertFalse(button.performAccessibilityAction(accessibilityClick, null))
                        button.callOnClick()
                        assertEquals(listOf("next", "finish"), clicks)
                    }
                    footer.visibility = View.INVISIBLE
                    assertTrue(button.isAttachedToWindow)
                    assertUnavailable()
                    activity.setContentView(View(context))
                    footer.visibility = View.VISIBLE
                    assertFalse(button.isAttachedToWindow)
                    assertUnavailable()
                    activity.setContentView(footer)
                    size(151)
                    assertSame(button, footer.findViewWithTag<Button>("finish"))
                    assertTrue(button.performAccessibilityAction(accessibilityClick, null))
                    assertEquals(listOf("next", "finish", "finish"), clicks)
                } finally {
                    footer.retire()
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun footerRetainsThePressedActionThroughPaletteChangesInBothThemes() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            setScale.invoke(null, 1f)
            for (dark in listOf(false, true)) {
                val theme = if (dark) R.style.Theme_Reverb_Dark else R.style.Theme_Reverb_Light
                val context = android.view.ContextThemeWrapper(activity, theme)
                val colors = NativeReaderPalette.resolve(context, dark)
                val clicks = mutableListOf<String>()
                val footer = NativeOnboardingFooter(context, dark, reverbTypography) { clicks.add(it) }
                activity.setContentView(footer)
                try {
                    val backItem = NativeItem("back", "Back", enabled = false)
                    val nextItem = NativeItem("next", "Continue")
                    fun bind(item: NativeItem) = footer.bind(listOf(backItem, item), 0, 3)
                    fun size(w: Int) {
                        footer.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.AT_MOST))
                        footer.layout(0, 0, w, footer.measuredHeight)
                    }
                    bind(nextItem)
                    size(312)
                    val back = requireNotNull(footer.findViewWithTag<Button>("back"))
                    val next = requireNotNull(footer.findViewWithTag<Button>("next"))
                    val face = next.background as GradientDrawable
                    val press = next.foreground as RippleDrawable
                    val mask = press.findDrawableByLayerId(android.R.id.mask) as GradientDrawable
                    assertEquals(151, next.width)
                    assertEquals(48, next.height)
                    fun tap(x: Float, y: Float): Boolean {
                        val now = android.os.SystemClock.uptimeMillis()
                        fun dispatch(action: Int, time: Long): Boolean {
                            val event = MotionEvent.obtain(now, time, action, x + next.left, y + next.top, 0)
                            return try { footer.dispatchTouchEvent(event) } finally { event.recycle() }
                        }
                        val accepted = dispatch(MotionEvent.ACTION_DOWN, now)
                        dispatch(MotionEvent.ACTION_UP, now)
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        return accepted
                    }
                    assertFalse(tap(1f, 1f))
                    assertTrue(clicks.isEmpty())
                    assertTrue(tap(next.width / 2f, next.height / 2f))
                    assertEquals(listOf("next"), clicks)
                    assertEquals(89, press.radius)
                    assertEquals(24f, mask.cornerRadius, 0f)
                    assertNull(back.stateListAnimator)
                    assertEquals(0f, back.z, 0f)
                    val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
                    val quietFill = requireNotNull(face.color).defaultColor
                    val quietInk = next.currentTextColor
                    next.isPressed = true
                    bind(nextItem.copy(checked = true))
                    assertTrue(next.isPressed)
                    assertSame(press, next.foreground)
                    assertSame(face, next.background)
                    assertEquals(quietFill, requireNotNull(face.color).defaultColor)
                    assertEquals(quietInk, next.currentTextColor)
                    main.idleFor(java.time.Duration.ofMillis(80))
                    val halfway = requireNotNull(face.color).defaultColor
                    assertNotEquals(quietFill, halfway)
                    assertNotEquals(colors.primary, halfway)
                    assertSame(press, next.foreground)
                    main.idleFor(java.time.Duration.ofMillis(160))
                    assertEquals(colors.primary, requireNotNull(face.color).defaultColor)
                    val preferred = org.smallthingz.ui.NativeSurfaceMaterial.color(context, dark,
                        org.smallthingz.ui.NativeSurfaceMaterial.FILLED_INK)
                    val ink = org.smallthingz.ui.NativeSurfaceMaterial.pageInk(colors.primary,
                        org.smallthingz.ui.NativeSurfaceMaterial.foregroundGrainAlpha(dark), preferred).toInt()
                    assertEquals(ink, next.currentTextColor)
                    size(352)
                    assertEquals(171, next.width)
                    assertEquals(99, press.radius)
                    // During navigation the published action refuses input but keeps its page colors.
                    val blocked = listOf(backItem, nextItem.copy(enabled = false))
                    footer.bind(blocked, 1, 3, OnboardingForwardPaint.EMPHASIZED)
                    assertFalse(next.isEnabled)
                    assertFalse(next.performClick())
                    assertFalse(next.isPressed)
                    main.idleFor(java.time.Duration.ofMillis(200))
                    assertEquals(colors.primary, requireNotNull(face.color).defaultColor)
                    assertEquals(ink, next.currentTextColor)
                    assertEquals(colors.primary, back.currentTextColor)
                    assertFalse(back.isEnabled)
                    // Finishing changes the paint while the exact same actions remain disabled.
                    footer.bind(blocked, 1, 3, OnboardingForwardPaint.DISABLED)
                    assertSame(press, next.foreground)
                    assertEquals(colors.primary, requireNotNull(face.color).defaultColor)
                    main.idleFor(java.time.Duration.ofMillis(200))
                    assertEquals((colors.onSurfaceVariant and 0xffffff) or (97 shl 24), next.currentTextColor)
                    assertEquals((colors.onSurface and 0xffffff) or (26 shl 24), requireNotNull(face.color).defaultColor)
                    bind(NativeItem("finish", "Finish"))
                    assertSame(next, footer.findViewWithTag<Button>("finish"))
                    assertNotSame(press, next.foreground)
                    assertNull(press.callback)
                    fun settleShadow() = main.idleFor(java.time.Duration.ofMillis(250))
                    settleShadow()
                    assertNull(next.stateListAnimator)
                    assertEquals(0f, next.z, 0f)
                    next.isHovered = true
                    settleShadow()
                    assertEquals(1f, next.elevation, 0f)
                    assertEquals(0f, next.translationZ, 0f)
                    next.isPressed = true
                    settleShadow()
                    assertEquals(0f, next.z, 0f)
                    next.isPressed = false
                    settleShadow()
                    assertEquals(1f, next.z, 0f)
                    val lastFace = next.background as GradientDrawable
                    bind(NativeItem("finish", "Finish", enabled = false))
                    val lastFill = requireNotNull(lastFace.color).defaultColor
                    val lastInk = next.currentTextColor
                    assertEquals(colors.primary, lastFill)
                    footer.retire()
                    assertEquals(lastFill, requireNotNull(lastFace.color).defaultColor)
                    assertEquals(lastInk, next.currentTextColor)
                    settleShadow()
                    assertEquals(lastFill, requireNotNull(lastFace.color).defaultColor)
                    assertEquals(lastInk, next.currentTextColor)
                    assertEquals(0f, next.z, 0f)
                } finally {
                    footer.retire()
                }
            }
        } finally {
            setScale.invoke(null, previousScale)
            controller.pause().stop().destroy()
        }
    }

    @Test fun livePriorBodyTracksPinnedEdgeAndReusesItsContentsAfterCommit() {
        // Legacy graphics samples the app-visible flag when the decor window is registered.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        val activity = try {
            Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
        val context = activity.get()
        val screen = Screen(1)
        val labels = mutableListOf<TextView>()
        val host = NativeOnboardingPagerHost(context, rows = ReverbCompressionRows, typography = { reverbTypography },
                createSlot = ::createReverbOnboardingSlot, isCurrentMount = { true },
            open = { content, _, _ ->
                val label = TextView(context).apply {
                    id = View.generateViewId()
                    text = "Body ${labels.size}"
                }
                content.addView(label)
                labels += label
                labels.size.toLong()
            }, paint = { _, _, _, height, _, _ -> intArrayOf(height) }, closeScene = {}, action = { _, _ -> })
        val back = NativeOnboardingBack(screen) { host }
        try {
            context.setContentView(host)
            host.bind(NativeOnboardingPagerModel<NativePage, NativeItem>(List(3) { NativePage("Page $it", emptyList()) }, emptyList(),
                currentPage = 1, offsetFraction = 0f, settledPage = 1, targetPage = null,
                moving = false, visible = true, vertical = listOf(0, 0, 0), enabled = true,
                onPosition = { _, _, _, _, _ -> }, onVertical = { _, _ -> }))
            activity.windowFocusChanged(true)
            val exact = View.MeasureSpec.EXACTLY
            host.measure(View.MeasureSpec.makeMeasureSpec(954, exact), View.MeasureSpec.makeMeasureSpec(600, exact))
            host.layout(0, 0, 954, 600)
            val prior = host.pager.getChildAt(0) as ScrollView
            val source = host.pager.getChildAt(1) as ScrollView
            val label = labels.first()
            assertEquals(View.VISIBLE, host.windowVisibility)
            assertTrue(host.isAttachedToWindow && host.isShown && host.hasWindowFocus())
            assertEquals(1, host.pager.settledPage)
            assertTrue(back.start(event(0f)))
            assertNotNull("First frame must retain the admitted gesture", screen.phase)
            back.progress(event(.4f, BackEventCompat.EDGE_RIGHT))
            assertSame(host.pager, prior.parent)
            assertTrue(prior.isShown)
            assertEquals(-45.792f, prior.translationX, .00001f)
            assertEquals(.982f, prior.scaleX, .00001f)
            assertEquals(954f * .4f, source.translationX, 0f)
            label.text = "Changed during preview"
            back.progress(event(1.5f))
            assertTrue(back.pressed(tracked = true))
            assertSame(prior, host.pager.getChildAt(0))
            assertSame(label, prior.findViewById<TextView>(label.id))
            assertEquals("Changed during preview", label.text.toString())
            assertEquals(0, host.pager.settledPage)
            assertEquals(0, screen.step)
            assertEquals(0f, prior.translationX, 0f)
        } finally {
            back.clear()
            host.retire()
            activity.pause().stop().destroy()
        }
    }

    @Test fun activeNavigationCannotChangePinnedPagesAndCancelReleasesOnlyThatGesture() = with(Scene()) {
        screen.onBegin = { screen.step = 1 } // A synchronous completion from the cancelled Continue.
        assertTrue(back.start(event(-.2f, BackEventCompat.EDGE_RIGHT)))
        val first = requireNotNull(screen.phase)
        assertEquals(2, first.source)
        assertEquals(1, first.previous)
        assertEquals(BackEventCompat.EDGE_RIGHT, first.edge)
        assertEquals(first to 0f, viewport.frames.last())
        back.progress(event(.67f))
        assertEquals(first to .67f, viewport.frames.last())
        back.cancel()
        assertEquals(listOf(first to false), screen.results)
        assertEquals(listOf(first to 2), viewport.ends)
        assertEquals(2, screen.step)
        back.progress(event(1f))
        assertTrue(back.pressed(tracked = true))
        assertEquals(1, viewport.ends.size)
        assertTrue(back.start(event(.25f)))
        val second = requireNotNull(screen.phase)
        assertNotSame(first, second)
        assertEquals(second to .25f, viewport.frames.last())
        back.clear()
    }

    @Test fun invocationContinuesFromLastFrameAndDeliversOnceAfterViewportSnap() = with(Scene()) {
        assertTrue(back.start(event(.15f)))
        val phase = requireNotNull(screen.phase)
        back.progress(event(.4f))
        screen.onEnd = {
            assertEquals(phase to 1f, viewport.frames.last())
            assertEquals(listOf(phase to 1), viewport.ends)
            assertTrue(back.pressed()) // A synchronous callback cannot step another page.
        }
        assertTrue(back.pressed(tracked = true))
        val animation = clock
        assertEquals(132L, animation.duration)
        animation.setCurrentFraction(.5f)
        val halfway = viewport.frames.last().second
        assertTrue(halfway > .4f && halfway < 1f)
        assertTrue(screen.results.isEmpty())
        back.progress(event(0f))
        assertTrue(back.pressed(tracked = true))
        assertSame(animation, clock)
        animation.end()
        assertTrue(back.pressed(tracked = true))
        assertEquals(listOf(phase to true), screen.results)
        assertEquals(1, screen.step)
    }

    @Test fun retakeDuringCommitRejectsTheOldClockEvenForTheSamePagePair() = with(Scene()) {
        back.start(event(.5f))
        val first = requireNotNull(screen.phase)
        back.pressed(tracked = true)
        val old = clock
        assertTrue(back.start(event(.2f, BackEventCompat.EDGE_RIGHT)))
        val second = requireNotNull(screen.phase)
        assertNotSame(first, second)
        assertEquals(first.source, second.source)
        old.end()
        assertEquals(listOf(first to false), screen.results)
        assertEquals(second to .2f, viewport.frames.last())
        back.progress(event(2f))
        back.pressed(tracked = true)
        assertEquals(listOf(first to false, second to true), screen.results)
    }

    @Test fun mountReplacementLifecycleLossAndBodyRevocationConsumeTrackedTerminal() {
        for (loss in listOf("mount", "screen", "body", "clear")) with(Scene()) {
            back.start(event(.4f))
            val phase = requireNotNull(screen.phase)
            back.pressed(tracked = true)
            val old = clock
            when (loss) {
                "mount" -> mounted = Viewport()
                "screen" -> screen.available = false
                "body" -> viewport.accepts = false
                "clear" -> back.clear()
            }
            back.refresh()
            assertEquals(listOf(phase to false), screen.results)
            screen.available = true
            viewport.accepts = true
            assertTrue(back.pressed(tracked = true))
            old.end()
            assertEquals(listOf(phase to 2), viewport.ends)
            assertEquals(2, screen.step)
            if (loss == "mount") assertTrue(requireNotNull(mounted).frames.isEmpty())
        }
    }

    @Test fun admissionPinsMountBeforeCancellingNavigationAndConsumesARevokedFirstFrame() = with(Scene()) {
        screen.onBegin = { mounted = Viewport() }
        assertTrue(back.start(event(.4f)))
        assertTrue(viewport.frames.isEmpty())
        assertTrue(requireNotNull(mounted).frames.isEmpty())
        assertTrue(back.pressed(tracked = true))
        assertEquals(false, screen.results.single().second)
        assertEquals(2, screen.step)
        assertEquals(2, viewport.ends.single().second)
    }

    @Test fun synchronousBodyReplacementAndRetirementKeepTheLatestFooterAndCloseAfterPaint() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        fun page(title: String) = NativePage(title, emptyList())
        val initial = NativeOnboardingPagerModel<NativePage, NativeItem>(List(3) { page("Initial $it") },
            listOf(NativeItem("initial", "Initial")), 1, 0f, 1, null, false, true,
            listOf(0, 0, 0), true, { _, _, _, _, _ -> }, { _, _ -> })
        val latest = initial.copy(pages = List(3) { page("Latest $it") }, footer = listOf(NativeItem("latest", "Latest")))
        var nextHandle = 0L
        val painting = mutableSetOf<Long>()
        val closed = mutableSetOf<Long>()
        val painted = mutableListOf<String>()
        lateinit var host: NativeOnboardingPagerHost<NativePage, NativeItem>
        host = NativeOnboardingPagerHost(activity, rows = ReverbCompressionRows, typography = { reverbTypography },
                createSlot = ::createReverbOnboardingSlot, isCurrentMount = { it === host },
            open = { _, _, _ -> ++nextHandle },
            paint = { handle, body, _, height, _, _ ->
                assertTrue(painting.add(handle))
                try {
                    painted += body.title
                    when (body.title) {
                        "replace last" -> host.bind(latest)
                        "retire first" -> host.retire()
                    }
                    intArrayOf(height)
                } finally {
                    painting.remove(handle)
                }
            }, closeScene = { handle ->
                assertFalse("A borrowed scene cannot close from its own paint", handle in painting)
                assertTrue("Each scene closes exactly once", closed.add(handle))
            }, action = { _, _ -> })
        fun place() {
            fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
            host.measure(exact(400), exact(500))
            host.layout(0, 0, 400, 500)
        }
        try {
            activity.setContentView(host)
            host.bind(initial)
            place()
            host.bind(initial.copy(pages = initial.pages.take(2) + page("replace last"),
                footer = listOf(NativeItem("stale", "Stale"))))
            assertNotNull(host.findViewWithTag<View>("latest"))
            assertNull(host.findViewWithTag<View>("stale"))
            host.requestLayout()
            host.pager.getChildAt(2).requestLayout()
            place()
            assertTrue("Latest body must finish placement", "Latest 2" in painted)
            painted.clear()
            host.bind(initial.copy(pages = listOf(page("retire first"), page("unused"), page("unused")),
                footer = listOf(NativeItem("retired", "Retired"))))
            assertEquals(listOf("retire first"), painted)
            assertNull(host.findViewWithTag<View>("retired"))
            assertEquals(setOf(1L, 2L, 3L), closed)
        } finally {
            host.retire()
            controller.pause().stop().destroy()
        }
    }

    @Test fun unplacedBodiesLeaveLogicalBackAvailableBeforeAnyPhaseIsClaimed() = with(Scene()) {
        viewport.ready = false
        assertFalse(back.start(event(.4f)))
        assertFalse(back.pressed())
        assertNull(screen.phase)
        assertTrue(screen.results.isEmpty())
        assertTrue(viewport.frames.isEmpty())
        viewport.ready = true
        assertTrue(back.start(event(.4f)))
        assertEquals(requireNotNull(screen.phase) to .4f, viewport.frames.single())
        back.cancel()
    }

    @Test fun firstPageYieldsSystemBackAndHardwareInvocationTakesOnlyOnePage() = with(Scene()) {
        screen.step = 0
        assertFalse(back.start(event(0f)))
        assertFalse(back.pressed())
        assertTrue(screen.results.isEmpty())
        screen.step = 1
        assertTrue(back.pressed())
        val phase = requireNotNull(screen.phase)
        assertEquals(BackEventCompat.EDGE_NONE, phase.edge)
        assertEquals(phase to 0f, viewport.frames.first())
        assertEquals(220L, clock.duration)
        clock.end()
        assertEquals(0, screen.step)
        assertFalse(back.pressed())
        assertEquals(listOf(phase to true), screen.results)
    }

    @Test fun retiringSliderCannotSendThroughAReusedPagerSlot() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val layer = android.widget.FrameLayout(controller.get())
        controller.get().setContentView(layer)
        val face = View(layer.context)
        val sinks = mutableListOf<(String) -> Unit>()
        val actions = mutableListOf<Pair<String, String>>()
        var creations = 0
        var releases = 0
        val slots = app.smallthingz.nativecomponents.reverb.NativeOnboardingBodySlots<NativeItem>(
            layer, { _, kind ->
                check(kind == "compression-slider")
                creations++
                object : app.smallthingz.nativecomponents.reverb.NativeOnboardingBodySlot<NativeItem> {
                    override val view = face
                    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
                        dispatch?.let { sinks.add(it) }
                    }
                    override fun cancelGesture() {}
                    override fun close() { releases++ }
                }
            }, false, { true }, { id, value -> actions.add(id to value) },
        )
        try {
            val first = NativeItem("old", "FLAC", kind = "compression-slider", editorRestoreKey = "a")
            val next = first.copy(id = "fresh", editorRestoreKey = "b")
            val geometry = intArrayOf(80, 0, 0, 0, 160, 48)
            slots.place(listOf(first), geometry, 1f)
            slots.bindInput(null, true)
            val old = sinks.single()
            old("1")
            val originalClip = layer.getChildAt(0)
            slots.retain(listOf(next))
            // The old, still-mounted callback must fail even before its replacement is bound.
            old("stale-before-bind")
            slots.place(listOf(next), geometry, 1f)
            slots.bindInput(null, true)
            assertSame(originalClip, layer.getChildAt(0))
            assertSame(originalClip, face.parent)
            assertEquals(1, creations)
            assertEquals(2, sinks.size)
            val fresh = sinks.last()
            old("stale-after-bind")
            fresh("7")
            layer.removeView(originalClip)
            fresh("detached")
            slots.clear()
            fresh("retired")
            assertEquals(listOf("old" to "1", "fresh" to "7"), actions)
            assertEquals(1, releases)
        } finally {
            slots.clear()
            controller.pause().stop().destroy()
        }
    }
}

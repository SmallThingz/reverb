package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.ViewConfiguration
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.view.accessibility.AccessibilityNodeInfo
import app.smallthingz.nativecomponents.reverb.LibraryRefreshSurface
import app.smallthingz.reverb.R
import app.smallthingz.nativecomponents.reverb.NativeLibraryRefreshPull
import app.smallthingz.nativecomponents.reverb.NativeLibraryRefreshViewport
import app.smallthingz.nativecomponents.reverb.NativePullRefreshDrag
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
class NativeLibraryPullRefreshTest {
    @Test fun exactThresholdDoesNotRefresh_andFirstGreaterFloatDoes() {
        val drag = NativePullRefreshDrag(80)
        assertEquals(160f, drag.consume(160f, refreshing = false), 0f)
        assertEquals(80f, drag.verticalOffset, 0f)
        assertFalse(drag.shouldRefresh)
        drag.consume(Math.ulp(160f), refreshing = false)
        assertTrue(drag.shouldRefresh)
    }

    @Test fun upwardConsumptionReleasesOnlyTheHeldDistance() {
        val drag = NativePullRefreshDrag(80)
        drag.consume(60f, false)
        assertEquals(-25f, drag.consume(-25f, false), 0f)
        assertEquals(17.5f, drag.verticalOffset, 0f)
        assertEquals(-35f, drag.consume(-90f, false), 0f)
        assertEquals(0f, drag.distancePulled, 0f)
        assertEquals(0f, drag.consume(-10f, false), 0f)
    }

    @Test fun tensionCapsVisibleOffsetButPreservesAllConsumedPull() {
        val drag = NativePullRefreshDrag(80)
        drag.consume(320f, false) // adjusted160 -> overshoot1 -> tension.75.
        assertEquals(140f, drag.verticalOffset, 0f)
        assertEquals(680f, drag.consume(680f, false), 0f)
        assertEquals(160f, drag.verticalOffset, 0f)
        assertEquals(1000f, drag.distancePulled, 0f)
    }

    @Test fun refreshingDoesNotConsume_andReleasePreservesUpwardFling() {
        val drag = NativePullRefreshDrag(80)
        assertEquals(0f, drag.consumedReleaseVelocity(400f), 0f)
        drag.consume(25f, false)
        assertEquals(0f, drag.consume(20f, true), 0f)
        assertEquals(25f, drag.distancePulled, 0f)
        assertEquals(0f, drag.consumedReleaseVelocity(-400f), 0f)
        assertEquals(400f, drag.consumedReleaseVelocity(400f), 0f)
        drag.atThreshold()
        // Source finally stores threshold (not twice threshold) in the raw accumulator.
        assertEquals(80f, drag.distancePulled, 0f)
        assertEquals(80f, drag.verticalOffset, 0f)
    }

    @Test fun nestedOrder_parentPreBeforeLocal_andLocalPostBeforeParent() {
        val owner = NativeLibraryRefreshPull(80) {}
        owner.bind(false) {}
        val calls = mutableListOf<String>()
        assertEquals(30f, owner.post(7f, 30f, true) { used, left ->
            calls += "post:$used:$left"; 0f
        }, 0f)
        assertEquals("post:37.0:0.0", calls.last())
        assertEquals(-40f, owner.pre(-50f, true) { calls += "pre:$it"; -10f }, 0f)
        assertEquals("pre:-50.0", calls.last())
        assertEquals(0f, owner.post(0f, 90f, false) { used, left ->
            calls += "post:$used:$left"; 0f
        }, 0f)
        assertEquals("post:0.0:90.0", calls.last())
    }

    @Test fun releaseInvokesLatestCallback_thenWaitsForHiddenSpringBeforeVelocityReturn() {
        val owner = NativeLibraryRefreshPull(80) {}
        var oldCalls = 0
        var currentCalls = 0
        owner.bind(false) { oldCalls++ }
        owner.bind(false) { currentCalls++ }
        owner.post(0f, 200f, true) { _, _ -> 0f }
        assertTrue(owner.fraction > 1f)
        var returned: Float? = null
        owner.release(500f) { returned = it }
        assertEquals(0, oldCalls)
        assertEquals(1, currentCalls)
        assertNull(returned)
        assertEquals(0f, owner.post(0f, 30f, true) { _, _ -> 0f }, 0f)
        val start = SystemClock.uptimeMillis()
        repeat(240) { owner.frame(start + it * 16L) }
        assertEquals(500f, requireNotNull(returned), 0f)
        assertEquals(0f, owner.fraction, 0f)
    }

    @Test fun alreadyRefreshingNeverRequestsAgainOrConsumesFling() {
        val owner = NativeLibraryRefreshPull(80) {}
        var calls = 0
        owner.bind(true) { calls++ }
        assertEquals(1f, owner.fraction, 0f)
        assertEquals(0f, owner.post(0f, 200f, true) { _, _ -> 0f }, 0f)
        var returned: Float? = null
        owner.release(500f) { returned = it }
        assertEquals(0f, requireNotNull(returned), 0f)
        assertEquals(0, calls)
        owner.bind(false, null)
        assertEquals(0f, owner.post(0f, 200f, true) { _, _ -> 0f }, 0f)
    }

    @Test fun mountedLibraryViewportRefreshesFromBodyAndCancelsRevokedOrInterruptedPull() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val context = controller.get()
            val viewport = NativeLibraryRefreshViewport(context, R.string.template_percent, R.string.in_progress, { true }, { fail("Unexpected edge dismissal") })
            viewport.addView(View(context).apply { minimumHeight = 1600 }, FrameLayout.LayoutParams(400, 1600))
            context.setContentView(viewport)
            val spec = View.MeasureSpec.EXACTLY
            viewport.measure(View.MeasureSpec.makeMeasureSpec(400, spec), View.MeasureSpec.makeMeasureSpec(700, spec))
            viewport.layout(0, 0, 400, 700)
            var requests = 0
            fun bind() = viewport.bindRefresh(false) { requests++ }
            fun send(action: Int, y: Float) {
                val time = SystemClock.uptimeMillis()
                val event = MotionEvent.obtain(time, time, action, 200f, y, 0)
                try { viewport.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            fun pull() { send(MotionEvent.ACTION_DOWN, 100f); send(MotionEvent.ACTION_MOVE, 350f) }
            bind()
            pull()
            send(MotionEvent.ACTION_CANCEL, 350f)
            pull()
            viewport.bindRefresh(false, null)
            send(MotionEvent.ACTION_UP, 350f)
            bind()
            viewport.scrollTo(0, 500)
            pull()
            send(MotionEvent.ACTION_UP, 350f)
            assertEquals(0, requests)
            viewport.scrollTo(0, 0)
            pull()
            send(MotionEvent.ACTION_UP, 350f)
            assertEquals(1, requests)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    // Only the opaque plate's coverage, not arc color, shadow or busy animation.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun draggedPlateEmergesFromBodyTopAndSettlesAtThreshold() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val a = controller.get()
            val view = NativeLibraryRefreshViewport(a, R.string.template_percent, R.string.in_progress, { false }, { error("Unexpected panel dismiss") })
            val spec = View.MeasureSpec.EXACTLY
            view.setDefaultFocusHighlightEnabled(false)
            view.overScrollMode = View.OVER_SCROLL_NEVER
            view.isVerticalScrollBarEnabled = false
            view.setBackgroundColor(Color.TRANSPARENT)
            view.addView(View(a), FrameLayout.LayoutParams(-1, 400))
            val host = FrameLayout(a)
            host.addView(view, FrameLayout.LayoutParams(-1, -1))
            a.setContentView(host)
            view.setPadding(3, 5, 8, 4)
            view.pinnedHeaderHeight = 64
            fun layout(w: Int, h: Int) {
                host.measure(View.MeasureSpec.makeMeasureSpec(w, spec), View.MeasureSpec.makeMeasureSpec(h, spec))
                host.layout(0, 0, w, h)
            }
            fun alpha(draw: (Canvas) -> Unit): IntArray {
                val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                try {
                    draw(Canvas(b))
                    return IntArray(b.width * b.height).also { pixels ->
                        b.getPixels(pixels, 0, b.width, 0, 0, b.width, b.height)
                        for (i in pixels.indices) pixels[i] = pixels[i] ushr 24
                    }
                } finally { b.recycle() }
            }
            fun checkPlate(bottomWithinBody: Float) {
                // Execute the same pre-draw sampling and requested layout traversal as ViewRoot.
                repeat(3) {
                    if (host.isLayoutRequested) layout(view.width, view.height)
                    host.viewTreeObserver.dispatchOnPreDraw()
                }
                val expected = alpha { canvas ->
                    // Independent released child placement: body.layout, centeredAt, surface.translationY.
                    val bodyWidth = view.width - 3 - 8
                    val bodyHeight = view.height - 64 - 4
                    val w = minOf(40, bodyWidth)
                    val h = minOf(40, bodyHeight)
                    canvas.translate(3f, 64f)
                    canvas.clipRect(0, 0, bodyWidth, bodyHeight)
                    canvas.translate(((bodyWidth - w) * .5f).roundToInt().toFloat(), bottomWithinBody - h)
                    val radius = minOf(w, h) * .5f
                    canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Paint(Paint.ANTI_ALIAS_FLAG))
                }
                assertArrayEquals("plate coverage at body offset $bottomWithinBody", expected, alpha(host::draw))
            }
            val slop = ViewConfiguration.get(a).scaledTouchSlop
            var requests = 0
            fun held(deltaAfterSlop: Int, expected: Float) {
                val down = SystemClock.uptimeMillis()
                val y = 68f
                val x = view.width * .5f
                fun event(action: Int, at: Float, ms: Long) {
                    val e = MotionEvent.obtain(down, down + ms, action, x, at, 0)
                    try { host.dispatchTouchEvent(e) } finally { e.recycle() }
                }
                event(MotionEvent.ACTION_DOWN, y, 0)
                val moved = y + slop + deltaAfterSlop
                event(MotionEvent.ACTION_MOVE, moved, 16)
                try {
                    checkPlate(expected)
                    val surface = ((host.getChildAt(1) as android.view.ViewGroup).getChildAt(0) as LibraryRefreshSurface)
                    val leaf = requireNotNull(surface.arrow)
                    val node = leaf.createAccessibilityNodeInfo()
                    val fraction = expected / 80f
                    assertEquals("android.widget.ProgressBar", node.className)
                    assertEquals(fraction, node.rangeInfo.current, .0001f)
                    assertEquals(0f, node.rangeInfo.min, 0f)
                    assertEquals(1f, node.rangeInfo.max, 0f)
                    val percent = (fraction * 100).roundToInt().coerceIn(1, 100)
                    assertEquals(a.getString(R.string.template_percent, percent), node.stateDescription)
                    assertTrue(leaf.isScreenReaderFocusable)
                    assertFalse(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS))
                    assertFalse(leaf.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, null))
                    assertNull(view.createAccessibilityNodeInfo().rangeInfo)
                    assertNotEquals("android.widget.ProgressBar", view.createAccessibilityNodeInfo().className)
                } finally { event(MotionEvent.ACTION_CANCEL, moved, 24) }
                checkPlate(0f)
                val hidden = ((host.getChildAt(1) as android.view.ViewGroup).getChildAt(0) as LibraryRefreshSurface).arrow!!
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, hidden.importantForAccessibility)
                assertFalse(hidden.createAccessibilityNodeInfo().isVisibleToUser)
                assertNull(hidden.createAccessibilityNodeInfo().rangeInfo)
                assertEquals(0, requests)
            }
            layout(212, 260)
            view.bindRefresh(false) { requests++ }
            checkPlate(0f)
            held(16, 8f)
            held(80, 40f)
            held(200, 98.75f)
            view.layoutDirection = View.LAYOUT_DIRECTION_RTL
            layout(46, 91)
            held(16, 8f)
            layout(212, 260)
            view.bindRefresh(false, null)
            view.bindRefresh(true) { requests++ }
            checkPlate(80f)
            val busy = ((host.getChildAt(1) as android.view.ViewGroup).getChildAt(0) as LibraryRefreshSurface).spinner!!
            // Observe the actual busy leaf's JNI Canvas calls, not the plate bitmap or a reconstructed Paint.
            lateinit var stroke: Paint
            lateinit var grain: Paint
            var strokeAlpha = -1
            var grainCalls = 0
            val paletteAlpha = org.smallthingz.ui.NativeSurfaceMaterial.foregroundGrainAlpha(view.darkThumb)
            busy.draw(object : Canvas() {
                override fun drawArc(left: Float, top: Float, right: Float, bottom: Float,
                                     startAngle: Float, sweepAngle: Float, useCenter: Boolean, paint: Paint) {
                    stroke = paint
                    strokeAlpha = paint.alpha
                }
                override fun drawPath(path: android.graphics.Path, paint: Paint) {
                    grain = paint
                    grainCalls++
                    assertTrue(paint.shader is android.graphics.BitmapShader)
                    assertTrue(paint.isAntiAlias && paint.isDither && paint.isFilterBitmap)
                    assertTrue(strokeAlpha > 0 && paint.alpha > 0)
                    assertEquals((paletteAlpha * strokeAlpha + 127) / 255, paint.alpha)
                }
            })
            assertEquals(1, grainCalls)
            assertSpinnerFailureCleanup(stroke, grain)
            val node = busy.createAccessibilityNodeInfo()
            assertEquals("android.widget.ProgressBar", node.className)
            assertEquals(a.getString(R.string.in_progress), node.stateDescription)
            assertNull(node.rangeInfo)
            assertNull(view.createAccessibilityNodeInfo().stateDescription)
            assertEquals(0, requests)
            view.bindRefresh(false, null)
            assertEquals(1, host.childCount)
            assertSame(view, host.getChildAt(0))
            assertFalse(busy.isAttachedToWindow)
        } finally { controller.pause().stop().destroy() }
    }
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun scaleNotificationWakesTheSameSpinnerAndHiddenZeroDoesNotResetIt() {
        val prior = android.animation.ValueAnimator.getDurationScale()
        val setter = android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale", java.lang.Float.TYPE)
        setter.isAccessible = true
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val view = NativeLibraryRefreshViewport(activity, R.string.template_percent, R.string.in_progress, { false }, { fail("Unexpected dismiss") })
            view.addView(View(activity), FrameLayout.LayoutParams(-1, 400))
            val host = FrameLayout(activity)
            host.addView(view, FrameLayout.LayoutParams(-1, -1))
            activity.setContentView(host)
            fun frame() {
                host.measure(View.MeasureSpec.makeMeasureSpec(212, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(260, View.MeasureSpec.EXACTLY))
                host.layout(0, 0, 212, 260)
                host.viewTreeObserver.dispatchOnPreDraw()
                if (host.isLayoutRequested) {
                    host.measure(View.MeasureSpec.makeMeasureSpec(212, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(260, View.MeasureSpec.EXACTLY))
                    host.layout(0, 0, 212, 260)
                }
            }
            fun scale(value: Float) {
                setter.invoke(null, value)
                assertEquals(value, android.animation.ValueAnimator.getDurationScale(), 0f)
                activity.contentResolver.notifyChange(android.provider.Settings.Global.getUriFor(
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE), null)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            }
            fun advance(ms: Long) = org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(ms))
            fun sweep(leaf: View): Float {
                var calls = 0
                var result = Float.NaN
                leaf.draw(object : Canvas() {
                    override fun drawArc(left: Float, top: Float, right: Float, bottom: Float,
                                         startAngle: Float, sweepAngle: Float, useCenter: Boolean, paint: Paint) {
                        calls++
                        result = sweepAngle
                    }
                })
                assertEquals(1, calls)
                return result
            }
            frame()
            scale(0f)
            view.bindRefresh(true) { fail("Busy refresh must not activate") }
            frame()
            val mount = host.getChildAt(1) as android.view.ViewGroup
            val surface = mount.getChildAt(0) as LibraryRefreshSurface
            val spinner = requireNotNull(surface.spinner)
            assertEquals(.87f * 360f, sweep(spinner), .001f)
            advance(10_000)
            scale(1f) // No rebind, pull change or geometry change.
            frame()
            assertSame(spinner, surface.spinner)
            assertEquals(36f, sweep(spinner), .001f)
            advance(500)
            frame()
            val running = sweep(spinner)
            assertTrue(running > 36f)
            view.visibility = View.INVISIBLE
            assertEquals(View.INVISIBLE, mount.visibility)
            advance(100)
            scale(0f)
            frame()
            assertEquals(running, sweep(spinner), 0f)
            advance(100)
            scale(1f)
            view.visibility = View.VISIBLE
            frame()
            assertSame(spinner, surface.spinner)
            assertEquals(View.VISIBLE, mount.visibility)
            assertTrue(sweep(spinner) > running)
            view.bindRefresh(false, null)
            scale(0f)
            frame()
            assertEquals(1, host.childCount)
            assertFalse(spinner.isAttachedToWindow)
        } finally {
            try { setter.invoke(null, prior) }
            finally { controller.pause().stop().destroy() }
        }
    }

    private fun assertSpinnerFailureCleanup(stroke: Paint, grain: Paint) {
        val pose = floatArrayOf(3f, 12f, 12f, 3f, 3f, 21f, 21f, 20f, 0f, 150f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        val tint = 0x80010203.toInt()
        val alpha = grain.alpha
        val coverage = (alpha * 128 + 127) / 255
        assertTrue(coverage in 1 until alpha)
        val oldColor = stroke.color
        val oldWidth = stroke.strokeWidth
        try {
            for (failSave in listOf(false, true)) {
                val primary = IllegalStateException(if (failSave) "save" else "grain")
                val secondary = IllegalStateException("restore after super")
                var armed = false
                var arcs = 0
                var paths = 0
                var restores = 0
                var restoredTo = -1
                var alphaAtPath = -1
                var alphaAtRestore = -1
                val canvas = object : Canvas(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)) {
                    override fun save(): Int {
                        if (armed && failSave) throw primary
                        return super.save()
                    }

                    override fun drawArc(left: Float, top: Float, right: Float, bottom: Float,
                                         startAngle: Float, sweepAngle: Float, useCenter: Boolean, paint: Paint) {
                        arcs++
                        assertSame(stroke, paint)
                        super.drawArc(left, top, right, bottom, startAngle, sweepAngle, useCenter, paint)
                    }

                    override fun drawPath(path: android.graphics.Path, paint: Paint) {
                        paths++
                        assertSame(grain, paint)
                        alphaAtPath = paint.alpha
                        throw primary
                    }

                    override fun restoreToCount(saveCount: Int) {
                        restores++
                        restoredTo = saveCount
                        alphaAtRestore = grain.alpha
                        super.restoreToCount(saveCount)
                        throw secondary
                    }
                }
                canvas.save() // A caller-owned frame must survive.
                val depth = canvas.saveCount
                armed = true
                val thrown = try {
                    app.smallthingz.nativecomponents.reverb.LibraryRefreshJni.draw(canvas, stroke,
                        android.graphics.Path(), android.graphics.Path(), grain, pose, tint, true)
                    null
                } catch (failure: Throwable) { failure }
                assertSame(primary, thrown)
                val expected = if (failSave) 0 else 1
                assertEquals(expected, arcs)
                assertEquals(expected, paths)
                assertEquals(expected, restores)
                assertEquals(if (failSave) -1 else coverage, alphaAtPath)
                assertEquals(if (failSave) -1 else alpha, alphaAtRestore)
                assertEquals(if (failSave) -1 else depth, restoredTo)
                assertEquals(depth, canvas.saveCount)
                assertEquals(alpha, grain.alpha)
            }
        } finally {
            stroke.color = oldColor
            stroke.strokeWidth = oldWidth
        }
    }

}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerViewport
import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerMotion
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import java.time.Duration
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeOnboardingPagerTest {
    @Test fun requestedFractionRoundsPhysicalOffsetBeforeNegationAtHalfPixels() = withViewport {
        for ((width, fractions) in listOf(3 to listOf(.5f, -.5f), 1000 to listOf(-.5f, -.25f, .25f, .5f))) {
            for (fraction in fractions) {
                val offset = when {
                    width == 3 -> if (fraction > 0f) 4 else 1
                    else -> 1000 + (fraction * 1000).toInt()
                }
                val page = if (width == 3 && fraction < 0 || width == 1000 && fraction == -.5f) 0 else 1
                val expectedFraction = (offset - page * width).toFloat() / width
                mount(1, fraction)
                layout(width)
                assertPose(offset, page, expectedFraction)
                pager.requestScrollToPage(1, fraction)
                layout(width)
                assertPose(offset, page, expectedFraction)
            }
        }
    }

    @Test fun zeroWidthMeasureSelectsFinalPageFromEveryPageAndFractionThenRetainsItOnResize() = withViewport {
        for (page in 0..2) for (fraction in listOf(-.5f, -.25f, 0f, .25f, .5f)) {
            mount(page, fraction)
            layout(1000)
            layout(0)
            assertPose(0, 2, 0f)
            assertEquals(listOf(2), placedPages())
            assertEquals(2, pager.settledPage)
            assertTrue(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
            assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            layout(777)
            assertPose(1554, 2, 0f)
            assertEquals(listOf(2), placedPages())
        }
    }

    @Test fun initialZeroWidthIsUnmeasuredUntilLayoutAndPendingRequestsDoNotChangeVisibleState() = withViewport {
        mount()
        assertFalse(pager.isLaidOut)
        assertPose(0, 0, 0f)
        assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        pager.requestScrollToPage(1, .25f)
        assertEquals(1, pager.currentPage)
        assertEquals(0f, absolutePixels, 0f)
        assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        layout(0)
        assertPose(0, 2, 0f)
        assertTrue(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        pager.requestScrollToPage(0, .5f)
        assertEquals(0, pager.currentPage)
        assertEquals(listOf(2), placedPages())
        assertTrue(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        layout(0)
        assertPose(0, 2, 0f)
        pager.requestScrollToPage(1, -.25f)
        layout(0)
        assertPose(0, 2, 0f)
    }

    @Test fun scrollWaitsForFirstLayoutAndClampsRequestedPage() = withViewport {
        mount()
        navigate(20)
        assertFalse(pager.isLaidOut)
        assertFalse(last.moving)
        assertEquals(0f, absolutePixels, 0f)
        layout(1000)
        settle(2)
        assertPose(2000, 2, 0f)
    }

    @Test fun currentTargetAndSettledPagesKeepDifferentMeaningsDuringDrag() = withViewport {
        mount()
        layout(1000)
        down()
        move(56f)
        assertEquals(0, pager.currentPage)
        assertEquals(1, pager.targetPage)
        move(556f)
        assertPose(556, 1, -.444f)
        assertEquals(1, pager.targetPage)
        assertEquals(0, pager.settledPage)
        assertTrue(last.moving)
        release()
        settle(1)
        assertFalse(last.moving)
    }

    @Test fun fractionalDeltasAccumulateAndBoundariesReturnOnlyConsumedDistance() = withViewport {
        mount()
        layout(1000)
        repeat(4) { assertEquals(.25f, pager.consumeLogicalDelta(.25f), 0f) }
        assertEquals(1f, absolutePixels, 0f)
        assertEquals(-1f, pager.consumeLogicalDelta(-50f), 0f)
        assertEquals(0f, absolutePixels, 0f)
        assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        assertEquals(0f, pager.consumeLogicalDelta(-50f), 0f)
        assertEquals(2000f, pager.consumeLogicalDelta(2500f), 0f)
        assertEquals(2000f, absolutePixels, 0f)
        assertFalse(canScroll(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
    }

    @Test fun rtlChangesPhysicalMotionAndPlacementWithoutReversingLogicalPages() = withViewport {
        for (rtl in listOf(false, true)) {
            mount(rtl = rtl)
            layout(1000)
            val sign = if (rtl) -1 else 1
            assertEquals(1000f * sign, pager.getChildAt(1).translationX, 0f)
            down()
            move(50f)
            assertEquals(50f, absolutePixels, 0f)
            pager.requestScrollToPage(1, .25f)
            layout(1000)
            assertPose(1250, 1, .25f)
            assertEquals(-250f * sign, pager.getChildAt(1).translationX, 0f)
        }
    }

    @Test fun aUserDragInterruptsButtonAnimationButDefaultNavigationCannotInterruptHeldDrag() = withViewport {
        mount()
        layout(1000)
        navigate(2)
        assertTrue(last.moving)
        assertEquals(2, pager.targetPage)
        down()
        move(100f)
        navigate(1)
        frames(25)
        assertPose(100, 0, .1f)
        assertTrue(last.moving)
        release(cancel = true)
        settle(0)
        frames(25)
        assertPose(0, 0, 0f)
        assertFalse(last.moving)
    }

    @Test fun equalPriorityReplacementCancelsOldTargetAndSettlesOnlyAtNewDestination() = withViewport {
        mount()
        layout(1000)
        navigate(2)
        frames(4)
        assertTrue(absolutePixels > 0f)
        navigate(1)
        assertEquals(1, pager.targetPage)
        settle(1)
        assertPose(1000, 1, 0f)
        assertFalse(reports.any { !it.moving && it.page == 2 })
    }

    @Test fun requestScrollChangesStateBeforeLayoutAndCancelsTheOldMutation() = withViewport {
        mount()
        layout(1000)
        navigate(2)
        assertTrue(last.moving)
        navigate(null)
        pager.requestScrollToPage(1)
        assertEquals(1, pager.currentPage)
        assertEquals(0f, absolutePixels, 0f)
        assertTrue(pager.isLayoutRequested)
        layout(1000)
        frames(30)
        assertPose(1000, 1, 0f)
        assertFalse(last.moving)
    }

    @Test fun sameCurrentPageEarlyReturnDoesNotCancelAnAlreadyAcceptedAnimation() = withViewport {
        mount()
        layout(1000)
        navigate(2)
        navigate(0)
        assertTrue(last.moving)
        assertEquals(2, pager.targetPage)
        settle(2)
        assertPose(2000, 2, 0f)
    }

    @Test fun zeroScaleCompletesButtonAndFlingOnTheirFirstFrames() = withViewport {
        mount()
        layout(1000)
        scale(0f)
        navigate(1)
        frames(1)
        assertPose(1000, 1, 0f)
        assertFalse(last.moving)
        navigate(null)
        pager.requestScrollToPage(0)
        layout(1000)
        down()
        move(560f)
        release(cancel = true)
        assertEquals(560f, absolutePixels, .0001f)
        frames(1)
        assertPose(1000, 1, 0f)
        assertFalse(last.moving)
        val snap = NativeOnboardingPagerMotion(440f, 0f, false)
        assertEquals(0f, snap.frame(100_000_000L, 0f) { assertEquals(440f, it, 0f); it }!!, 0f)
    }

    @Test fun flingReadsZeroScaleWhenItsFirstPendingFrameArrives() = withViewport {
        mount()
        layout(1000)
        down()
        move(560f)
        release(cancel = true)
        assertEquals(560f, absolutePixels, .0001f)
        assertTrue(last.moving)
        scale(0f)
        frames(1)
        assertPose(1000, 1, 0f)
        assertFalse(last.moving)
        val motion = NativeOnboardingPagerMotion(440f, -500f, false)
        val deltas = mutableListOf<Float>()
        assertEquals(0f, motion.frame(1_000_000_000L, 0f) { deltas.add(it); it }!!, 0f)
        assertEquals(listOf(440f), deltas)
    }

    @Test fun nonzeroVelocityFlingKeepsSpringSamplesAcrossPositiveScalesThenConsumesOnlyRemainder() {
        val motion = NativeOnboardingPagerMotion(440f, -500f, false)
        val deltas = mutableListOf<Float>()
        val consume = NativeOnboardingPagerMotion.DeltaConsumer { deltas.add(it); it }
        val start = 1_000_000_000L
        assertTrue(deltas.isEmpty())
        assertNull(motion.frame(start, 2f, consume))
        assertEquals(listOf(0f), deltas)
        // Released Float spring at 16 ms and 80 ms, x(0)=0, target 440, v(0)=500.
        val first = 24.061832f
        val second = 217.10625f
        assertNull(motion.frame(start + 32_000_000L, 2f, consume))
        assertEquals(first, deltas.last(), .0001f)
        assertNull(motion.frame(start + 64_000_000L, .5f, consume))
        assertEquals(second - first, deltas.last(), .0001f)
        assertEquals(440f - second, motion.remainingDistancePx, .0001f)
        assertEquals(0f, motion.frame(start + 96_000_000L, 0f, consume)!!, 0f)
        assertEquals(440f - second, deltas.last(), .0001f)
        assertEquals(4, deltas.size)
        assertEquals(0f, motion.remainingDistancePx, 0f)
    }

    @Test fun earlyFlingStopReturnsTheClampedSampledPhysicalVelocity() {
        for (rtl in listOf(false, true)) for (throws in listOf(false, true)) {
            val physicalSign = if (rtl) 1f else -1f
            val motion = NativeOnboardingPagerMotion(440f, physicalSign * 2500f, rtl)
            val start = 1_000_000_000L
            assertNull(motion.frame(start, 1f) { assertEquals(0f, it, 0f); 0f })
            val remainingVelocity = motion.frame(start + 100_000_000L, 1f) {
                assertEquals(295.19125f, it, .0001f)
                if (throws) throw CancellationException()
                0f
            }
            assertEquals(physicalSign * 2043.5627f, remainingVelocity!!, .0001f)
            assertEquals(440f, motion.remainingDistancePx, 0f)
        }
        // On an earlier frame the spring can exceed the incoming speed. Clamp the residual.
        val rising = NativeOnboardingPagerMotion(440f, -500f, false)
        assertNull(rising.frame(0L, 1f) { it })
        assertEquals(-500f, rising.frame(16_000_000L, 1f) { 0f }!!, 0f)
    }

    @Test fun detachedZeroScaleSnapReturnsIncomingPhysicalVelocity() {
        val motion = NativeOnboardingPagerMotion(440f, -500f, false)
        val residual = motion.frame(1_000_000_000L, 0f) {
            assertEquals(440f, it, 0f)
            throw CancellationException()
        }
        assertEquals(-500f, residual!!, 0f)
        assertEquals(440f, motion.remainingDistancePx, 0f)
    }

    @Test fun clippedImmediateSnapReturnsPreviousSampleEvenWithinHalfPixel() {
        val motion = NativeOnboardingPagerMotion(880f, -2500f, false)
        val start = 1_000_000_000L
        var placed = 1120f
        val consume = NativeOnboardingPagerMotion.DeltaConsumer { placed += it; it }
        assertNull(motion.frame(start, 1f, consume))
        assertNull(motion.frame(start + 150_000_000L, 1f, consume))
        val residual = motion.frame(start + 166_000_000L, 0f) { consume.consume(it - .4f) }
        assertEquals(-2379.8218f, residual!!, .0001f)
        assertEquals(.4f, motion.remainingDistancePx, .0001f)
        assertEquals(2000, kotlin.math.round(placed).toInt())
    }

    @Test fun unchangedFlingTargetSkipsDuplicatePlacementButKeepsGeometryAndTerminalNotifications() = withViewport {
        mount()
        layout(1000)
        down()
        move(560f)
        assertEquals(0, pager.settledPage)
        val held = last
        reports.clear()
        release(cancel = true)
        val admission = reports.toList()
        assertEquals(1, pager.targetPage)
        assertTrue(held.moving)
        val enteringFling = Report(1, -.44f, 1, true)
        assertEquals(listOf(enteringFling, enteringFling), admission)
        assertEquals(560f, absolutePixels, .0001f)
        // Release posted the fling first. Observe its first vsync before a second
        // vsync at the idleFor deadline can advance the spring.
        var firstFrame: Pair<Float, List<Report>>? = null
        val clock = Choreographer.getInstance()
        val sample = Choreographer.FrameCallback { firstFrame = absolutePixels to reports.toList() }
        clock.postFrameCallback(sample)
        try { frames(1) } finally { clock.removeFrameCallback(sample) }
        val (firstPixels, firstReports) = checkNotNull(firstFrame) { "First fling frame was not dispatched" }
        assertEquals(560f, firstPixels, .0001f)
        assertEquals(admission, firstReports)
        frames(5)
        assertTrue(absolutePixels > 560f && absolutePixels < 1000f)
        assertTrue(last.moving)
        assertEquals(1, last.target)
        assertEquals(absolutePixels, (last.page + last.offset) * 1000, .0001f)
        settle(1)
        assertPose(1000, 1, 0f)
        assertEquals(1, last.target)
        assertFalse(last.moving)
        assertEquals(1, reports.count { !it.moving })
        assertTrue(reports.drop(admission.size - 1).zipWithNext().none { (previous, next) -> previous == next })
    }

    private data class Report(val page: Int, val offset: Float, val target: Int, val moving: Boolean)

    private class Scene(val activity: Activity) {
        private val root = FrameLayout(activity).also { activity.setContentView(it) }
        lateinit var pager: NativeOnboardingPagerViewport
        private lateinit var model: NativeOnboardingPagerModel<NativePage, NativeItem>
        val reports = mutableListOf<Report>()
        val last get() = reports.last()
        private var rtl = false
        private var downTime = 0L
        private var eventTime = 0L
        private var fingerX = 0f
        private val slop = ViewConfiguration.get(activity).scaledTouchSlop
        val absolutePixels: Float get() = pager.getChildAt(0).translationX * if (rtl) 1f else -1f

        fun mount(page: Int = 0, fraction: Float = 0f, rtl: Boolean = false) {
            if (::pager.isInitialized) pager.retire()
            root.removeAllViews()
            reports.clear()
            this.rtl = rtl
            pager = NativeOnboardingPagerViewport(activity)
            pager.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val pages = List(3) { NativePage(it.toString(), emptyList()) }
            repeat(pages.size) { pager.addView(FrameLayout(activity), FrameLayout.LayoutParams(-1, -1)) }
            root.addView(pager, FrameLayout.LayoutParams(0, 100))
            model = NativeOnboardingPagerModel<NativePage, NativeItem>(pages, emptyList(), page, fraction, page, null, false,
                false, List(3) { 0 }, true, onPosition = { current, offset, moving, visible, target ->
                    if (visible) assertEquals(pager.targetPage, target)
                    reports.add(Report(current, offset, target, moving))
                }, onVertical = { _, _ -> })
            pager.bind(model)
        }

        fun layout(width: Int) {
            pager.layoutParams = FrameLayout.LayoutParams(width, 100)
            pager.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
            pager.layout(0, 0, width, 100)
        }

        fun assertPose(px: Int, page: Int, fraction: Float) {
            assertEquals(px.toFloat(), absolutePixels, .0001f)
            assertEquals(page, pager.currentPage)
            assertEquals(fraction, pager.currentPageOffsetFraction, .000001f)
        }

        fun canScroll(action: Int): Boolean {
            val node = pager.createAccessibilityNodeInfo()
            return try { node.actionList.any { it.id == action } } finally { node.recycle() }
        }

        fun placedPages() = (0 until pager.childCount).filter {
            pager.getChildAt(it).importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        fun navigate(target: Int?) {
            model = model.copy(targetPage = target)
            pager.bind(model)
        }

        fun down() {
            downTime = SystemClock.uptimeMillis()
            eventTime = downTime
            fingerX = pager.width * .5f
            touch(MotionEvent.ACTION_DOWN)
        }

        fun move(logical: Float) {
            val beyondSlop = if (logical >= 0) logical + slop else logical - slop
            fingerX = pager.width * .5f + if (rtl) beyondSlop else -beyondSlop
            touch(MotionEvent.ACTION_MOVE)
        }

        fun release(cancel: Boolean = false) {
            touch(if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP)
        }

        private fun touch(action: Int) {
            val event = MotionEvent.obtain(downTime, eventTime, action, fingerX, 40f, 0)
            try { pager.dispatchTouchEvent(event) } finally { event.recycle() }
            eventTime += 16
        }

        fun scale(value: Float) {
            ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
                .invoke(null, value)
        }

        fun frames(count: Int) {
            repeat(count) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }
        }

        fun settle(page: Int) {
            repeat(120) {
                if (!last.moving && pager.settledPage == page) return
                frames(1)
            }
            fail("Pager did not settle at page $page (last report $last)")
        }

        fun retire() {
            if (::pager.isInitialized) pager.retire()
        }
    }

    private fun withViewport(block: Scene.() -> Unit) {
        val delay = ShadowChoreographer.getFrameDelay()
        val paused = ShadowChoreographer.isPaused()
        val previousScale = ValueAnimator.getDurationScale()
        val property = "robolectric.areWindowsMarkedVisible"
        val previousVisibility = System.setProperty(property, "true")
        val controller = try {
            Robolectric.buildActivity(Activity::class.java).setup()
        } finally {
            if (previousVisibility == null) System.clearProperty(property)
            else System.setProperty(property, previousVisibility)
        }
        val scene = Scene(controller.get())
        try {
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            ShadowChoreographer.setPaused(true)
            scene.scale(1f)
            scene.block()
        } finally {
            try {
                scene.retire()
                controller.pause().stop().destroy()
            } finally {
                scene.scale(previousScale)
                ShadowChoreographer.setPaused(paused)
                ShadowChoreographer.setFrameDelay(delay)
            }
        }
    }
}

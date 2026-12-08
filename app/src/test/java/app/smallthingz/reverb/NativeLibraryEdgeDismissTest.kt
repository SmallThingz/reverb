package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryPanelViewport
import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryEdgeDismissTest {
    private class Stream(beforeWindowFocus: ((View) -> Unit)? = null) : AutoCloseable {
        val host = NativeMotionHostFixture(beforeWindowFocus)
        var admitted = true
        var dismissals = 0
        var clicks = 0
        var cancels = 0
        val viewport = NativeLibraryPanelViewport(host.activity, { admitted }, {
            dismissals++
            host.hardwareBack()
        })
        val input = NativeMotionEvents(viewport::dispatchTouchEvent)
        val slop = ViewConfiguration.get(host.activity).scaledTouchSlop
        var x = 25f
        fun point(dy: Int) = Contact(7, x, 320f + dy)
        fun down() = input.event(MotionEvent.ACTION_DOWN, point(0))
        fun move(dy: Int) = input.event(MotionEvent.ACTION_MOVE, point(dy))
        fun up(dy: Int) {
            input.event(MotionEvent.ACTION_UP, point(dy))
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun canceled(dy: Int) = input.event(MotionEvent.ACTION_CANCEL, point(dy))

        init {
            host.open("library")
            host.settle()
            val body = View(host.activity).apply {
                minimumHeight = 3000
                setOnClickListener { clicks++ }
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) cancels++
                    false
                }
            }
            viewport.addView(body)
            host.motion.content.addView(viewport, FrameLayout.LayoutParams(500, 1000))
            val exact = View.MeasureSpec.EXACTLY
            viewport.measure(View.MeasureSpec.makeMeasureSpec(500, exact), View.MeasureSpec.makeMeasureSpec(1000, exact))
            viewport.layout(0, 0, 500, 1000)
            viewport.scrollTo(0, 500)
        }
        override fun close() = host.close()
    }

    @Test fun reservedEdgeTapReachesChildButBothDragDirectionsCancelIt() {
        for (step in listOf(-2, -1, 0, 1, 2)) Stream().use { s ->
            val dy = when (step) {
                -2 -> -s.slop - 64
                2 -> s.slop + 64
                0 -> s.slop / 2
                else -> step * s.slop
            }
            s.down(); s.move(dy); s.up(dy)
            assertEquals(if (step == 0) 1 else 0, s.clicks)
            assertEquals(if (step == 0) 0 else 1, s.cancels)
            assertEquals(if (step == 2) 1 else 0, s.dismissals)
            assertEquals(500, s.viewport.scrollY)
        }
    }

    private val frame = Duration.ofMillis(16)

    private fun awaitDecorTraversal(decor: View) {
        var traversed = false
        val listener = ViewTreeObserver.OnPreDrawListener {
            traversed = decor.isAttachedToWindow && decor.windowToken != null &&
                decor.isLaidOut && decor.width > 0 && decor.height > 0
            true
        }
        val observer = decor.viewTreeObserver
        observer.addOnPreDrawListener(listener)
        try {
            decor.requestLayout()
            val main = shadowOf(Looper.getMainLooper())
            for (attempt in 1..10) {
                if (traversed) break
                main.idleFor(frame)
            }
            assertTrue("Expected pre-draw on the attached, laid-out Activity decor", traversed)
        } finally {
            (if (observer.isAlive) observer else decor.viewTreeObserver).removeOnPreDrawListener(listener)
        }
    }

    private fun withPacedStream(verify: (Stream) -> Unit) {
        val oldDelay = ShadowChoreographer.getFrameDelay()
        val oldPaused = ShadowChoreographer.isPaused()
        val oldScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val visibleOption = "robolectric.areWindowsMarkedVisible"
        val oldVisible = System.setProperty(visibleOption, "true")
        try {
            // Focus dispatch in Robolectric needs a real ViewRootImpl. Deliver mount frames
            // normally for every fresh Activity, including the second edge and later matrix entries.
            ShadowChoreographer.setPaused(false)
            setScale.invoke(null, 1f)
            Stream(::awaitDecorTraversal).use { stream ->
                val decor = stream.host.activity.window.decorView
                val viewport = stream.viewport
                awaitDecorTraversal(decor)
                assertSame(decor, viewport.rootView)
                assertTrue("Expected the mounted viewport to receive window focus",
                    viewport.isAttachedToWindow && viewport.isShown && viewport.hasWindowFocus() &&
                        viewport.windowVisibility == View.VISIBLE && viewport.windowToken == decor.windowToken)
                val origin = IntArray(2)
                viewport.getLocationInWindow(origin)
                val visible = Rect()
                assertTrue("Both edge tap targets must be visible", viewport.getGlobalVisibleRect(visible) &&
                    visible.contains(origin[0] + 65, origin[1] + 320) &&
                    visible.contains(origin[0] + 435, origin[1] + 320))
                viewport.scrollTo(0, 500)
                ShadowChoreographer.setFrameDelay(frame)
                ShadowChoreographer.setPaused(true)
                try {
                    verify(stream)
                } finally {
                    ShadowChoreographer.setPaused(false)
                }
            }
        } finally {
            ShadowChoreographer.setFrameDelay(oldDelay)
            ShadowChoreographer.setPaused(oldPaused)
            setScale.invoke(null, oldScale)
            if (oldVisible == null) System.clearProperty(visibleOption) else System.setProperty(visibleOption, oldVisible)
        }
    }

    @Config(qualifiers = "w600dp-h1100dp-mdpi")
    @Test fun reservedEdgeTapDuringCatalogFlingStopsScrollingAndClicksChildOnce() {
        val main = shadowOf(Looper.getMainLooper())
        for (x in listOf(65f, 435f)) withPacedStream { s ->
            s.x = x
            s.viewport.catalogThumb = true
            s.viewport.fling(1500)
            // The first display callback establishes the fling clock. Deliver distinct frames
            // so the next two scroll offsets sample the running spline.
            repeat(3) { main.idleFor(frame) }
            val first = s.viewport.scrollY
            main.idleFor(frame)
            val atDown = s.viewport.scrollY
            assertTrue("Catalog must be moving immediately before DOWN at x=$x: 500 -> $first -> $atDown",
                first > 500 && atDown > first)

            s.down()
            val dy = s.slop / 2
            s.move(dy)
            main.idleFor(frame)
            assertEquals(atDown, s.viewport.scrollY)
            assertEquals(0, s.clicks)
            s.up(dy)
            repeat(3) { main.idleFor(frame) }
            assertEquals("Released edge tap at x=$x", 1, s.clicks)
            assertEquals(0, s.cancels)
            assertEquals(0, s.dismissals)
            assertFalse(s.host.motion.closingToHome)
            assertEquals(listOf("home", "library"), s.host.routes.snapshot())
            assertEquals(atDown, s.viewport.scrollY)
        }
    }

    @Config(qualifiers = "w600dp-h1100dp-mdpi")
    @Test fun inclusiveEdgesReserveTheStreamEvenDuringFling() {
        val main = shadowOf(Looper.getMainLooper())
        for (x in listOf(-15f, 0f, 65f, 435f, 500f, 515f)) for (fling in listOf(false, true)) withPacedStream { s ->
            val host = s.host
            val motion = host.motion
            var acceptedCloses = 0
            val movementChanged = motion.movementChanged
            motion.movementChanged = {
                if (motion.closingToHome && motion.ownsPanelBack) acceptedCloses++
                movementChanged()
            }
            fun state(stage: String) = "$stage x=$x fling=$fling routes=${host.routes.snapshot()} " +
                "dismissals=${s.dismissals} accepted=$acceptedCloses focus=${motion.hasWindowFocus()} " +
                "size=${motion.width}x${motion.height} scale=${ValueAnimator.getDurationScale()} " +
                "ownsBack=${motion.ownsPanelBack} closing=${motion.closingToHome} pose=${host.pose} " +
                "animator=${host.animator} scrollY=${s.viewport.scrollY}"

            val ready = state("before DOWN")
            assertTrue(ready, motion.isAttachedToWindow && motion.hasWindowFocus() && motion.width > 0 && motion.height > 0)
            assertTrue(ready, host.activity.onBackPressedDispatcher.hasEnabledCallbacks())
            assertTrue(ready, ValueAnimator.areAnimatorsEnabled())
            assertFalse(ready, motion.moving)
            assertEquals(ready, 500, s.viewport.width)
            assertEquals(ready, 500, s.viewport.scrollY)
            s.x = x
            if (fling) s.viewport.fling(1500)
            val dy = s.slop + 80
            s.down(); s.move(dy)
            val before = state("before UP")
            assertEquals(before, listOf("home", "library"), host.routes.snapshot())
            assertEquals(before, 0, s.dismissals)
            assertEquals(before, 0, acceptedCloses)

            // Stream.up also drains the looper for posted child clicks. Observe the dispatcher first.
            s.input.event(MotionEvent.ACTION_UP, s.point(dy))
            val released = state("on return from UP")
            assertEquals(released, 1, s.dismissals)
            assertEquals(released, 1, acceptedCloses)
            assertEquals(released, listOf("home", "library"), host.routes.snapshot())
            assertTrue(released, motion.closingToHome && motion.ownsPanelBack)
            val closing = host.animator
            assertNotNull(released, closing)
            assertEquals(released, 500, s.viewport.scrollY)

            main.idle()
            val idle = state("after idle at the same clock time")
            assertTrue(idle, motion.closingToHome && motion.ownsPanelBack)
            assertSame(idle, closing, host.animator)
            assertEquals(idle, listOf("home", "library"), host.routes.snapshot())
            host.settle()
            val settled = state("after settlement")
            assertEquals(settled, listOf("home"), host.routes.snapshot())
            assertEquals(settled, 1, s.dismissals)
            assertFalse(settled, motion.moving)
            assertNull(settled, host.animator)
            host.settle()
            val again = state("after second settlement")
            assertEquals(again, listOf("home"), host.routes.snapshot())
            assertEquals(again, 1, s.dismissals)
        }
    }

    @Test fun centerCanInterruptAFlingAndContinueScrolling() {
        for (x in listOf(66f, 250f, 434f)) for (fling in listOf(false, true)) Stream().use { s ->
            s.x = x
            if (fling) s.viewport.fling(1500)
            s.down(); s.move(-70); s.move(-150); s.up(-150)
            assertTrue(s.viewport.scrollY > 500)
            assertEquals(0, s.dismissals)
            assertEquals(0, s.clicks)
        }
    }

    @Test fun replacementInCenterInheritsDistanceWithoutHandingTheDragToScroll() = Stream().use { s ->
        s.down(); s.move(s.slop + 40)
        s.x = 250f
        val first = s.point(s.slop + 40)
        val next = Contact(12, 250f, 440f)
        s.input.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, next)
        s.input.event(MotionEvent.ACTION_POINTER_UP, first, next)
        val last = next.copy(y = next.y + 25f)
        s.input.event(MotionEvent.ACTION_MOVE, last)
        s.input.event(MotionEvent.ACTION_UP, last)
        assertEquals(1, s.dismissals)
        assertEquals(0, s.clicks)
        assertEquals(500, s.viewport.scrollY)
    }

    @Test fun cancelledDragAndShortReleaseDoNotLeakIntoNextCenterStream() = Stream().use { s ->
        s.down(); s.move(100); s.canceled(100)
        s.down(); s.move(s.slop + 63); s.up(s.slop + 63)
        assertEquals(0, s.dismissals)
        assertEquals(0, s.clicks)
        s.x = 250f
        s.down(); s.move(-70); s.move(-130); s.up(-130)
        assertTrue(s.viewport.scrollY > 500)
    }

    @Test fun postSlopThresholdCommitsOnlyOnNormalRelease() {
        for (extra in listOf(63, 64)) Stream().use { s ->
            s.down(); s.move(s.slop); s.move(2 * s.slop + extra)
            assertEquals(0, s.dismissals)
            s.up(2 * s.slop + extra)
            assertEquals(if (extra == 64) 1 else 0, s.dismissals)
        }
    }

    @Test fun lossOfBackAdmissionAtReleaseKeepsLibraryAndCancelsChild() = Stream().use { s ->
        s.down()
        s.admitted = false
        s.move(150); s.up(150)
        assertEquals(1, s.cancels)
        assertEquals(0, s.clicks)
        assertEquals("library", s.host.routes.current)
    }

    @Test fun focusLossBeforeSlopCannotDismissAfterFocusReturns() = Stream().use { s ->
        s.down(); s.move(1)
        s.viewport.onWindowFocusChanged(false)
        s.viewport.onWindowFocusChanged(true)
        s.move(160); s.up(160)
        assertEquals(0, s.dismissals)
        assertEquals(0, s.clicks)
        s.down(); s.move(160); s.up(160)
        assertEquals(1, s.dismissals)
    }

    @Test fun reversingAnAcceptedPullSubtractsDistance() = Stream().use { s ->
        // Reversing an initially rejected upward crossing must clear slop again.
        // The final downward distance before debiting slop is exactly 64 px.
        s.down(); s.move(-30); s.move(60); s.move(34); s.up(34)
        assertEquals(0, s.dismissals)
        assertEquals(0, s.clicks)
        assertEquals(500, s.viewport.scrollY)
    }

    @Test fun canceledTerminalOfReplacementCannotCommit() = Stream().use { s ->
        s.down(); s.move(100)
        val first = s.point(100)
        val next = Contact(13, 240f, 520f)
        s.input.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, next)
        s.input.event(MotionEvent.ACTION_POINTER_UP, first, next)
        s.input.event(MotionEvent.ACTION_UP, next, flags = MotionEvent.FLAG_CANCELED)
        assertEquals(0, s.dismissals)
        assertEquals(0, s.clicks)
    }

    @Test fun secondaryMouseDragIsReservedAndCancelDoesNotCommit() = Stream().use { s ->
        for ((action, dy) in listOf(MotionEvent.ACTION_DOWN to 0, MotionEvent.ACTION_MOVE to 160,
            MotionEvent.ACTION_CANCEL to 160)) {
            assertTrue(s.input.event(action, s.point(dy), mouse = true, buttons = MotionEvent.BUTTON_SECONDARY))
        }
        assertEquals(0, s.dismissals)
        assertEquals(500, s.viewport.scrollY)
        assertEquals("library", s.host.routes.current)
    }
}

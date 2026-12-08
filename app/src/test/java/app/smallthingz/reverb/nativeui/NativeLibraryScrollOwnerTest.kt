package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import android.app.Activity
import android.app.Application
import android.content.Context
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.Scroller
import androidx.core.view.NestedScrollingParent2
import androidx.core.view.ViewCompat
import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import app.smallthingz.reverb.NativeMotionEvents
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
class NativeLibraryScrollOwnerTest {
    private class Frames : NativeWaveformClock {
        var pending: Choreographer.FrameCallback? = null
        override fun post(frame: Choreographer.FrameCallback) {
            check(pending == null)
            pending = frame
        }
        override fun remove(frame: Choreographer.FrameCallback) {
            if (pending === frame) pending = null
        }
        fun deliver(time: Long) {
            val frame = checkNotNull(pending)
            pending = null
            frame.doFrame(time)
        }
    }

    private class Parent(context: Context) : FrameLayout(context), NestedScrollingParent2 {
        var preFlingVelocity: Float? = null
        var childFling: Pair<Float, Boolean>? = null
        var nonTouchFinished = 0
        var nonTouchConsumed = 0
        override fun onStartNestedScroll(child: View, target: View, axes: Int) =
            axes and View.SCROLL_AXIS_VERTICAL != 0
        override fun onStartNestedScroll(child: View, target: View, axes: Int, type: Int) =
            onStartNestedScroll(child, target, axes)
        override fun onNestedScrollAccepted(child: View, target: View, axes: Int, type: Int) = Unit
        override fun onNestedPreScroll(target: View, dx: Int, dy: Int, consumed: IntArray, type: Int) = Unit
        override fun onNestedScroll(target: View, dxConsumed: Int, dyConsumed: Int, dxUnconsumed: Int,
            dyUnconsumed: Int, type: Int) {
            if (type == ViewCompat.TYPE_NON_TOUCH) nonTouchConsumed += dyConsumed
        }
        override fun onStopNestedScroll(target: View, type: Int) {
            if (type == ViewCompat.TYPE_NON_TOUCH) nonTouchFinished++
        }
        override fun onNestedPreFling(target: View, velocityX: Float, velocityY: Float): Boolean {
            preFlingVelocity = velocityY
            return false
        }
        override fun onNestedFling(target: View, velocityX: Float, velocityY: Float, consumed: Boolean): Boolean {
            childFling = velocityY to consumed
            return false
        }
    }

    private class Fixture(height: Int) : AutoCloseable {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val frames = Frames()
        val parent = Parent(host.get())
        var scale = 2f
        var reads = 0
        val samples = mutableListOf<Float>()
        var velocity: Int? = null
        val v = object : NativeCatalogScrollView(host.get(), frames, { reads++; scale }) {
            override fun dispatchPhysicalScroll(distance: Float): Float {
                samples += distance
                return super.dispatchPhysicalScroll(distance)
            }
            override fun fling(velocityY: Int) {
                velocity = velocityY
                super.fling(velocityY)
            }
        }
        val touch = NativeMotionEvents(v::dispatchTouchEvent)
        init {
            parent.addView(v, FrameLayout.LayoutParams(400, height))
            host.get().setContentView(parent)
            v.addView(FrameLayout(host.get()).apply { minimumHeight = 50_000 })
            v.catalogThumb = true
            v.isNestedScrollingEnabled = true
            fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
            parent.measure(exact(400), exact(height))
            parent.layout(0, 0, 400, height)
        }
        fun page() = v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
        override fun close() { host.pause().stop().destroy() }
    }

    @Test fun semanticsPrewarmsScaleAndReadsItAgainOnTheFirstFrame() = Fixture(80).use { f ->
        assertTrue(f.page())
        assertEquals(1, f.reads)
        assertTrue(f.samples.isEmpty())
        f.scale = 0f
        f.frames.deliver(1_000_000_000L)
        assertEquals(2, f.reads)
        assertEquals(80f, -f.samples.sum(), .001f)
        assertEquals(80, f.v.scrollY)
        assertNull(f.frames.pending)
    }

    @Test fun semanticsAccumulatesScaledIntervalsAndFinishesWhenScaleBecomesZero() = Fixture(80).use { f ->
        fun assertSpring(millis: Int) {
            val t = millis / 1000.0 * sqrt(1500.0)
            val expected = (80 * (1 - (1 + t) * exp(-t))).toFloat()
            assertEquals(expected, -f.samples.sum(), .001f)
            assertEquals(expected.roundToInt(), f.v.scrollY)
        }
        assertTrue(f.page())
        f.frames.deliver(1_000_000_000L)
        f.frames.deliver(1_016_000_000L)
        assertSpring(8)
        f.scale = .5f
        f.frames.deliver(1_032_000_000L)
        assertSpring(40)
        f.scale = 1f
        f.frames.deliver(1_048_000_000L)
        assertSpring(56)
        f.scale = 0f
        f.frames.deliver(1_064_000_000L)
        assertEquals(80f, -f.samples.sum(), .001f)
        assertEquals(80, f.v.scrollY)
        assertNull(f.frames.pending)
    }

    @Test fun dragMovesImmediatelyAndFlingUsesScaleAtFrameDelivery() = Fixture(400).use { f ->
        f.scale = 0f
        f.touch.one(MotionEvent.ACTION_DOWN, 100f, 240f)
        f.touch.one(MotionEvent.ACTION_MOVE, 100f, 200f)
        f.touch.one(MotionEvent.ACTION_MOVE, 100f, 160f)
        val afterSlop = f.v.scrollY
        assertTrue(afterSlop > 0)
        f.touch.one(MotionEvent.ACTION_MOVE, 100f, 120f)
        assertEquals(afterSlop + 40, f.v.scrollY)
        assertNull(f.velocity)
        assertNull(f.parent.preFlingVelocity)
        assertNull(f.frames.pending)

        f.scale = 2f
        f.touch.one(MotionEvent.ACTION_UP, 100f, 120f)
        val speed = checkNotNull(f.velocity)
        assertTrue(speed > 1)
        assertEquals(speed.toFloat(), checkNotNull(f.parent.preFlingVelocity), .001f)
        assertEquals(speed.toFloat() to true, f.parent.childFling)
        assertEquals(0, f.parent.nonTouchFinished)
        val releaseY = f.v.scrollY
        val androidSpline = Scroller(f.v.context).apply {
            fling(0, 0, 0, speed, 0, 0, 0, Int.MAX_VALUE)
        }
        assertEquals(1, f.reads)
        f.frames.deliver(1_000_000_000L)
        assertEquals(2, f.reads)
        assertNotNull(f.frames.pending)
        assertEquals(0, f.parent.nonTouchFinished)
        // The Android spline's time-zero sample is approximately 2.2888e-5 of its target.
        val first = -f.samples.single()
        assertEquals(androidSpline.finalY * .000022888f, first, .00004f)
        f.scale = 0f
        f.frames.deliver(1_016_000_000L)
        assertEquals(2, f.samples.size)
        assertEquals(androidSpline.finalY.toFloat() - first, -f.samples.last(), 1f)
        assertEquals(androidSpline.finalY.toFloat(), (f.v.scrollY - releaseY).toFloat(), 1f)
        assertEquals(f.v.scrollY - releaseY, f.parent.nonTouchConsumed)
        assertEquals(1, f.parent.nonTouchFinished)
        assertNull(f.frames.pending)
    }
}

package app.smallthingz.reverb

import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ScrollView
import app.smallthingz.reverb.nativeui.NativeMeasuredBlob
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeHomeNestedPointerTest {
    private class Child(val host: NativeMotionHostFixture) {
        var clicks = 0
        var cancels = 0
        val button = View(host.activity).apply {
            setOnClickListener { clicks++ }
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) cancels++
                false
            }
        }
        init {
            host.motion.content.addView(button, FrameLayout.LayoutParams(500, 1000))
            button.layout(0, 0, 500, 1000)
        }
        fun send(action: Int, y: Float) = host.touch.one(action, 40f, y)
    }

    @Test fun acceptedVerticalRevealCancelsChildOnceAndCommitsOnePanel() = NativeMotionHostFixture().use { f ->
        val child = Child(f)
        child.send(MotionEvent.ACTION_DOWN, 100f); child.send(MotionEvent.ACTION_MOVE, 180f)
        child.send(MotionEvent.ACTION_MOVE, 340f); child.send(MotionEvent.ACTION_UP, 340f)
        assertEquals("settings", f.routes.current)
        assertEquals(1, f.navigationCount); assertEquals(1, child.cancels); assertEquals(0, child.clicks)
    }

    private fun NativeMotionHostFixture.mountBlob(): NativeMeasuredBlob {
        val blob = NativeMeasuredBlob(activity)
        blob.setWillNotDraw(true)
        blob.minimumHeight = 1600
        val viewport = ScrollView(activity)
        viewport.addView(blob, FrameLayout.LayoutParams(500, 1600))
        motion.content.addView(viewport, FrameLayout.LayoutParams(500, 1000))
        val exact = View.MeasureSpec.EXACTLY
        viewport.measure(View.MeasureSpec.makeMeasureSpec(500, exact), View.MeasureSpec.makeMeasureSpec(1000, exact))
        viewport.layout(0, 0, 500, 1000)
        assertTrue(viewport.canScrollVertically(1))
        motion.trackingHomeSwipe = { blob.trackingHomeSwipe }
        return blob
    }

    @Test fun verticalRevealCancelsBlobClickAndHorizontalSlopInFinal() = NativeMotionHostFixture().use { f ->
        val blob = f.mountBlob()
        blob.setOnClickListener { error("Panel reveal activated capture") }
        blob.onBufferDragStart = { error("Vertical travel started a buffer swipe") }
        var cancels = 0
        blob.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_CANCEL) cancels++
            false
        }
        val slop = ViewConfiguration.get(f.activity).scaledTouchSlop
        f.touch.one(MotionEvent.ACTION_DOWN, 40f, 100f)
        assertTrue(blob.isPressed)
        f.touch.one(MotionEvent.ACTION_MOVE, 42f, 105f + slop)
        assertEquals(.005f, f.pose, .000001f)
        f.touch.one(MotionEvent.ACTION_MOVE, 42f, 115f + slop)
        assertEquals(.015f, f.pose, .000001f)
        f.touch.one(MotionEvent.ACTION_MOVE, 42f, 300f)
        f.touch.one(MotionEvent.ACTION_UP, 42f, 300f)
        assertEquals(1, cancels)
        assertFalse(blob.isPressed)
        assertEquals("settings", f.routes.current)
        assertEquals(1, f.navigationCount)
    }

    @Test fun horizontalChildWinsWhenBothAxesCrossSlopInSameMainPass() = NativeMotionHostFixture().use { f ->
        val blob = f.mountBlob()
        val slop = ViewConfiguration.get(f.activity).scaledTouchSlop
        val amounts = mutableListOf<Float>()
        var starts = 0
        var ends = 0
        blob.setOnClickListener { error("Buffer swipe activated capture") }
        blob.onBufferDragStart = { starts++ }
        blob.onBufferDragDelta = { amounts += it }
        blob.onBufferDragFinish = { cancelled -> assertFalse(cancelled); ends++ }
        f.touch.one(MotionEvent.ACTION_DOWN, 40f, 100f)
        f.touch.one(MotionEvent.ACTION_MOVE, 45f + slop, 105f + slop)
        assertFalse(blob.isPressed)
        f.touch.one(MotionEvent.ACTION_MOVE, 55f + slop, 340f)
        f.touch.one(MotionEvent.ACTION_UP, 55f + slop, 340f)
        assertEquals(listOf(5f, 10f), amounts)
        assertEquals(1, starts)
        assertEquals(1, ends)
        assertEquals(0, f.navigationCount)
    }

    @Test fun claimedHorizontalAuditionKeepsLaterVerticalTravel() = NativeMotionHostFixture().use { f ->
        val blob = f.mountBlob()
        val held = ViewConfiguration.getLongPressTimeout() + 1L
        val heard = mutableListOf<Float>()
        var ends = 0
        blob.onAudition = { fraction, _ -> heard += fraction }
        blob.onAuditionEnd = { ends++ }
        blob.onBufferDragStart = { error("Audition switched to a buffer drag") }
        blob.setOnClickListener { error("Audition activated capture") }
        fun send(action: Int, time: Long, x: Float, y: Float) {
            val e = MotionEvent.obtain(0L, time, action, x, y, 0)
            try { assertTrue(f.motion.dispatchTouchEvent(e)) } finally { e.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0, 40f, 100f)
        send(MotionEvent.ACTION_MOVE, held, 80f, 180f)
        send(MotionEvent.ACTION_MOVE, held + 10, 100f, 340f)
        send(MotionEvent.ACTION_UP, held + 20, 100f, 340f)
        assertEquals(listOf(.16f, .2f), heard)
        assertEquals(1, ends)
        assertEquals(0, f.navigationCount)
    }

    @Test fun buttonTapSurvivesParentObservationExactlyOnce() = NativeMotionHostFixture().use { f ->
        val child = Child(f)
        child.send(MotionEvent.ACTION_DOWN, 100f); child.send(MotionEvent.ACTION_UP, 100f)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, child.clicks); assertEquals(0, child.cancels); assertEquals(0, f.navigationCount)
    }

    @Test fun canceledParentStreamCannotCommitOrClick() = NativeMotionHostFixture().use { f ->
        val child = Child(f)
        for ((index, terminal) in listOf(MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP).withIndex()) {
            child.send(MotionEvent.ACTION_DOWN, 800f); child.send(MotionEvent.ACTION_MOVE, 540f)
            f.touch.event(terminal, Contact(7, 40f, 540f),
                flags = if (terminal == MotionEvent.ACTION_UP) MotionEvent.FLAG_CANCELED else 0)
            f.settle()
            assertEquals(index + 1, child.cancels); assertEquals(0, child.clicks)
            assertEquals("home", f.routes.current); assertFalse(f.motion.moving)
        }
    }

    @Test fun retirementAfterClaimCannotProduceASecondChildCancelOrCommit() = NativeMotionHostFixture().use { f ->
        val child = Child(f)
        child.send(MotionEvent.ACTION_DOWN, 100f); child.send(MotionEvent.ACTION_MOVE, 350f)
        f.motion.retire()
        child.send(MotionEvent.ACTION_UP, 350f)
        assertEquals(1, child.cancels); assertEquals(0, child.clicks); assertEquals(0, f.navigationCount)
    }
}

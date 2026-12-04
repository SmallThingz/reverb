package app.smallthingz.reverb

import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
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

    @Test fun diagonalBlobDragAndVerticalBlobStreamNeverBecomePanelGestures() = NativeMotionHostFixture().use { f ->
        val blob = NativeMeasuredBlob(f.activity).apply { setWillNotDraw(true) } // Touch-only host fixture.
        f.motion.content.addView(blob, FrameLayout.LayoutParams(500, 1000))
        blob.layout(0, 0, 500, 1000)
        val commits = mutableListOf<Float>()
        var clicks = 0
        blob.setOnClickListener { clicks++ }
        blob.onSeekRelease = { _, end -> commits.add(end) }
        f.motion.admitsHome = { _, _ -> false } // MainActivity excludes the blob's visible rect on DOWN.
        for (endX in listOf(200f, 42f)) {
            f.touch.one(MotionEvent.ACTION_DOWN, 40f, 100f)
            f.touch.one(MotionEvent.ACTION_MOVE, endX, 260f)
            f.touch.one(MotionEvent.ACTION_UP, endX, 260f)
        }
        assertEquals(listOf(.4f), commits); assertEquals(0, clicks); assertEquals(0, f.navigationCount)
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

package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import app.smallthingz.reverb.nativeui.NativeMeasuredBlob
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
class NativeHomeHorizontalDragTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val blob = NativeMeasuredBlob(context).apply { layout(0, 0, 400, 200) }
    private val input = NativeMotionEvents(blob::dispatchTouchEvent)
    private val seek = mutableListOf<Float>()
    private val release = mutableListOf<Pair<Float, Float>>()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    init {
        blob.onSeek = { seek.add(it) }
        blob.onSeekRelease = { start, end -> release.add(start to end) }
    }

    private fun one(action: Int, x: Float) = input.one(action, x, 20f)

    @Test fun acceptedDownWaitsForSlopAndReleasesOnceAtPhysicalEndpoints() {
        assertTrue(one(MotionEvent.ACTION_DOWN, 100f))
        one(MotionEvent.ACTION_MOVE, 100f + slop)
        assertTrue(seek.isEmpty())
        one(MotionEvent.ACTION_MOVE, 101f + slop)
        assertEquals((101f + slop) / 400f, seek.single(), 0f)
        one(MotionEvent.ACTION_UP, 200f)
        assertEquals(listOf(.25f to .5f), release)
    }

    @Test fun stationarySwipeAreaDeliversPhysicalPostSlopDeltasWithoutAuditionOrClick() {
        val deltas = mutableListOf<Float>()
        val finishes = mutableListOf<Boolean>()
        var starts = 0
        blob.layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        blob.onBufferDragStart = { starts++ }
        blob.onBufferDragDelta = { deltas += it }
        blob.onBufferDragFinish = { finishes += it }
        blob.onAudition = { _, _ -> error("Outside-blob swipe entered audition") }
        blob.setOnClickListener { error("Outside-blob tap invoked capture") }
        val surfaceInput = NativeMotionEvents(blob::onSwipeSurfaceTouch)
        fun send(action: Int, x: Float) = surfaceInput.one(action, x, 20f)
        send(MotionEvent.ACTION_DOWN, 200f)
        send(MotionEvent.ACTION_UP, 200f)
        send(MotionEvent.ACTION_DOWN, 200f)
        send(MotionEvent.ACTION_MOVE, 197f - slop)
        send(MotionEvent.ACTION_UP, 193f - slop)
        send(MotionEvent.ACTION_DOWN, 10f)
        send(MotionEvent.ACTION_MOVE, 12f + slop)
        send(MotionEvent.ACTION_CANCEL, 12f + slop)
        assertEquals(2, starts)
        assertEquals(listOf(-3f, -4f, 2f), deltas)
        assertEquals(listOf(false, true), finishes)
    }

    @Test fun secondaryMouseIsRejectedWhilePrimaryCanCommit() {
        val contact = Contact(7, 100f, 20f)
        fun mouse(action: Int, x: Float, button: Int) =
            input.event(action, contact.copy(x = x), mouse = true, buttons = button)
        assertFalse(mouse(MotionEvent.ACTION_DOWN, 100f, MotionEvent.BUTTON_SECONDARY))
        mouse(MotionEvent.ACTION_UP, 200f, 0)
        assertTrue(release.isEmpty())
        assertTrue(mouse(MotionEvent.ACTION_DOWN, 100f, MotionEvent.BUTTON_PRIMARY))
        mouse(MotionEvent.ACTION_MOVE, 200f, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_UP, 200f, 0)
        assertEquals(listOf(.25f to .5f), release)
    }

    @Test fun canceledSlopCandidateCannotPickUpUntilFreshDown() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 101f)
        one(MotionEvent.ACTION_CANCEL, 101f); one(MotionEvent.ACTION_MOVE, 150f); one(MotionEvent.ACTION_UP, 150f)
        assertTrue(seek.isEmpty()); assertTrue(release.isEmpty())
        one(MotionEvent.ACTION_DOWN, 200f); one(MotionEvent.ACTION_MOVE, 100f); one(MotionEvent.ACTION_UP, 100f)
        assertEquals(listOf(.5f to .25f), release)
    }

    private fun secondFinger(firstX: Float) {
        val first = Contact(7, firstX, 20f)
        val second = Contact(19, 280f, 20f)
        input.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, second)
        input.event(MotionEvent.ACTION_POINTER_UP, first, second)
        input.event(MotionEvent.ACTION_MOVE, second.copy(x = 360f))
        input.event(MotionEvent.ACTION_UP, second.copy(x = 360f))
    }

    @Test fun replacementFingerBeforeSlopCannotSwitchBuffer() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 101f)
        secondFinger(101f)
        assertTrue(seek.isEmpty()); assertTrue(release.isEmpty())
    }

    @Test fun replacementFingerDuringDragCannotInheritRelease() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 160f)
        assertEquals(listOf(.4f), seek)
        secondFinger(160f)
        assertEquals(listOf(.4f), seek); assertTrue(release.isEmpty())
    }

    @Test fun stationaryFrameRetainsDragAndCanceledTerminalUpCannotCommit() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 180f)
        one(MotionEvent.ACTION_MOVE, 180f)
        assertTrue(release.isEmpty())
        input.event(MotionEvent.ACTION_UP, Contact(7, 180f, 20f), flags = MotionEvent.FLAG_CANCELED)
        assertTrue(release.isEmpty())
    }

    @Test fun ownerRetirementAndPlatformCancelSuppressLateUp() {
        for (retire in listOf(true, false)) {
            one(MotionEvent.ACTION_DOWN, 20f); one(MotionEvent.ACTION_MOVE, 120f)
            if (retire) blob.cancelGesture() else one(MotionEvent.ACTION_CANCEL, 120f)
            one(MotionEvent.ACTION_UP, 160f)
            assertTrue(release.isEmpty())
        }
    }
}

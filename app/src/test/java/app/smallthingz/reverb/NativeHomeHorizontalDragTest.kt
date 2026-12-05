package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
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

    @Test fun consumedDownStillStartsAndFirstDeltaExcludesOnlyHorizontalSlop() {
        val deltas = mutableListOf<Float>()
        val events = mutableListOf<String>()
        blob.bindCaptureAction { error("Claimed drag activated capture") }
        blob.onBufferDragStart = { events += "start" }
        blob.onBufferDragDelta = { events += "delta"; deltas += it }
        blob.onBufferDragFinish = { cancelled -> events += if (cancelled) "cancel" else "end" }
        assertTrue(one(MotionEvent.ACTION_DOWN, 0f))
        assertTrue(blob.isPressed)
        one(MotionEvent.ACTION_MOVE, slop - 4f)
        assertTrue(events.isEmpty())
        one(MotionEvent.ACTION_MOVE, slop + 5f)
        assertEquals(listOf("start", "delta"), events)
        assertEquals(5f, deltas.single(), 0f)
        assertFalse(blob.isPressed)
        one(MotionEvent.ACTION_UP, slop + 5f)
        assertEquals("end", events.last())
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
        val surfaceInput = NativeMotionEvents { blob.onSwipeSurfaceTouch(it, 0f, 200f) }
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

    @Test fun secondaryMouseDownUsesAndroidAwaitFirstDownAdmission() {
        val deltas = mutableListOf<Float>()
        val ends = mutableListOf<Boolean>()
        blob.onBufferDragDelta = { deltas += it }
        blob.onBufferDragFinish = { ends += it }
        blob.setOnClickListener { error("Secondary mouse drag clicked capture") }
        val contact = Contact(7, 0f, 20f)
        fun mouse(action: Int, x: Float, buttons: Int) =
            input.event(action, contact.copy(x = x), mouse = true, buttons = buttons)
        assertTrue(mouse(MotionEvent.ACTION_DOWN, 0f, MotionEvent.BUTTON_SECONDARY))
        mouse(MotionEvent.ACTION_MOVE, 1f, MotionEvent.BUTTON_SECONDARY)
        assertEquals(1f - slop / 144f, deltas.single(), 0f)
        mouse(MotionEvent.ACTION_UP, 1f, 0)
        assertEquals(listOf(false), ends)
    }

    @Test fun canceledSlopCandidateCannotPickUpUntilFreshDown() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 101f)
        one(MotionEvent.ACTION_CANCEL, 101f); one(MotionEvent.ACTION_MOVE, 150f); one(MotionEvent.ACTION_UP, 150f)
        assertTrue(seek.isEmpty()); assertTrue(release.isEmpty())
        one(MotionEvent.ACTION_DOWN, 200f); one(MotionEvent.ACTION_MOVE, 100f); one(MotionEvent.ACTION_UP, 100f)
        assertEquals(listOf(.5f to .25f), release)
    }

    private fun transfer(firstX: Float, flags: Int = 0) {
        val first = Contact(7, firstX, 20f)
        val second = Contact(19, 100f, 20f)
        input.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, second)
        input.event(MotionEvent.ACTION_POINTER_UP, first, second, flags = flags)
    }

    @Test fun slopPointerHandoffPreservesAccumulatedDistance() {
        val deltas = mutableListOf<Float>()
        blob.onBufferDragDelta = { deltas += it }
        one(MotionEvent.ACTION_DOWN, 0f)
        one(MotionEvent.ACTION_MOVE, slop - 4f)
        transfer(slop - 4f)
        assertTrue(deltas.isEmpty())
        input.event(MotionEvent.ACTION_MOVE, Contact(19, 105f, 20f))
        assertEquals(1f, deltas.single(), 0f)
        input.event(MotionEvent.ACTION_UP, Contact(19, 105f, 20f))
        assertEquals(listOf(0f to 105f / 400f), release)
    }

    @Test fun dragHandoffIgnoresConsumedLiftBeforeCheckingNextPointersMovement() {
        val deltas = mutableListOf<Float>()
        val ends = mutableListOf<Boolean>()
        blob.onBufferDragDelta = { deltas += it }
        blob.onBufferDragFinish = { ends += it }
        for (flags in listOf(0, MotionEvent.FLAG_CANCELED)) {
            deltas.clear()
            ends.clear()
            one(MotionEvent.ACTION_DOWN, 0f)
            one(MotionEvent.ACTION_MOVE, slop + 2f)
            transfer(slop + 2f, flags)
            assertEquals(listOf(2f), deltas)
            assertTrue(ends.isEmpty())
            input.event(MotionEvent.ACTION_MOVE, Contact(19, 104f, 20f))
            assertEquals(listOf(2f, 4f), deltas)
            assertTrue(ends.isEmpty())
            input.event(MotionEvent.ACTION_UP, Contact(19, 104f, 20f))
            assertEquals(listOf(false), ends)
        }
    }

    @Test fun stationaryFrameRetainsDragAndCanceledTerminalUpCannotCommit() {
        one(MotionEvent.ACTION_DOWN, 100f); one(MotionEvent.ACTION_MOVE, 180f)
        one(MotionEvent.ACTION_MOVE, 180f)
        assertTrue(release.isEmpty())
        input.event(MotionEvent.ACTION_UP, Contact(7, 180f, 20f), flags = MotionEvent.FLAG_CANCELED)
        assertTrue(release.isEmpty())
    }

    @Test fun flaggedSiblingLiftKeepsTheOwnerAndAMissingOwnerCancelsOnlyOnce() {
        val ends = mutableListOf<Boolean>()
        val deltas = mutableListOf<Float>()
        blob.onBufferDragFinish = { ends += it }
        blob.onBufferDragDelta = { deltas += it }
        val owner = Contact(7, slop + 2f, 20f)
        val other = Contact(19, 200f, 20f)
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        one(MotionEvent.ACTION_DOWN, 0f)
        input.event(MotionEvent.ACTION_MOVE, owner)
        input.event(MotionEvent.ACTION_POINTER_DOWN or second, owner, other)
        input.event(MotionEvent.ACTION_POINTER_UP or second, owner, other, flags = MotionEvent.FLAG_CANCELED)
        input.event(MotionEvent.ACTION_MOVE, owner.copy(x = owner.x + 5f))
        assertEquals(listOf(2f, 5f), deltas)
        assertTrue(ends.isEmpty())
        input.event(MotionEvent.ACTION_MOVE, other)
        input.event(MotionEvent.ACTION_UP, other)
        assertEquals(listOf(true), ends)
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

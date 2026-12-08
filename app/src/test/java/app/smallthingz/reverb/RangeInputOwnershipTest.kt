package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import app.smallthingz.nativecomponents.reverb.NativeFineSeekClock
import app.smallthingz.nativecomponents.reverb.NativeFineSeekRust

import android.view.Choreographer
import android.view.MotionEvent
import android.widget.FrameLayout
import org.robolectric.util.ReflectionHelpers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class,
    qualifiers = "mdpi", shadows = [HomeClearServiceShadow::class, OwnershipPreviewShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.TimelineAudioPreviewController"])
class RangeInputOwnershipTest : HomeEndpointFixture() {
    private var time = 1L
    private var down = time

    private fun touch(action: Int, seconds: Float) {
        time += 16
        if (action == MotionEvent.ACTION_DOWN) down = time
        val event = MotionEvent.obtain(down, time, action, seconds * 10, 40f, 0)
        try { marker.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test
    fun bodyEntryWhileWheelIsActiveDoesNotEditOrCancelTheWheelOwner() {
        openRange(100.0)
        marker.layout(0, 0, 1000, 80)
        setValues(30f, 80f)
        val edit = requireNotNull(requireNotNull(wheel()).begin())
        content().onGestureStart = { error("blocked body must not pause or scrub") }
        touch(MotionEvent.ACTION_DOWN, 30f)
        touch(MotionEvent.ACTION_UP, 35f)
        assertTrue(selectedEnd)
        assertEquals(RangeEditValues(30f, 80f), values())
        edit.finish(25.0)
        assertEquals(RangeEditValues(30f, 55f), values())
    }

    @Test
    fun completedWheelBetweenBodyCallbacksRetiresMoveAndReleaseButAllowsFreshBody() {
        openRange(100.0)
        marker.layout(0, 0, 1000, 80)
        for (changed in listOf(false, true)) for (releaseNext in listOf(false, true)) {
            setValues(30f, 80f)
            select(false)
            assertTrue(moveTo(35f))
            touch(MotionEvent.ACTION_DOWN, 35f)
            val owner = requireNotNull(requireNotNull(wheel()).begin())
            owner.finish(if (changed) 25.0 else null)
            val expected = RangeEditValues(if (changed) 55f else 35f, 80f)
            assertEquals(expected, values())
            if (!releaseNext) touch(MotionEvent.ACTION_MOVE, 40f)
            touch(MotionEvent.ACTION_UP, 40f)
            assertEquals(expected, values())
            touch(MotionEvent.ACTION_DOWN, expected.startSeconds)
            touch(MotionEvent.ACTION_UP, expected.startSeconds + 1)
            assertEquals(RangeEditValues(expected.startSeconds + 1, 80f), values())
        }
    }

    private fun fine() = requireNotNull(screen.page().items.single { it.id == content().id + ".fine-seek" }.fineSeek)

    private fun openPuckRange() {
        openRange(276.0)
        setValues(30f, 80f)
        select(false)
    }

    private fun beginWheel() = requireNotNull(requireNotNull(wheel()).begin())

    // At full horizontal pull on a 300 x 120 mdpi field, these vertical offsets
    // give the indicated source rates for a 276-second clip. DOWN is at y = 0.
    private val rate15_625 = 2.326626f
    private val rate25 = -32.83481f
    private val rate12_5 = 12.715572f
    private val rate50 = -218.30614f
    private val rate3_125 = 85.55123f

    private inner class Puck(duration: Float = 276f) : NativeFineSeekClock, AutoCloseable {
        private val root = activity.findViewById<FrameLayout>(android.R.id.content)
        private val view = NativeFineSeekPuck(activity, R.string.player_play, R.string.player_pause, this)
        private var callback: Choreographer.FrameCallback? = null
        private var nanos = 1L
        val commits = mutableListOf<Float>()
        val pending = mutableListOf<Float>()
        val cancelledWithCurrentKey = mutableListOf<Boolean>()
        val deniedWithCurrentKey = mutableListOf<Boolean>()
        var finishes = 0
        var taps = 0

        init {
            val home = fine()
            root.addView(view, FrameLayout.LayoutParams(300, 120))
            view.layout(0, 0, 300, 120)
            view.bind(home.copy(durationSeconds = duration, toggle = { taps++; home.toggle() },
                captureAdmission = {
                    val admitted = home.captureAdmission()
                    fun checkAdmission(): Boolean = admitted().also { allowed ->
                        if (!allowed) deniedWithCurrentKey += fine().interactionKey === home.interactionKey
                    }
                    ::checkAdmission
                }, begin = { rate ->
                home.begin(rate)?.let { gesture ->
                    object : NativeFineSeekGesture {
                        override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
                            commits += deltaSeconds
                            return gesture.commit(deltaSeconds, toleranceSeconds)
                        }
                        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
                            pending += pendingSeconds
                            return gesture.shuttle(rate, pendingSeconds)
                        }
                        override fun finish(): Boolean {
                            finishes++
                            return gesture.finish()
                        }
                        override fun cancel() {
                            cancelledWithCurrentKey += fine().interactionKey === home.interactionKey
                            gesture.cancel()
                        }
                    }
                }
            }), false)
        }

        override fun post(frame: Choreographer.FrameCallback) { callback = frame }
        override fun remove(frame: Choreographer.FrameCallback) {
            if (callback === frame) callback = null
        }
        fun frame(ms: Int) {
            nanos += ms * 1_000_000L
            val next = requireNotNull(callback)
            callback = null
            next.doFrame(nanos)
        }
        fun send(action: Int, x: Float = 299f, y: Float = 0f) {
            val event = MotionEvent.obtain(1L, ++time, action, x, y, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        fun start() {
            send(MotionEvent.ACTION_DOWN)
            frame(0)
        }
        fun pull(y: Float, reverse: Boolean = false) =
            send(MotionEvent.ACTION_MOVE, if (reverse) 0f else 299f, y)
        fun consumeMove() {
            val handle = ReflectionHelpers.getField<Long>(view, "handle")
            NativeFineSeekPhaseProbe.arm(handle, 0L)
            try { send(MotionEvent.ACTION_MOVE, 151f, 60f) } finally { NativeFineSeekPhaseProbe.clear(handle) }
        }
        override fun close() {
            try { view.close() } finally { root.removeView(view) }
        }
    }

    @Test
    fun nextPuckFrameAfterImmediateWheelTransactionCannotCommitOrShuttleWithoutPointerEvent() {
        openPuckRange()
        for (changed in listOf(false, true)) {
            select(false, 30.0)
            Puck().use { old ->
                old.start()
                old.pull(rate15_625)
                old.frame(16)
                assertTrue(old.commits.isEmpty())
                assertEquals(listOf(.25f), old.pending)
                old.pull(rate25)
                beginWheel().finish(if (changed) 25.0 else null)
                val start = if (changed) 55f else 30f
                fine().toggle()
                assertTrue(fine().playing)
                old.frame(20)
                old.send(MotionEvent.ACTION_UP)
                assertEquals(RangeEditValues(start, 80f), values())
                assertTrue(old.commits.isEmpty())
                assertEquals(listOf(.25f), old.pending)
                assertEquals(listOf(false), old.cancelledWithCurrentKey)
                assertEquals(0, old.finishes)
                assertTrue(fine().playing)
                fine().toggle()
                Puck().use { fresh ->
                    fresh.start()
                    fresh.pull(rate3_125)
                    fresh.frame(40)
                    fresh.send(MotionEvent.ACTION_UP)
                    assertEquals(listOf(.125f), fresh.commits)
                    assertEquals(start + .125f, values().startSeconds, 0f)
                }
            }
        }
    }

    @Test
    fun puckReleaseAfterWheelTakeoverDiscardsPendingDeltaBeforeAnyNextFrame() {
        openPuckRange()
        for (completeWheel in listOf(false, true)) Puck().use { old ->
            old.start()
            old.pull(rate25)
            old.frame(10)
            assertEquals(listOf(.25f), old.pending)
            val wheel = beginWheel()
            if (completeWheel) wheel.finish(null)
            old.send(MotionEvent.ACTION_UP)
            old.send(MotionEvent.ACTION_MOVE)
            old.send(MotionEvent.ACTION_CANCEL)
            assertEquals(listOf(false), old.cancelledWithCurrentKey)
            assertEquals(0, old.finishes)
            assertTrue(old.commits.isEmpty())
            assertEquals(RangeEditValues(30f, 80f), values())
            if (!completeWheel) wheel.finish(null)
        }
    }

    @Test
    fun normalPuckFramesCoalesceAndReleaseFlushesExactRemainderOnce() {
        openPuckRange()
        Puck().use { puck ->
            puck.start()
            puck.pull(rate15_625)
            puck.frame(16)
            puck.pull(rate25)
            puck.frame(20)
            puck.pull(rate12_5, reverse = true)
            puck.frame(10)
            assertEquals(listOf(.75f), puck.commits)
            puck.send(MotionEvent.ACTION_UP)
            puck.frame(40)
            puck.send(MotionEvent.ACTION_UP)
            puck.send(MotionEvent.ACTION_CANCEL)
            assertEquals(listOf(.75f, -.125f), puck.commits)
            assertEquals(listOf(.25f, 0f, -.125f), puck.pending)
            assertEquals(1, puck.finishes)
            assertTrue(puck.cancelledWithCurrentKey.isEmpty())
            assertEquals(30.625f, values().startSeconds, 0f)
        }
    }

    @Test
    fun readinessLossCancelsCurrentPuckOnceAndNeverFlushesOrResumes() {
        openPuckRange()
        fine().toggle()
        Puck().use { puck ->
            puck.start()
            puck.pull(rate50)
            puck.frame(10)
            assertEquals(listOf(.5f), puck.pending)
            content().admitsInput = { false }
            puck.frame(30)
            puck.send(MotionEvent.ACTION_UP)
            puck.send(MotionEvent.ACTION_CANCEL)
            assertEquals(listOf(true), puck.cancelledWithCurrentKey)
            assertEquals(0, puck.finishes)
            assertTrue(puck.commits.isEmpty())
            assertEquals(listOf(.5f), puck.pending)
            assertFalse(fine().playing)
            assertEquals(30f, values().startSeconds, 0f)
        }
    }

    @Test
    fun heldPuckTapCannotPlayAfterWheelTransactionButFreshTapCan() {
        openPuckRange()
        select(true)
        Puck().use { old ->
            old.send(MotionEvent.ACTION_DOWN, 150f, 60f)
            beginWheel().finish(null)
            old.send(MotionEvent.ACTION_UP, 150f, 60f)
            assertEquals(listOf(false), old.deniedWithCurrentKey)
            assertEquals(0, old.taps)
            assertFalse(fine().playing)
        }
        Puck().use { fresh ->
            fresh.send(MotionEvent.ACTION_DOWN, 150f, 60f)
            repeat(2) { fresh.send(MotionEvent.ACTION_UP, 150f, 60f) }
            assertEquals(1, fresh.taps)
            assertTrue(fine().playing)
        }
    }

    @Test
    fun lateRetirementDoesNotTouchAnotherSessionsAccumulator() {
        openPuckRange()
        Puck(276f * 80).use { old ->
            old.start()
            old.pull(rate25)
            old.frame(10)
            assertEquals(listOf(20f), old.pending)
            beginWheel().finish(null)
            Puck().use { fresh ->
                fresh.start()
                fresh.pull(rate12_5)
                fresh.frame(20)
                assertEquals(listOf(.25f), fresh.pending)
                old.send(MotionEvent.ACTION_CANCEL)
                old.send(MotionEvent.ACTION_UP)
                assertEquals(listOf(false), old.cancelledWithCurrentKey)
                assertTrue(old.commits.isEmpty())
                assertEquals(0, old.finishes)
                fresh.pull(rate25)
                fresh.frame(20)
                fresh.send(MotionEvent.ACTION_UP)
                assertEquals(listOf(.75f), fresh.commits)
                assertEquals(30.75f, values().startSeconds, 0f)
                assertEquals(1, fresh.finishes)
            }
        }
    }

    @Test
    fun pointerTapUsesLiveSquareBoundsAndCannotRecoverAfterLeavingOrConsumption() {
        // At mdpi the hit radius is 32 px. Keep the finger in field coordinates
        // while reducing the width by four pixels to move the center left by two.
        ReverbAndroidRuntime.ensureLoaded()
        fun nativeOutcome(width: Int, downX: Float, downY: Float, upX: Float, upY: Float): Pair<Boolean, Boolean> {
            val handle = NativeFineSeekRust.create()
            val packet = FloatArray(64)
            fun step(op: Int, x: Float, y: Float) = NativeFineSeekRust.step(handle, op, width, 120, -1,
                1f, 8f, 276f, false, true, 1L, x, y, 0L, packet)
            try {
                step(0, 0f, 0f)
                step(1, downX, downY)
                val draggingAtDown = packet[11] != 0f
                step(3, upX, upY)
                val toggled = (0 until packet[43].toInt()).any { packet[44 + 3 * it] == 6f }
                return draggingAtDown to toggled
            } finally {
                NativeFineSeekRust.close(handle)
            }
        }
        // A release at (+31, +31) qualifies as a tap. A down there starts a drag.
        assertEquals(false to true, nativeOutcome(300, 150f, 60f, 181f, 91f))
        assertEquals(true to false, nativeOutcome(300, 181f, 91f, 181f, 91f))
        // The same release at (+31, 0) misses once the center moves from 150 to 148.
        assertEquals(false to true, nativeOutcome(300, 150f, 60f, 181f, 60f))
        assertEquals(false to false, nativeOutcome(296, 150f, 60f, 181f, 60f))
        openPuckRange()
        for (consumed in listOf(false, true)) Puck().use { puck ->
            val x = if (consumed) 150f else 181f
            puck.send(MotionEvent.ACTION_DOWN, x, 60f)
            if (consumed) puck.consumeMove() else puck.send(MotionEvent.ACTION_MOVE, 183f, 60f)
            puck.send(MotionEvent.ACTION_MOVE, x, 60f)
            puck.send(MotionEvent.ACTION_UP, x, 60f)
            assertEquals(0, puck.taps)
            assertTrue(puck.cancelledWithCurrentKey.isEmpty())
            assertEquals(0, puck.finishes)
            assertFalse(fine().playing)
        }
    }
}

@org.robolectric.annotation.Implements(TimelineAudioPreviewController::class, isInAndroidSdk = false)
@Suppress("UNUSED_PARAMETER")
internal class OwnershipPreviewShadow {
    @org.robolectric.annotation.Implementation
    fun play(snapshot: ReverbService.TimelineSnapshot, fromSeconds: Double, untilSeconds: Double,
             onProgress: ((Double) -> Unit)?, onStarted: () -> Unit, onFinished: () -> Unit,
             onError: (Throwable) -> Unit, onClockSample: ((PreviewPlaybackSample) -> Unit)?): Boolean {
        onStarted()
        return true
    }
}

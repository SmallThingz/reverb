package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.app.Application
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.RangeDurationWheelInteraction
import app.smallthingz.reverb.RangeInputGesture
import app.smallthingz.reverb.PreviewFixtureCleanup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import smallthingz.ui.geometry.Offset
import smallthingz.ui.geometry.Size
import smallthingz.ui.input.phase.NativeDragPointerEvent
import smallthingz.ui.input.phase.NativePointerPass
import smallthingz.ui.input.phase.NativeViewPhasePointerNode
import smallthingz.ui.input.phase.NativeViewPointerHitLayout
import smallthingz.ui.input.phase.NativeWindowPointerCoordinates
import smallthingz.ui.input.phase.PhasePointerRoot
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.unit.Density

/**
 * Recorded handset geometry through real MotionEvent -> PhasePointerRoot -> per-view
 * matrices -> actual fine View/input model. No fabricated local pointer event or rate helper.
 * The host models the 100 px content-root inset with an actual ancestor layout; it does
 * not claim to reproduce the handset WindowManager's matrix implementation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RangeFineSeekScreenCoordinatesTest {
    @Test fun recordedForwardScreenGestureReportsUnsaturatedRate() =
        gesture(screenMoveX = 769f, expectedLocalMoveX = 722f, expectedRate = .9903736f)

    @Test fun mirroredReverseScreenGestureReportsSameUnsaturatedMagnitude() =
        gesture(screenMoveX = 311f, expectedLocalMoveX = 264f, expectedRate = -.9903736f)

    private fun gesture(screenMoveX: Float, expectedLocalMoveX: Float, expectedRate: Float) {
        val activity = Robolectric.buildActivity(Activity::class.java)
        activity.get().setTheme(android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        val frames = FrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + Job() + frames)
        val cleanup = PreviewFixtureCleanup()
        var root: PhasePointerRoot? = null
        var fine: ReverbSpringFineSeekView? = null
        try {
            activity.setup().visible()
            val context = activity.get()
            val host = FrameLayout(context)
            lateinit var input: PhasePointerRoot
            lateinit var control: ReverbSpringFineSeekView
            lateinit var fineLayout: NativeViewPointerHitLayout
            val coordinates = NativeWindowPointerCoordinates { input }
            val rootLayout = object : NativeViewPointerHitLayout {
                override val placed get() = input.isAttachedToWindow && input.isLaidOut
                override val size get() = Size(input.width.toFloat(), input.height.toFloat())
                override val minimumTouchTarget = Size.Zero
                override val nodes = emptyList<NativeViewPhasePointerNode>()
                override val childrenInHitOrder get() = listOf(fineLayout)
                override fun screenToLocal(screen: Offset) = coordinates.coordinates(input).local(screen)
                override fun withinLayerBounds(local: Offset) = true
            }
            input = PhasePointerRoot(context, coordinates::rootToScreen, coordinates::coordinates,
                rootLayout, coordinates::begin).also { root = it }
            control = createReverbSpringFineSeekView(context, SpringFineSeekEnvironment(
                ReverbPalette.fallback(false), Density(2.63125f), 21f, frames, scope, input, { false },
            )).also { fine = it }

            val beginRates = mutableListOf<Float>()
            val shuttleRates = mutableListOf<Float>()
            val commits = mutableListOf<Float>()
            val delivered = mutableListOf<Offset>()
            var ended = 0
            var cancelled = 0
            var toggled = 0
            val wheel = RangeDurationWheelInteraction()
            control.bind(SpringFineSeekBinding(
                enabled = true, isPlaying = false, durationSeconds = 30f, interactionKey = "range-start",
                onTogglePlayback = { toggled++ }, onInteractionStart = {},
                onBeginFineAdjust = { beginRates += it },
                onFineAdjust = { delta, _ -> commits += delta },
                onUpdateFineAdjustShuttle = { rate, _ -> shuttleRates += rate },
                onEndFineAdjust = { ended++ }, onCancelFineAdjust = { cancelled++ },
                createInputGesture = { cancel -> RangeInputGesture({ true }, { wheel }, cancel) },
            ))
            // Transparent observer: the unchanged event still reaches the actual fine View node.
            val fineNode = object : NativeViewPhasePointerNode {
                override val view: View get() = control
                override fun dispatch(event: NativeDragPointerEvent, pass: NativePointerPass) {
                    if (pass == NativePointerPass.MAIN) delivered += event.changes.single().position
                    control.fineSeekNode.dispatch(event, pass)
                }
                override fun cancel() = control.fineSeekNode.cancel()
            }
            val puckLayout = hitLayout(control.puckClickView, listOf(control.puckClickNode),
                emptyList(), coordinates)
            fineLayout = hitLayout(control, listOf(fineNode), listOf(puckLayout), coordinates)
            input.addView(control, FrameLayout.LayoutParams(986, 347).apply {
                leftMargin = 47
                topMargin = 1493 // 1593 screen Y minus the root's 100 px inset.
            })
            host.addView(input, FrameLayout.LayoutParams(1080, 2300).apply { topMargin = 100 })
            context.setContentView(host)
            host.measure(exact(1080), exact(2400))
            host.layout(0, 0, 1080, 2400)
            assertTrue("Real root must be attached", input.isAttachedToWindow)
            assertTrue("Real fine View must be attached", control.isAttachedToWindow)
            assertArrayEquals("Fixture must represent the recorded root inset", intArrayOf(0, 100), location(input))
            assertArrayEquals("Fixture must represent the recorded field origin", intArrayOf(47, 1593), location(control))
            assertEquals(986, control.width)
            assertEquals(347, control.height)

            val downTime = SystemClock.uptimeMillis()
            fun send(action: Int, screenX: Float, eventTime: Long) {
                val properties = arrayOf(MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                })
                val points = arrayOf(MotionEvent.PointerCoords().apply {
                    x = screenX
                    y = 1767f
                    pressure = if (action == MotionEvent.ACTION_UP) 0f else 1f
                    size = 1f
                })
                val event = MotionEvent.obtain(downTime, eventTime, action, 1, properties, points,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
                try {
                    // Android delivers root-local x/y while retaining raw screen coordinates.
                    // This offsets only the root inset, NEVER the fine View's 47 px origin.
                    event.offsetLocation(0f, -100f)
                    assertEquals(screenX, event.rawX, 0f)
                    assertEquals(1767f, event.rawY, 0f)
                    assertEquals(1667f, event.y, 0f)
                    assertTrue(MotionEvent.actionToString(action), input.dispatchTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }
            send(MotionEvent.ACTION_DOWN, 540f, downTime)
            assertEquals(listOf(Offset(493f, 174f)), delivered)
            assertTrue("Center DOWN must remain a tap until MOVE", beginRates.isEmpty())
            send(MotionEvent.ACTION_MOVE, screenMoveX, downTime + 16L)
            assertEquals(Offset(expectedLocalMoveX, 174f), delivered.last())
            assertEquals("Exactly one accepted fine gesture", 1, beginRates.size)
            assertEquals("Actual begin callback must not saturate", expectedRate, beginRates.single(), .0002f)

            // Drive the real View's frame coroutine, not NativeSpringFineSeekState.frame directly.
            frames.at(1000L)
            frames.at(1020L)
            frames.at(1040L)
            assertEquals(2, shuttleRates.size)
            shuttleRates.forEach { assertEquals(expectedRate, it, .0002f) }
            assertEquals("40 ms integrates once through the real accumulator", 1, commits.size)
            assertEquals(expectedRate * .04f, commits.single(), .00002f)
            send(MotionEvent.ACTION_UP, screenMoveX, downTime + 56L)
            assertEquals(1, ended)
            assertEquals(0, cancelled)
            assertEquals(0, toggled)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            cleanup.attempt { root?.cancelPointerInput() }
            cleanup.attempt { fine?.release() }
            cleanup.attempt { scope.cancel() }
            cleanup.attempt { activity.pause().stop().destroy() }
        }
        cleanup.throwIfFailed()
    }

    private fun hitLayout(view: View, nodes: List<NativeViewPhasePointerNode>,
                          children: List<NativeViewPointerHitLayout>,
                          coordinates: NativeWindowPointerCoordinates) = object : NativeViewPointerHitLayout {
        override val placed get() = view.isAttachedToWindow && view.isLaidOut
        override val size get() = Size(view.width.toFloat(), view.height.toFloat())
        override val minimumTouchTarget = Size(48f * 2.63125f, 48f * 2.63125f)
        override val nodes = nodes
        override val childrenInHitOrder = children
        override fun screenToLocal(screen: Offset) = coordinates.coordinates(view).local(screen)
        override fun withinLayerBounds(local: Offset) = true
    }

    private fun location(view: View) = IntArray(2).also(view::getLocationOnScreen)
    private fun exact(pixels: Int) = View.MeasureSpec.makeMeasureSpec(pixels, View.MeasureSpec.EXACTLY)

    private class FrameClock : MonotonicFrameClock {
        private val pending = mutableListOf<(Long) -> Unit>()
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = suspendCancellableCoroutine { continuation ->
            val callback: (Long) -> Unit = { time ->
                if (continuation.isActive) continuation.resumeWith(runCatching { onFrame(time) })
            }
            pending += callback
            continuation.invokeOnCancellation { pending.remove(callback) }
        }
        fun at(millis: Long) {
            val batch = pending.toList()
            pending.clear()
            batch.forEach { it(millis * 1_000_000L) }
        }
    }
}

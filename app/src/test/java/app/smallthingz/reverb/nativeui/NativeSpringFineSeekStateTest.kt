package app.smallthingz.reverb.nativeui

import android.app.Application
import android.graphics.PointF
import app.smallthingz.nativecomponents.reverb.NativeWindowFineSeek
import app.smallthingz.reverb.NativeFineSeekRateFixture
import app.smallthingz.reverb.NativeFineSeekRateFixture.Contact
import app.smallthingz.reverb.NativeFineSeekRateFixture.Geometry
import app.smallthingz.reverb.PreviewFixtureCleanup
import app.smallthingz.reverb.R
import app.smallthingz.reverb.ReverbAndroidRuntime
import app.smallthingz.reverb.releasedFineSeekDisplayDelta
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeSpringFineSeekStateTest {
    private val owners = mutableListOf<NativeFineSeekRateFixture>()

    private fun harness(slop: Float = 10f, initialEnabled: Boolean = true, durationSeconds: Float = 100f,
        windowSlot: NativeWindowFineSeek? = null, onInvalidate: () -> Unit = {}) =
        NativeFineSeekRateFixture(durationSeconds, slop, initialEnabled, onInvalidate, windowSlot).also(owners::add)

    @Before fun loadProductionRenderer() = ReverbAndroidRuntime.ensureLoaded()

    @After fun dispose() {
        val cleanup = PreviewFixtureCleanup()
        owners.reversed().forEach { owner -> cleanup.attempt(owner::close) }
        cleanup.throwIfFailed()
    }

    private val geometry = Geometry(300, 120, 1f)

    @Test fun childConsumedOrdinaryTapDoesNotPauseAudio() {
        val h = harness()
        val down = event(150f, 60f, pressed = true, previouslyPressed = false, consumed = true)
        h.send(down)
        assertFalse(h.dragging)
        h.send(event(150f, 60f, pressed = false, previouslyPressed = true, consumed = true))
        assertTrue(h.events.isEmpty())
        assertFalse(h.needsFrames)
    }

    @Test fun outsideCircularPuckStartsFineAdjustOnTheDown() {
        val h = harness()
        val down = event(260f, 60f, true, false)
        h.send(down)
        assertTrue(h.dragging)
        assertTrue(down.single().consumed)
        assertEquals(listOf("old:start", "old:begin"), h.events)
        assertEquals(110f / 116f, h.horizontalPull, 0f)
    }

    @Test fun radialSlopEqualityDoesNotDragButNextMovementDoes() {
        val h = harness(slop = 10f)
        h.send(event(150f, 60f, true, false))
        val exact = event(156f, 68f, true, true, previous = PointF(150f, 60f))
        h.send(exact)
        assertFalse(h.dragging)
        assertFalse(exact.single().consumed)
        val over = event(156f, 68.01f, true, true, previous = PointF(156f, 68f))
        h.send(over)
        assertTrue(h.dragging)
        assertTrue(over.single().consumed)
    }

    @Test fun frameAccumulatorCommitsAtThirtyThreeMillisAndRetainsPendingShuttle() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.frame(1_000_000_000L) // first source frame only validates the session
        assertTrue(h.commits.isEmpty())
        assertTrue(h.pending.isEmpty())
        h.frame(1_020_000_000L)
        assertTrue(h.commits.isEmpty())
        assertTrue(h.pending.single() > 0f)
        val first = h.pending.single()
        h.frame(1_040_000_000L)
        assertEquals(1, h.commits.size)
        assertEquals(first * 2f, h.commits.single(), 0f)
        assertEquals(0f, h.pending.last(), 0f)
    }

    @Test fun resizeDuringGestureUsesLiveCenterButRetainsDownTravel() {
        val h = harness()
        h.send(event(150f, 60f, true, false))
        val wider = Geometry(400, 120, 1f)
        h.send(event(210f, 60f, true, true), wider)
        assertTrue(h.dragging)
        assertEquals(10f / geometry.inputHorizontalTravel, h.horizontalPull, 0f)
        val narrower = Geometry(200, 120, 1f)
        h.send(event(110f, 60f, true, true), narrower)
        assertEquals(10f / geometry.inputHorizontalTravel, h.horizontalPull, 0f)
    }

    @Test fun normalReleaseFlushesSubThresholdDeltaBeforeEndExactlyOnce() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.frame(1_000_000_000L)
        h.frame(1_010_000_000L)
        val pending = h.pending.single()
        h.send(event(266f, 60f, false, true))
        assertEquals(listOf(pending), h.commits)
        assertEquals(listOf("old:start", "old:begin", "old:commit", "old:end"), h.events)
        assertFalse(h.dragging)
        h.cancel()
        assertFalse(h.events.any { it.endsWith(":cancel") })
    }

    @Test fun cancelDiscardsPendingDeltaAndOnlyCancelsItsOwnedDrag() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.frame(1_000_000_000L)
        h.frame(1_010_000_000L)
        h.cancel()
        h.cancel()
        assertTrue(h.commits.isEmpty())
        assertEquals(1, h.events.count { it == "old:cancel" })
        assertFalse(h.events.any { it.endsWith(":end") })
    }

    @Test fun releaseClearsTheGestureAndBindingWhenItsCancelCallbackThrows() {
        val slot = NativeWindowFineSeek(R.string.player_play, R.string.player_pause)
        val h = harness(windowSlot = slot)
        val retired = checkNotNull(slot.view)
        val retiredHandle = h.handle
        val failure = IllegalStateException("cancel failed")
        var cancelled = 0
        h.bind(h.binding("retired").copy(cancelInput = {
            cancelled++
            throw failure
        }))
        h.send(event(266f, 60f, true, false))
        assertTrue(h.dragging)
        assertEquals(1, h.queuedFrames)

        assertSame(failure, runCatching(slot::clear).exceptionOrNull())
        assertNull(slot.view)
        assertNull(retired.parent)
        assertFalse(retired.isAttachedToWindow)
        assertEquals(listOf("retired"), h.resourceCancels)
        assertEquals(1, cancelled)
        val beforeStaleInput = h.events.toList()
        retired.bind(h.binding("stale"), dark = false)
        assertFalse(retired.isEnabled)
        assertFalse(retired.isClickable)
        assertFalse(retired.isFocusable)
        h.send(event(266f, 60f, true, false), expectClosed = true)
        assertEquals(beforeStaleInput, h.events)
        assertFalse(h.dragging)
        assertFalse(h.needsFrames)
        h.assertClosedAndCleared(retiredHandle)
        slot.clear()
        assertEquals(1, cancelled)
        assertEquals(listOf("retired"), h.resourceCancels)

        h.bind(h.binding("reopened"))
        val reopened = checkNotNull(slot.view)
        assertNotSame(retired, reopened)
        assertTrue(retiredHandle != h.handle)
        assertTrue(reopened.isAttachedToWindow && reopened.hasWindowFocus())
        assertFalse(h.dragging)
        assertFalse(h.needsFrames)
        assertEquals(0, h.queuedFrames)
        assertEquals(0f, h.horizontalPull, 0f)
        h.send(event(266f, 60f, true, false))
        assertTrue(h.dragging)
        assertEquals("reopened:begin", h.events.last())
    }

    @Test fun pointerFailureRemainsPrimaryWhenCancelReentersReleaseAndThrows() {
        val h = harness()
        val retiredHandle = h.handle
        val primary = IllegalStateException("begin failed")
        val cleanup = IllegalStateException("cancel failed")
        var cancelled = 0
        h.bind(h.binding("throwing").copy(
            begin = { throw primary },
            cancelInput = {
                cancelled++
                h.closePuck()
                throw cleanup
            },
        ))
        assertSame(primary, runCatching { h.send(event(266f, 60f, true, false)) }.exceptionOrNull())
        assertEquals(listOf(cleanup), primary.suppressed.toList())
        assertFalse(h.dragging)
        assertFalse(h.needsFrames)
        h.assertClosedAndCleared(retiredHandle)
        assertTrue(h.resourceCancels.isEmpty()) // Begin threw before returning a gesture resource.
        h.cancel()
        h.closePuck()
        h.send(event(266f, 60f, false, true), expectClosed = true)
        assertEquals(1, cancelled)
        assertFalse(h.events.any { it.endsWith(":end") || it.endsWith(":toggle") })
    }

    @Test fun returnInvalidationFailureDoesNotSkipAudioCancellationOrRetainRun() {
        val expected = IllegalStateException("return invalidation failed")
        var failInvalidation = false
        var cancelled = 0
        val state = harness(onInvalidate = { if (failInvalidation) throw expected })
        state.bind(state.binding("throwing").copy(cancelInput = { cancelled++ }))
        state.send(event(266f, 60f, true, false))
        failInvalidation = true
        assertSame(expected, runCatching(state::cancel).exceptionOrNull())
        failInvalidation = false
        assertFalse(state.dragging)
        assertFalse(state.needsFrames)
        assertEquals(0f, state.horizontalPull, 0f)
        assertEquals(0f, state.rawVerticalPull, 0f)
        assertEquals(0, state.queuedFrames)
        assertEquals(1, cancelled)
        assertEquals(listOf("throwing"), state.resourceCancels)
        state.cancel()
        state.closePuck()
        assertEquals(1, cancelled)
        assertEquals(listOf("throwing"), state.resourceCancels)
        assertEquals(0, state.queuedFrames)
        assertFalse(state.dragging)
        assertFalse(state.needsFrames)
    }

    @Test fun normalReleaseKeepsVisualFailurePrimaryWhenEndReentersReleaseAndThrows() {
        val visualFailure = IllegalStateException("return invalidation failed")
        val endFailure = IllegalStateException("host end failed")
        var failInvalidation = false
        var ended = 0
        var cancelled = 0
        val state = harness(onInvalidate = { if (failInvalidation) throw visualFailure })
        val retiredHandle = state.handle
        state.bind(state.binding("normal-up",
            onEnd = {
                ended++
                state.events += "normal-up:end"
                failInvalidation = false
                state.cancel()
                state.closePuck()
                throw endFailure
            },
            onCancel = { cancelled++ },
        ))
        state.send(event(266f, 60f, true, false))
        state.frame(1_000_000_000L)
        state.frame(1_010_000_000L)
        val pending = state.pending.single()
        assertTrue(pending > 0f)
        failInvalidation = true

        assertSame(visualFailure, runCatching {
            state.send(event(266f, 60f, false, true))
        }.exceptionOrNull())
        assertEquals(listOf(endFailure), visualFailure.suppressed.toList())
        assertEquals(listOf(pending), state.commits)
        assertEquals(listOf("normal-up:start", "normal-up:begin", "normal-up:commit", "normal-up:end"), state.events)
        assertFalse(state.dragging)
        assertFalse(state.needsFrames)
        state.assertClosedAndCleared(retiredHandle)
        assertTrue(state.resourceCancels.isEmpty()) // End owned the already finishing gesture.
        state.cancel()
        state.closePuck()
        state.send(event(266f, 60f, false, true), expectClosed = true)
        assertEquals(1, ended)
        assertEquals(0, cancelled)
    }

    @Test fun elapsedFrameHitchIsCappedToFiftyMillis() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.frame(1_000_000_000L)
        h.frame(2_000_000_000L)
        val expected = releasedFineSeekDisplayDelta(1f, 0f, 100f, .05f)
        assertEquals(expected, h.commits.single(), 0f)
        assertEquals(expected, h.shuttleRates.single(), 0f) // Exactly one wall second elapsed.
        h.frame(2_020_000_000L)
        assertEquals(h.beginRates.single(), h.shuttleRates.last(), 0f)
    }

    @Test fun shuttleRateMatchesSignedSourceAdvancePerWallSecondAtDifferentDurations() {
        val frameSeconds = .02f
        val centerX = geometry.width * .5f
        for (duration in listOf(20f, 2_000f)) {
            // Find the pull that advances 20 ms of this recording in a 20 ms wall interval.
            var low = 0f
            var high = 1f
            repeat(24) {
                val candidate = (low + high) * .5f
                val advance = releasedFineSeekDisplayDelta(candidate, 0f, duration, frameSeconds)
                if (advance < frameSeconds) low = candidate else high = candidate
            }
            val travel = (low + high) * .5f * geometry.inputHorizontalTravel
            for (direction in listOf(-1f, 1f)) {
                val h = harness(durationSeconds = duration)
                h.send(event(centerX, 60f, true, false))
                h.send(event(centerX + direction * travel, 60f, true, true, previous = PointF(centerX, 60f)))
                assertTrue(h.dragging)
                h.frame(1_000_000_000L)
                h.frame(1_020_000_000L)
                assertEquals(direction * frameSeconds, h.pending.single(), .000001f)
                assertEquals(direction, h.shuttleRates.single(), .0001f)
                assertEquals(h.beginRates.single(), h.shuttleRates.single(), 0f)
            }
        }
    }

    @Test fun consumedReleaseCancelsRatherThanFlushingOrEnding() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.frame(1_000_000_000L); h.frame(1_010_000_000L)
        h.send(event(266f, 60f, false, true, consumed = true))
        assertTrue(h.commits.isEmpty())
        assertEquals(1, h.events.count { it == "old:cancel" })
        assertFalse(h.events.any { it.endsWith(":end") })
    }

    @Test fun sameKeyRebindKeepsRunningPointerAndFrameCallbacksButCancelIsCurrent() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.bind(h.binding("new", key = "recording"))
        assertTrue(h.dragging)
        assertFalse(h.events.any { it.endsWith(":cancel") })
        h.frame(1_000_000_000L); h.frame(1_040_000_000L)
        assertTrue("old:commit" in h.events)
        assertFalse("new:commit" in h.events)
        h.cancel()
        assertTrue("new:cancel" in h.events)
    }

    @Test fun changedKeyRetiresTheOldSessionThroughTheCurrentSourceCancelCallback() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.bind(h.binding("new", key = "different-recording"))
        assertEquals(1, h.events.count { it == "new:cancel" })
        assertFalse("old:cancel" in h.events)
        assertFalse(h.dragging)
    }

    @Test fun unchangedDisabledBindingDoesNotReplayItsEnabledEffect() {
        val h = harness(initialEnabled = false)
        assertEquals(listOf("old:cancel"), h.events)
        h.bind(h.binding("new", enabled = false))
        assertEquals(listOf("old:cancel"), h.events)
    }

    @Test fun originalPointerReleaseDoesNotHandoverAndWaitsForAllPointersUp() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        val firstUp = change(1, 266f, 60f, false, true)
        val secondHeld = change(2, 100f, 60f, true, true)
        h.send(listOf(firstUp, secondHeld))
        assertFalse(h.dragging)
        h.send(listOf(
            change(2, 100f, 60f, true, true), change(3, 260f, 60f, true, false),
        ))
        assertFalse(h.dragging)
        h.send(listOf(
            change(2, 100f, 60f, false, true), change(3, 260f, 60f, true, true),
        ))
        assertFalse(h.dragging)
        assertEquals(1, h.events.count { it.endsWith(":begin") })
        h.send(listOf(change(3, 260f, 60f, false, true)))
        h.send(event(266f, 60f, true, false))
        // No animation frame has returned the puck from x=266 yet: this DOWN is ON the puck.
        // Source waits for radial slop before beginning the next fine-adjust drag.
        assertFalse(h.dragging)
        h.send(event(200f, 60f, true, true, previous = PointF(266f, 60f)))
        assertTrue(h.dragging)
        assertEquals(2, h.events.count { it.endsWith(":begin") })
    }

    @Test fun returnWaitsForItsFirstFrameThenReachesExactlyZeroAtTwoHundredTenMillis() {
        val h = harness()
        h.send(event(266f, 60f, true, false))
        h.send(event(266f, 60f, false, true))
        val start = h.horizontalPull
        assertEquals(1f, start, 0f)
        h.frame(3_000_000_000L)
        assertEquals(start, h.horizontalPull, 0f)
        h.frame(3_105_000_000L)
        assertTrue(h.horizontalPull > 0f && h.horizontalPull < start)
        h.frame(3_210_000_000L)
        assertEquals(0f, h.horizontalPull, 0f)
        assertEquals(0f, h.rawVerticalPull, 0f)
        assertFalse(h.needsFrames)
    }

    @Test fun returnCurveMatchesReleasedFloatBitsAcrossCompleteAndInterruptedReturns() {
        // Independent released expression: retain its per-call Float arithmetic as the oracle.
        fun released(elapsedNanos: Long): Float {
            val t = (elapsedNanos.toFloat() / 210_000_000L).coerceIn(0f, 1f)
            val strength = 3.4f
            return (kotlin.math.cosh(strength * (1f - t)) - 1f) /
                (kotlin.math.cosh(strength) - 1f)
        }
        fun checkSample(elapsed: Long) {
            val expected = released(elapsed)
            val actual = geometry.horizontal(elapsed = elapsed)[3]
            assertEquals("remaining at $elapsed", expected.toRawBits(), actual.toRawBits())
            // A new return may begin at either sign or an interrupted fractional displacement.
            for (start in floatArrayOf(-1f, -.375f, -0.0f, 0f, .0001f, .625f, 1f)) {
                assertEquals("displacement $start at $elapsed",
                    (start * expected).toRawBits(), (start * actual).toRawBits())
            }
        }
        for (elapsed in 0L..210_000_000L step 100_000L) checkSample(elapsed)
        for (elapsed in longArrayOf(Long.MIN_VALUE, -1L, 1L, 16_666_666L, 33_333_333L,
            104_999_999L, 105_000_001L, 209_999_999L, 210_000_001L, Long.MAX_VALUE)) {
            checkSample(elapsed)
        }
    }

    @Test fun fractionalDensityKeepsOddCenteredPositionAndPhysicalPullDirection() {
        val g = Geometry(421, 316, 421f / 160f)
        assertEquals(168, g.hitWidth)
        assertEquals(127, g.puckLeft(0f))
        assertEquals(248, g.puckLeft(1f))
        assertEquals(6, g.puckLeft(-1f))
        val tiny = Geometry(60, 60, 2.5f)
        assertEquals(1f, tiny.inputHorizontalTravel, 0f)
        assertEquals(2.5f, tiny.drawHorizontalTravel, 0f)
    }

    @Test fun puckTracksPhysicalFieldCenterAcrossPullsAndDensities() {
        for (density in listOf(1f, 1.25f, 2.625f)) {
            for (width in listOf(300, 421)) {
                val g = Geometry(width, 316, density)
                for (pull in listOf(-1f, -.4f, 0f, .4f, 1f)) {
                    val fieldCenter = width * .5f + pull * g.drawHorizontalTravel
                    val puckCenter = g.puckLeft(pull) + g.hitWidth * .5f
                    // Independent rounding of centered placement and offset costs at most one pixel.
                    assertEquals(fieldCenter, puckCenter, 1f)
                    if (pull > 0f) assertTrue(g.puckLeft(pull) > g.puckLeft(0f))
                    if (pull < 0f) assertTrue(g.puckLeft(pull) < g.puckLeft(0f))
                }
            }
        }
    }

    private fun event(x: Float, y: Float, pressed: Boolean, previouslyPressed: Boolean,
        consumed: Boolean = false, previous: PointF = PointF(x, y)) =
        listOf(change(1, x, y, pressed, previouslyPressed, consumed, previous))

    private fun change(id: Int, x: Float, y: Float, pressed: Boolean, previouslyPressed: Boolean,
        consumed: Boolean = false, previous: PointF = PointF(x, y)) =
        Contact(id, x, y, pressed, previouslyPressed, consumed, previous)
}

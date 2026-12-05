package app.smallthingz.reverb

import androidx.activity.BackEventCompat
import app.smallthingz.nativecomponents.reverb.TrimGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderPresentationMathTest {
    private fun trimBounds(lower: Int, upper: Int, duration: Int, start: Boolean): IntRange {
        val packed = TrimGeometry.bounds(lower, upper, duration, start)
        return (packed ushr 32).toInt()..packed.toInt()
    }

    @Test
    fun libraryDismissEdge_isExactlyThirteenPercentOnEachSide() {
        assertTrue(nativeLibraryDismissEdge(0f, 100))
        assertTrue(nativeLibraryDismissEdge(13f, 100))
        assertFalse(nativeLibraryDismissEdge(13.01f, 100))
        assertFalse(nativeLibraryDismissEdge(86.99f, 100))
        assertTrue(nativeLibraryDismissEdge(87f, 100))
        assertTrue(nativeLibraryDismissEdge(100f, 100))
        assertFalse(nativeLibraryDismissEdge(0f, 0))
    }

    @Test
    fun inlineTrimFineSeek_pushesOppositeBoundaryAtMinimumRange() {
        fun adjusted(start: Int, end: Int, startActive: Boolean, delta: Int) =
            if (startActive) trimBounds(start + delta, end, 10_000, true)
            else trimBounds(start, end + delta, 10_000, false)

        assertEquals(1250..8000, adjusted(1000, 8000, true, 250))
        assertEquals(1000..7750, adjusted(1000, 8000, false, -250))
        assertEquals(8400..8450, adjusted(7900, 8000, true, 500))
        assertEquals(550..600, adjusted(1000, 1100, false, -500))
        assertEquals(8950..9000, adjusted(9950, 10000, false, -1000))
        assertEquals(1000..1050, adjusted(0, 50, true, 1000))
    }

    @Test
    fun inlineTrimHasOnlyTwoEditableAuditionCursors_andBodyMovesActiveBoundary() {
        assertEquals(1250..8000, trimBounds(1250, 8000, 10_000, true))
        assertEquals(1000..7750, trimBounds(1000, 7750, 10_000, false))
        assertTrue(TrimGeometry.targetsStart(1020, 1000, 8000, 100, false))
        assertFalse(TrimGeometry.targetsStart(7950, 1000, 8000, 100, true))
        assertTrue(TrimGeometry.targetsStart(4000, 1000, 8000, 100, true))
        assertFalse(TrimGeometry.targetsStart(4000, 1000, 8000, 100, false))
    }

    @Test
    fun trimGeometry_keepsWrappedDistancesAndBothPackedEndpoints() {
        assertTrue(TrimGeometry.targetsStart(Int.MIN_VALUE, 0, Int.MIN_VALUE, -1, false))
        assertFalse(TrimGeometry.targetsStart(Int.MIN_VALUE, 10, Int.MAX_VALUE, 1, true))
        for (active in listOf(false, true)) {
            for (duration in listOf(Int.MIN_VALUE, -1, 0, 1, 49, 50)) {
                val packed = TrimGeometry.bounds(Int.MAX_VALUE, Int.MIN_VALUE, duration, active)
                assertEquals(0, (packed ushr 32).toInt())
                assertEquals(duration, packed.toInt())
            }
        }
    }

    @Test
    fun deferredInlinePlaybackStartsOnlyWhenPreparedAndResumed() {
        val route = RecordingPlaybackRoute()
        val request = RecordingPlaybackRequest("tap", "/clip.wav", RecordingStorageType.FILE, "rev")
        assertEquals(null, route.takeIfReady(true))
        route.submit(request)
        assertEquals(null, route.takeIfReady(true))
        route.verified(request.token, route.proofGeneration)
        assertEquals(null, route.takeIfReady(false))
        val revoked = route.proofGeneration
        route.invalidateProof()
        route.verified(request.token, revoked)
        assertEquals(null, route.takeIfReady(true))
        route.verified(request.token, route.proofGeneration)
        assertEquals(request, route.takeIfReady(true))
        assertEquals(null, route.takeIfReady(true))
    }

    @Test
    fun panelRevealProgress_tracksDragDistanceContinuously() {
        assertEquals(0f, panelRevealProgress(-10f, 100f), 0.0001f)
        assertEquals(0.25f, panelRevealProgress(25f, 100f), 0.0001f)
        assertEquals(1f, panelRevealProgress(150f, 100f), 0.0001f)
        assertEquals(0f, panelRevealProgress(25f, 0f), 0.0001f)
        assertFalse(shouldCommitPanelReveal(0.119f))
        assertTrue(shouldCommitPanelReveal(0.12f))
        assertFalse(shouldComposeMainPanel(previouslyComposed = false, visible = false, progress = 0f))
        assertTrue(shouldComposeMainPanel(previouslyComposed = false, visible = true, progress = 0f))
        assertTrue(shouldComposeMainPanel(previouslyComposed = false, visible = false, progress = 0.001f))
        assertTrue(shouldComposeMainPanel(previouslyComposed = true, visible = false, progress = 0f))
    }

    @Test
    fun bufferSwipeProgress_tracksOnlyTheForwardDirection() {
        for ((source, sign) in listOf(ReverbService.BufferSlot.ONE_SHOT to -1, ReverbService.BufferSlot.LOOPING to 1)) {
            fun drag(delta: Float, width: Float = 100f): NativeHomeBufferMotion =
                NativeHomeBufferMotion(source).apply {
                    dragStarted()
                    assertTrue(dragged(sign * delta, width))
                }
            assertEquals(.25f, drag(25f).progress, .0001f)
            assertEquals(0f, drag(-25f).progress, 0f)
            assertEquals(0f, drag(25f, 0f).progress, 0f)
            val below = drag(159f, 1000f)
            below.dragEnded()
            assertEquals(null, below.frame(1, 0f))
            assertEquals(source, below.renderedBuffer)
            val threshold = drag(160f, 1000f)
            threshold.dragEnded()
            val target = if (sign < 0) ReverbService.BufferSlot.LOOPING else ReverbService.BufferSlot.ONE_SHOT
            assertEquals(target, threshold.frame(1, 0f))
            assertEquals(null, threshold.frame(2, 0f))
        }
    }

    @Test
    fun bufferFlip_tracksProgressAndChangesFaceAtTheMidpoint() {
        for ((source, sign) in listOf(ReverbService.BufferSlot.ONE_SHOT to -1, ReverbService.BufferSlot.LOOPING to 1)) {
            val target = if (sign < 0) ReverbService.BufferSlot.LOOPING else ReverbService.BufferSlot.ONE_SHOT
            val motion = NativeHomeBufferMotion(source)
            motion.dragStarted()
            assertEquals(.5f, motion.pivotFractionX, 0f)
            assertEquals(1f, motion.depthScale, .0001f)
            motion.dragged(sign * 25f, 100f)
            assertEquals(sign * 45f, motion.degrees, .0001f)
            motion.dragged(sign * 24f, 100f)
            assertEquals(source, motion.renderedBuffer)
            motion.dragged(sign * 1f, 100f)
            assertEquals(target, motion.renderedBuffer)
            assertEquals(sign * -90f, motion.degrees, .0001f)
            assertEquals(.94f, motion.depthScale, .0001f)
            motion.dragged(sign * 25f, 100f)
            assertEquals(sign * -45f, motion.degrees, .0001f)
            motion.dragged(sign * 25f, 100f)
            assertEquals(0f, motion.degrees, .0001f)
            assertEquals(1f, motion.depthScale, .0001f)
            motion.dragCancelled()
            assertEquals(null, motion.frame(0, 0f))
            assertEquals(source, motion.renderedBuffer)
            motion.requestSelection(target)
            motion.frame(0, 1f)
            motion.frame(130_000_000L, 1f)
            val interrupted = motion.progress
            assertTrue(interrupted > .5f && interrupted < 1f)
            motion.bind(target, false)
            motion.bind(source, false)
            assertEquals(interrupted, motion.progress, 0f)
            assertEquals(null, motion.frame(150_000_000L, 0f))
            assertEquals(source, motion.renderedBuffer)
            assertFalse(motion.running)
            motion.dragStarted()
            motion.dragged(sign * 60f, 100f)
            motion.bind(source, true)
            assertEquals(null, motion.frame(1, 0f))
            assertEquals(source, motion.renderedBuffer)
            motion.requestSelection(target)
            assertFalse(motion.running)
            motion.bind(source, false)
            motion.requestSelection(target)
            motion.frame(0, 1f)
            motion.frame(130_000_000L, 1f)
            assertEquals(target, motion.renderedBuffer)
            motion.bind(source, true)
            motion.bind(source, false)
            assertEquals(target, motion.frame(140_000_000L, 0f))
            assertEquals(target, motion.renderedBuffer)
            motion.reset(source)
            motion.requestSelection(target)
            motion.reset(source)
            assertEquals(null, motion.frame(2, 0f))
            motion.bind(target, false)
            assertEquals(null, motion.frame(3, 0f))
            assertEquals(target, motion.renderedBuffer)
        }
    }

    @Test
    fun predictiveBackOpenProgress_reversesAndClampsDestinationReveal() {
        assertEquals(1f, backPanelPose(1f, -1f), 0f)
        assertEquals(1f, backPanelPose(1f, 0f), 0f)
        assertEquals(0.75f, backPanelPose(1f, 0.25f), 0.0001f)
        assertEquals(0f, backPanelPose(1f, 1f), 0f)
        assertEquals(0f, backPanelPose(1f, 2f), 0f)
    }


    @Test
    fun predictiveBackHorizontalDirection_followsGestureEdge() {
        assertEquals(1f, horizontalPanelSign(BackEventCompat.EDGE_LEFT, false).toFloat(), 0f)
        assertEquals(-1f, horizontalPanelSign(BackEventCompat.EDGE_RIGHT, false).toFloat(), 0f)
        assertEquals(1f, horizontalPanelSign(BackEventCompat.EDGE_NONE, false).toFloat(), 0f)
    }
}

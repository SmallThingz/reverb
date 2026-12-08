package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.backPanelPose
import app.smallthingz.nativecomponents.reverb.panelRevealProgress as supplierPanelRevealProgress
import app.smallthingz.nativecomponents.reverb.shouldCommitPanelReveal as supplierShouldCommitPanelReveal
import app.smallthingz.nativecomponents.reverb.shouldComposeMainPanel as supplierShouldComposeMainPanel
import app.smallthingz.nativecomponents.reverb.nativeLibraryDismissEdge
import app.smallthingz.nativecomponents.reverb.horizontalPanelSign
import app.smallthingz.nativecomponents.reverb.HomeBufferMotion as Motion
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
        assertEquals(0f, supplierPanelRevealProgress(-10f, 100f), 0.0001f)
        assertEquals(0.25f, supplierPanelRevealProgress(25f, 100f), 0.0001f)
        assertEquals(1f, supplierPanelRevealProgress(150f, 100f), 0.0001f)
        assertEquals(0f, supplierPanelRevealProgress(25f, 0f), 0.0001f)
        assertFalse(supplierShouldCommitPanelReveal(0.119f))
        assertTrue(supplierShouldCommitPanelReveal(0.12f))
        assertFalse(supplierShouldComposeMainPanel(previouslyComposed = false, visible = false, progress = 0f))
        assertTrue(supplierShouldComposeMainPanel(previouslyComposed = false, visible = true, progress = 0f))
        assertTrue(supplierShouldComposeMainPanel(previouslyComposed = false, visible = false, progress = 0.001f))
        assertTrue(supplierShouldComposeMainPanel(previouslyComposed = true, visible = false, progress = 0f))
    }

    @Test
    fun bufferSwipeProgress_tracksOnlyTheForwardDirection() {
        for ((source, sign) in listOf(Motion.ONE_SHOT to -1, Motion.LOOPING to 1)) {
            fun drag(delta: Float, width: Float = 100f): Motion =
                Motion.create(source).apply {
                    Motion.dragStarted(this)
                    assertTrue(Motion.dragged(this, sign * delta, width))
                }
            assertEquals(.25f, Motion.progress(drag(25f)), .0001f)
            assertEquals(0f, Motion.progress(drag(-25f)), 0f)
            assertEquals(0f, Motion.progress(drag(25f, 0f)), 0f)
            val below = drag(159f, 1000f)
            Motion.dragEnded(below, 1f)
            assertEquals(Motion.NONE, Motion.frame(below, 1, 0f))
            assertEquals(source, Motion.renderedBuffer(below))
            val threshold = drag(160f, 1000f)
            Motion.dragEnded(threshold, 1f)
            val target = if (sign < 0) Motion.LOOPING else Motion.ONE_SHOT
            assertEquals(target, Motion.frame(threshold, 1, 0f))
            assertEquals(Motion.NONE, Motion.frame(threshold, 2, 0f))
        }
    }

    @Test
    fun bufferFlip_tracksProgressAndChangesFaceAtTheMidpoint() {
        for ((source, sign) in listOf(Motion.ONE_SHOT to -1, Motion.LOOPING to 1)) {
            val target = if (sign < 0) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.dragStarted(motion)
            assertEquals(.5f, Motion.pivotFractionX(motion), 0f)
            assertEquals(1f, Motion.depthScale(motion), .0001f)
            Motion.dragged(motion, sign * 25f, 100f)
            assertEquals(sign * 45f, Motion.degrees(motion), .0001f)
            Motion.dragged(motion, sign * 24f, 100f)
            assertEquals(source, Motion.renderedBuffer(motion))
            Motion.dragged(motion, sign * 1f, 100f)
            assertEquals(target, Motion.renderedBuffer(motion))
            assertEquals(sign * -90f, Motion.degrees(motion), .0001f)
            assertEquals(.94f, Motion.depthScale(motion), .0001f)
            Motion.dragged(motion, sign * 25f, 100f)
            assertEquals(sign * -45f, Motion.degrees(motion), .0001f)
            Motion.dragged(motion, sign * 25f, 100f)
            assertEquals(0f, Motion.degrees(motion), .0001f)
            assertEquals(1f, Motion.depthScale(motion), .0001f)
            Motion.dragCancelled(motion, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 0, 0f))
            assertEquals(source, Motion.renderedBuffer(motion))
            Motion.requestSelection(motion, target, 1f)
            Motion.frame(motion, 0, 1f)
            Motion.frame(motion, 130_000_000L, 1f)
            val interrupted = Motion.progress(motion)
            assertTrue(interrupted > .5f && interrupted < 1f)
            Motion.bind(motion, target, false, 1f)
            Motion.bind(motion, source, false, 1f)
            assertEquals(interrupted, Motion.progress(motion), 0f)
            assertEquals(Motion.NONE, Motion.frame(motion, 150_000_000L, 0f))
            assertEquals(source, Motion.renderedBuffer(motion))
            assertFalse(Motion.running(motion))
            Motion.dragStarted(motion)
            Motion.dragged(motion, sign * 60f, 100f)
            Motion.bind(motion, source, true, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 1, 0f))
            assertEquals(source, Motion.renderedBuffer(motion))
            Motion.requestSelection(motion, target, 1f)
            assertFalse(Motion.running(motion))
            Motion.bind(motion, source, false, 1f)
            Motion.requestSelection(motion, target, 1f)
            Motion.frame(motion, 0, 1f)
            Motion.frame(motion, 130_000_000L, 1f)
            assertEquals(target, Motion.renderedBuffer(motion))
            Motion.bind(motion, source, true, 1f)
            Motion.bind(motion, source, false, 1f)
            assertEquals(target, Motion.frame(motion, 140_000_000L, 0f))
            assertEquals(target, Motion.renderedBuffer(motion))
            Motion.reset(motion, source)
            Motion.requestSelection(motion, target, 1f)
            Motion.reset(motion, source)
            assertEquals(Motion.NONE, Motion.frame(motion, 2, 0f))
            Motion.bind(motion, target, false, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 3, 0f))
            assertEquals(target, Motion.renderedBuffer(motion))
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

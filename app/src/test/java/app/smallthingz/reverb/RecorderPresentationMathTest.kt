package app.smallthingz.reverb

import androidx.activity.BackEventCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderPresentationMathTest {
    @Test
    fun libraryDismissEdge_isExactlyThirteenPercentOnEachSide() {
        assertTrue(isLibraryDismissEdge(0f, 100f))
        assertTrue(isLibraryDismissEdge(13f, 100f))
        assertFalse(isLibraryDismissEdge(13.01f, 100f))
        assertFalse(isLibraryDismissEdge(86.99f, 100f))
        assertTrue(isLibraryDismissEdge(87f, 100f))
        assertTrue(isLibraryDismissEdge(100f, 100f))
        assertFalse(isLibraryDismissEdge(0f, 0f))
    }

    @Test
    fun inlineTrimFineSeek_pushesOppositeBoundaryAtMinimumRange() {
        fun adjusted(start: Int, end: Int, target: InlineFineSeekTarget, delta: Int) =
            adjustInlineFineSeekTarget(
                InlineFineSeekValues(cursorMillis = 4_000, startMillis = start, endMillis = end),
                durationMillis = 10_000,
                target = target,
                deltaMillis = delta,
            )

        assertEquals(
            InlineFineSeekValues(4_000, 1_250, 8_000),
            adjusted(1_000, 8_000, InlineFineSeekTarget.TRIM_START, 250),
        )
        assertEquals(
            InlineFineSeekValues(4_000, 1_000, 7_750),
            adjusted(1_000, 8_000, InlineFineSeekTarget.TRIM_END, -250),
        )
        assertEquals(
            InlineFineSeekValues(4_000, 8_400, 8_450),
            adjusted(7_900, 8_000, InlineFineSeekTarget.TRIM_START, 500),
        )
        assertEquals(
            InlineFineSeekValues(4_000, 550, 600),
            adjusted(1_000, 1_100, InlineFineSeekTarget.TRIM_END, -500),
        )
        assertEquals(
            InlineFineSeekValues(4_000, 8_950, 9_000),
            adjusted(9_950, 10_000, InlineFineSeekTarget.TRIM_END, -1_000),
        )
        assertEquals(
            InlineFineSeekValues(4_000, 1_000, 1_050),
            adjusted(0, 50, InlineFineSeekTarget.TRIM_START, 1_000),
        )
    }

    @Test
    fun inlineTrimHasOnlyTwoEditableAuditionCursors_andBodyMovesActiveBoundary() {
        val initial = InlineFineSeekValues(cursorMillis = 4_000, startMillis = 1_000, endMillis = 8_000)
        assertEquals(
            InlineFineSeekValues(cursorMillis = 4_000, startMillis = 1_250, endMillis = 8_000),
            adjustInlineFineSeekTarget(initial, 10_000, InlineFineSeekTarget.TRIM_START, 250),
        )
        assertEquals(
            InlineFineSeekValues(cursorMillis = 4_000, startMillis = 1_000, endMillis = 7_750),
            adjustInlineFineSeekTarget(initial, 10_000, InlineFineSeekTarget.TRIM_END, -250),
        )
        assertEquals(
            InlineFineSeekTarget.TRIM_START,
            inlineTrimGestureTarget(1_020, 1_000, 8_000, 100, InlineFineSeekTarget.TRIM_END),
        )
        assertEquals(
            InlineFineSeekTarget.TRIM_END,
            inlineTrimGestureTarget(7_950, 1_000, 8_000, 100, InlineFineSeekTarget.TRIM_START),
        )
        assertEquals(
            InlineFineSeekTarget.TRIM_START,
            inlineTrimGestureTarget(4_000, 1_000, 8_000, 100, InlineFineSeekTarget.TRIM_START),
        )
        assertEquals(
            InlineFineSeekTarget.TRIM_END,
            inlineTrimGestureTarget(4_000, 1_000, 8_000, 100, InlineFineSeekTarget.TRIM_END),
        )
    }

    @Test
    fun deferredInlinePlaybackStartsOnlyWhenPreparedAndResumed() {
        assertTrue(
            inlinePlaybackShouldAutoStart(
                prepared = true,
                initialAutoStartPending = true,
                lifecycleResumed = true,
            ),
        )
        assertFalse(inlinePlaybackShouldAutoStart(false, true, true))
        assertFalse(inlinePlaybackShouldAutoStart(true, false, true))
        assertFalse(inlinePlaybackShouldAutoStart(true, true, false))
        assertFalse(inlinePlaybackShouldAutoStart(true, true, true, blocked = true))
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
        val oneShot = ReverbService.BufferSlot.ONE_SHOT
        val looping = ReverbService.BufferSlot.LOOPING

        assertEquals(0.25f, bufferSwipeProgress(oneShot, -25f, 100f), 0.0001f)
        assertEquals(0f, bufferSwipeProgress(oneShot, 25f, 100f), 0.0001f)
        assertEquals(0.25f, bufferSwipeProgress(looping, 25f, 100f), 0.0001f)
        assertEquals(0f, bufferSwipeProgress(looping, -25f, 100f), 0.0001f)
        assertEquals(0f, bufferSwipeProgress(oneShot, -25f, 0f), 0.0001f)
        assertFalse(shouldCommitBufferSwipe(0.159f))
        assertTrue(shouldCommitBufferSwipe(0.16f))
    }

    @Test
    fun bufferFlip_tracksProgressAndChangesFaceAtTheMidpoint() {
        val oneShot = ReverbService.BufferSlot.ONE_SHOT
        val looping = ReverbService.BufferSlot.LOOPING

        assertEquals(oneShot, bufferTransitionDisplayedSlot(oneShot, looping, 0.49f))
        assertEquals(looping, bufferTransitionDisplayedSlot(oneShot, looping, 0.5f))
        assertEquals(-45f, bufferTransitionFlipDegrees(oneShot, looping, 0.25f), 0.0001f)
        assertEquals(90f, bufferTransitionFlipDegrees(oneShot, looping, 0.5f), 0.0001f)
        assertEquals(45f, bufferTransitionFlipDegrees(oneShot, looping, 0.75f), 0.0001f)
        assertEquals(0f, bufferTransitionFlipDegrees(oneShot, looping, 1f), 0.0001f)
        assertEquals(45f, bufferTransitionFlipDegrees(looping, oneShot, 0.25f), 0.0001f)
        assertEquals(-90f, bufferTransitionFlipDegrees(looping, oneShot, 0.5f), 0.0001f)
        assertEquals(-45f, bufferTransitionFlipDegrees(looping, oneShot, 0.75f), 0.0001f)

        assertEquals(0.5f, bufferTransitionPivotFractionX(), 0.0001f)
        assertTrue(bufferTransitionFlipDegrees(oneShot, looping, 0.25f) < 0f)
        assertTrue(bufferTransitionFlipDegrees(looping, oneShot, 0.25f) > 0f)
        assertEquals(1f, bufferTransitionDepthScale(0f), 0.0001f)
        assertEquals(0.94f, bufferTransitionDepthScale(0.5f), 0.0001f)
        assertEquals(1f, bufferTransitionDepthScale(1f), 0.0001f)
    }

    @Test
    fun predictiveBackOpenProgress_reversesAndClampsDestinationReveal() {
        assertEquals(1f, predictiveBackOpenProgress(-1f), 0f)
        assertEquals(1f, predictiveBackOpenProgress(0f), 0f)
        assertEquals(0.75f, predictiveBackOpenProgress(0.25f), 0.0001f)
        assertEquals(0f, predictiveBackOpenProgress(1f), 0f)
        assertEquals(0f, predictiveBackOpenProgress(2f), 0f)
    }


    @Test
    fun predictiveBackHorizontalDirection_followsGestureEdge() {
        assertEquals(1f, predictiveBackHorizontalDirection(BackEventCompat.EDGE_LEFT), 0f)
        assertEquals(-1f, predictiveBackHorizontalDirection(BackEventCompat.EDGE_RIGHT), 0f)
        assertEquals(1f, predictiveBackHorizontalDirection(BackEventCompat.EDGE_NONE), 0f)
    }
}

package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.HomeBufferMotion as Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReverbHomeBufferMotionTest {
    @Test fun externalSelectionAfterCancelledSwipeStillSchedulesReducedMotionCompletion() {
        for (initial in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) {
            val destination = if (initial == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = returningFromCancelledSwipe(initial)

            // A recorder-state reconciliation can change selection after animations are disabled.
            // Retargeting an already sampled tween then settles it inside bind(), before a frame.
            Motion.bind(motion, destination, false, 0f)
            assertEquals(destination, Motion.renderedBuffer(motion))
            assertEquals(initial, Motion.displayedBuffer(motion))
            assertTrue("The binding must schedule the outstanding terminal delivery", Motion.running(motion))

            assertEquals(Motion.NONE, Motion.frame(motion, 1_032_000_000L, 0f)) // External selection is not a navigation commit.
            assertEquals(destination, Motion.displayedBuffer(motion))
            assertFalse(Motion.running(motion))
            assertNeutralPose(motion)

            // Completion must retire the old target, so the next navigation is accepted.
            Motion.requestSelection(motion, initial, 0f)
            assertTrue(Motion.running(motion))
            assertEquals(initial, Motion.frame(motion, 1_048_000_000L, 0f))
            assertEquals(initial, Motion.displayedBuffer(motion))
            assertFalse(Motion.running(motion))
            assertEquals(Motion.NONE, Motion.frame(motion, 1_064_000_000L, 0f))
        }
    }

    @Test fun repeatedBindingBeforeTerminalDoesNotLoseOrDuplicateCompletion() {
        val motion = returningFromCancelledSwipe(Motion.ONE_SHOT)
        Motion.bind(motion, Motion.LOOPING, false, 0f)
        Motion.bind(motion, Motion.LOOPING, true, 0f)
        assertTrue(Motion.running(motion))
        assertEquals(Motion.NONE, Motion.frame(motion, 1_032_000_000L, 0f))
        assertEquals(Motion.LOOPING, Motion.displayedBuffer(motion))
        assertFalse(Motion.running(motion))
        assertEquals(Motion.NONE, Motion.frame(motion, 1_048_000_000L, 0f))

        Motion.bind(motion, Motion.LOOPING, false, 1f)
        Motion.dragStarted(motion)
        assertTrue(Motion.dragged(motion, 100f, 1_000f))
    }

    @Test fun activeDragDoesNotScheduleAnimationOrRetireItsTarget() {
        val motion = Motion.create(Motion.ONE_SHOT)
        Motion.dragStarted(motion)
        assertTrue(Motion.dragged(motion, -400f, 1_000f))
        assertFalse(Motion.running(motion))
        val pose = Triple(Motion.degrees(motion), Motion.depthScale(motion), Motion.pivotFractionX(motion))
        assertEquals(Motion.NONE, Motion.frame(motion, 1_000_000_000L, 0f))
        assertEquals(pose, Triple(Motion.degrees(motion), Motion.depthScale(motion), Motion.pivotFractionX(motion)))
        assertFalse(Motion.running(motion))
        assertTrue(Motion.dragged(motion, -100f, 1_000f))
    }

    @Test fun ordinaryCancelledSwipeRetiresWithoutNavigationCommit() {
        val motion = returningFromCancelledSwipe(Motion.ONE_SHOT)
        assertTrue(Motion.running(motion))
        assertEquals(Motion.NONE, Motion.frame(motion, 1_260_000_000L, 1f))
        assertEquals(Motion.ONE_SHOT, Motion.displayedBuffer(motion))
        assertFalse(Motion.running(motion))
        assertNeutralPose(motion)
        Motion.requestSelection(motion, Motion.LOOPING, 1f)
        assertTrue(Motion.running(motion))
    }

    @Test fun cancelledSwipeReleasesTargetWhenAnimationsBecomeDisabled() {
        val motion = returningFromCancelledSwipe(Motion.ONE_SHOT)
        assertEquals(Motion.NONE, Motion.frame(motion, 1_032_000_000L, 0f))
        assertEquals(Motion.ONE_SHOT, Motion.displayedBuffer(motion))
        assertFalse(Motion.running(motion))
        assertNeutralPose(motion)
        assertEquals(Motion.NONE, Motion.frame(motion, 1_048_000_000L, 0f))
        Motion.requestSelection(motion, Motion.LOOPING, 0f)
        assertEquals(Motion.LOOPING, Motion.frame(motion, 1_064_000_000L, 0f))
    }

    @Test fun tabNavigationDeliversExactlyOnceAtNormalAndZeroDurationScale() {
        for (scale in listOf(0f, 1f)) {
            val motion = Motion.create(Motion.ONE_SHOT)
            Motion.requestSelection(motion, Motion.LOOPING, scale)
            assertTrue(Motion.running(motion))
            val first = Motion.frame(motion, 1_000_000_000L, scale)
            if (scale == 0f) {
                assertEquals(Motion.LOOPING, first)
            } else {
                assertEquals(Motion.NONE, first)
                assertEquals(Motion.LOOPING, Motion.frame(motion, 1_260_000_000L, scale))
            }
            assertEquals(Motion.LOOPING, Motion.displayedBuffer(motion))
            assertFalse(Motion.running(motion))
            assertNeutralPose(motion)
            assertEquals(Motion.NONE, Motion.frame(motion, 1_520_000_000L, scale))
        }
    }

    @Test fun cancellingUnmovedDragDoesNotLeavePhantomFrameWork() {
        val motion = Motion.create(Motion.ONE_SHOT)
        assertTrue(Motion.settled(motion))
        Motion.dragStarted(motion)
        assertEquals(0f, Motion.degrees(motion), 0f)
        assertFalse(Motion.running(motion))
        assertFalse(Motion.settled(motion))
        Motion.dragCancelled(motion, 0f)
        assertTrue(Motion.settled(motion))
        assertFalse(Motion.running(motion))
        assertEquals(Motion.NONE, Motion.frame(motion, 1_000_000_000L, 0f))
        Motion.requestSelection(motion, Motion.LOOPING, 0f)
        assertFalse(Motion.settled(motion))
        assertEquals(Motion.LOOPING, Motion.frame(motion, 1_016_000_000L, 0f))
        assertTrue(Motion.settled(motion))
    }

    private fun returningFromCancelledSwipe(initial: Int): Motion =
        Motion.create(initial).apply {
            Motion.dragStarted(this)
            val delta = if (initial == Motion.ONE_SHOT) -400f else 400f
            assertTrue(Motion.dragged(this, delta, 1_000f))
            Motion.dragCancelled(this, 1f)
            assertEquals(Motion.NONE, Motion.frame(this, 1_000_000_000L, 1f))
            assertEquals(Motion.NONE, Motion.frame(this, 1_016_000_000L, 1f))
            assertTrue(Motion.running(this))
        }

    private fun assertNeutralPose(motion: Motion) {
        assertEquals(0f, Motion.degrees(motion), 0f)
        assertEquals(1f, Motion.depthScale(motion), 0f)
        assertEquals(.5f, Motion.pivotFractionX(motion), 0f)
    }
}

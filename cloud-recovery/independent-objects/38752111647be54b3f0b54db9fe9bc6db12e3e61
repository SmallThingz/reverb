package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.HomeBufferMotion as Motion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReverbHomeExternalSelectionTest {
    @Test fun externalReturnBeforeAndAfterMidpointReversesWithoutCommitting() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) for (elapsed in listOf(20L, 200L)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.bind(motion, target, false, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 0L, 1f))
            assertEquals(Motion.NONE, Motion.frame(motion, elapsed * 1_000_000L, 1f))
            assertEquals(if (elapsed == 20L) source else target, Motion.renderedBuffer(motion))
            val pose = Triple(Motion.degrees(motion), Motion.depthScale(motion), Motion.pivotFractionX(motion))
            Motion.bind(motion, source, false, 1f)
            assertEquals("Retarget must preserve the current physical pose", pose, Triple(Motion.degrees(motion), Motion.depthScale(motion), Motion.pivotFractionX(motion)))
            Motion.bind(motion, source, false, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, (elapsed + 260L) * 1_000_000L, 1f))
            assertSettled(motion, source)
            Motion.bind(motion, source, false, 1f)
            assertSettled(motion, source)
            assertEquals(Motion.NONE, Motion.frame(motion, (elapsed + 520L) * 1_000_000L, 1f))
        }
    }

    @Test fun externalReturnBeforeAnyFrameRetiresAtNormalAndZeroScale() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) for (scale in listOf(0f, 1f)) {
            val motion = Motion.create(source)
            Motion.bind(motion, if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT, false, scale)
            // The owner may be paused and therefore deliver no intermediate frames.
            Motion.bind(motion, source, false, scale)
            assertEquals(Motion.NONE, Motion.frame(motion, 8_000_000_000L, scale))
            assertEquals(Motion.NONE, Motion.frame(motion, 8_260_000_000L, scale))
            assertSettled(motion, source)
        }
    }

    @Test fun externalReturnAfterSamplingCanDisableAnimationImmediately() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) {
            val motion = Motion.create(source)
            Motion.bind(motion, if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT, false, 1f)
            Motion.frame(motion, 0L, 1f)
            Motion.frame(motion, 200_000_000L, 1f)
            Motion.bind(motion, source, false, 0f)
            assertTrue("Terminal retirement still needs a frame", Motion.running(motion))
            assertEquals(Motion.NONE, Motion.frame(motion, 216_000_000L, 0f))
            assertSettled(motion, source)
        }
    }

    @Test fun rapidExternalAlternationSettlesAtTheLatestAuthority() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) for (sample in listOf(false, true)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.bind(motion, target, false, 1f)
            if (sample) { Motion.frame(motion, 0L, 1f); Motion.frame(motion, 40_000_000L, 1f) }
            Motion.bind(motion, source, false, 1f)
            if (sample) Motion.frame(motion, 60_000_000L, 1f)
            Motion.bind(motion, target, false, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 80_000_000L, 1f))
            assertEquals(Motion.NONE, Motion.frame(motion, 400_000_000L, 1f))
            assertSettled(motion, target)
        }
    }

    @Test fun unchangedExternalSelectionCannotCancelManualNavigationOrDuplicateItsCommit() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) for (scale in listOf(0f, 1f)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.requestSelection(motion, target, scale)
            Motion.bind(motion, source, false, scale)
            val first = Motion.frame(motion, 0L, scale)
            Motion.bind(motion, source, false, scale)
            val last = Motion.frame(motion, 260_000_000L, scale)
            assertEquals(listOf(target), listOf(first, last).filter { it != Motion.NONE })
            assertSettled(motion, target)
            Motion.bind(motion, source, false, scale)
            assertSettled(motion, target)
            assertEquals(Motion.NONE, Motion.frame(motion, 520_000_000L, scale))
        }
    }

    @Test fun changedExternalSelectionTakesOwnershipFromPendingManualCommit() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.requestSelection(motion, target, 1f)
            Motion.frame(motion, 0L, 1f)
            Motion.frame(motion, 40_000_000L, 1f)
            Motion.bind(motion, target, false, 1f)
            Motion.bind(motion, source, false, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 300_000_000L, 1f))
            assertSettled(motion, source)
            Motion.requestSelection(motion, target, 0f)
            assertEquals(target, Motion.frame(motion, 320_000_000L, 0f))
            assertEquals(Motion.NONE, Motion.frame(motion, 340_000_000L, 0f))
        }
    }

    @Test fun changedAuthorityRetiresDragOwnershipForForwardAndReturnTargets() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) for (returnToSource in listOf(false, true)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            if (returnToSource) {
                // Manual navigation has not yet been acknowledged by external selection.
                Motion.requestSelection(motion, target, 0f)
                assertEquals(target, Motion.frame(motion, 0L, 0f))
            }
            val displayed = Motion.displayedBuffer(motion)
            Motion.dragStarted(motion)
            val amount = if (displayed == Motion.ONE_SHOT) -400f else 400f
            assertTrue(Motion.dragged(motion, amount, 1_000f))
            Motion.bind(motion, target, false, 1f)
            assertFalse("External authority owns the transition now", Motion.dragged(motion, amount, 1_000f))
            Motion.dragEnded(motion, 1f)
            Motion.dragCancelled(motion, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 10_000_000L, 1f))
            assertEquals(Motion.NONE, Motion.frame(motion, 270_000_000L, 1f))
            assertSettled(motion, target)
        }
    }

    @Test fun savingUpdatesGateLocalNavigationButDoNotDiscardExternalAuthority() {
        for (source in intArrayOf(Motion.ONE_SHOT, Motion.LOOPING)) {
            val target = if (source == Motion.ONE_SHOT) Motion.LOOPING else Motion.ONE_SHOT
            val motion = Motion.create(source)
            Motion.bind(motion, source, true, 1f)
            Motion.requestSelection(motion, target, 1f)
            assertSettled(motion, source)
            Motion.bind(motion, target, true, 1f)
            Motion.frame(motion, 0L, 1f)
            Motion.frame(motion, 40_000_000L, 1f)
            Motion.bind(motion, source, true, 1f)
            assertEquals(Motion.NONE, Motion.frame(motion, 300_000_000L, 1f))
            assertSettled(motion, source)
            Motion.requestSelection(motion, target, 0f)
            assertSettled(motion, source)
            Motion.bind(motion, source, false, 0f)
            Motion.requestSelection(motion, target, 0f)
            assertEquals(target, Motion.frame(motion, 320_000_000L, 0f))
            assertSettled(motion, target)
        }
    }

    private fun assertSettled(motion: Motion, slot: Int) {
        assertEquals(slot, Motion.displayedBuffer(motion))
        assertEquals(slot, Motion.renderedBuffer(motion))
        assertFalse(Motion.running(motion))
        assertEquals(0f, Motion.degrees(motion), 0f)
        assertEquals(1f, Motion.depthScale(motion), 0f)
        assertEquals(.5f, Motion.pivotFractionX(motion), 0f)
    }
}

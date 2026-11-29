package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Budget policy oracle; worker placement is a separate integration-review obligation. */
class ShuttlePhysicalBudgetResetTest {
    @Test fun physicalAdaptationSurvivesQueueResetWithoutGrowingItsLimit() {
        for (sampleRate in listOf(48_000, 96_000)) {
            val budget = ShuttleRenderBudget(sampleRate)
            assertFalse(budget.observeGrainRender(ns(100), ns(5), 0L, ns(20)))
            // A queue reset must not erase repeated expensive rendering on this physical owner.
            budget.discardUnityPressure()
            assertTrue(budget.observeGrainRender(ns(130), ns(5), 0L, ns(20)))
            assertFalse(budget.phaseAlignmentEnabled)
            assertFalse(budget.observeUnity(ns(140), ns(5), 0L, 10))
            assertFalse(budget.observeUnity(ns(170), ns(5), 0L, 11))
            assertTrue(budget.observeUnity(ns(200), ns(5), 0L, 12))
            val boundedExtra = sampleRate * 8 / 1_000
            assertEquals(boundedExtra, budget.extraUnityLookaheadFrames)
            repeat(40) {
                budget.discardUnityPressure()
                assertFalse(budget.phaseAlignmentEnabled)
                assertEquals(boundedExtra, budget.extraUnityLookaheadFrames)
                assertFalse(budget.observeUnity(ns(210L + it), ns(5), 0L, 100 + it))
            }
            val replacement = ShuttleRenderBudget(sampleRate)
            assertTrue(replacement.phaseAlignmentEnabled)
            assertEquals(0, replacement.extraUnityLookaheadFrames)
        }
    }

    @Test fun resetUnderrunJumpCannotCompletePreResetPressureEvidence() {
        val budget = ShuttleRenderBudget(96_000)
        assertFalse(budget.observeUnity(ns(100), ns(5), 0L, 0))
        assertFalse(budget.observeUnity(ns(130), ns(5), 0L, 1))
        budget.discardUnityPressure()
        assertFalse(budget.observeUnity(ns(160), ns(5), 0L, 100))
        assertFalse(budget.observeUnity(ns(190), ns(5), 0L, 101))
        assertEquals(0, budget.extraUnityLookaheadFrames)
        assertTrue(budget.observeUnity(ns(220), ns(5), 0L, 102))
        assertEquals(768, budget.extraUnityLookaheadFrames)
    }

    private fun ns(milliseconds: Long) = milliseconds * 1_000_000L
}

package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderSampleWindowTest {
    @Test fun proofIsBracketedThrottledAndBoundToOneInputEvenAfterBudgetExhaustion() {
        val proof = longArrayOf(Long.MIN_VALUE, 0, 0, 0, 1)
        fun query(epoch: Long, start: Long, now: Long) = CapturePolicy.bootQuery(proof, 0, epoch, start, now)
        fun answer(whenObserved: Long) = CapturePolicy.bootQuery(proof, 1, 0, 0, whenObserved)

        assertTrue(query(1, 0, 0))
        assertFalse(query(1, 1, 300_000_000)) // Already in flight.
        assertFalse(answer(200))
        assertFalse(query(1, 200, 249_999_999))
        assertFalse(query(1, 199, 250_000_000))
        assertTrue(query(1, 200, 250_000_000)) // Closing doesn't require a fresh opening.
        assertTrue(answer(250_000_001))
        assertFalse(query(2, 500_000_000, 500_000_000))
        assertFalse(query(1, 500_000_000, 500_000_000)) // Old proof is invalid too.
        assertFalse(CapturePolicy.bootQuery(proof, 3, 0, 0, 0))
        assertTrue(query(2, 500_000_000, 500_000_000))
        assertFalse(CapturePolicy.bootQuery(proof, 2, 0, 0, 0))
        assertFalse(query(2, 1_000_000_000, 1_000_000_000))
    }

    @Test fun aSilencedSecondObservationCannotConfirmOrBecomeTheNextOpening() {
        val proof = longArrayOf(Long.MIN_VALUE, 0, 0, 0, -1)
        repeat(5) {
            val now = 500_000_000L * it
            assertTrue(CapturePolicy.bootQuery(proof, 0, 4, now, now))
            assertFalse(CapturePolicy.bootQuery(proof, 1, 0, 0, now + 1))
            assertTrue(CapturePolicy.bootQuery(proof, 0, 4, now + 1, now + 250_000_000))
            assertFalse(CapturePolicy.bootQuery(proof, 2, 0, 0, now + 250_000_001))
        }
    }

    @Test fun sampleCutRoundsOutwardWithoutOverflowOrClockSubstitution() {
        assertEquals(-1, CapturePolicy.samplePrefix(0, false, 0, 0, 48_000, 600))
        assertEquals(-1, CapturePolicy.samplePrefix(0, true, 1, 0, 48_000, 600))
        assertEquals(1, CapturePolicy.samplePrefix(1, true, 0, 1, 48_000, 600))
        assertEquals(600, CapturePolicy.samplePrefix(Long.MAX_VALUE, true, Long.MIN_VALUE, 1, 48_000, 600))
        assertEquals(1L, CapturePolicy.sampleRemaining(Long.MIN_VALUE, Long.MAX_VALUE))
    }
}

package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.StopEffect.*
import app.smallthingz.reverb.CapturePolicy.StopEffect
import app.smallthingz.reverb.CapturePolicy.StopEpisode.*
import org.junit.Assert.*
import org.junit.Test

class StopEpisodeWireTest {
    @Test fun sealCanReenterButDurabilityProofMustWinBeforeItsOwnRelease() {
        val trace = mutableListOf<StopEffect>()
        assertTrue(CapturePolicy.stopEpisode(SEALED.ordinal) { op ->
            trace.add(StopEffect.entries[op])
            if (op == COMMIT_EVIDENCE.ordinal) {
                assertFalse(CapturePolicy.stopEpisode(FINISH.ordinal) { inner ->
                    trace.add(StopEffect.entries[inner])
                    false // Replacement owns the ticket now.
                })
            }
            true
        })
        assertEquals(listOf(DRAINED, COMMIT_EVIDENCE, OWNS_DRAIN, DROP_EVIDENCE), trace)
    }

    @Test fun deniedForcedReleaseAndPendingExceptionNeverTouchReplacement() {
        val trace = mutableListOf<StopEffect>()
        assertFalse(CapturePolicy.stopEpisode(FORCE_RELEASE.ordinal) {
            val phase = StopEffect.entries[it].also(trace::add)
            phase != CLAIM_FORCED_RELEASE
        })
        assertEquals(listOf(SAMPLE_RECORD, WATCHDOG_STOP, CLAIM_FORCED_RELEASE), trace)
        val failure = IllegalStateException("watchdog lease fault")
        trace.clear()
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            CapturePolicy.stopEpisode(FORCE_RELEASE.ordinal) {
                val phase = StopEffect.entries[it].also(trace::add)
                if (phase == CLAIM_FORCED_RELEASE) throw failure
                true
            }
        })
        assertEquals(listOf(SAMPLE_RECORD, WATCHDOG_STOP, CLAIM_FORCED_RELEASE), trace)
    }
}

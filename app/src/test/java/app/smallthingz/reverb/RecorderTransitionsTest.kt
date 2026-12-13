package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Cross the real Rust JNI boundary; check the same facts as the old service, including stale identities. */
class RecorderTransitionsTest {
    @Test fun teardownRetainsOnlyAnAlreadyAdmittedReadAndTimeoutDoesNotCancelClear() {
        repeat(32) { bits ->
            val end = bits and 1 != 0
            val active = bits and 2 != 0
            val valid = bits and 4 != 0
            val enabled = bits and 8 != 0
            val blocked = bits and 16 != 0
            val ingress = CapturePolicy.ingress(end, active, valid, enabled, blocked)
            val live = active && valid && enabled && !blocked
            assertEquals(live && !end, ingress == CapturePolicy.LIVE)
            assertEquals(live && end, ingress == CapturePolicy.DRAIN)
            val restore = CapturePolicy.restoreForeground(end, valid, active, enabled, blocked)
            assertEquals(end && valid, restore == CapturePolicy.DROP_FOREGROUND)
            assertEquals(!(end && valid) && active && enabled && !blocked, restore == CapturePolicy.RESTORE_MIC)
        }
    }

    @Test fun noProgressBudgetEndsOnlyOnExactConsumedReplacementPcm() {
        val old = Long.MIN_VALUE + 42
        val newer = old + (1L shl 32)
        repeat(32) { bits ->
            val state = LongArray(CapturePolicy.RESTART_WORDS)
            val continuity = if (bits and 8 == 0) newer else old
            val release = if (bits and 4 == 0) old else newer
            assertEquals(1, CapturePolicy.reserveRestart(state, continuity, 700))
            assertEquals(CapturePolicy.BOUND, CapturePolicy.publishRestart(state, false, true,
                continuity, release, continuity, CapturePolicy.LIVE))
            val ok = CapturePolicy.consumeRestart(state, bits and 2 == 0, if (bits and 1 == 0) 2 else 0,
                old, newer, if (bits and 16 == 0) old else newer)
            assertEquals(bits == 0, ok)
            if (ok) {
                assertEquals(700L, state[CapturePolicy.RESTART_AT])
                assertFalse(CapturePolicy.consumeRestart(state, true, 2, old, newer, old))
            }
            assertEquals(if (ok) 1 else 2, CapturePolicy.reserveRestart(state, continuity, 900))
        }
    }

    @Test fun overflowIsDataOnlyAndCannotSurvivePersistenceInterruption() {
        repeat(64) { bits ->
            val current = 1L shl 32
            val obsolete = bits and 7 != 0
            val enabled = bits and 1 == 0
            val command = if (bits and 2 == 0) current else 0L
            val release = if (bits and 4 == 0) current else 0L
            val owned = bits and 8 == 0
            val authority = bits and 16 == 0
            val poisoned = bits and 32 != 0
            assertEquals(obsolete && owned && authority && !poisoned,
                CapturePolicy.drainOverflow(authority, owned, 7, if (poisoned) 7 else 6,
                    command, current, release, current, enabled))
        }
    }

    @Test fun syncUsesSignedElapsedNanosAndNeverDispatchesForRetiredInput() {
        val previous = Long.MAX_VALUE - 200
        val due = Long.MIN_VALUE + 999_999_799
        assertFalse(CapturePolicy.syncDue(false, true, true, previous, due - 1))
        assertTrue(CapturePolicy.syncDue(false, true, true, previous, due))
        assertFalse(CapturePolicy.syncDue(false, true, true, previous, previous - 1))
        repeat(8) { bits ->
            assertEquals(bits == 0, CapturePolicy.syncDue(bits and 1 != 0, bits and 2 == 0, bits and 4 == 0, 0, 1))
        }
    }
}

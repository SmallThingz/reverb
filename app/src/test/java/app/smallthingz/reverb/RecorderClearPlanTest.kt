package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.ClearEffect.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RecorderClearPlanTest {
    @Test fun cancellationAfterStepPublishesItsProgressButNeverRetiresTheNextChunk() {
        for (complete in listOf(false, true)) {
            var cancelled = false
            var count = 0
            val effects = mutableListOf<CapturePolicy.ClearEffect>()
            val outcome = CapturePolicy.runClear { code ->
                val effect = CapturePolicy.ClearEffect.entries[code]
                effects += effect
                when (effect) {
                    CURRENT -> !cancelled
                    RETIRE -> { cancelled = true; count++; true }
                    PUBLISH -> complete
                    else -> true
                }
            }
            assertEquals(1, count)
            val expected = listOf(CURRENT, AWAIT, ADMITTED, SNAPSHOT, CURRENT, RETIRE, PUBLISH)
            assertEquals(if (complete) expected else expected + CURRENT, effects)
            assertEquals(if (complete) CapturePolicy.CLEAR_COMPLETED else CapturePolicy.CLEAR_CANCELLED, outcome)
        }
    }

    @Test fun eachFailedFenceStopsBeforeSubsequentEffectsAndExceptionsKeepIdentity() {
        for (failed in CapturePolicy.ClearEffect.entries) {
            for (throwError in listOf(false, true)) {
                val failure = IOException("test failure")
                var stop = false
                try {
                    val outcome = CapturePolicy.runClear { code ->
                        check(!stop)
                        val effect = CapturePolicy.ClearEffect.entries[code]
                        if (effect == failed) {
                            stop = true
                            if (throwError) throw failure
                            effect == PUBLISH
                        } else true
                    }
                    assertFalse(throwError)
                    assertTrue(stop)
                    assertEquals(when (failed) {
                        AWAIT -> CapturePolicy.CLEAR_REJECTED
                        SNAPSHOT, PUBLISH -> CapturePolicy.CLEAR_COMPLETED
                        else -> CapturePolicy.CLEAR_CANCELLED
                    }, outcome)
                } catch (e: IOException) {
                    assertTrue(throwError)
                    assertSame(failure, e)
                }
            }
        }
    }

    @Test fun mixedLeaseAndRunnableStoresNeverParkTogether() {
        fun step(bits: Int) = PersistentAudioChunkStore.RetentionMaintenanceStep(
            progressed = bits and 1 != 0, needsMore = bits and 2 != 0,
            blocked = bits and 4 != 0, blockedOnLease = bits and 8 != 0)
        for (a in 0..15) for (b in 0..15) {
            val looping = step(a)
            val one = step(b)
            val work = listOf(looping, one).filter { it.needsMore }
            val summary = retentionPassSummary(looping, one)
            assertEquals(work.isNotEmpty(), summary and CapturePolicy.MORE != 0)
            assertEquals(work.isNotEmpty() && work.all { it.blocked && it.blockedOnLease && !it.progressed },
                retentionPassWaitsOnlyForLeases(looping, one))
            for (completion in RetentionPassCompletion.entries) for (active in listOf(false, true)) {
                val expected = when {
                    completion == RetentionPassCompletion.STALE -> CapturePolicy.Wake.STALE
                    completion == RetentionPassCompletion.WAIT_FOR_LEASE -> CapturePolicy.Wake.PARK
                    work.isEmpty() || !active -> CapturePolicy.Wake.INSPECT
                    looping.blocked || one.blocked -> CapturePolicy.Wake.DELAY
                    else -> CapturePolicy.Wake.IMMEDIATE
                }
                assertEquals(expected, CapturePolicy.Wake.entries[CapturePolicy.retentionWake(completion.ordinal, summary, active)])
            }
        }
    }
}

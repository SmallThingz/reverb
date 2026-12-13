package app.smallthingz.reverb

import app.smallthingz.reverb.OutputCleanupReplay.Step
import app.smallthingz.reverb.OutputCleanupReplay.Step.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class OutputCleanupReplayTest {
    @Test fun unknownOrReplacedNeverAuthorizesDeletionAndFileAbsenceNeedsTheRightBarrier() {
        for (file in listOf(false, true)) for (hasClaim in listOf(false, true))
            for (claim in -1..3) for (observation in -1..3) for (verify in -1..3) for (proof in listOf(0, 1)) {
                val expected = mutableListOf<Step>()
                fun reference(): Boolean {
                    if (hasClaim) {
                        expected += CLAIM
                        when (claim) {
                            0 -> Unit
                            2 -> { expected += DELETE; return proof == 1 }
                            else -> return false
                        }
                    }
                    expected += OBSERVE
                    when (observation) {
                        0 -> Unit
                        1 -> {
                            if (!file) return true
                            expected += CONFIRM_MISSING
                            return proof == 1
                        }
                        else -> return false
                    }
                    expected += VERIFY
                    return when (verify) {
                        0 -> { expected += DELETE; proof == 1 }
                        1 -> {
                            if (!file) true else { expected += CONFIRM_PARENT; proof == 1 }
                        }
                        else -> false
                    }
                }

                val expectedRetired = reference()
                val effects = mutableListOf<Step>()
                val retired = OutputCleanupReplay.run(file, hasClaim) { raw ->
                    val step = Step.entries[raw]
                    effects += step
                    when (step) {
                        CLAIM -> claim
                        OBSERVE -> observation
                        VERIFY -> verify
                        else -> proof
                    }
                }
                assertEquals(expected, effects)
                assertEquals(expectedRetired, retired)
            }
    }

    @Test fun platformExceptionDoesNotTurnIntoAnAuthorization() {
        val original = IllegalStateException("observer failed")
        val trace = mutableListOf<Step>()
        assertSame(original, assertThrows(IllegalStateException::class.java) {
            OutputCleanupReplay.run(true, true) { raw ->
                val step = Step.entries[raw]
                trace += step
                if (step == OBSERVE) throw original
                0
            }
        })
        assertEquals(listOf(CLAIM, OBSERVE), trace)
    }
}

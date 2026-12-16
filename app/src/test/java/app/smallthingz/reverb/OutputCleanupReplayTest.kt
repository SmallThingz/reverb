package app.smallthingz.reverb

import app.smallthingz.reverb.OutputCleanupReplay.Step
import app.smallthingz.reverb.OutputCleanupReplay.Step.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class OutputCleanupReplayTest {
    @Test fun directCleanupCannotSkipProofOrRetireAnotherFailure() {
        for (file in listOf(false, true)) for (exact in listOf(false, true)) for (state in -1..3) {
            val order = buildList {
                add(OBSERVE)
                when (state) {
                    0 -> {
                        add(MATCH_EXPECTED)
                        if (file) add(CLAIM)
                        if (!exact) add(INSTALL)
                        add(REVOKE_STAGING); add(DELETE); add(RETIRE_EXACT)
                    }
                    1 -> {
                        if (file) { add(CONFIRM_MISSING); add(CLAIM) }
                        add(REVOKE_STAGING); add(RETIRE_SNAPSHOT)
                    }
                }
            }
            val seen = mutableListOf<Step>()
            fun run(stop: Step? = null, failure: Throwable? = null): Boolean {
                seen.clear()
                return OutputCleanupReplay.suppress(file, exact) {
                    val op = Step.entries[it]
                    seen += op
                    if (stop == op && failure != null) throw failure
                    when (op) { OBSERVE -> state; stop -> -1; CLAIM -> 0; else -> 1 }
                }
            }
            assertEquals(state == 0 || state == 1, run())
            assertEquals(order, seen)
            for ((i, step) in order.withIndex()) {
                if (step != OBSERVE) {
                    assertEquals(false, run(step))
                    assertEquals(order.take(i + 1), seen)
                }
                val error = IllegalStateException("interrupted")
                assertSame(error, assertThrows(IllegalStateException::class.java) { run(step, error) })
                assertEquals(order.take(i + 1), seen)
            }
        }
    }

    @Test fun weakClaimsCanOnlyRestoreAndDeletedClaimsNeedFreshSourceEvidence() {
        for (authority in listOf(false, true)) for (claim in -1..3) for (result in -1..3)
            for (source in -1..4) for (proof in -1..1) for (changed in 0..1) {
                val expected = mutableListOf<Step>()
                fun reference(): Boolean {
                    when {
                        claim == 2 -> expected += REPLAY_CLAIM
                        claim == 0 && authority -> expected += CLAIM_FRESH
                        else -> return false
                    }
                    if (!authority || result !in 0..1) return false
                    expected += CONFIRM_PARENT
                    if (proof != 1 || result == 1) return proof == 1
                    expected += SOURCE_STATE
                    if (source == 0) expected += SOURCE_CHANGED
                    return (source == 0 && changed == 1) || source == 1 || source == 3
                }
                val seen = mutableListOf<Step>()
                val actual = OutputCleanupReplay.settleFile(authority, claim) {
                    val op = Step.entries[it]
                    seen += op
                    when (op) {
                        CLAIM_FRESH, REPLAY_CLAIM -> result
                        SOURCE_STATE -> source
                        SOURCE_CHANGED -> changed
                        else -> proof
                    }
                }
                assertEquals(reference(), actual)
                assertEquals(expected, seen)
            }
    }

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

    @Test fun batchRetiresOnlyTheExactPreviousRowAndKeepsUnprovenEntries() {
        val trace = mutableListOf<Step>()
        var row = -1
        val records = listOf(4, 7, 5, 0)
        val retired = mutableListOf<Int>()
        assertEquals(true, OutputCleanupReplay.journal {
            val op = Step.entries[it]
            trace += op
            when (op) {
                ADVANCE, ADVANCE_RETIRING -> {
                    if (op == ADVANCE_RETIRING) retired += row
                    records[++row]
                }
                CLAIM -> 1 // A held FILE claim stays suppressed.
                OBSERVE -> 1
                CONFIRM_MISSING -> 1
                else -> error("Unexpected cleanup effect")
            }
        })
        assertEquals(listOf(0, 2), retired)
        assertEquals(listOf(ADVANCE, OBSERVE, ADVANCE_RETIRING, CLAIM,
            ADVANCE, OBSERVE, CONFIRM_MISSING, ADVANCE_RETIRING), trace)
    }

    @Test fun batchDoesNotAdvanceAfterAThrownEffectOrImpossibleAdmission() {
        val original = IllegalStateException("rows interrupted")
        val trace = mutableListOf<Step>()
        assertSame(original, assertThrows(IllegalStateException::class.java) {
            OutputCleanupReplay.journal {
                val op = Step.entries[it]
                trace += op
                if (op == OBSERVE) throw original
                4
            }
        })
        assertEquals(listOf(ADVANCE, OBSERVE), trace)
        trace.clear()
        assertEquals(false, OutputCleanupReplay.journal {
            trace += Step.entries[it]
            6 // A provider is never admitted as a FILE claim.
        })
        assertEquals(listOf(ADVANCE), trace)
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

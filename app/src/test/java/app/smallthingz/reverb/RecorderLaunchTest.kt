package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.InputEffect
import app.smallthingz.reverb.CapturePolicy.InputEffect.*
import org.junit.Assert.*
import org.junit.Test

class RecorderLaunchTest {
    private val initialAdmission = listOf(PENDING_STOP, SEAL_STOP, RETIRE_STOP, READY,
        CONFIGURE, CURRENT, SELECT_TARGET, PUBLISH_READY, WRITABLE, SAMPLE_GENERATION, TRIM)
    private val start = listOf(CREATE, INSTALL, CURRENT, INITIALIZED, PREPARE, CURRENT,
        START, CURRENT, RECORDING, ARM, READY, QUEUE, ACTIVATE)
    private val recover = listOf(SEAL, CURRENT, RELEASE, CURRENT, CREATE, INSTALL,
        INITIALIZED, CURRENT, PREPARE, CURRENT, START, CURRENT, RECORDING, ARM, READY, QUEUE, ACTIVATE)

    private fun checkLaunch(recovery: Boolean, expected: List<InputEffect>, outcome: Int,
        rejectAt: Int = -1) {
        val trace = mutableListOf<InputEffect>()
        val admission = if (recovery) emptyList() else initialAdmission
        val result = CapturePolicy.startInput(recovery) { code ->
            trace += InputEffect.entries[code]
            rejectAt < 0 || trace.lastIndex != admission.size + rejectAt
        }
        assertEquals(admission + expected, trace)
        assertEquals(outcome, result)
    }

    @Test fun initialAndReplacementOpenHaveDifferentOwnershipBarriers() {
        checkLaunch(false, start, CapturePolicy.STARTED)
        checkLaunch(true, recover, CapturePolicy.STARTED)
        checkLaunch(false, start.take(3), CapturePolicy.INVALID_INPUT, 0)
        checkLaunch(true, recover.take(5), CapturePolicy.INVALID_INPUT, 4)
        checkLaunch(true, recover.take(6) + DISCARD, 0, 5)
        checkLaunch(true, recover.take(3), 0, 2)
        for ((recovery, path) in listOf(false to start, true to recover)) {
            path.forEachIndexed { index, effect ->
                val prefix = path.take(index + 1)
                when (effect) {
                    INITIALIZED, RECORDING -> checkLaunch(recovery, prefix, CapturePolicy.INVALID_INPUT, index)
                    CURRENT -> checkLaunch(recovery, if (INSTALL in prefix) prefix + RELEASE else prefix, 0, index)
                    ARM, READY -> checkLaunch(recovery, if (recovery) prefix + RELEASE else prefix, 0, index)
                    QUEUE, START, PREPARE -> checkLaunch(recovery, prefix, 0, index)
                    else -> Unit
                }
            }
        }
    }

    @Test fun ordinaryStartCannotProbeHardwareBeforeRetiringAnOldStop() {
        for (reject in listOf(SEAL_STOP, RETIRE_STOP, READY, CONFIGURE, CURRENT, SELECT_TARGET, PUBLISH_READY)) {
            val trace = mutableListOf<InputEffect>()
            assertEquals(0, CapturePolicy.startInput(false) { code ->
                val effect = InputEffect.entries[code]
                trace += effect
                effect != reject
            })
            assertEquals(initialAdmission.take(initialAdmission.indexOf(reject) + 1), trace)
        }
        val trace = mutableListOf<InputEffect>()
        assertEquals(CapturePolicy.STARTED, CapturePolicy.startInput(false) { code ->
            val effect = InputEffect.entries[code]
            trace += effect
            effect != PENDING_STOP
        })
        assertEquals(initialAdmission.filterNot { it == SEAL_STOP } + start, trace)
    }

    @Test fun exceptionAtAnyBoundaryReachesTheOriginalCallerBeforeFurtherEffects() {
        for ((recovery, path) in listOf(false to (initialAdmission + start), true to recover)) {
            for (index in path.indices) {
                val fault = IllegalStateException(path[index].name)
                val trace = mutableListOf<InputEffect>()
                assertSame(fault, assertThrows(IllegalStateException::class.java) {
                    CapturePolicy.startInput(recovery) {
                        trace += InputEffect.entries[it]
                        if (index == trace.lastIndex) throw fault
                        true
                    }
                })
                assertEquals(path.take(index + 1), trace)
            }
        }
    }

    @Test fun admittedProofOutlivesRevocationButAReplacementDoesNotInheritAnOldBudget() {
        val old = Long.MIN_VALUE
        val newer = old + (1L shl 32)
        for (mode in 0..2) for (continuity in listOf(old, newer)) {
            val state = LongArray(CapturePolicy.RESTART_WORDS)
            assertEquals(1, CapturePolicy.reserveRestart(state, old, 70))
            val expected = if (mode == CapturePolicy.LIVE && continuity == old) CapturePolicy.DETACH else CapturePolicy.RETIRE
            val unbound = state.clone()
            assertEquals(expected, CapturePolicy.publishRestart(unbound, false, false, old, 0, continuity, mode))
            assertEquals(CapturePolicy.BOUND, CapturePolicy.publishRestart(state, false, true, old, 0, old, CapturePolicy.LIVE))
            // An exact queue remains proof after Stop/forced release, but a new queue
            // or a mismatched release cannot inherit that authority.
            assertEquals(CapturePolicy.BOUND, CapturePolicy.publishRestart(state, true, false, old, 0, continuity, mode))
            assertEquals(expected, CapturePolicy.publishRestart(state.clone(), true, false, old, newer, continuity, mode))
            assertEquals(expected, CapturePolicy.publishRestart(state, false, false, old, 0, continuity, mode))
            assertEquals(if (expected == CapturePolicy.DETACH) 2 else 1, CapturePolicy.reserveRestart(state, old, 80))
        }
    }

    @Test fun restartReservationSurvivesContinuousReplacementUntilTheFourthFailure() {
        val state = LongArray(CapturePolicy.RESTART_WORDS)
        val start = Long.MIN_VALUE
        val epoch = 1L shl 32
        for (attempt in 1..3) {
            assertEquals(attempt, CapturePolicy.reserveRestart(state, epoch, if (attempt == 1) start else 0))
            assertEquals(CapturePolicy.DETACH, CapturePolicy.publishRestart(state, false, false, 0, 0, epoch, CapturePolicy.LIVE))
            assertFalse(CapturePolicy.consumeRestart(state, true, 2, attempt.toLong(), epoch, 0))
            assertEquals(CapturePolicy.BOUND, CapturePolicy.publishRestart(state, false, true,
                epoch, attempt.toLong(), epoch, CapturePolicy.LIVE))
            assertFalse(CapturePolicy.consumeRestart(state, true, 0, attempt.toLong(), epoch, 0))
            assertEquals(start, state[CapturePolicy.RESTART_AT])
        }
        assertEquals(0, CapturePolicy.reserveRestart(state, epoch, Long.MAX_VALUE))
        assertEquals(3L, state[CapturePolicy.RESTART_ATTEMPTS])
        assertEquals(start, state[CapturePolicy.RESTART_AT])
        assertEquals(1, CapturePolicy.reserveRestart(state, 0, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, state[CapturePolicy.RESTART_AT])
        assertFalse(CapturePolicy.consumeRestart(state, true, 2, 3, 0, -1))
    }

    @Test fun stopEvidenceCoversNativeReadUnpoisonedBacklogAndGateTail() {
        repeat(32) { bits ->
            val live = bits and 1 != 0
            val packets = bits and 2 != 0
            val blocked = bits and 4 != 0
            val gate = bits and 8 != 0
            val interrupted = bits and 16 != 0
            assertEquals(live || (packets && !blocked) || (gate && !interrupted),
                CapturePolicy.needsStopEvidence(live, if (packets) 1 else 0, blocked, gate,
                    Long.MIN_VALUE + 1, if (interrupted) Long.MIN_VALUE + 1 else Long.MIN_VALUE))
        }
    }
}

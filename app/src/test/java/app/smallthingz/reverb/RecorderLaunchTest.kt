package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.InputEffect
import app.smallthingz.reverb.CapturePolicy.InputEffect.*
import org.junit.Assert.*
import org.junit.Test

class RecorderLaunchTest {
    private val start = listOf(CREATE, INSTALL, CURRENT, INITIALIZED, PREPARE, CURRENT,
        START, CURRENT, RECORDING, ARM, READY, QUEUE, ACTIVATE)
    private val recover = listOf(SEAL, CURRENT, RELEASE, CURRENT, CREATE, INSTALL,
        INITIALIZED, CURRENT, PREPARE, CURRENT, START, CURRENT, RECORDING, ARM, READY, QUEUE, ACTIVATE)

    private fun checkLaunch(recovery: Boolean, expected: List<InputEffect>, outcome: Int,
        rejectAt: Int = -1) {
        val trace = mutableListOf<InputEffect>()
        val result = CapturePolicy.launchInput(recovery) { code ->
            trace += InputEffect.entries[code]
            trace.lastIndex != rejectAt
        }
        assertEquals(expected, trace)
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

    @Test fun exceptionAtAnyBoundaryReachesTheOriginalCallerBeforeFurtherEffects() {
        for ((recovery, path) in listOf(false to start, true to recover)) {
            for (index in path.indices) {
                val fault = IllegalStateException(path[index].name)
                val trace = mutableListOf<InputEffect>()
                assertSame(fault, assertThrows(IllegalStateException::class.java) {
                    CapturePolicy.launchInput(recovery) {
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
            assertEquals(0, CapturePolicy.restartPublication(true, true, old, continuity, mode))
            val expected = if (mode == CapturePolicy.LIVE && continuity == old) CapturePolicy.DETACH else CapturePolicy.RETIRE
            assertEquals(expected, CapturePolicy.restartPublication(true, false, old, continuity, mode))
            assertEquals(expected, CapturePolicy.restartPublication(false, false, old, continuity, mode))
        }
        assertEquals(1, CapturePolicy.nextRestart(3, false))
        assertEquals(0, CapturePolicy.nextRestart(3, true))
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

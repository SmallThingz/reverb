package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderTransactionTest {
    @Test fun comparesEveryCommandAndPersistenceOutcomeToOriginalOrdering() {
        for (kind in listOf(CapturePolicy.SELECT, CapturePolicy.START, CapturePolicy.STOP, CapturePolicy.HANDOFF)) {
            repeat(128) { bits ->
                val valid = bits and 1 != 0
                val previous = bits and 2 != 0
                val stored = bits and 4 != 0
                val active = bits and 8 != 0
                val committed = bits and 16 != 0
                val reserved = bits and 32 != 0
                val restored = bits and 64 != 0
                val expected = mutableListOf<Int>()
                val destination = kind == CapturePolicy.SELECT || kind == CapturePolicy.HANDOFF
                val start = kind == CapturePolicy.START
                val stop = kind == CapturePolicy.STOP
                val changesIntent = !valid || previous != start || (start && !stored)
                assertEquals(changesIntent, CapturePolicy.intentWrites(valid, previous, start, stored))
                val write = when {
                    destination && valid && !stored && (kind == CapturePolicy.SELECT || !active) -> CapturePolicy.WRITE_SLOT
                    !destination && changesIntent && (start || !valid) -> CapturePolicy.WRITE_BOTH
                    stop && changesIntent -> CapturePolicy.WRITE_ENABLED
                    else -> null
                }
                if (write != null) expected.add(write)
                val failedCommit = write != null && !committed
                if (stop && !failedCommit) expected.add(CapturePolicy.RESERVE_STOP)
                val fails = failedCommit || stop && !reserved
                if (fails) expected.add(CapturePolicy.ROLLBACK)
                val actual = mutableListOf<Int>()
                val result = CapturePolicy.commitIntent(kind, valid, previous, stored, active) { action ->
                    actual.add(action)
                    when (action) {
                        CapturePolicy.ROLLBACK -> restored
                        CapturePolicy.RESERVE_STOP -> reserved
                        else -> committed
                    }
                }
                val case = "kind=$kind bits=$bits"
                assertEquals(case, expected, actual)
                assertEquals(case, !fails && (!destination || valid), result > 0)
                assertEquals(case, fails && !restored, result < 0)
                assertEquals(case, stop && !failedCommit && !reserved && !restored, result == CapturePolicy.RESERVATION_LOST)
                if (!destination) {
                    val actions = mutableListOf<Int>()
                    val plan = CapturePolicy.commitIntent(
                        if (start) CapturePolicy.START_SESSION else CapturePolicy.STOP_SESSION,
                        valid, previous, stored, active,
                    ) { action ->
                        actions.add(action)
                        when (action) {
                            CapturePolicy.ROLLBACK -> restored
                            CapturePolicy.RESERVE_STOP -> reserved
                            else -> committed
                        }
                    }
                    assertEquals(case, expected, actions)
                    if (fails) assertEquals(case, result, plan)
                    val publication = mutableListOf<Int>()
                    CapturePolicy.publishSession(plan) { publication.add(it) }
                    val ordered = buildList {
                        if (fails) return@buildList
                        if (start) {
                            if (changesIntent) add(CapturePolicy.DURABLE)
                            add(CapturePolicy.ACTIVATE)
                            add(CapturePolicy.CLEAR_FAILURE)
                            add(if (changesIntent || !active) CapturePolicy.VERSION_COMMAND else CapturePolicy.READ_COMMAND)
                        } else {
                            add(CapturePolicy.OWN_DRAIN)
                            add(CapturePolicy.DURABLE)
                            if (!valid) add(CapturePolicy.CLEAR_FAILURE)
                            add(CapturePolicy.DISCONTINUE)
                            if (previous) add(CapturePolicy.VERSION_COMMAND)
                        }
                        add(CapturePolicy.ACCEPT_CONTROL)
                        add(CapturePolicy.INGRESS)
                        if (stop) add(CapturePolicy.QUEUE_DRAIN)
                    }
                    assertEquals(case, ordered, publication)
                }
                if (result > 0) {
                    val change = if (destination) !active || (!stored && kind == CapturePolicy.SELECT) else stop || changesIntent
                    assertEquals(case, change, result and CapturePolicy.PUBLISH != 0)
                    assertEquals(case, !valid && stop, result and CapturePolicy.REPAIR != 0)
                    if (!destination) {
                        assertEquals(case, if (start) changesIntent || !active else previous,
                            result and CapturePolicy.VERSION != 0)
                    }
                }
            }
        }
    }

    @Test fun exceptionalCallbackDoesNotInvokeLaterPlatformEffects() {
        val failure = IllegalStateException("platform")
        var effects = 0
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            CapturePolicy.commitIntent(CapturePolicy.STOP_SESSION, true, true, true, true) {
                effects++
                throw failure
            }
        })
        assertEquals(1, effects)
    }
}

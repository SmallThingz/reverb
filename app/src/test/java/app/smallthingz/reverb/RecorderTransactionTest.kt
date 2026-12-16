package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.Mutation
import app.smallthingz.reverb.CapturePolicy.Mutation.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RecorderTransactionTest {
    private data class Witness(val actions: List<Mutation>, val result: Int)

    private fun expected(
        kind: Int, valid: Boolean, previous: Boolean, stored: Boolean, active: Boolean,
        commit: Boolean, reserve: Boolean, restore: Boolean, live: Boolean,
    ): Witness {
        val select = kind == CapturePolicy.SELECT
        val start = kind == CapturePolicy.START
        val stop = kind == CapturePolicy.STOP
        val handoff = kind == CapturePolicy.HANDOFF
        val destination = select || handoff
        if (destination && !valid) return Witness(emptyList(), 0)

        val changesIntent = !valid || previous != start || (start && !stored)
        val changedDestination = !active || (select && !stored)
        val write = when {
            destination && !stored && changedDestination -> WRITE_SLOT
            !destination && changesIntent && (start || !valid) -> WRITE_BOTH
            stop && changesIntent -> WRITE_ENABLED
            else -> null
        }
        val actions = mutableListOf<Mutation>()
        if (write != null) actions.add(write)
        val failedCommit = write != null && !commit
        if (stop && !failedCommit) actions.add(RESERVE_STOP)
        if (failedCommit || (stop && !reserve)) {
            actions.add(ROLLBACK)
            if (!handoff) actions.add(INGRESS)
            return Witness(actions, if (restore) 0 else if (failedCommit) -1 else CapturePolicy.RESERVATION_LOST)
        }

        return when {
            start -> {
                if (changesIntent) actions.add(DURABLE)
                actions.add(ACTIVATE)
                actions.add(CLEAR_FAILURE)
                actions.add(if (changesIntent || !active) VERSION_COMMAND else READ_COMMAND)
                actions.add(ACCEPT_CONTROL)
                actions.add(INGRESS)
                Witness(actions, CapturePolicy.BEGIN_CAPTURE)
            }
            stop -> {
                actions.add(OWN_DRAIN)
                actions.add(DURABLE)
                if (!valid) actions.add(CLEAR_FAILURE)
                actions.add(DISCONTINUE)
                if (previous) actions.add(VERSION_COMMAND)
                actions.add(ACCEPT_CONTROL)
                actions.add(INGRESS)
                actions.add(QUEUE_DRAIN)
                Witness(actions, 1)
            }
            else -> {
                if (changedDestination) {
                    actions.add(if (select) SELECT_SLOT else HANDOFF_SLOT)
                    if (select || live) actions.add(VERSION_COMMAND)
                    if (live) actions.add(MARK_HANDOFF)
                } else if (select) {
                    actions.add(READ_COMMAND)
                }
                if (select) actions.add(ACCEPT_SELECTION)
                if (select || changedDestination) actions.add(INGRESS)
                Witness(actions, when {
                    !changedDestination -> 1
                    live -> CapturePolicy.ADOPT_READER
                    else -> CapturePolicy.REFRESH_TILES
                })
            }
        }
    }

    @Test fun everyLiveCommandAndEffectFailurePreservesOrderingAndReceipt() {
        for (kind in listOf(CapturePolicy.SELECT, CapturePolicy.START, CapturePolicy.STOP, CapturePolicy.HANDOFF)) {
            repeat(256) { bits ->
                val valid = bits and 1 != 0
                val previous = bits and 2 != 0
                val stored = bits and 4 != 0
                val active = bits and 8 != 0
                val commit = bits and 16 != 0
                val reserve = bits and 32 != 0
                val restore = bits and 64 != 0
                val live = bits and 128 != 0
                val want = expected(kind, valid, previous, stored, active, commit, reserve, restore, live)
                val case = "kind=$kind bits=$bits"
                val actual = mutableListOf<Mutation>()
                val result = CapturePolicy.transition(kind, valid, previous, stored, active) { code ->
                    val op = Mutation.entries[code]
                    actual.add(op)
                    when (op) {
                        WRITE_SLOT, WRITE_ENABLED, WRITE_BOTH -> commit
                        RESERVE_STOP -> reserve
                        ROLLBACK -> restore
                        SELECT_SLOT, HANDOFF_SLOT -> live
                        else -> true
                    }
                }
                val start = kind == CapturePolicy.START
                val changesIntent = !valid || previous != start || (start && !stored)
                assertEquals(case, changesIntent, CapturePolicy.intentWrites(valid, previous, start, stored))
                assertEquals(case, want.actions, actual)
                assertEquals(case, want.result, result)
            }
        }
    }

    @Test fun exceptionalCallbacksPreserveIdentityAndStopBeforeAnyLaterEffect() {
        for (kind in listOf(CapturePolicy.SELECT, CapturePolicy.START, CapturePolicy.STOP, CapturePolicy.HANDOFF)) {
            for ((commit, reserve) in listOf(true to true, true to false, false to false)) {
                val want = expected(kind, true, true, false, false, commit, reserve, restore = true, live = true)
                for (index in want.actions.indices) {
                    val failure = IllegalStateException(want.actions[index].name)
                    val seen = mutableListOf<Mutation>()
                    assertSame(failure, assertThrows(IllegalStateException::class.java) {
                        CapturePolicy.transition(kind, true, true, false, false) { code ->
                            val op = Mutation.entries[code]
                            seen.add(op)
                            if (seen.lastIndex == index) throw failure
                            when (op) {
                                WRITE_SLOT, WRITE_ENABLED, WRITE_BOTH -> commit
                                RESERVE_STOP -> reserve
                                else -> true
                            }
                        }
                    })
                    assertEquals(want.actions.take(index + 1), seen)
                }
            }
        }
    }
}

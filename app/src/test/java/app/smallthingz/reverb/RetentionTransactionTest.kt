package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Shrink
import app.smallthingz.reverb.CaptureWriter.Truncate
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RetentionTransactionTest {
    @Test fun forceAndPinOrderingOnLoopingHandoffs() {
        fun trace(cut: Long, deferred: Boolean, result: Int, vararg plan: Triple<Shrink, Long, Long>) {
            val failure = IOException("injected scheduler error")
            var i = 0
            fun run(fault: Int) = CaptureWriter.shrink(CaptureWriter.LOOPING, 16, cut, deferred, true, null) { step, arg ->
                val (expected, value, reply) = plan[i++]
                assertEquals(expected, Shrink.entries[step.toInt()])
                assertEquals(value, arg)
                if (i == fault) throw failure
                reply
            }
            assertEquals(result, run(-1))
            assertEquals(plan.size, i)
            for (at in 1..plan.size) {
                i = 0
                assertSame(failure, runCatching { run(at) }.exceptionOrNull())
                assertEquals(at, i)
            }
        }
        fun io(step: Shrink, reply: Long = 1L, arg: Long = 0L) = Triple(step, arg, reply)
        trace(4, true, 1, io(Shrink.ACTIVE_SYNC), io(Shrink.PENDING), io(Shrink.PIN),
            io(Shrink.PIN), io(Shrink.MARK, arg = 1))
        trace(4, false, 0, io(Shrink.ACTIVE_SYNC), io(Shrink.PENDING, 0), io(Shrink.FORCE_ACTIVE),
            io(Shrink.MARK), io(Shrink.PIN, 0), io(Shrink.SHORTEN, arg = 4), io(Shrink.NEXT, -1),
            io(Shrink.MARK, arg = 1))
        trace(-2, false, 0, io(Shrink.ACTIVE_SYNC), io(Shrink.PENDING), io(Shrink.PIN),
            io(Shrink.FORCE_ACTIVE), io(Shrink.MARK), io(Shrink.RETIRE), io(Shrink.NEXT, 0), io(Shrink.MARK))
        trace(-2, true, 0, io(Shrink.ACTIVE_SYNC, 0), io(Shrink.RETIRE, arg = 1))
    }

    @Test fun oneShotScansBoundedTilesAndPinsCutoffBeforeRemovingSuccessors() {
        val tile = LongArray(198)
        var visited = 0
        val noIo = arrayListOf<Shrink>()
        val result = CaptureWriter.shrink(CaptureWriter.SIZE, 196L, 0L, false, false, tile) { code, arg ->
            val step = Shrink.entries[code.toInt()]
            noIo += step
            when (step) {
                Shrink.COUNT -> 52L
                Shrink.TILE -> {
                    repeat(arg.toInt()) { row ->
                        val p = 6 + 4 * row
                        tile[p] = 4L + (if (row + visited == 49) 4L else 0L)
                        tile[p + 1] = tile[p] / 2L
                        tile[p + 2] = 8_000
                        tile[p + 3] = 2
                    }
                    visited += arg.toInt()
                    0L
                }
                Shrink.PREPARE -> {
                    // All earlier 49 records consume 196 bytes, so the wide row
                    // plus the two successors go; no partial access is needed.
                    assertEquals(3L shl 32, arg)
                    0L
                }
                Shrink.RETIRE, Shrink.REFRESH_TAIL, Shrink.EXCEEDS, Shrink.MARK -> 0L
                else -> error("Unexpected $step")
            }
        }
        assertEquals(0, result)
        assertEquals(52, visited)
        assertEquals(listOf(Shrink.COUNT, Shrink.TILE, Shrink.TILE, Shrink.PREPARE,
            Shrink.RETIRE, Shrink.RETIRE, Shrink.RETIRE, Shrink.REFRESH_TAIL, Shrink.EXCEEDS, Shrink.MARK), noIo)
        noIo.clear()
        val blocked = CaptureWriter.shrink(CaptureWriter.SIZE, 2L, 0L, true, false, tile) { code, arg ->
            val step = Shrink.entries[code.toInt()]
            noIo += step
            when (step) {
                Shrink.COUNT -> { tile[0] = 8L; 1L }
                Shrink.TILE -> { tile[6] = 8; tile[7] = 4; tile[8] = 8_000; tile[9] = 2; 0L }
                Shrink.PREPARE -> { assertEquals(2L, arg); 0L }
                Shrink.PIN -> 1L
                Shrink.MARK -> { assertEquals(1L, arg); 0L }
                else -> error("Blocked cutoff ran $step")
            }
        }
        assertEquals(1, blocked)
        assertEquals(listOf(Shrink.COUNT, Shrink.TILE, Shrink.PREPARE, Shrink.PIN, Shrink.MARK), noIo)
    }

    @Test fun truncationDurabilityAndMoveSideProofStopOnEveryFailure() {
        fun step(op: Truncate, arg: Long = 0L, reply: Long = 1L) = Triple(op, arg, reply)
        val failure = IOException("injected truncation error")
        fun trace(offset: Long, keep: Long, success: Boolean, vararg plan: Triple<Truncate, Long, Long>) {
            var cursor = 0
            fun run(fault: Int) = CaptureWriter.truncate(16L, offset, keep, 2, 10, 700L) { op, arg ->
                val (expected, value, reply) = plan[cursor++]
                assertEquals(expected, Truncate.entries[op.toInt()])
                assertEquals(value, arg)
                if (cursor == fault) throw failure
                reply
            }
            assertEquals(success, run(-1))
            assertEquals(plan.size, cursor)
            for (at in 1..plan.size) {
                cursor = 0
                assertSame(failure, runCatching { run(at) }.exceptionOrNull())
                assertEquals(at, cursor)
            }
        }
        val pin = arrayOf(step(Truncate.PIN_AND_DISARM), step(Truncate.REQUIRE_UNREFERENCED))
        val tailCut = arrayOf(*pin, step(Truncate.FINALIZE), step(Truncate.MARKERS),
            step(Truncate.PREPARE, 700L), step(Truncate.OPEN), step(Truncate.COPY, 10L), step(Truncate.SEAL, 3L),
            step(Truncate.CLOSE), step(Truncate.READ_REPLACEMENT))
        val headCut = arrayOf(*pin, step(Truncate.FINALIZE), step(Truncate.PREPARE, 1_200L),
            step(Truncate.OPEN), step(Truncate.COPY), step(Truncate.SEAL, 3L), step(Truncate.CLOSE),
            step(Truncate.READ_REPLACEMENT))
        val moved = arrayOf(step(Truncate.INSTALL), step(Truncate.FORCE))
        val failedMove = arrayOf(step(Truncate.MOVE, reply = 0), step(Truncate.READ_TARGET))
        trace(1L, 6L, false, *pin, step(Truncate.INVALID_SPAN))
        trace(0L, 6L, true, *tailCut, step(Truncate.MOVE), *moved)
        trace(10L, 6L, true, *headCut, step(Truncate.MOVE), *moved, step(Truncate.RESTORE))
        trace(0L, 6L, true, *tailCut, *failedMove, step(Truncate.MATCHES, 1L), *moved)
        trace(0L, 6L, false, *tailCut, *failedMove, step(Truncate.MATCHES, 1L, 0L),
            step(Truncate.MATCHES, 0L), step(Truncate.ORIGINAL))
        trace(0L, 6L, false, *tailCut, *failedMove, step(Truncate.MATCHES, 1L, 0L),
            step(Truncate.MATCHES, 0L, 0L), step(Truncate.UNCERTAIN))
    }
}

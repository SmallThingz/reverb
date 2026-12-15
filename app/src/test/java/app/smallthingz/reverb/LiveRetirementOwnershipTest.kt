package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.LiveRetirement
import app.smallthingz.reverb.CaptureWriter.LiveRetirement.*
import app.smallthingz.reverb.CaptureWriter.RetireLive
import app.smallthingz.reverb.CaptureWriter.RetireLive.*
import app.smallthingz.reverb.CaptureWriter.RetryMarker
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class LiveRetirementOwnershipTest {
    @Test fun headTailAndBarrierFailureRetainTheCorrectOwner() {
        val failure = IOException("injected retirement failure")
        fun run(kind: LiveRetirement, outcome: Int, vararg expected: Pair<RetireLive, Long>) {
            var cursor = 0
            fun step(fault: Int) = CaptureWriter.retireLive(kind.ordinal) { op, _ ->
                val (event, reply) = expected[cursor++]
                assertEquals(event, RetireLive.entries[op.toInt()])
                if (cursor == fault) throw failure
                reply
            }
            assertEquals(outcome, step(0))
            assertEquals(expected.size, cursor)
            for (at in 1..expected.size) {
                cursor = 0
                assertSame(failure, assertThrows(IOException::class.java) { step(at) })
                assertEquals(at, cursor)
            }
        }
        fun op(step: RetireLive, result: Long = 1) = step to result
        val head = arrayOf(op(HAS_ACTIVE_PAYLOAD), op(SEAL), op(MARKER), op(CLOSE), op(REMOVE), op(PENDING))
        val tail = arrayOf(op(TAIL), op(VERIFY), op(MARKER), op(CLOSE))
        run(CLEAR_HEAD, 1, *head, op(CLEAR_BARRIER), op(HAS_LEASE, 0), op(DELETE), op(REPORT))
        run(CLEAR_HEAD, 1, *head, op(CLEAR_BARRIER), op(HAS_LEASE), op(REMEMBER), op(REPORT))
        run(TRIM_HEAD, 1, op(VERIFY), op(HAS_ACTIVE_PAYLOAD, 0), op(MARKER, 0), op(CLOSE),
            op(REMOVE), op(PENDING), op(KEEP_BARRIER), op(REMEMBER), op(REPORT))
        run(TRIM_TAIL, 0, op(TAIL, 0))
        run(TRIM_TAIL, 0, *tail, op(REMOVE, 0), op(ROLLBACK), op(CLOSE_FAILURE))
        run(TRIM_TAIL, -1, *tail, op(REMOVE, 0), op(ROLLBACK, 0), op(ROLLBACK_FAILED))
        run(TRIM_TAIL, 1, *tail, op(REMOVE), op(PENDING), op(CLEAR_BARRIER),
            op(HAS_LEASE, 0), op(DELETE), op(REPORT))
    }

    @Test fun boundedUnsignedReplaySkipsWorkerOwnedMarkersAndStopsBeforeAnyLaterBarrier() {
        val failure = IOException("injected marker barrier failure")
        val ids = IntArray(132) { it - 66 }
        val events = ArrayList<Pair<RetryMarker, Long>>()
        fun retry(skip: Boolean, at: Int, invalidAt: Int = 0) = CaptureWriter.retryMarkers(ids, 130, skip) { op, arg ->
            val effect = RetryMarker.entries[op.toInt()]
            events += effect to arg
            if (events.size == at) throw failure
            when (effect) {
                RetryMarker.WORKER_OWNED -> if (arg and 1L == 0L) 1L else 0L
                RetryMarker.REMOVE -> if (events.size == invalidAt) 0L else 1L
            }
        }

        assertTrue(retry(true, 0))
        val required = ids.take(130).map { it.toUInt().toLong() }
        assertEquals(required, events.filter { it.first == RetryMarker.WORKER_OWNED }.map { it.second })
        assertEquals(required.filter { it and 1L != 0L }, events.filter { it.first == RetryMarker.REMOVE }.map { it.second })
        val expected = events.toList()
        for (at in expected.indices) {
            events.clear()
            assertSame(failure, assertThrows(IOException::class.java) { retry(true, at + 1) })
            assertEquals(expected.take(at + 1), events)
        }
        events.clear()
        assertFalse(retry(false, 0, invalidAt = 66))
        assertEquals(required.take(66).map { RetryMarker.REMOVE to it }, events)
        assertTrue(CaptureWriter.retryMarkers(ids, 0, true) { _, _ -> error("empty pass") })
        assertFalse(CaptureWriter.retryMarkers(ids, ids.size + 1, false) { _, _ -> error("invalid count") })
    }
}

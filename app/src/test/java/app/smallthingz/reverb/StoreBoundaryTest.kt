package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Boundary
import app.smallthingz.reverb.CaptureWriter.Effect
import app.smallthingz.reverb.CaptureWriter.Effect.*
import app.smallthingz.reverb.CaptureWriter.Partial
import app.smallthingz.reverb.CaptureWriter.Partial.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class StoreBoundaryTest {
    @Test fun failedWriteSettlesOnlyWholeFramesOnTheObservedDescriptor() {
        for (frame in intArrayOf(1, 2, 4, 8)) for (actual in -1..17) {
            val calls = mutableListOf<Pair<Partial, Long>>()
            val start = 4256L
            val complete = (actual.coerceAtLeast(0) / frame * frame).toLong()
            val end = start + complete
            val accepted = CaptureWriter.partial(start, 16, frame) { index, value ->
                val step = Partial.entries[index.toInt()]
                calls += step to value
                when (step) {
                    OBSERVE -> start + actual
                    LENGTH, POSITION -> end
                    else -> 0L
                }
            }
            val expected = mutableListOf(OBSERVE to 0L)
            if (actual in 0..16) {
                if (complete > 0L) expected += COMMIT to complete
                if (start + actual != end) expected += PRESERVE to end
                expected += RESTORE to end
                expected += LENGTH to 0L
                expected += POSITION to 0L
            }
            assertEquals(if (actual in 0..16) 1 else 0, accepted)
            assertEquals(expected, calls)
        }
    }

    @Test fun failedPreservationCannotTruncateAndBothRestoreChecksAreMandatory() {
        val failure = IOException("torn frame preservation failed")
        val trace = mutableListOf<Partial>()
        assertSame(failure, runCatching {
            CaptureWriter.partial(128, 8, 2) { command, _ ->
                val step = Partial.entries[command.toInt()]
                trace += step
                if (step == PRESERVE) throw failure
                133L
            }
        }.exceptionOrNull())
        assertEquals(listOf(OBSERVE, COMMIT, PRESERVE), trace)
        for (fault in listOf(LENGTH, POSITION)) {
            trace.clear()
            assertEquals(-1, CaptureWriter.partial(128, 8, 2) { command, _ ->
                val step = Partial.entries[command.toInt()]
                trace += step
                if (step == fault) 129L else 132L
            })
            assertEquals(listOf(OBSERVE, COMMIT, RESTORE, LENGTH, POSITION), trace)
        }
    }

    @Test fun slotMatchesReleasedWriterIncludingGenerationWrap() {
        for (previous in listOf(0L, 1L, 2L, 7L, Long.MAX_VALUE - 1, Long.MAX_VALUE)) {
            val next = if (previous == Long.MAX_VALUE) 1L else previous + 1
            val old = ByteArray(40)
            val advanced = ByteArray(40) { -1 }
            val offset = CaptureWriter.encodeChunkSlot(old, next, 2, -71, 1024, 512)
            assertEquals(offset, CaptureWriter.advanceSlot(advanced, previous, 2, -71, 1024, 512))
            assertArrayEquals(old, advanced)
        }
        val short = ByteArray(39) { 42 }
        assertEquals(-1, CaptureWriter.advanceSlot(short, 31, 2, -71, 1024, 512))
        assertTrue(short.all { it.toInt() == 42 })
    }

    @Test fun configurationReplacesBothGrantBoundsAndNeverClearsDisabledHistory() {
        for (mode in 0..3) for (channels in 0..3) for (width in intArrayOf(1, 2, 4)) {
            for (limit in listOf(-1L, 0L, 3L, 4097L, 86400L, Long.MAX_VALUE)) {
                val valid = channels in 1..2
                val rate = if (valid) 48000 else 0
                val stride = if (valid) width * channels else 0
                val positive = limit.coerceAtLeast(0L)
                val normalized = when {
                    mode and 1 != 0 -> positive
                    stride == 0 -> 0L
                    else -> positive - positive % stride
                }
                assertEquals(normalized, CaptureWriter.limit(mode, limit, stride))
                val grant = CaptureWriter.grant(mode or CaptureWriter.PROBE_BOUND, normalized, rate, stride)
                val events = mutableListOf<Pair<Effect, Long>>()
                assertEquals(0, CaptureWriter.boundary(Boundary.CONFIGURE.ordinal, mode, limit, 48000,
                    channels, width, true) { code, value ->
                    events += Effect.entries[code.toInt()] to value
                    0L
                })
                assertEquals(CHANGED to if (valid) ((48000L shl 32) or channels.toLong()) else 0L, events.first())
                assertTrue(APPLY to normalized in events)
                assertTrue(GRANT to grant in events)
                if (grant < 0L) assertTrue(INTERIOR to
                    CaptureWriter.grant(mode or CaptureWriter.INTERIOR, normalized, rate, stride) in events)
                assertEquals(if (normalized == 0L) CLEAR_PENDING else MARK_PENDING, events.last().first)
                assertFalse(events.any { it.first == REMOVE_FIRST || it.first == INDEX })
            }
        }
    }

    private fun trace(op: Boundary, flags: Int = 0, vararg events: Pair<Effect, Int>): Int {
        var i = 0
        val result = CaptureWriter.boundary(op.ordinal, flags, 100L, 8000, 1, 2, true) { code, _ ->
            val (step, response) = events[i++]
            assertEquals(step, Effect.entries[code.toInt()])
            response.toLong()
        }
        assertEquals(events.size, i)
        return result
    }

    @Test fun checkpointAndTerminalCloseCannotReorderEffects() {
        val barriers = arrayOf(ACTIVE_HEADER to 0, RETRY_RECORDS to 0, RETRY_MARKERS to 0, INDEX to 0)
        trace(Boundary.CHECKPOINT, 0, *barriers)
        trace(Boundary.CLOSE, 0, PRESERVATION to 0, LOADED to 1, *barriers, CLOSE_ACCESS to 0, CLOSED to 0)
        trace(Boundary.CLOSE, 0, PRESERVATION to 0, LOADED to 0, CLOSED to 0)
        trace(Boundary.CLOSE, CaptureWriter.TERMINAL, CLOSE_ACCESS to 0, CLOSED to 0)
        val error = IOException("header sync")
        val calls = mutableListOf<Effect>()
        assertSame(error, runCatching {
            CaptureWriter.boundary(Boundary.CHECKPOINT.ordinal, 0, 0, 0, 0, 0, false) { code, _ ->
                calls += Effect.entries[code.toInt()]
                throw error
            }
        }.exceptionOrNull())
        assertEquals(listOf(ACTIVE_HEADER), calls)
    }

    @Test fun oneMaintenanceUnitOrOneClearCannotClaimANewerOwner() {
        assertEquals(3, trace(Boundary.MAINTAIN, 0, ELIGIBLE to 1, NEEDS_MORE to 1))
        assertEquals(4, trace(Boundary.MAINTAIN, 0, ELIGIBLE to 0, NEEDS_MORE to 0))
        assertEquals(14, trace(Boundary.MAINTAIN, 2, ELIGIBLE to -1, NEEDS_MORE to 1, LOOP_STEP to 1,
            NEEDS_MORE to 1, MARK_PENDING to 0))
        assertEquals(1, trace(Boundary.MAINTAIN, 0, ELIGIBLE to -1, NEEDS_MORE to 1, SINGLE_STEP to 0,
            NEEDS_MORE to 0, CLEAR_PENDING to 0, INDEX to 0))
        assertEquals(0, trace(Boundary.CLEAR_ONE, 0, EMPTY to 0, REMOVE_FIRST to 0, EMPTY to 0))
        assertEquals(2, trace(Boundary.CLEAR_ONE, 0, EMPTY to 1, CLEAR_PENDING to 0, FINISH_CLEAR to 0))
        assertEquals(1, trace(Boundary.CLEAR_ONE, 0, EMPTY to 0, REMOVE_FIRST to 0, EMPTY to 1,
            CLEAR_PENDING to 0, FINISH_CLEAR to 0, INDEX to 0))
    }
}

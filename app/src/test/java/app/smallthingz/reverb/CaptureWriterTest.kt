package app.smallthingz.reverb

import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test

class CaptureWriterTest {
    @Test fun onlyLoopingCanAdmitInnerWritesWithoutConsultingTheLiveBudget() {
        for (mode in listOf(CaptureWriter.SIZE, CaptureWriter.TIME)) {
            assertEquals(0L, CaptureWriter.grant(mode, 0L, 48000, 4))
            assertEquals(-1L, CaptureWriter.grant(mode, 1L, 48000, 4))
            for (rate in listOf(44100, 48000, 96000)) for (frame in listOf(2, 4, 6, 8)) {
                val loop = mode or CaptureWriter.LOOPING
                val cap = CaptureWriter.grant(loop, 65536, rate, frame)
                assertTrue(cap > 2 * frame)
                assertEquals(0L, cap % frame)
                fun plan(payload: Long) = CaptureWriter.plan(frame, loop, 65536,
                    Long.MAX_VALUE, Double.POSITIVE_INFINITY, rate, frame, payload)
                assertEquals(frame, plan(cap - 2 * frame))
                assertEquals(frame.inv(), plan(cap - frame))
                assertEquals(0.inv(), plan(cap))
            }
        }
    }

    @Test fun nativeTimeBudgetPreservesTheOriginalFractionalFrameTolerance() {
        for (rate in listOf(7350, 8000, 44100, 48000, 96000)) {
            for (frame in listOf(1, 2, 4, 8)) {
                for (limit in listOf(1L, 60L, 86400L, Long.MAX_VALUE)) {
                    val target = limit.toDouble() * rate
                    for (used in listOf(0.0, 1.0 / rate, (target - 1) / rate, (target - 0.5) / rate,
                        Math.nextUp(limit.toDouble()), Double.NaN, Double.POSITIVE_INFINITY)) {
                        val consumed = used.coerceAtLeast(0.0) * rate
                        val tolerance = minOf(0.25, 8 * (Math.ulp(target) + Math.ulp(consumed)))
                        val count = floor((target - consumed + tolerance).coerceAtLeast(0.0)).toLong()
                        val available = if (count > Long.MAX_VALUE / frame) Long.MAX_VALUE else count * frame
                        assertEquals(available - available % frame,
                            oneShotWritableBytes(RetentionMode.TIME, limit, 0, used, rate, frame))
                        assertEquals(minOf(1000L, count) * frame,
                            oneShotRetainedChunkBytesForTime(limit, used, 1000, rate, frame))
                    }
                }
            }
        }
    }

    @Test fun planDistinguishesStopFromZeroByteRolloverAndPartialRecovery() {
        fun plan(used: Long, payload: Long, mode: Int = CaptureWriter.SIZE) =
            CaptureWriter.plan(24, mode, 256, used, 0.0, 44100, 4, payload)

        assertEquals(0, plan(256, 16)) // Full one-shot: no further file mutation.
        assertEquals(0.inv(), plan(32, 16)) // Seal a preexisting full chunk before retrying.
        assertEquals(16.inv(), plan(0, 0))
        assertEquals(12.inv(), plan(4, 4))
        assertEquals(4, plan(252, 4))
        assertEquals(12.inv(), plan(256, 4, CaptureWriter.LOOPING))
        assertEquals(4, CaptureWriter.prefix(0, 7, 16, 4))
        assertEquals(-1, CaptureWriter.prefix(8, 7, 16, 4))
        assertEquals(-1, CaptureWriter.prefix(0, 17, 16, 4))
    }
}

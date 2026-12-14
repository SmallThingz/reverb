package app.smallthingz.reverb

import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test

class CaptureWriterTest {
    @Test fun oneShotInteriorHasCapacityForTheWholeChunkEvenAtTheLastGrantedTotal() {
        for (mode in 0..1) for (rate in listOf(1, 7350, 44100, 96000, Int.MAX_VALUE)) {
            for (frame in listOf(1, 2, 4, 6, 8)) for (limit in listOf(0L, 1L, 60L, 86400L,
                1L shl 24, (1L shl 53) + 1, Long.MAX_VALUE)) {
                val grant = CaptureWriter.grant(mode or CaptureWriter.INTERIOR, limit, rate, frame)
                if (grant <= 0) continue
                val cap = grant and 0x1fffff
                val bound = grant ushr 21
                assertEquals(CaptureWriter.grant(mode or CaptureWriter.LOOPING, limit, rate, frame), cap)
                assertTrue(bound > 0 && cap > 0)
                val seconds = Math.nextDown(bound.toDouble())
                assertTrue(CaptureWriter.available(mode, limit, bound - 1, seconds, rate, frame) >= cap)
                fun plan(bytes: Int) = CaptureWriter.plan(bytes, mode, limit, bound - 1, seconds, rate, frame, 0)
                if (cap > frame) assertEquals(cap.toInt() - frame, plan(cap.toInt() - frame))
                assertEquals(cap.toInt().inv(), plan(cap.toInt()))
            }
            assertTrue(CaptureWriter.grant(mode or CaptureWriter.INTERIOR, 86400, rate, 2) > 0)
        }
    }

    @Test fun probeWireKeepsLegacyCallersAndSignedWriteArithmeticSafe() {
        for (rate in listOf(1, 44100, 48000, 96000, Int.MAX_VALUE)) {
            for (frame in listOf(1, 2, 4, 6, 8)) {
                for (limit in listOf(1L, 2L, 65535L, 86400L, 1L shl 53, (1L shl 53) + 1, Long.MAX_VALUE)) {
                    fun probe(mode: Int): Long {
                        fun grant(flags: Int) = CaptureWriter.grant(mode or flags, limit, rate, frame)
                        assertEquals(-1L, grant(0))
                        assertEquals(grant(CaptureWriter.LOOPING),
                            grant(CaptureWriter.LOOPING or CaptureWriter.PROBE_BOUND))
                        val encoded = grant(CaptureWriter.PROBE_BOUND)
                        assertTrue(encoded < 0L && encoded - Int.MAX_VALUE < 0L)
                        return encoded.inv()
                    }
                    val bytes = probe(CaptureWriter.SIZE)
                    assertEquals((limit - frame + 1).coerceIn(0L, Long.MAX_VALUE - Int.MAX_VALUE), bytes)
                    if (bytes > 0L) assertTrue(CaptureWriter.available(
                        CaptureWriter.SIZE, limit, bytes - 1, 0.0, rate, frame) >= frame)
                    val seconds = probe(CaptureWriter.TIME)
                    assertTrue(seconds in 0L until limit)
                    if (limit == 86400L) assertEquals(limit - 1, seconds)
                    if (seconds > 0L) assertTrue(CaptureWriter.available(
                        CaptureWriter.TIME, limit, 0, Math.nextDown(seconds.toDouble()), rate, frame) >= frame)
                }
            }
        }
    }

    @Test fun negativeProbeCannotWrapIntoWriteAuthorityOrSurviveAResize() {
        withTestDirectory("build/tmp/capture-probe", "store-") { root ->
            PersistentAudioChunkStore(root, overwriteOldest = false).use { store ->
                val pcm = ByteArray(1024 * 1024 + 32)
                store.configure(RetentionMode.SIZE, Long.MAX_VALUE, 48000, 1, PcmSampleFormat.PCM_8)
                assertFalse(store.isFull())
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                assertEquals(2, checkNotNull(store.peekSnapshot()).chunkCount)
                store.configure(RetentionMode.SIZE, pcm.size.toLong(), 48000, 1, PcmSampleFormat.PCM_8)
                assertTrue(store.isFull())
                assertEquals(0, store.append(pcm, 0, 4))
                store.configure(RetentionMode.TIME, 24, 44100, 1, PcmSampleFormat.PCM_16)
                assertFalse(store.isFull())
                val left = CaptureWriter.available(CaptureWriter.TIME, 24, pcm.size.toLong(),
                    store.durationSeconds(), 44100, 2).toInt()
                assertEquals(left - 2, store.append(pcm, 0, left - 2))
                assertFalse(store.isFull())
                assertEquals(2, store.append(pcm, 0, 4))
                assertTrue(store.isFull())
            }
        }
    }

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

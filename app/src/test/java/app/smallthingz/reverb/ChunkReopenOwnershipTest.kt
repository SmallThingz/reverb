package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Reopen
import app.smallthingz.reverb.CaptureWriter.Reopen.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class ChunkReopenOwnershipTest {
    @Test fun detachedProjectionPreservesOldSlotGeometryAndAdmissionAcrossFormats() {
        val fields = LongArray(7)
        for (format in 0..4) for (channels in listOf(-1, 0, 1, 2, 3, 257)) {
            for (rate in listOf(-1, 0, 8000, Int.MAX_VALUE)) for (finalized in listOf(false, true)) {
                for (actual in listOf(0L, 7L, 8L, 9L, 16L, 1_048_577L)) {
                    val firstState = if (finalized) 2 else 1
                    val raw = ByteArray(128)
                    val created = Long.MIN_VALUE + 71
                    val id = 0xfedcba98.toInt()
                    val checksum = 0xff7f5523.toInt()
                    val frame = channels * (1 shl (format - 1).coerceAtLeast(0))
                    val samples = if (frame > 0 && frame <= 8) 8L / frame else 0L
                    assertTrue(CaptureWriter.encodeChunkHeader(raw, id, created, rate, channels, format, true,
                        firstState, checksum, 8L, samples))
                    val offset = CaptureWriter.checkpoint(raw)
                    assertEquals(48, offset)
                    val status = CaptureWriter.chunkFacts(raw, 128L + actual, fields)
                    if (format !in 1..3) {
                        assertEquals(0, status)
                        continue
                    }
                    assertEquals(1, status)
                    assertEquals(1L, fields[0])
                    assertEquals(created, fields[1])
                    assertEquals(8L, fields[2])
                    assertEquals(samples, fields[3])
                    assertEquals(id, fields[4].toInt())
                    assertEquals(checksum, (fields[4] ushr 32).toInt())
                    assertEquals(rate, fields[5].toInt())
                    assertEquals(channels, (fields[5] ushr 32).toInt())
                    assertEquals(format, fields[6].toInt())
                    val flags = (fields[6] ushr 32).toInt()
                    assertEquals(firstState or 4, flags and 7)
                    val expected = if (rate > 0 && channels in 1..2)
                        CaptureWriter.recover(actual, frame, finalized, 8L, samples) else 0L
                    assertEquals(expected, if (flags and 8 != 0) -1L else (flags ushr 4).toLong())
                }
            }
        }

        val raw = ByteArray(128)
        assertTrue(CaptureWriter.encodeChunkHeader(raw, 123, 4, 8_000, 1, 2, true, 2, 88, 8, 4))
        val slot = ByteArray(40)
        assertEquals(88, CaptureWriter.encodeChunkSlot(slot, 6, 1, 181, 4, 2))
        System.arraycopy(slot, 0, raw, 88, slot.size)
        // Newer ACTIVE slot remains authoritative; never pick FINALIZED just
        // because its old CRC would make the corrupt current prefix fit.
        assertEquals(1, CaptureWriter.chunkFacts(raw, 133, fields))
        assertEquals(6L, fields[0])
        assertEquals(1L or 4L or (4L shl 4), fields[6] ushr 32)
        raw[88 + 32] = (raw[88 + 32].toInt() xor 1).toByte()
        assertEquals(1, CaptureWriter.chunkFacts(raw, 133, fields))
        assertEquals(1L, fields[0])
        assertEquals(2L or 4L, fields[6] ushr 32)

        // Preserve the old version's noncanonical continuation behavior:
        // CRC-correct flag 257 must not be coerced to canonical true.
        val bytes = ByteBuffer.wrap(raw).order(LITTLE_ENDIAN)
        bytes.putInt(36, 257)
        bytes.putInt(40, CRC32().apply { update(raw, 0, 40) }.value.toInt())
        assertEquals(1, CaptureWriter.chunkFacts(raw, 136, fields))
        assertEquals(2L or (8L shl 4), fields[6] ushr 32)
    }

    @Test fun checkpointBeforeMutationThenForensicsProofAndFreshSeal() {
        fun effect(step: Reopen, arg: Long = 0, reply: Long = 1) = Triple(step, arg, reply)
        val failure = IOException("injected physical effects fault")
        fun run(actual: Long, aligned: Long, durable: Long, result: Int, vararg effects: Triple<Reopen, Long, Long>) {
            var cursor = 0
            fun call(stop: Int) = CaptureWriter.reopenActive(actual, aligned, durable, -71) { step, arg ->
                val (expected, value, reply) = effects[cursor++]
                assertEquals(expected, Reopen.entries[step.toInt()])
                assertEquals(value, arg)
                if (cursor == stop) throw failure
                reply
            }
            assertEquals(result, call(-1))
            assertEquals(effects.size, cursor)
            for (stop in 1..effects.size) {
                cursor = 0
                assertSame(failure, assertThrows(IOException::class.java) { call(stop) })
                assertEquals(stop, cursor)
            }
        }
        run(1, 0, 0, 0)
        run(8, -1, 12, 0, effect(PIN))
        run(1024, 1024, 256, 0, effect(PIN), effect(SCRATCH, 1024), effect(CHECKSUM, 256, -70))
        run(9, 8, 4, 1, effect(PIN), effect(SCRATCH, 8), effect(CHECKSUM, 4, -71),
            effect(ACCESS), effect(PRESERVE, 136), effect(LENGTH, 136), effect(CLOSE),
            effect(CHECKSUM, 8, -99), effect(SEAL, -99))
        run(65540, 65540, 0, 1, effect(PIN), effect(SCRATCH, 65536),
            effect(ACCESS), effect(LENGTH, 65668), effect(CLOSE), effect(CHECKSUM, 65540, -99), effect(SEAL, -99))
        run(7, 8, 4, -1)
        run(7, 6, 8, -1)
    }
}

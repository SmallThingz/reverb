package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureCheckpointTest {
    private fun header(): ByteBuffer = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(0, 0x52564348).putInt(4, 2).putInt(12, 128)
        putInt(24, 8000).putInt(28, 1).putInt(32, 2)
        putLong(48, 1).putInt(56, 1)
        putLong(88, 2).putInt(96, 2).putLong(104, 8).putLong(112, 4)
        checksums()
    }

    private fun ByteBuffer.checksums() {
        fun update(offset: Int, length: Int) {
            val crc = CRC32().apply { update(array(), offset, length) }
            putInt(offset + length, crc.value.toInt())
        }
        update(0, 40)
        update(48, 32)
        update(88, 32)
    }

    @Test fun everySingleBitFlipRespectsCrcBoundariesAndReservedBytes() {
        val bytes = header().array()
        for (size in 0..127) assertEquals(0, CaptureWriter.checkpoint(bytes.copyOf(size)))
        assertEquals(88, CaptureWriter.checkpoint(bytes))
        for (i in bytes.indices) for (bit in 0..7) {
            val changed = bytes.copyOf()
            changed[i] = (bytes[i].toInt() xor (1 shl bit)).toByte()
            val expected = when (i) {
                in 0..43 -> 0
                in 88..123 -> 48
                else -> 88
            }
            assertEquals("byte $i bit $bit", expected, CaptureWriter.checkpoint(changed))
        }
    }

    @Test fun validCrcDoesNotOverrideGenerationStateOrSignChecks() {
        fun select(edit: ByteBuffer.() -> Unit) =
            CaptureWriter.checkpoint(header().apply(edit).apply { checksums() }.array())
        assertEquals(0, select { putInt(4, 1) })
        assertEquals(48, select { putLong(88, 1) }) // Old reader prefers A on ties.
        assertEquals(48, select { putInt(96, 3) })
        assertEquals(48, select { putLong(104, -1) })
        assertEquals(48, select { putLong(112, Long.MIN_VALUE) })
        assertEquals(88, select { putLong(88, Long.MAX_VALUE) })
        assertEquals(0, select { putLong(48, 0).putLong(88, -1) })
    }

    @Test fun recoveryRejectsTornFinalizedDataAndDefersBadActivePrefixUntilPinAdmission() {
        for (frame in listOf(1, 2, 4, 8)) {
            for (actual in listOf(0L, 1L, 15L, 16L, 17L, 1048576L, 1048577L)) {
                val aligned = actual - actual % frame
                for (prefix in listOf(0L, 1L, 8L, 16L, 17L, aligned, Long.MAX_VALUE)) {
                    for (frames in listOf(prefix / frame, 1L, Long.MAX_VALUE)) {
                        val eligible = aligned > 0 && actual <= 1048576
                        val coherent = prefix % frame == 0L && prefix / frame == frames
                        val active = when {
                            !eligible -> 0L
                            !coherent || prefix > aligned -> -1L
                            else -> aligned
                        }
                        val sealed = if (eligible && coherent && prefix == actual) actual else 0L
                        assertEquals(active, CaptureWriter.recover(actual, frame, false, prefix, frames))
                        assertEquals(sealed, CaptureWriter.recover(actual, frame, true, prefix, frames))
                    }
                }
            }
        }
    }
}

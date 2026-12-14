package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class CaptureIndexStreamTest {
    private fun index(ids: List<Int>, generation: Long = 7, magic: Int = 0x52564958): ByteArray {
        val buffer = ByteBuffer.allocate(28 + ids.size * 48).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(magic).putInt(2).putLong(generation).putInt((ids.lastOrNull() ?: -1) + 1)
            .putInt(ids.size)
        for (id in ids) {
            // Index v2 intentionally admits geometry that a later RVCH reconciliation can reject.
            buffer.putInt(id).putInt(2).putLong(Long.MIN_VALUE).putLong(7).putLong(85)
                .putInt(Int.MAX_VALUE).putInt(2).putInt(3).putInt(0xaab699ff.toInt())
        }
        return buffer.putInt(CRC32().apply {
            update(buffer.array(), 0, buffer.position())
        }.value.toInt()).array()
    }

    private fun decode(bytes: ByteArray, generation: Long = -1): ByteArray? =
        CaptureWriter.readIndex(ChunkIndexInput(ByteArrayInputStream(bytes), "slot"), bytes.size, generation)

    @Test fun multipleBlocksKeepTheCompleteUnsignedOrderAndReconciliationFacts() {
        val ids = List(4000) { -1000 + it }
        val bytes = checkNotNull(decode(index(ids)))
        assertEquals(12 + ids.size * 20, bytes.size)
        val packed = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(7L, packed.long)
        assertEquals(ids.last() + 1, packed.int)
        for (id in ids) {
            assertEquals(id, packed.int)
            assertEquals(Long.MIN_VALUE, packed.long)
            assertEquals(Int.MAX_VALUE, packed.int)
            assertEquals(2 or (3 shl 8), packed.int)
        }
        val empty = ByteBuffer.wrap(checkNotNull(decode(index(emptyList())))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(7L, empty.long)
        assertEquals(0, empty.int)
        assertFalse(empty.hasRemaining())
    }

    @Test fun sparseMultilapOrderRequiresUniqueIdsAndVerifiedCrc() {
        val cycle = listOf(0, 0x40000000, Int.MIN_VALUE, 0xc0000000.toInt())
        assertNull(decode(index(cycle + 0)))
        val valid = index(cycle + 1)
        assertNotNull(decode(valid))
        valid[valid.lastIndex] = (valid.last().toInt() xor 0x08).toByte()
        assertNull(decode(valid))
    }

    @Test fun olderTiedAndCorruptSlotsCannotHideTruncationOrReadFailure() {
        for (bytes in listOf(index(List(4000) { it }), index(List(4000) { it }, magic = 0))) {
            for (supersede in listOf(-1L, 7L, 8L)) {
                val truncated = ByteArrayInputStream(bytes.copyOf(130_000))
                try {
                    CaptureWriter.readIndex(ChunkIndexInput(truncated, "slot"), bytes.size, supersede)
                    fail("Expected exact observed-length read failure")
                } catch (error: IOException) {
                    assertEquals("Unexpected EOF reading slot", error.message)
                }
            }
        }
        val bytes = index(List(4000) { it })
        assertNull(decode(bytes, 7L))
        assertNull(decode(bytes, 8L))
        assertNotNull(decode(bytes, 6L))
        val expected = IOException("provider-like read failure")
        val failed = object : InputStream() {
            override fun read(): Int = throw expected
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw expected
        }
        try {
            CaptureWriter.readIndex(ChunkIndexInput(failed, "slot"), bytes.size, 8)
            fail("Expected preserved platform exception")
        } catch (error: IOException) {
            assertSame(expected, error)
        }
    }
}

package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveSegmentWireTest {
    private fun oldTail(f: LongArray): ByteArray = ByteArrayOutputStream().also { sink ->
        DataOutputStream(sink).use {
            it.writeLong(f[0]); it.writeLong(f[1]); it.writeLong(f[2]); it.writeInt(f[3].toInt())
            it.writeInt(f[4].toInt()); it.writeByte(f[5].toInt()); it.writeInt(f[6].toInt())
            it.writeLong(f[7]); it.writeLong(f[8]); it.writeLong(f[9]); it.writeLong(f[10])
            it.writeLong(f[11]); it.writeLong(f[12]); it.writeInt(f[13].toInt())
            it.writeDouble(Double.fromBits(f[14])); it.writeDouble(Double.fromBits(f[15]))
            it.writeBoolean(f[16] != 0L); it.writeLong(f[17])
        }
    }.toByteArray()

    private fun valid(format: Int = 2, channels: Int = 1): LongArray {
        val stride = (1 shl (format - 1)) * channels
        return longArrayOf(160, 17L * stride, 17, 48_000, channels.toLong(), format.toLong(),
            -47, Long.MAX_VALUE, 128, 2, 8, 128, 10L * stride, -23, (-0.0).toBits(), 0.5.toBits(), 1, -1)
    }

    @Test fun numericTailHasExactlyTheReleasedWireBytes() {
        val rng = Random(1793)
        val wire = ByteArray(SaveSegmentWire.BYTES)
        val found = LongArray(SaveSegmentWire.FIELDS)
        repeat(4096) { i ->
            val format = i % 3 + 1
            val channels = i / 3 % 2 + 1
            val expected = valid(format, channels)
            expected[0] = rng.nextLong().ushr(1)
            expected[6] = rng.nextInt().toLong()
            expected[13] = rng.nextInt().toLong()
            expected[16] = rng.nextInt(2).toLong()
            expected[17] = rng.nextLong()
            assertTrue(SaveSegmentWire.encodeTail(wire, expected))
            assertArrayEquals(oldTail(expected), wire)
            assertEquals(0, SaveSegmentWire.decodeTail(wire, found))
            assertArrayEquals(expected, found)
        }
    }

    @Test fun corruptGeometryCannotOverwriteThePreviouslyDecodedFields() {
        val unchanged = LongArray(SaveSegmentWire.FIELDS) { 57 }
        val invalid = listOf(
            0 to -1L, 1 to Long.MAX_VALUE, 2 to 16L, 3 to 0L, 4 to Int.MAX_VALUE.toLong(),
            5 to 5L, 8 to -128L, 9 to Long.MAX_VALUE, 10 to Long.MAX_VALUE, 11 to 0L,
            12 to 3L, 14 to Double.NaN.toBits(), 15 to Double.POSITIVE_INFINITY.toBits(),
        )
        for ((index, value) in invalid) {
            val wire = oldTail(valid().also { it[index] = value })
            assertEquals(if (index == 5) 1 else 2, SaveSegmentWire.decodeTail(wire, unchanged))
            assertArrayEquals(LongArray(SaveSegmentWire.FIELDS) { 57 }, unchanged)
        }
        val wire = oldTail(valid())
        wire[105] = 0x80.toByte()
        assertEquals(0, SaveSegmentWire.decodeTail(wire, unchanged))
        assertEquals(1L, unchanged[16])
        assertEquals(-1, SaveSegmentWire.decodeTail(wire.copyOf(wire.size - 1), unchanged))
    }
}

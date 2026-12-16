package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveSegmentWireTest {
    private fun valid(format: Int = 2, channels: Int = 1): LongArray {
        val stride = (1 shl (format - 1)) * channels
        return longArrayOf(160, 17L * stride, 17, 48_000, channels.toLong(), format.toLong(),
            -47, Long.MAX_VALUE, 128, 2, 8, 128, 10L * stride, -23, (-0.0).toBits(), 0.5.toBits(), 1, -1)
    }

    private fun readSlab(tail: ByteArray, destination: LongArray): Long {
        val wire = ByteArrayOutputStream().also { sink ->
            DataOutputStream(sink).use {
                it.writeInt(1)
                it.writeLong(0xffffffffL)
                it.writeUTF("pcm-00009")
                it.write(tail)
            }
        }.toByteArray()
        return SaveSegmentWire.decodeSegments(wire, 0, wire.size, -1, destination)
    }

    @Test fun numericTailHasExactlyTheReleasedWireBytes() {
        val rng = Random(1793)
        val writer = ManifestTailFixture()
        val found = LongArray(1 + SaveSegmentWire.SLAB_ROWS * SaveSegmentWire.SEGMENT_WORDS)
        repeat(4096) { i ->
            val format = i % 3 + 1
            val channels = i / 3 % 2 + 1
            val expected = valid(format, channels)
            expected[0] = rng.nextLong().ushr(1)
            expected[6] = rng.nextInt().toLong()
            expected[13] = rng.nextInt().toLong()
            expected[16] = rng.nextInt(2).toLong()
            expected[17] = rng.nextLong()
            val wire = writer.numericTail(expected)
            assertArrayEquals(releasedSegmentTail(expected), wire)
            assertEquals(0L, readSlab(wire, found) ushr 56)
            assertArrayEquals(expected, found.copyOfRange(3, 3 + expected.size))
        }
    }

    @Test fun corruptGeometryCannotOverwriteThePreviouslyDecodedFields() {
        val untouched = LongArray(1 + SaveSegmentWire.SLAB_ROWS * SaveSegmentWire.SEGMENT_WORDS) { 57 }
        val found = untouched.clone()
        val invalid = listOf(
            0 to -1L, 1 to Long.MAX_VALUE, 2 to 16L, 3 to 0L, 4 to Int.MAX_VALUE.toLong(),
            5 to 5L, 8 to -128L, 9 to Long.MAX_VALUE, 10 to Long.MAX_VALUE, 11 to 0L,
            12 to 3L, 14 to Double.NaN.toBits(), 15 to Double.POSITIVE_INFINITY.toBits(),
        )
        for ((index, value) in invalid) {
            val wire = releasedSegmentTail(valid().also { it[index] = value })
            assertEquals(if (index == 5) 7L else 8L, readSlab(wire, found) ushr 56)
            assertArrayEquals(untouched, found)
        }
        val wire = releasedSegmentTail(valid())
        val truncated = readSlab(wire.copyOf(wire.size - 1), found)
        assertEquals(1L, truncated ushr 56)
        assertEquals(4 + 8 + 2 + 9 + wire.size - 1, truncated.toInt())
        assertArrayEquals(untouched, found)
        wire[105] = 0x80.toByte()
        assertEquals(0L, readSlab(wire, found) ushr 56)
        assertEquals(1L, found[3 + 16])
    }
}

// Feed the live manifest JNI writer with an ordinary one-row source. These
// are its existing port effect codes, not alternate production serialization.
private class ManifestTailFixture {
    private val words = LongArray(SaveSegmentWire.SLAB_ROWS * (1 + SaveSegmentWire.FIELDS))
    private val texts = arrayOfNulls<String>(SaveSegmentWire.SLAB_ROWS * 5)
    private val transferred = ByteArray(2048)
    private enum class Effect {
        HEADER, PIN_COUNT, BIND_SOURCES, GROUP_COUNT, SEGMENT_ROWS, DEFERRED_PATH,
        PROOF_ROWS, TARGET, FINGERPRINT, WRITE, CHECKSUM, FINISH, RERAISE,
    }

    fun numericTail(fields: LongArray): ByteArray {
        val sink = ByteArrayOutputStream()
        assertTrue(SaveSegmentWire.writeManifest(words, texts, transferred, null, 8192, 0) { op, arg ->
            when (Effect.entries[op.toInt()]) {
                Effect.HEADER -> {
                    arrayOf("a".repeat(32), "fixture", "/fixture", "", "capture").copyInto(texts)
                    longArrayOf(2, 0, 0, fields[3], fields[4], fields[5], 5, 500, 0, 500, 0.5.toBits())
                        .copyInto(words)
                    0L
                }
                Effect.PIN_COUNT -> 1L
                Effect.BIND_SOURCES -> 0L
                Effect.GROUP_COUNT -> if (arg == 0L) 1L else -1L
                Effect.SEGMENT_ROWS -> {
                    words[0] = 0xffffffffL
                    fields.copyInto(words, 1)
                    texts[0] = "pcm-00009"
                    7L // one row, end
                }
                Effect.PROOF_ROWS -> {
                    arrayOf("pcm-00009", "stat:1:2:3:4:0", "/fixture/chunk",
                        "stat:2:2:3:4:0", "stat:3:2:3:4:0").copyInto(texts)
                    longArrayOf(fields[8], fields[1], fields[6]).copyInto(words)
                    7L
                }
                Effect.WRITE, Effect.FINISH -> {
                    sink.write(transferred, 0, arg.toInt())
                    0L
                }
                Effect.CHECKSUM -> {
                    assertEquals(sink.size().toLong(), arg)
                    CRC32().apply { update(sink.toByteArray()) }.value
                }
                else -> error("Unexpected manifest effect $op")
            }
        })
        DataInputStream(ByteArrayInputStream(sink.toByteArray())).use { input ->
            assertEquals(0x5256534a, input.readInt())
            assertEquals(2, input.readInt())
            input.readUTF()
            input.readUnsignedByte()
            input.readUTF(); input.readUTF()
            input.readUnsignedByte(); input.readUnsignedByte()
            input.readInt(); input.readInt(); input.readUnsignedByte(); input.readInt()
            input.readUTF(); input.readUTF()
            repeat(4) { input.readLong() }
            assertEquals(1, input.readInt())
            assertEquals(0xffffffffL, input.readLong())
            assertEquals("pcm-00009", input.readUTF())
            return ByteArray(SaveSegmentWire.BYTES).also(input::readFully)
        }
    }
}

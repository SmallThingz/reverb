package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureChunkHeaderTest {
    private fun wire(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteBuffer.checksum() = putInt(CRC32().apply { update(array(), 0, position()) }.value.toInt())

    private fun slot(generation: Long, state: Int, crc: Int, payload: Long, frames: Long): ByteArray =
        wire(40).apply {
            putLong(generation)
            putInt(state)
            putInt(crc)
            putLong(payload)
            putLong(frames)
            checksum()
        }.array()

    @Test fun allHeaderAndSlotBytesMatchThePreviousWriter() {
        val random = Random(18073)
        val bytes = ByteArray(128)
        val checkpoint = ByteArray(40)
        repeat(2048) { i ->
            val id = random.nextInt()
            val created = random.nextLong()
            val rate = 48_000 + i
            val channels = 1 + (i and 1)
            val format = 1 + i % 4
            val continues = i % 3 == 0
            val state = 1 + i % 2
            val crc = random.nextInt()
            val frames = random.nextInt(262145).toLong()
            val payload = frames * 2 * channels
            val initial = slot(1L, state, crc, payload, frames)
            val expected = wire(128).apply {
                putInt(0x52564348)
                putInt(2)
                putInt(id)
                putInt(128)
                putLong(created)
                putInt(rate)
                putInt(channels)
                putInt(format)
                putInt(if (continues) 1 else 0)
                checksum()
                position(48)
                put(initial)
            }.array()
            bytes.fill(0x55)
            assertTrue(CaptureWriter.encodeChunkHeader(bytes, id, created, rate, channels, format,
                continues, state, crc, payload, frames))
            assertArrayEquals(expected, bytes)
            assertEquals(48, CaptureWriter.checkpoint(bytes))
            val generation = i + 2L
            val offset = if (generation and 1L == 0L) 88 else 48
            checkpoint.fill(0x55)
            assertEquals(offset, CaptureWriter.encodeChunkSlot(checkpoint, generation, state, crc, payload, frames))
            assertArrayEquals(slot(generation, state, crc, payload, frames), checkpoint)
            checkpoint.copyInto(bytes, offset)
            assertEquals(offset, CaptureWriter.checkpoint(bytes))
            if (offset == 88) {
                bytes[88 + 32] = (bytes[88 + 32].toInt() xor 1).toByte()
                assertEquals(48, CaptureWriter.checkpoint(bytes))
            }
        }
    }

    @Test fun wrongSizeCannotPartiallyPublishEitherEncoding() {
        val short = ByteArray(39) { 16 }
        val long = ByteArray(129) { 32 }
        assertEquals(-1, CaptureWriter.encodeChunkSlot(short, 1, 1, 0, 0, 0))
        assertFalse(CaptureWriter.encodeChunkHeader(long, 0, 0, 48_000, 1, 1, false, 1, 0, 0, 0))
        assertArrayEquals(ByteArray(39) { 16 }, short)
        assertArrayEquals(ByteArray(129) { 32 }, long)
    }
}

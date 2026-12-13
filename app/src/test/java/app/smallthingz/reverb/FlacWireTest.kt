package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class FlacWireTest {
    private val config = ByteArray(34).also { it[1] = 16; it[3] = 16 }
    private val checksum = ByteArray(16) { (it * 7).toByte() }
    private fun encoded(level: Int = 5, rate: Int = 48000, channels: Int = 2, frames: Long = 123): ByteArray =
        requireNotNull(FlacWire.header(config, level)).also {
            assertTrue(FlacWire.finish(it, rate, channels, frames, checksum))
        }

    @Test fun encoderAcceptsBothCodecLayoutsAndRoundTripsTheFullFrameField() {
        for (level in 0..8) for (channels in 1..2) for (frames in listOf(1L, 0xF_FFFF_FFFFL)) {
            val bytes = encoded(level, 655350, channels, frames)
            val expected = ByteBuffer.allocate(90)
                .put("fLaC".toByteArray()).putInt(34).put(config)
                .putInt(0x8400002c.toInt()).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(6).put("Reverb".toByteArray()).putInt(1).putInt(26)
                .put("REVERB_COMPRESSION_LEVEL=$level".toByteArray()).order(ByteOrder.BIG_ENDIAN)
                .putLong(18, (655350L shl 44) or ((channels - 1L) shl 41) or (15L shl 36) or frames).array()
            checksum.copyInto(expected, 26)
            assertArrayEquals(expected, bytes)
            assertArrayEquals(bytes, FlacWire.header(bytes, level))
            val info = readFlacInfo(ByteArrayInputStream(bytes))
            assertEquals(frames, info.frameCount)
            assertEquals(655350, info.sampleRate)
            assertEquals(channels, info.channelCount)
            assertEquals(level, info.compressionLevel)
            assertArrayEquals(checksum, info.md5)
        }
    }

    @Test fun rejectsBadInputsBeforeMutatingOutput() {
        for (n in 0..45) if (n != 34) assertNull(FlacWire.header(ByteArray(n), 0))
        for (level in listOf(-1, 9)) assertNull(FlacWire.header(config, level))
        for (n in listOf(0, 41, 89, 91)) assertFalse(FlacWire.finish(ByteArray(n), 1, 1, 1, checksum))
        val bytes = encoded()
        for (frames in listOf(0L, -1L, 1L shl 36, Long.MAX_VALUE))
            assertFalse(FlacWire.finish(bytes, 1, 1, frames, checksum))
        assertFalse(FlacWire.finish(bytes, 1, 1, 1, ByteArray(15)))
        assertArrayEquals(encoded(), bytes)
    }

    @Test fun exactReadHandlesZeroProgressAndSplitCommentsWithoutReadingAudio() {
        val key = "reverb_compreſſİon_level=7".toByteArray()
        for (padding in 470..520) {
            val size = padding + key.size + 12
            val bytes = ByteBuffer.allocate(46 + size + 1)
                .put(encoded(), 0, 42).putInt(0x84000000.toInt() or size)
                .order(ByteOrder.LITTLE_ENDIAN).putInt(padding).put(ByteArray(padding))
                .putInt(1).putInt(key.size).put(key).put(77).array()
            val input = object : ByteArrayInputStream(bytes) {
                var calls = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    if (++calls % 3 == 0) 0 else super.read(b, off, minOf(7, len))
            }
            val info = readFlacInfo(input)
            assertEquals(7, info.compressionLevel)
            assertEquals(bytes.size - 1, info.headerBytes)
            assertEquals(77, input.read())
        }
    }

    @Test fun opaqueMetadataIsReadInBoundedBulkThroughTheFingerprintStream() {
        val bytes = ByteBuffer.allocate(46 + 1_048_576).put(encoded(), 0, 42)
            .putInt(0x86100000.toInt()).array()
        for (i in 46 until bytes.size) bytes[i] = i.toByte()
        val source = object : ByteArrayInputStream(bytes) {
            var reads = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue(len <= 8192)
                reads++
                return super.read(b, off, len)
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        assertEquals(bytes.size, readFlacInfo(DigestInputStream(source, digest)).headerBytes)
        assertTrue(source.reads < 150)
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes), digest.digest())
    }

    @Test fun incompleteBlockAndReadFailuresBeatMalformedCommentPayloads() {
        val bytes = encoded().copyOf(570).also { it[44] = 4; it[46] = -1; it[47] = -1 }
        assertEquals("Truncated FLAC metadata", assertThrows(InvalidFlacException::class.java) {
            readFlacInfo(ByteArrayInputStream(bytes))
        }.message)
        val failure = IOException("fixture")
        val stream = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (pos >= 558) throw failure else super.read(b, off, len)
        }
        assertSame(failure, assertThrows(IOException::class.java) { readFlacInfo(stream) })
    }
}

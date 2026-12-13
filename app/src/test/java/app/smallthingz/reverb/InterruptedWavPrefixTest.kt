package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class InterruptedWavPrefixTest {
    @Test fun placeholderAndClosedPrefixesUseWriterGeometryAndExactBytes() {
        for (format in PcmSampleFormat.entries) for (channels in 1..2) {
            val frame = format.bytesPerSample * channels
            val data = 19L * frame
            val open = buildWavHeaderBytes(48000, channels, format, 0)
            val closed = buildWavHeaderBytes(48000, channels, format, data)
            val header = open.size.toLong()
            val size = header + data + (data and 1)
            fun prefix(length: Long, bytes: ByteArray? = null) = interruptedWavPrefix(48000, channels, format, length, bytes)
            assertEquals(0L, prefix(header))
            if (frame > 1) assertEquals(0L, prefix(header + frame - 1))
            assertEquals(header, prefix(size))
            assertEquals(data, prefix(header + data, open))
            assertEquals(data, prefix(size, closed))
            assertEquals(-1L, prefix(size + frame, closed))
            assertEquals(-1L, prefix(size, closed.copyOf(closed.size - 1)))
            assertEquals(-1L, prefix(size, closed + byteArrayOf(0)))
            assertEquals(-1L, prefix(header + 0x1_0000_0000L))
            if (data % 2L != 0L) assertEquals(-1L, prefix(header + data, closed))
            for (i in closed.indices) {
                val damaged = closed.clone()
                damaged[i] = (damaged[i].toInt() xor 1).toByte()
                assertEquals("Byte $i", -1L, prefix(size, damaged))
            }
        }
    }

    @Test fun malformedRiffOverflowIsNotReinterpretedAsAShortWrite() {
        val format = PcmSampleFormat.PCM_16
        val header = buildWavHeaderBytes(8000, 1, format, 0)
        header.fill((-1).toByte(), header.size - 4)
        header[header.size - 4] = (-2).toByte()
        assertThrows(IllegalArgumentException::class.java) {
            interruptedWavPrefix(8000, 1, format, header.size + 0xffff_fffeL, header)
        }
        assertThrows(IllegalArgumentException::class.java) { interruptedWavPrefix(0, 1, format, 44) }
    }
}

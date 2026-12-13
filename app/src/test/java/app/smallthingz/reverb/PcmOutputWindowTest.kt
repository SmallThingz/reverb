package app.smallthingz.reverb

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class PcmOutputWindowTest {
    @Test fun verifiedRunsAppendIntoOnePrivateArrayAndNeverCommitFailedSlices() {
        val file = Files.createTempFile("private-pcm", ".raw").toFile()
        try {
            val payload = ByteArray(196_614) { (it * 19 + it / 37).toByte() }
            file.writeBytes(payload)
            val checksum = CRC32().apply { update(payload) }.value.toInt()
            val window = PcmOutputWindow(12, fixed = true)
            val backing = window.reserve(12)
            val scratch = PcmNormalizer.SegmentScratch()
            fun append(start: Long) = PcmNormalizer.copyVerifiedSegment(
                file, 0, payload.size.toLong(), checksum, start, 6, 2, window, scratch,
            )
            assertEquals(6L, append(1))
            // Corrupt only the unselected suffix, after the destination was filled.
            payload[payload.lastIndex] = (payload.last().toInt() xor 1).toByte()
            file.writeBytes(payload)
            assertThrows(IOException::class.java) { append(20) }
            assertEquals(6, window.position)
            assertThrows(IllegalStateException::class.java) { window.finish() }

            payload[payload.lastIndex] = (payload.last().toInt() xor 1).toByte()
            file.writeBytes(payload)
            var checks = 0
            assertThrows(InterruptedIOException::class.java) {
                withPcmConversionAdmission({
                    if (++checks == 6) throw InterruptedIOException("revoked")
                }) { append(42) }
            }
            assertEquals(6, window.position)
            assertEquals(6L, append(100_000))
            assertSame(backing, window.finish())
            assertArrayEquals(payload.copyOfRange(1, 7) + payload.copyOfRange(100_000, 100_006), window.finish())
            assertThrows(IllegalStateException::class.java) { window.reserve(1) }
        } finally { file.delete() }
    }

    @Test fun scratchRegionsAreIndependentAndOnlyGrowForALargerRequest() {
        val scratch = PcmNormalizer.SegmentScratch()
        val selected = scratch.bytesFor(4096)
        val gap = scratch.gapFor(8192)
        val output = scratch.outputFor(65536)
        assertNotSame(selected, gap)
        assertNotSame(selected, output)
        assertNotSame(gap, output)
        repeat(128) {
            assertSame(selected, scratch.bytesFor(it))
            assertSame(gap, scratch.gapFor(it))
            assertSame(output, scratch.outputFor(it))
        }
    }

    @Test fun roundedWindowsMayGrowOrTrimButNeverReturnUncommittedBytes() {
        val window = PcmOutputWindow(2)
        val start = window.reserve(2)
        start[0] = 3
        start[1] = 7
        window.consume(start, 0, 2)
        val grown = window.reserve(4)
        grown[2] = 4
        grown[3] = 9
        window.consume(grown, 2, 2)
        assertArrayEquals(byteArrayOf(3, 7, 4, 9), window.finish())
        assertThrows(IllegalStateException::class.java) { window.consume(start, 4, 1) }
    }
}

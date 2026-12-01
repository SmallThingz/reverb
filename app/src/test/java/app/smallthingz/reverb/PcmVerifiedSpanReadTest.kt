package app.smallthingz.reverb

import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class PcmVerifiedSpanReadTest {
    @Test fun nearWholeReadLeavesBorrowedTailIntactAndChecksAdmissionDuringLongGap() {
        val file = Files.createTempFile("verified-span", ".pcm").toFile()
        try {
            val payload = ByteArray(256 * 1024) { (it * 17 + it / 251).toByte() }
            file.writeBytes(payload)
            val checksum = CRC32().apply { update(payload) }.value.toInt()
            val scratch = PcmNormalizer.SegmentScratch()
            val borrowed = scratch.bytesFor(payload.size).apply { fill(99) }
            val count = payload.size - 4
            val result = PcmNormalizer.readVerifiedSegment(file, 0, payload.size.toLong(), checksum,
                2, count.toLong(), scratch)
            assertSame(borrowed, result)
            assertArrayEquals(payload.copyOfRange(2, 2 + count), result.copyOf(count))
            assertArrayEquals(ByteArray(4) { 99 }, result.copyOfRange(count, result.size))

            var admissions = 0
            assertThrows(InterruptedIOException::class.java) {
                withPcmConversionAdmission({
                    if (++admissions == 5) throw InterruptedIOException("cancelled")
                }) {
                    PcmNormalizer.readVerifiedSegment(file, 0, payload.size.toLong(), checksum, 0, 2, scratch)
                }
            }
        } finally {
            file.delete()
        }
    }
}

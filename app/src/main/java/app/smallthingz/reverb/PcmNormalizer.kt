package app.smallthingz.reverb

import java.io.RandomAccessFile
import java.util.zip.CRC32

/** Export-only PCM conversion. Recording stores exactly what AudioRecord produced. */
internal object PcmNormalizer {
    const val DEFAULT_OUTPUT_BATCH_BYTES = 64 * 1024
    private const val CRC_SCRATCH_BYTES = 64 * 1024

    /** Retains the largest slice requested by one synchronous stream normalization. */
    internal class SegmentScratch {
        private var bytes: ByteArray? = null
        private var tile: java.nio.ByteBuffer? = null

        fun tileFor(count: Int): java.nio.ByteBuffer {
            val current = tile
            if (current != null && current.capacity() >= count) return current
            return java.nio.ByteBuffer.allocateDirect(count).also { tile = it }
        }

        fun bytesFor(count: Int): ByteArray {
            val current = bytes
            if (current != null && current.size >= count) return current
            return ByteArray(count).also { bytes = it }
        }
    }

    internal fun copyVerifiedSegment(
        file: java.io.File,
        payloadDataOffset: Long,
        payloadBytes: Long,
        expectedPayloadChecksum: Int,
        segmentByteOffset: Long,
        segmentByteCount: Long,
        outputBatchBytes: Int,
        consumer: PersistentAudioChunkStore.Consumer,
        segmentScratch: SegmentScratch? = null,
    ): Long {
        require(payloadDataOffset >= 0L && payloadBytes > 0L)
        val segmentBytes = readVerifiedSegment(
            file = file,
            payloadDataOffset = payloadDataOffset,
            payloadBytes = payloadBytes,
            expectedPayloadChecksum = expectedPayloadChecksum,
            segmentByteOffset = segmentByteOffset,
            segmentByteCount = segmentByteCount,
            segmentScratch = segmentScratch,
        )

        val validBytes = segmentByteCount.toInt()
        var offset = 0
        while (offset < validBytes) {
            checkPcmConversionNotInterrupted()
            val count = minOf(outputBatchBytes, validBytes - offset)
            if (consumer.consume(segmentBytes, offset, count) != count) {
                throw java.io.IOException("PCM consumer rejected output")
            }
            offset += count
        }
        return segmentByteCount
    }

    /** Returns the verified prefix of [segmentByteCount] bytes, borrowed when scratch is supplied. */
    internal fun readVerifiedSegment(
        file: java.io.File,
        payloadDataOffset: Long,
        payloadBytes: Long,
        expectedPayloadChecksum: Int,
        segmentByteOffset: Long,
        segmentByteCount: Long,
        segmentScratch: SegmentScratch? = null,
    ): ByteArray {
        require(payloadBytes >= 0L) { "Negative PCM payload size" }
        require(segmentByteCount <= Int.MAX_VALUE.toLong()) { "PCM segment too large" }
        require(segmentByteOffset >= 0L && segmentByteCount >= 0L)
        require(segmentByteOffset <= payloadBytes - segmentByteCount) { "PCM segment outside payload" }

        checkPcmConversionNotInterrupted()
        val validBytes = segmentByteCount.toInt()
        val segmentBytes = segmentScratch?.bytesFor(validBytes) ?: ByteArray(validBytes)
        val suffixBytes = payloadBytes - segmentByteOffset - segmentByteCount
        val gapBytes = minOf(CRC_SCRATCH_BYTES.toLong(), maxOf(segmentByteOffset, suffixBytes)).toInt()
        val crc = CRC32()
        RandomAccessFile(file, "r").use { input ->
            input.seek(payloadDataOffset)
            val gap = if (gapBytes == 0) segmentBytes else ByteArray(gapBytes)
            fun readSpan(length: Long, buffer: ByteArray, keep: Boolean) {
                var offset = 0L
                while (offset < length) {
                    checkPcmConversionNotInterrupted()
                    val count = minOf(CRC_SCRATCH_BYTES.toLong(), length - offset).toInt()
                    val start = if (keep) offset.toInt() else 0
                    input.readFully(buffer, start, count)
                    crc.update(buffer, start, count)
                    offset += count
                }
            }
            readSpan(segmentByteOffset, gap, keep = false)
            readSpan(segmentByteCount, segmentBytes, keep = true)
            readSpan(suffixBytes, gap, keep = false)
        }
        if (crc.value.toInt() != expectedPayloadChecksum) {
            throw java.io.IOException("PCM chunk checksum mismatch: ${file.name}")
        }
        return segmentBytes
    }
}

package app.smallthingz.reverb

import java.io.RandomAccessFile
import java.util.zip.CRC32

/**
 * Only for a single, private shuttle read. Staged bytes never escape the
 * reader before every contributing chunk passes CRC and admission checks.
 * Other consumers still receive one verified borrowed slice at a time.
 */
internal class PcmOutputWindow(
    expectedBytes: Int,
    val scratch: PcmNormalizer.SegmentScratch = PcmNormalizer.SegmentScratch(),
    private val fixed: Boolean = false,
) : PersistentAudioChunkStore.Consumer {
    private var bytes = ByteArray(expectedBytes)
    var position = 0
        private set

    fun reserve(count: Int): ByteArray {
        val end = Math.addExact(position, count)
        if (end > bytes.size) {
            check(!fixed) { "Captured shuttle PCM exceeds the admitted output" }
            bytes = bytes.copyOf(end)
        }
        return bytes
    }

    override fun consume(array: ByteArray, offset: Int, count: Int): Int {
        check(array === bytes && offset == position && count in 0..bytes.size - position)
        position += count
        return count
    }

    fun finish(): ByteArray {
        if (position == bytes.size) return bytes
        check(!fixed) { "Captured shuttle PCM did not fill the admitted output" }
        return bytes.copyOf(position)
    }
}

/** Export-only PCM conversion. Recording stores exactly what AudioRecord produced. */
internal object PcmNormalizer {
    const val DEFAULT_OUTPUT_BATCH_BYTES = 64 * 1024
    private const val CRC_SCRATCH_BYTES = 64 * 1024

    /** Retains capacity for serial reads by one owner. No cursor or CRC proof is retained. */
    internal class SegmentScratch {
        // These can be live simultaneously. Never alias the CRC gap with the
        // selected source, nor either with an incomplete converted batch.
        private var gap: ByteArray? = null
        private var output: ByteArray? = null
        private var bytes: ByteArray? = null
        private var tile: java.nio.ByteBuffer? = null

        fun tileFor(count: Int): java.nio.ByteBuffer {
            val current = tile
            if (current != null && current.capacity() >= count) return current
            return java.nio.ByteBuffer.allocateDirect(count).also { tile = it }
        }

        fun gapFor(count: Int): ByteArray = gap?.takeIf { it.size >= count }
            ?: ByteArray(count).also { gap = it }

        fun outputFor(count: Int): ByteArray = output?.takeIf { it.size >= count }
            ?: ByteArray(count).also { output = it }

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
        val window = consumer as? PcmOutputWindow
        val start = window?.position ?: 0
        val segmentBytes = readVerifiedSegment(
            file = file,
            payloadDataOffset = payloadDataOffset,
            payloadBytes = payloadBytes,
            expectedPayloadChecksum = expectedPayloadChecksum,
            segmentByteOffset = segmentByteOffset,
            segmentByteCount = segmentByteCount,
            segmentScratch = segmentScratch,
            window = window,
        )

        val validBytes = segmentByteCount.toInt()
        var offset = 0
        while (offset < validBytes) {
            checkPcmConversionNotInterrupted()
            val count = minOf(outputBatchBytes, validBytes - offset)
            if (consumer.consume(segmentBytes, start + offset, count) != count) {
                throw java.io.IOException("PCM consumer rejected output")
            }
            offset += count
        }
        return segmentByteCount
    }

    /** Returns a verified slice starting at the private window position or at zero. */
    internal fun readVerifiedSegment(
        file: java.io.File,
        payloadDataOffset: Long,
        payloadBytes: Long,
        expectedPayloadChecksum: Int,
        segmentByteOffset: Long,
        segmentByteCount: Long,
        segmentScratch: SegmentScratch? = null,
        window: PcmOutputWindow? = null,
    ): ByteArray {
        require(payloadBytes >= 0L) { "Negative PCM payload size" }
        require(segmentByteCount <= Int.MAX_VALUE.toLong()) { "PCM segment too large" }
        require(segmentByteOffset >= 0L && segmentByteCount >= 0L)
        require(segmentByteOffset <= payloadBytes - segmentByteCount) { "PCM segment outside payload" }

        checkPcmConversionNotInterrupted()
        val validBytes = segmentByteCount.toInt()
        val base = window?.position ?: 0
        val segmentBytes = window?.reserve(validBytes) ?: segmentScratch?.bytesFor(validBytes) ?: ByteArray(validBytes)
        val suffixBytes = payloadBytes - segmentByteOffset - segmentByteCount
        val gapBytes = minOf(CRC_SCRATCH_BYTES.toLong(), maxOf(segmentByteOffset, suffixBytes)).toInt()
        val crc = CRC32()
        RandomAccessFile(file, "r").use { input ->
            input.seek(payloadDataOffset)
            val gap = if (gapBytes == 0) segmentBytes else segmentScratch?.gapFor(gapBytes) ?: ByteArray(gapBytes)
            fun readSpan(length: Long, buffer: ByteArray, keep: Boolean) {
                var offset = 0L
                while (offset < length) {
                    checkPcmConversionNotInterrupted()
                    val count = minOf(CRC_SCRATCH_BYTES.toLong(), length - offset).toInt()
                    val start = if (keep) base + offset.toInt() else 0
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

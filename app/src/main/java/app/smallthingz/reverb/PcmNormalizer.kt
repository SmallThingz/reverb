package app.smallthingz.reverb

import java.io.RandomAccessFile
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** Export-only PCM conversion. Recording stores exactly what AudioRecord produced. */
internal object PcmNormalizer {
    const val DEFAULT_OUTPUT_BATCH_BYTES = 64 * 1024
    private const val CRC_SCRATCH_BYTES = 64 * 1024

    /** Retains the largest slice requested by one synchronous stream normalization. */
    internal class SegmentScratch {
        private var bytes: ByteArray? = null

        fun bytesFor(count: Int): ByteArray {
            val current = bytes
            if (current != null && current.size >= count) return current
            return ByteArray(count).also { bytes = it }
        }
    }

    fun normalizeSegment(
        file: java.io.File,
        payloadDataOffset: Long,
        payloadBytes: Long,
        expectedPayloadChecksum: Int,
        payloadByteOffset: Long,
        sourceFrameCount: Long,
        sourceSampleRate: Int,
        sourceChannelCount: Int,
        sourceSampleFormat: PcmSampleFormat,
        targetFrameCount: Long,
        targetChannelCount: Int,
        targetSampleFormat: PcmSampleFormat,
        maximumOutputBatchBytes: Int = DEFAULT_OUTPUT_BATCH_BYTES,
        consumer: PersistentAudioChunkStore.Consumer,
    ): Long {
        checkPcmConversionNotInterrupted()
        require(maximumOutputBatchBytes in 1..DEFAULT_OUTPUT_BATCH_BYTES)
        if (sourceFrameCount <= 0L || targetFrameCount <= 0L) return 0L
        require(sourceFrameCount <= Int.MAX_VALUE.toLong()) { "Chunk segment too large" }
        require(sourceChannelCount in 1..2 && targetChannelCount in 1..2)
        require(sourceSampleRate > 0)
        val targetFrameBytes = targetChannelCount * targetSampleFormat.bytesPerSample
        require(maximumOutputBatchBytes >= targetFrameBytes)
        val outputBatchBytes = maximumOutputBatchBytes / targetFrameBytes * targetFrameBytes

        val sourceFrameBytes = sourceChannelCount * sourceSampleFormat.bytesPerSample
        val sourceByteCountLong = sourceFrameCount * sourceFrameBytes.toLong()
        require(sourceByteCountLong <= Int.MAX_VALUE.toLong()) { "Chunk segment byte range too large" }
        require(payloadDataOffset >= 0L && payloadBytes > 0L)
        require(payloadByteOffset >= 0L && payloadByteOffset <= payloadBytes - sourceByteCountLong) {
            "Chunk segment outside payload"
        }

        if (
            targetFrameCount == sourceFrameCount &&
            targetChannelCount == sourceChannelCount &&
            targetSampleFormat == sourceSampleFormat
        ) {
            return copyVerifiedSegment(
                file = file,
                payloadDataOffset = payloadDataOffset,
                payloadBytes = payloadBytes,
                expectedPayloadChecksum = expectedPayloadChecksum,
                segmentByteOffset = payloadByteOffset,
                segmentByteCount = sourceByteCountLong,
                outputBatchBytes = outputBatchBytes,
                consumer = consumer,
            )
        }

        val sourceStep = sourceFrameCount.toDouble() / targetFrameCount
        val radius = pcmResamplingRadius(sourceStep)
        require(payloadByteOffset % sourceFrameBytes == 0L)
        val before = minOf(radius.toLong(), payloadByteOffset / sourceFrameBytes)
        // Linear upsampling needs the next same-payload frame even though its filter radius is zero.
        val after = minOf(if (sourceStep < 1.0) 1L else radius.toLong(), (payloadBytes - payloadByteOffset - sourceByteCountLong) / sourceFrameBytes)
        val bufferedFrames = sourceFrameCount + before + after
        val bufferedBytes = bufferedFrames * sourceFrameBytes
        require(bufferedBytes <= Int.MAX_VALUE.toLong()) { "PCM filter window too large" }
        // Halo samples come from the same whole-payload CRC pass, never per-tap reads
        // or another chunk that might be separated by a silence gap or format change.
        val useRateOneTile = sourceFrameCount == targetFrameCount && rateOneTileEligible(sourceFrameCount, 0, outputBatchBytes / targetFrameBytes)
        val sourceBytes = readVerifiedSegment(
            file = file,
            payloadDataOffset = payloadDataOffset,
            payloadBytes = payloadBytes,
            expectedPayloadChecksum = expectedPayloadChecksum,
            segmentByteOffset = payloadByteOffset - before * sourceFrameBytes,
            segmentByteCount = bufferedBytes,
        )

        if (useRateOneTile) {
            return convertVerifiedRateOne(sourceBytes, sourceFrameCount.toInt(), 0,
                sourceChannelCount, sourceSampleFormat, targetChannelCount, targetSampleFormat,
                outputBatchBytes, consumer)
        }

        val sourceFrames = bufferedFrames.toInt()
        val samples = FloatArray(sourceFrames * sourceChannelCount)
        decode(
            source = sourceBytes,
            sourceOffset = 0,
            format = sourceSampleFormat,
            output = samples,
        )
        val converter = PcmRateConverter(sourceFrames, sourceStep) { frame, channel ->
            samples[frame * sourceChannelCount + channel]
        }

        val framesPerOutputBuffer = outputBatchBytes / targetFrameBytes
        val output = ByteArray(framesPerOutputBuffer * targetFrameBytes)
        var producedFrames = 0L
        var producedBytes = 0L

        while (producedFrames < targetFrameCount) {
            checkPcmConversionNotInterrupted()
            val batchFrames = minOf(framesPerOutputBuffer.toLong(), targetFrameCount - producedFrames).toInt()
            var outputOffset = 0
            repeat(batchFrames) { batchIndex ->
                val targetIndex = producedFrames + batchIndex.toLong()
                val sourcePosition = before + targetIndex.toDouble() * sourceFrameCount.toDouble() / targetFrameCount.toDouble()
                val left = converter.sample(sourcePosition, 0)
                val right = if (sourceChannelCount == 2) {
                    converter.sample(sourcePosition, 1)
                } else {
                    left
                }

                if (targetChannelCount == 1) {
                    val mono = if (sourceChannelCount == 2) (left + right) * 0.5f else left
                    outputOffset = encodeSample(output, outputOffset, mono, targetSampleFormat)
                } else {
                    outputOffset = encodeSample(output, outputOffset, left, targetSampleFormat)
                    outputOffset = encodeSample(output, outputOffset, right, targetSampleFormat)
                }
            }

            if (consumer.consume(output, 0, outputOffset) != outputOffset) {
                throw java.io.IOException("PCM consumer rejected normalized output")
            }
            producedFrames += batchFrames.toLong()
            producedBytes += outputOffset.toLong()
        }
        return producedBytes
    }

    // Under this bound index * frameCount is exactly representable in binary64;
    // (index * frameCount) / frameCount is then the exact original integer frame.
    internal fun rateOneTileEligible(frames: Long, first: Long, batch: Int): Boolean =
        frames <= (1L shl 26) && frames - first >= 32 && batch >= 32 &&
            app.smallthingz.nativecomponents.reverb.ExportPcmTile.isAvailable()

    /** The whole selected source prefix has passed its original payload CRC. */
    internal fun convertVerifiedRateOne(
        source: ByteArray, frames: Int, first: Int, channels: Int, format: PcmSampleFormat,
        targets: Int, target: PcmSampleFormat, maximumBytes: Int, consumer: PersistentAudioChunkStore.Consumer,
        enteredFirstBatch: Boolean = false,
    ): Long {
        if (!enteredFirstBatch) checkPcmConversionNotInterrupted() // original PcmRateConverter initialization
        val stride = channels * format.bytesPerSample
        val outputStride = targets * target.bytesPerSample
        val perBatch = maximumBytes / outputStride
        val output = ByteArray(perBatch * outputStride)
        var cursor = first
        while (cursor < frames) {
            if (!enteredFirstBatch || cursor != first) checkPcmConversionNotInterrupted()
            val end = cursor + minOf(frames - cursor, perBatch)
            var written = 0
            while (cursor < end) {
                val phase = ((cursor - first) * channels) and 255
                if (phase == 0) checkPcmConversionNotInterrupted()
                val count = minOf(end - cursor, (256 - phase) / channels)
                app.smallthingz.nativecomponents.reverb.ExportPcmTile.convert(source, cursor * stride, count,
                    cursor + count < frames, channels, format.bytesPerSample, output, written,
                    targets, target.bytesPerSample)
                written += count * outputStride
                cursor += count
            }
            if (consumer.consume(output, 0, written) != written) throw java.io.IOException("PCM consumer rejected normalized output")
        }
        return (frames - first).toLong() * outputStride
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

    private fun decode(
        source: ByteArray,
        sourceOffset: Int,
        format: PcmSampleFormat,
        output: FloatArray,
    ) {
        when (format) {
            PcmSampleFormat.PCM_8 -> {
                for (index in output.indices) {
                    output[index] = ((source[sourceOffset + index].toInt() and 0xff) - 128) / 128f
                }
            }

            PcmSampleFormat.PCM_16 -> {
                var offset = sourceOffset
                for (index in output.indices) {
                    val bits = (source[offset].toInt() and 0xff) or (source[offset + 1].toInt() shl 8)
                    output[index] = bits.toShort() / 32768f
                    offset += 2
                }
            }

            PcmSampleFormat.PCM_FLOAT -> {
                var offset = sourceOffset
                for (index in output.indices) {
                    val bits =
                        (source[offset].toInt() and 0xff) or
                            ((source[offset + 1].toInt() and 0xff) shl 8) or
                            ((source[offset + 2].toInt() and 0xff) shl 16) or
                            (source[offset + 3].toInt() shl 24)
                    val decoded = Float.fromBits(bits)
                    output[index] = if (decoded.isFinite()) decoded.coerceIn(-1f, 1f) else 0f
                    offset += 4
                }
            }
        }
    }

    internal fun decodeSample(source: ByteArray, offset: Int, format: PcmSampleFormat): Float = when (format) {
        PcmSampleFormat.PCM_8 -> ((source[offset].toInt() and 255) - 128) / 128f
        PcmSampleFormat.PCM_16 -> ((source[offset].toInt() and 255) or
            (source[offset + 1].toInt() shl 8)).toShort() / 32768f
        PcmSampleFormat.PCM_FLOAT -> {
            val bits = (source[offset].toInt() and 255) or
                ((source[offset + 1].toInt() and 255) shl 8) or
                ((source[offset + 2].toInt() and 255) shl 16) or
                (source[offset + 3].toInt() shl 24)
            val value = Float.fromBits(bits)
            if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
        }
    }

    internal fun encodeSample(
        output: ByteArray,
        offset: Int,
        value: Float,
        format: PcmSampleFormat,
    ): Int {
        val sample = value.coerceIn(-1f, 1f)
        return when (format) {
            PcmSampleFormat.PCM_8 -> {
                output[offset] = (sample * 128f + 128f).roundToInt().coerceIn(0, 255).toByte()
                offset + 1
            }

            PcmSampleFormat.PCM_16 -> {
                val encoded = (sample * 32768f).roundToInt().coerceIn(-32768, 32767)
                output[offset] = encoded.toByte()
                output[offset + 1] = (encoded shr 8).toByte()
                offset + 2
            }

            PcmSampleFormat.PCM_FLOAT -> {
                val bits = sample.toBits()
                output[offset] = bits.toByte()
                output[offset + 1] = (bits ushr 8).toByte()
                output[offset + 2] = (bits ushr 16).toByte()
                output[offset + 3] = (bits ushr 24).toByte()
                offset + 4
            }
        }
    }
}

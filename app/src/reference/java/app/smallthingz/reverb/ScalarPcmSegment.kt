package app.smallthingz.reverb

/** Original whole-segment oracle for host and reliability comparisons only.
 * Keep decoding independent of the streaming implementation under test. */
internal fun PcmNormalizer.normalizeSegment(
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
    val sourceBytes = readVerifiedSegment(
        file = file,
        payloadDataOffset = payloadDataOffset,
        payloadBytes = payloadBytes,
        expectedPayloadChecksum = expectedPayloadChecksum,
        segmentByteOffset = payloadByteOffset - before * sourceFrameBytes,
        segmentByteCount = bufferedBytes,
    )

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

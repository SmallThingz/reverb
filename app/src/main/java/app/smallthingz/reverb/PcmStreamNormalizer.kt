package app.smallthingz.reverb

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.floor

internal object PcmTile {
    init { System.loadLibrary("reverb_file_move") }

    private external fun peak(
        pcm: ByteArray, length: Int, width: Int, previous: Float, shaped: Boolean,
    ): Float

    fun probePeak(
        pcm: ByteArray, length: Int, format: PcmSampleFormat, previous: Float = 0f, shaped: Boolean = false,
    ): Float = peak(pcm, length, format.bytesPerSample, previous, shaped)
        .also { if (it < 0f) throw IOException("Invalid waveform probe") }

    // One invocation per continuous run per pass, not per segment or PCM tile.
    external fun nextRun(cursor: LongArray, frames: Long, rate: Int, target: Int, sealBudget: Long): Long

    external fun playback(scratch: ByteBuffer, samples: Int, width: Int): Boolean

    // before >= 0: export halo frames. before < 0: saved-preview denominator (-1 for
    // WAV; -targetRate for FLAC). Preserve multiplication before division on the wire.
    external fun convert(
        scratch: ByteBuffer, kept: Int, size: Int, table: FloatArray?, output: ByteArray, offset: Int,
        width: Int, channels: Int, outWidth: Int, outChannels: Int, low: Long, first: Long,
        sourceFrames: Long, targetFrames: Long, before: Int, step: Double, gridStart: Double,
        radius: Int, count: Int,
    ): Int
}

/** A lease-proven continuous run shares one phase, independent of storage chunk boundaries. */
internal object PcmStreamNormalizer {
    /** Source position of the first output sample in a trimmed, verified source window. */
    data class OutputGrid(val sourceStep: Double, val firstSourcePosition: Double)

    /**
     * @param consumer Receives a borrowed, read-only slice valid only during the synchronous
     * callback. Read only the supplied offset and count, and copy the slice if retaining it.
     * @param segmentScratch Source byte capacity owned by the enclosing synchronous read.
     */
    fun normalize(
        segments: List<PersistentAudioChunkStore.Segment>,
        targetFrameCount: Long,
        firstTargetFrame: Long,
        targetChannelCount: Int,
        targetSampleFormat: PcmSampleFormat,
        maximumOutputBatchBytes: Int,
        consumer: PersistentAudioChunkStore.Consumer,
        leadingContext: List<PersistentAudioChunkStore.Segment> = emptyList(),
        trailingContext: List<PersistentAudioChunkStore.Segment> = emptyList(),
        allowOutsideRangeContext: Boolean = true,
        segmentScratch: PcmNormalizer.SegmentScratch = PcmNormalizer.SegmentScratch(),
        outputGrid: OutputGrid? = null,
        frozenSourceFrames: Long = -1L,
    ): Long {
        checkPcmConversionNotInterrupted()
        require(segments.isNotEmpty() && firstTargetFrame in 0..targetFrameCount)
        require(targetChannelCount in 1..2)
        val outputFrameBytes = targetChannelCount * targetSampleFormat.bytesPerSample
        require(maximumOutputBatchBytes in outputFrameBytes..PcmNormalizer.DEFAULT_OUTPUT_BATCH_BYTES)
        if (firstTargetFrame == targetFrameCount) return 0L
        val first = segments.first()
        val last = segments.last()
        val channels = first.record.channelCount
        val format = first.record.sampleFormat
        val frameBytes = first.record.frameBytes
        val sourceFrames = if (frozenSourceFrames >= 0L) {
            // The enclosing frozen run just summed these immutable descriptors.
            // Keep the fold's admission schedule without walking every segment again.
            for (index in segments.indices step 256) checkPcmConversionNotInterrupted()
            frozenSourceFrames
        } else segments.foldIndexed(0L) { index, count, segment ->
            if ((index and 255) == 0) checkPcmConversionNotInterrupted()
            Math.addExact(count, segment.frameCount)
        }
        require(sourceFrames > 0L)

        // Preserve exact input bytes, including float bit patterns, for matching geometry.
        if (sourceFrames == targetFrameCount && channels == targetChannelCount && format == targetSampleFormat &&
            (outputGrid == null || outputGrid.sourceStep == 1.0 && outputGrid.firstSourcePosition == 0.0)) {
            val outputBatchBytes = maximumOutputBatchBytes / outputFrameBytes * outputFrameBytes
            var skip = firstTargetFrame
            var produced = 0L
            for (segment in segments) {
                checkPcmConversionNotInterrupted()
                if (skip >= segment.frameCount) { skip -= segment.frameCount; continue }
                val count = segment.frameCount - skip
                require(segment.record.sampleRate > 0)
                produced += PcmNormalizer.copyVerifiedSegment(
                    file = segment.record.file,
                    payloadDataOffset = segment.payloadOffsetBytes,
                    payloadBytes = segment.payloadBytesAtAcquire,
                    expectedPayloadChecksum = segment.payloadChecksumAtAcquire,
                    segmentByteOffset = Math.multiplyExact(segment.startFrame + skip, frameBytes.toLong()),
                    segmentByteCount = Math.multiplyExact(count, frameBytes.toLong()),
                    outputBatchBytes = outputBatchBytes,
                    consumer = consumer,
                    segmentScratch = segmentScratch,
                )
                skip = 0L
            }
            return produced
        }

        val step = outputGrid?.sourceStep ?: sourceFrames.toDouble() / targetFrameCount
        val radius = pcmResamplingRadius(step)
        val ownBefore = if (allowOutsideRangeContext) minOf(radius.toLong(), first.startFrame) else 0L
        // Linear upsampling needs the next frame even though its filter radius is zero.
        val requiredAfter = if (step < 1.0) 1L else radius.toLong()
        val ownAfter = if (allowOutsideRangeContext) minOf(requiredAfter, last.payloadBytesAtAcquire / frameBytes - last.startFrame - last.frameCount) else 0L
        val availableBefore = leadingContext.sumOf { it.frameCount }
        val extraBefore = if (allowOutsideRangeContext) minOf(radius - ownBefore, availableBefore) else 0L
        val extraAfter = if (allowOutsideRangeContext) minOf(requiredAfter - ownAfter, trailingContext.sumOf { it.frameCount }) else 0L
        val before = ownBefore + extraBefore
        val after = ownAfter + extraAfter
        val bufferedFrames = Math.addExact(Math.addExact(sourceFrames, before), after)
        val readSegments = if (before == 0L && after == 0L) segments else ContextSegments(
            segments,
            sliceContext(leadingContext, availableBefore - extraBefore, extraBefore),
            sliceContext(trailingContext, 0L, extraAfter),
            ownBefore, ownAfter,
        )
        // No tile spans more than 256 channel observations or 512 source frames plus the FIR halo.
        // Borrow only whole-CRC-verified bytes. No JNI references survive a checkpoint or callback.
        require(channels in 1..2)
        val tileFrames = minOf(256 / channels, (512 / step).toInt().coerceAtLeast(1))
        val scratch = segmentScratch.tileFor((radius * 4 + 516) * 8)
        val cursor = VerifiedFrames(readSegments, segmentScratch)
        val kernel = if (radius == 0) null else pcmKernelTable
        val framesPerBatch = maximumOutputBatchBytes / outputFrameBytes
        // Rust writes a private refill straight into its final backing array.
        // Streaming consumers instead borrow at most one batch across all runs.
        val window = consumer as? PcmOutputWindow
        val remainingFrames = targetFrameCount - firstTargetFrame
        val output = window?.reserve(Math.multiplyExact(Math.toIntExact(remainingFrames), outputFrameBytes))
            ?: segmentScratch.outputFor(minOf(framesPerBatch.toLong(), remainingFrames).toInt() * outputFrameBytes)
        val gridStart = outputGrid?.firstSourcePosition ?: Double.NaN
        require(outputGrid == null || gridStart.isFinite())
        fun center(frame: Long): Long = floor(before + if (outputGrid == null) {
            frame.toDouble() * sourceFrames / targetFrameCount
        } else gridStart + frame * step).toLong()

        var targetIndex = firstTargetFrame
        var start = 0L
        var end = 0L
        while (targetIndex < targetFrameCount) {
            val batch = minOf(framesPerBatch.toLong(), targetFrameCount - targetIndex).toInt()
            val base = window?.position ?: 0
            var offset = 0
            while (offset < batch) {
                checkPcmConversionNotInterrupted()
                val count = minOf(tileFrames, batch - offset)
                val low = (center(targetIndex) - radius).coerceIn(0L, bufferedFrames - 1)
                val high = (center(targetIndex + count - 1) + maxOf(radius, 1)).coerceIn(0L, bufferedFrames - 1) + 1
                val kept = maxOf(0L, end - low).toInt()
                // Retain decoded pairs, then append packed bytes in the free tail. The kernel
                // expands backwards in place; no second raw halo or pinned input array.
                scratch.clear()
                if (kept > 0 && low > start) {
                    scratch.limit(((end - start) * 8).toInt()).position(((low - start) * 8).toInt())
                    scratch.compact()
                } else scratch.position(kept * 8)
                if (low > end) cursor.seek(low)
                val size = Math.toIntExact(high - low)
                cursor.read(scratch, (size - kept) * frameBytes)
                start = low
                end = high
                val written = PcmTile.convert(scratch, kept, size, kernel, output, base + offset * outputFrameBytes,
                    format.bytesPerSample, channels, targetSampleFormat.bytesPerSample, targetChannelCount,
                    low, targetIndex, sourceFrames, targetFrameCount, before.toInt(), step, gridStart, radius, count)
                if (written != count * outputFrameBytes) throw IOException("Invalid normalized PCM tile")
                targetIndex += count
                offset += count
            }
            checkPcmConversionNotInterrupted()
            val bytes = batch * outputFrameBytes
            if (consumer.consume(output, base, bytes) != bytes) throw IOException("PCM consumer rejected normalized output")
        }
        return (targetFrameCount - firstTargetFrame) * outputFrameBytes
    }

    private fun sliceContext(segments: List<PersistentAudioChunkStore.Segment>,
                             skipFrames: Long, takeFrames: Long): List<PersistentAudioChunkStore.Segment> {
        if (takeFrames == 0L) return emptyList()
        val result = ArrayList<PersistentAudioChunkStore.Segment>(minOf(segments.size.toLong(), takeFrames).toInt())
        var skip = skipFrames
        var remaining = takeFrames
        for ((index, segment) in segments.withIndex()) {
            if ((index and 255) == 0) checkPcmConversionNotInterrupted()
            if (skip >= segment.frameCount) { skip -= segment.frameCount; continue }
            val count = minOf(remaining, segment.frameCount - skip)
            result += if (skip == 0L && count == segment.frameCount) segment else
                segment.copy(startFrame = segment.startFrame + skip, frameCount = count)
            skip = 0L
            remaining -= count
            if (remaining == 0L) break
        }
        check(remaining == 0L)
        return result
    }

    /** Shares the selected middle; only the two edge descriptors and bounded halo are new. */
    private class ContextSegments(
        private val selected: List<PersistentAudioChunkStore.Segment>,
        private val leading: List<PersistentAudioChunkStore.Segment>,
        private val trailing: List<PersistentAudioChunkStore.Segment>,
        before: Long, after: Long,
    ) : AbstractList<PersistentAudioChunkStore.Segment>() {
        private val first = selected.first().let { segment ->
            val extra = before + if (selected.size == 1) after else 0L
            if (extra == 0L) segment else segment.copy(startFrame = segment.startFrame - before,
                frameCount = segment.frameCount + extra)
        }
        private val last = if (selected.size == 1) first else selected.last().let { segment ->
            if (after == 0L) segment else segment.copy(frameCount = segment.frameCount + after)
        }
        override val size = Math.addExact(Math.addExact(leading.size, selected.size), trailing.size)
        override fun get(index: Int): PersistentAudioChunkStore.Segment {
            if (index < 0 || index >= size) throw IndexOutOfBoundsException(index.toString())
            val middle = index - leading.size
            return when {
                middle < 0 -> leading[index]
                middle == 0 -> first
                middle == selected.lastIndex -> last
                middle < selected.size -> selected[middle]
                else -> trailing[middle - selected.size]
            }
        }
    }

    /** Holds one whole-CRC-verified payload slice plus the caller's bounded decoded window. */
    private class VerifiedFrames(
        private val segments: List<PersistentAudioChunkStore.Segment>,
        private val segmentScratch: PcmNormalizer.SegmentScratch,
    ) {
        private val channels = segments.first().record.channelCount
        private val format = segments.first().record.sampleFormat
        private val frameBytes = channels * format.bytesPerSample
        private var index = 0
        private var segment = segments[0]
        private var frames = segment.frameCount
        private var start = 0L
        private var frameInSegment = 0L
        private var bytes: ByteArray? = null

        private fun advance() {
            start += frames
            index++
            segment = segments[index]
            frames = segment.frameCount
            frameInSegment = 0L
            bytes = null
        }

        fun seek(frame: Long) {
            check(frame >= start + frameInSegment)
            while (frame >= start + frames) {
                if ((index and 255) == 0) checkPcmConversionNotInterrupted()
                advance()
            }
            frameInSegment = frame - start
        }

        fun read(output: ByteBuffer, length: Int) {
            var remaining = length
            while (remaining > 0) {
                if (frameInSegment == frames) advance()
                val source = bytes ?: PcmNormalizer.readVerifiedSegment(
                    segment.record.file, segment.payloadOffsetBytes, segment.payloadBytesAtAcquire,
                    segment.payloadChecksumAtAcquire, segment.startFrame * frameBytes, frames * frameBytes,
                    segmentScratch,
                ).also { bytes = it }
                val from = Math.toIntExact(frameInSegment * frameBytes)
                val count = minOf(remaining, Math.toIntExact((frames - frameInSegment) * frameBytes))
                output.put(source, from, count)
                frameInSegment += count / frameBytes
                remaining -= count
            }
        }
    }
}

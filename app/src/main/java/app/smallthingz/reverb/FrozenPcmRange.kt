package app.smallthingz.reverb

import app.smallthingz.reverb.PersistentAudioChunkStore.Segment
import app.smallthingz.reverb.PersistentAudioChunkStore.ReadResult
import app.smallthingz.reverb.PersistentAudioChunkStore.Consumer

/** Immutable geometry, independent of a live chunk store or process-local lease. */
internal data class FrozenPcmRange(
    val segments: List<Segment>,
    val leadingContext: List<Segment>,
    val trailingContext: List<Segment>,
    val startedAtMillis: Long,
    val endedAtMillis: Long,
    val durationSeconds: Double,
) {
    fun hasExactPcm16Format(sampleRate: Int, channelCount: Int): Boolean = segments.all {
        it.record.sampleRate == sampleRate && it.record.channelCount == channelCount &&
            it.record.sampleFormat == PcmSampleFormat.PCM_16
    }

    /** The consumer's read-only slice is borrowed only for the duration of its callback. */
    fun readNormalized(
        targetSampleRate: Int,
        targetChannelCount: Int,
        targetSampleFormat: PcmSampleFormat,
        maximumOutputFrames: Long,
        maximumOutputBatchBytes: Int = PcmNormalizer.DEFAULT_OUTPUT_BATCH_BYTES,
        allowOutsideRangeContext: Boolean = true,
        consumer: Consumer,
    ): ReadResult {
        require(targetSampleRate > 0 && targetChannelCount in 1..2)
        require(maximumOutputFrames >= 0L)
        checkPcmConversionNotInterrupted()
        val outputFrameBytes = targetChannelCount * targetSampleFormat.bytesPerSample
        require(maximumOutputBatchBytes in outputFrameBytes..PcmNormalizer.DEFAULT_OUTPUT_BATCH_BYTES)
        if (maximumOutputFrames == 0L) return ReadResult(0L, 0.0)
        // A private cursor per read, never cached on the range. Rust owns phase,
        // the newest-frame cut and the source duration. No descriptor crosses JNI.
        val cursor = LongArray(8)
        var totalOutputBytes = 0L
        val segmentScratch = (consumer as? PcmOutputWindow)?.scratch ?: PcmNormalizer.SegmentScratch()
        var measuring = maximumOutputFrames != Long.MAX_VALUE
        var first = 0
        while (first < segments.size) {
            checkPcmConversionNotInterrupted()
            var end = first + 1
            var frames = segments[first].frameCount
            while (end < segments.size && segmentsAreContinuous(segments[end - 1], segments[end])) {
                if ((end and 255) == 0) checkPcmConversionNotInterrupted()
                frames = Math.addExact(frames, segments[end].frameCount)
                end++
            }
            val rate = segments[first].record.sampleRate
            require(frames >= 0L && rate > 0)
            val seal = if (measuring && end == segments.size) maximumOutputFrames else 0L
            val targetFrames = PcmTile.nextRun(cursor, frames, rate, targetSampleRate, seal)
            if (targetFrames < 0L) throw ArithmeticException("long overflow")
            if (measuring) {
                if (seal == 0L) { first = end; continue }
                measuring = false
                if (first != 0) { first = 0; continue }
                // A single run needs no replay. Retain the second pass's
                // admission checks without rereading immutable descriptors.
                for (index in segments.indices step 256) checkPcmConversionNotInterrupted()
                // A legacy rewind returns zero for every seal, including nonempty audio.
                check(cursor[0] < 0L) { "Missing PCM seal receipt" }
                cursor[0] = cursor[0].inv()
            }
            if (targetFrames > 0L) {
                totalOutputBytes += PcmStreamNormalizer.normalize(
                    segments.subList(first, end), targetFrames, cursor[0],
                    targetChannelCount, targetSampleFormat, maximumOutputBatchBytes, consumer,
                    if (first == 0) leadingContext else emptyList(),
                    if (end == segments.size) trailingContext else emptyList(),
                    allowOutsideRangeContext = allowOutsideRangeContext,
                    segmentScratch = segmentScratch,
                    frozenSourceFrames = frames,
                )
            }
            first = end
        }
        val outputDuration = if (maximumOutputFrames == Long.MAX_VALUE) Double.fromBits(cursor[1])
            else totalOutputBytes.toDouble() / outputFrameBytes / targetSampleRate
        return ReadResult(totalOutputBytes, outputDuration)
    }

    private fun segmentsAreContinuous(previous: Segment, next: Segment): Boolean =
        recordsAreContinuous(previous, next) && next.startFrame == 0L &&
            previous.startFrame + previous.frameCount == previous.payloadBytesAtAcquire / previous.record.frameBytes
    private fun recordsAreContinuous(previous: Segment, next: Segment): Boolean =
        next.continuesPreviousChunkAtAcquire && next.record.id == previous.record.id + 1u &&
            previous.record.sampleRate == next.record.sampleRate &&
            previous.record.channelCount == next.record.channelCount &&
            previous.record.sampleFormat == next.record.sampleFormat
}

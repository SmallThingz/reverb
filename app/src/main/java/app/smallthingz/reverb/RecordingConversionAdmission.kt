package app.smallthingz.reverb

import java.io.IOException
import kotlin.math.roundToLong

internal enum class RecordingFrameRounding { FLOOR, NEAREST }

/** Preserve each durable save path's existing frame quantization in preview as well. */
internal fun recordingFrameAtMillis(millis: Long, sampleRate: Int, rounding: RecordingFrameRounding): Long {
    val frames = millis.toDouble() * sampleRate.toDouble() / 1000.0
    return when (rounding) {
        RecordingFrameRounding.FLOOR -> frames.toLong()
        RecordingFrameRounding.NEAREST -> frames.roundToLong()
    }
}

/** Match the trim UI's source-derived duration, including its one-millisecond minimum. */
internal fun recordingDisplayedDurationMillis(sampleRate: Int, sourceFrames: Long): Long =
    (sourceFrames.toDouble() / sampleRate * 1_000.0).toLong().coerceAtLeast(1L)

/** Only a displayed trim endpoint denotes EOF; ordinary timed conversions keep their rounding. */
internal fun recordingTrimEndFrame(
    millis: Long,
    sampleRate: Int,
    sourceFrames: Long,
    rounding: RecordingFrameRounding,
): Long = if (millis == recordingDisplayedDurationMillis(sampleRate, sourceFrames)) sourceFrames
    else recordingFrameAtMillis(millis, sampleRate, rounding)

internal fun recordingTrimEndSeconds(endSeconds: Double, sampleRate: Int, sourceFrames: Long): Double =
    if (endSeconds == recordingDisplayedDurationMillis(sampleRate, sourceFrames) / 1_000.0)
        sourceFrames.toDouble() / sampleRate else endSeconds

internal class RecordingOutputCapacityException(
    val format: ExportFormat,
    val maximumDurationMillis: Long,
) : IOException("Selected audio exceeds the $format output capacity")

internal data class RecordingConversionPlan(
    val firstFrame: Long,
    val frameCount: Long,
    val sampleFormat: PcmSampleFormat,
)

// Only the selected plan crosses back into the writer. Status 2 carries
// the rejection duration, never an admitted interval.
internal fun WavPcmLayout.admitted(
    format: ExportFormat, mode: Int, start: Long, end: Long, limit: Long?,
): RecordingConversionPlan {
    val flac = format == ExportFormat.FLAC
    val output = if (flac) PcmSampleFormat.PCM_16 else sampleFormat
    val selected = LongArray(2)
    when (WavReader.admit(sampleRate, frameCount, mode, start, end, channelCount,
        output.storageCode.toInt(), flac, limit != null, limit ?: 0L, selected)) {
        0 -> return RecordingConversionPlan(selected[0], selected[1], output)
        2 -> throw RecordingOutputCapacityException(format, selected[0])
        else -> throw IllegalArgumentException("Failed requirement.")
    }
}

internal inline fun <T> withAdmittedRecordingConversion(
    layout: WavPcmLayout, format: ExportFormat, startMillis: Long, endMillis: Long?,
    maximumOutputFrames: Long? = null,
    useDisplayedEnd: Boolean = false,
    convert: (RecordingConversionPlan) -> T,
): T {
    val mode = when {
        endMillis == null -> WavReader.TAIL
        useDisplayedEnd -> WavReader.DISPLAYED
        else -> WavReader.TIMED
    }
    return convert(layout.admitted(format, mode, startMillis, endMillis ?: 0L, maximumOutputFrames))
}

internal inline fun <T> withAdmittedRecordingFrameRange(
    layout: WavPcmLayout, format: ExportFormat, firstFrame: Long, frameCount: Long,
    maximumOutputFrames: Long? = null,
    convert: (RecordingConversionPlan) -> T,
): T = convert(layout.admitted(format, WavReader.EXACT, firstFrame, frameCount, maximumOutputFrames))

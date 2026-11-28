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

/** Source geometry is known before any output, writer or decoder is acquired. */
internal inline fun <T> withAdmittedRecordingConversion(
    layout: WavPcmLayout,
    format: ExportFormat,
    startMillis: Long,
    endMillis: Long?,
    maximumOutputFrames: Long = exportFrameLimit(
        format, ExportCodec.PCM_16, layout.sampleRate, layout.channelCount,
        if (format == ExportFormat.FLAC) PcmSampleFormat.PCM_16 else layout.sampleFormat,
    ),
    useDisplayedEnd: Boolean = false,
    convert: (RecordingConversionPlan) -> T,
): T {
    require(startMillis >= 0L && (endMillis == null || endMillis > startMillis))
    require(layout.sampleRate > 0 && layout.frameCount > 0L && maximumOutputFrames >= 0L)
    val first = recordingFrameAtMillis(startMillis, layout.sampleRate, RecordingFrameRounding.FLOOR)
        .coerceIn(0L, layout.frameCount - 1L)
    val end = endMillis?.let {
        if (useDisplayedEnd) recordingTrimEndFrame(it, layout.sampleRate, layout.frameCount, RecordingFrameRounding.FLOOR)
        else recordingFrameAtMillis(it, layout.sampleRate, RecordingFrameRounding.FLOOR)
    }
        ?.coerceIn(first + 1L, layout.frameCount) ?: layout.frameCount
    return withAdmittedRecordingFrameRange(layout, format, first, end - first, maximumOutputFrames, convert)
}

/** Callers retain their own frame rounding; capacity is checked before acquiring any output. */
internal inline fun <T> withAdmittedRecordingFrameRange(
    layout: WavPcmLayout,
    format: ExportFormat,
    firstFrame: Long,
    frameCount: Long,
    maximumOutputFrames: Long = exportFrameLimit(
        format, ExportCodec.PCM_16, layout.sampleRate, layout.channelCount,
        if (format == ExportFormat.FLAC) PcmSampleFormat.PCM_16 else layout.sampleFormat,
    ),
    convert: (RecordingConversionPlan) -> T,
): T {
    require(layout.sampleRate > 0 && layout.frameCount > 0L && maximumOutputFrames >= 0L)
    require(firstFrame >= 0L && frameCount > 0L && firstFrame <= layout.frameCount - frameCount)
    if (frameCount > maximumOutputFrames) {
        throw RecordingOutputCapacityException(format, maximumOutputFrames * 1000L / layout.sampleRate)
    }
    return convert(RecordingConversionPlan(firstFrame, frameCount,
        if (format == ExportFormat.FLAC) PcmSampleFormat.PCM_16 else layout.sampleFormat))
}

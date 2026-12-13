package app.smallthingz.reverb

import kotlin.math.abs
import kotlin.math.roundToInt

/** Bounded phase search inside the existing verified cache; transport anchors and pitch are unchanged. */
internal fun alignedShuttleStartFrame(
    window: ByteArray,
    channelCount: Int,
    nominalStart: Int,
    grainFrames: Int,
    previousTail: ByteArray,
    signedRate: Float,
    sampleRate: Int,
    allowAlignment: Boolean,
    selectedFirstFrame: Int = 0,
    selectedEndFrame: Int = window.size / (channelCount * 2),
    maximumContinuousShiftFrames: Int? = null,
    speed: Float = shuttleAudibleSpeed(signedRate),
): Int {
    val frameBytes = channelCount * 2
    require(channelCount in 1..2)
    val windowFrames = window.size / frameBytes
    require(nominalStart >= 0 && grainFrames > 0 && nominalStart.toLong() + grainFrames <= windowFrames)
    val magnitude = abs(signedRate)
    if (!allowAlignment || previousTail.isEmpty() || !signedRate.isFinite() ||
        (magnitude <= 1f && maximumContinuousShiftFrames == null) ||
        (sampleRate != 44_100 && sampleRate != 48_000 && sampleRate != 96_000) ||
        selectedFirstFrame < 0 || selectedEndFrame > windowFrames ||
        nominalStart < selectedFirstFrame || nominalStart.toLong() + grainFrames > selectedEndFrame
    ) return nominalStart
    checkPcmConversionNotInterrupted()
    val outputFrames = (grainFrames / speed).roundToInt().coerceIn(1, grainFrames)
    val overlap = minOf(previousTail.size / frameBytes, outputFrames / 3)
    if (overlap < 16 || outputFrames < 2) return nominalStart
    val radius = minOf((sampleRate * .004).roundToInt(), maximumContinuousShiftFrames ?: Int.MAX_VALUE)
    if (radius <= 0) return nominalStart
    val first = maxOf(selectedFirstFrame, nominalStart - radius)
    val last = minOf(selectedEndFrame - grainFrames, nominalStart + radius)
    if (first == last) return nominalStart
    val sourceSpan = (grainFrames - 1).toDouble()
    val outputSpan = (outputFrames - 1).toDouble()
    val best = ShuttlePcmNative.candidate(window, previousTail, channelCount, nominalStart,
        first, last, grainFrames, outputFrames, overlap, signedRate < 0f, (sampleRate / 12_000.0).roundToInt())
    check(best in first..last) { "Invalid shuttle phase candidate" }
    if (best == nominalStart) return nominalStart
    // Only accept the candidate after verifying both rendered channels in Rust.
    return if (ShuttlePcmNative.coherent(window, best, grainFrames, channelCount, signedRate < 0f,
            outputFrames, overlap, sourceSpan / outputSpan, previousTail)) best else nominalStart
}

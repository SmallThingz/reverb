package app.smallthingz.reverb

import kotlin.math.abs

// Pre-migration reference for source movement, audible overlap and settled edges.
private const val SHUTTLE_CROSSFADE_SECONDS = 0.008
private const val SHUTTLE_SOURCE_HOP_SECONDS = 0.024 - SHUTTLE_CROSSFADE_SECONDS
private const val SHUTTLE_MAX_TARGET_ERROR_SECONDS = SHUTTLE_SOURCE_HOP_SECONDS * 4.0
private const val SHUTTLE_MIN_AUDIBLE_SPEED = 1f

internal fun shuttleSourceRequiresReanchor(
    previousAnchorSeconds: Double?,
    targetAnchorSeconds: Double,
    signedRate: Float,
): Boolean {
    val previous = previousAnchorSeconds?.takeIf { it.isFinite() } ?: return false
    if (!targetAnchorSeconds.isFinite() || !signedRate.isFinite() || signedRate == 0f) {
        return false
    }
    val direction = if (signedRate >= 0f) 1.0 else -1.0
    return (targetAnchorSeconds - previous) * direction > SHUTTLE_MAX_TARGET_ERROR_SECONDS
}

internal fun nextShuttleSourceAnchorSeconds(
    previousAnchorSeconds: Double?,
    targetAnchorSeconds: Double,
    signedRate: Float,
): Double? {
    if (!targetAnchorSeconds.isFinite() || !signedRate.isFinite()) return null
    val magnitude = abs(signedRate)
    if (magnitude == 0f) return null
    val previous = previousAnchorSeconds?.takeIf { it.isFinite() } ?: return targetAnchorSeconds
    val direction = if (signedRate >= 0f) 1.0 else -1.0
    val distanceTowardTarget = (targetAnchorSeconds - previous) * direction
    // Below one output hop, replaying another grain would loop mostly the same waveform.
    // Wait for meaningful source movement instead of replaying the previous waveform.
    if (distanceTowardTarget + 1e-9 < SHUTTLE_SOURCE_HOP_SECONDS) return null
    // A smooth head must not become an audible history lesson on long timelines. If the
    // gesture target gets more than four output hops away, re-anchor at the current target;
    // the caller fades out/in across that discontinuity instead of letting latency grow unbounded.
    if (shuttleSourceRequiresReanchor(previous, targetAnchorSeconds, signedRate)) return targetAnchorSeconds
    // Otherwise converge in bounded source hops. The command rate is actual source-time per
    // wall-clock second, so it can be much larger than the audible pitch ceiling. Slow motion
    // waits for one meaningful hop and then jumps to the live target instead of replaying an
    // almost-identical grain.
    val maxAdvance = SHUTTLE_SOURCE_HOP_SECONDS * maxOf(1f, magnitude).toDouble()
    val advance = minOf(distanceTowardTarget, maxAdvance)
    return previous + direction * advance
}

private fun shuttleSourceOverlapSeconds(rate: Float): Double =
    SHUTTLE_CROSSFADE_SECONDS * shuttleAudibleSpeed(rate)

/** At slow rates, sample the gesture only once one source overlap of new material is available. */
internal fun nextContinuousShuttleGrainAnchorSeconds(previous: Double?, target: Double, rate: Float): Double? {
    if (previous == null) return target
    val magnitude = abs(rate.toDouble())
    val direction = if (rate < 0f) -1.0 else 1.0
    val sourceHop = maxOf(SHUTTLE_SOURCE_HOP_SECONDS * magnitude, shuttleSourceOverlapSeconds(rate))
    val directedAdvance = (target - previous) * direction
    val requiredAdvance = sourceHop - SHUTTLE_CROSSFADE_SECONDS * magnitude
    return if (directedAdvance + 1e-9 >= requiredAdvance) previous + direction * sourceHop else null
}

internal fun sparseShuttleWaitExceedsOverlap(previous: Double?, target: Double, rate: Float): Boolean {
    if (previous == null) return false
    val direction = if (rate < 0f) -1.0 else 1.0
    val progress = ((target - previous) * direction).coerceAtLeast(0.0)
    // The scheduler may render one overlap ahead. Settle only if even with that
    // lead, the next meaningfully different source still needs another overlap.
    return shuttleSourceOverlapSeconds(rate) - progress > 2.0 * SHUTTLE_CROSSFADE_SECONDS * abs(rate.toDouble())
}

internal fun shuttleWaitFinishesPendingTail(signedRate: Float): Boolean =
    abs(signedRate) < SHUTTLE_MIN_AUDIBLE_SPEED

internal fun shuttleAnchorAfterGrain(
    anchorSeconds: Double,
    startSeconds: Double,
    endSeconds: Double,
    durationSeconds: Double,
    signedRate: Float,
): Double = when {
    signedRate >= 0f && endSeconds >= durationSeconds -> durationSeconds
    signedRate < 0f && startSeconds <= 0.0 -> 0.0
    else -> anchorSeconds
}

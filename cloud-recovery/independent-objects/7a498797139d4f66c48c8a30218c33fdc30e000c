package app.smallthingz.reverb.reference

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

// Verbatim scalar definitions from the origin/main kotlin-ui pin c337da027e385bfa3d42523c822d0a35b3f414a0,
// src/main/kotlin/smallthingz/ui/common/SpringFineSeekMotion.kt (SHA-256 c7e958d4805943cbca0c3acd690489417758e0878ac07bef2843efa243088aeb).
private const val RANGE_FINE_TUNE_HORIZONTAL_SEEK_GAIN = 1f / 0.62f

fun rangeFineTuneSeekPull(horizontalVisualPull: Float): Float =
    (horizontalVisualPull * RANGE_FINE_TUNE_HORIZONTAL_SEEK_GAIN).coerceIn(-1f, 1f)

fun rangeFineTuneTimelineRate(
    horizontalPull: Float,
    verticalPull: Float = 0f,
): Float {
    val pull = horizontalPull.coerceIn(-1f, 1f)
    val magnitude = abs(pull)
    if (magnitude <= 0.002f) return 0f
    val normalized = ((magnitude - 0.002f) / 0.998f).coerceIn(0f, 1f)
    // Fraction of the whole timeline traversed per second. This deliberately
    // contains no absolute seconds, so gesture feel scales with clip length.
    val horizontalRate =
        0.00002f +
            0.00040f * normalized +
            0.0040f * normalized.pow(3) +
            0.055f * normalized.pow(7)
    val y = verticalPull.coerceIn(-1f, 1f)
    val speedScale = if (y <= 0f) {
        1f + 5f * (-y).pow(1.45f)
    } else {
        0.018f + 0.982f * (1f - y).pow(3.1f)
    }
    return sign(pull) * horizontalRate * speedScale
}

fun rangeFineTuneDeltaSeconds(
    horizontalPull: Float,
    verticalPull: Float,
    durationSeconds: Float,
    dtSeconds: Float,
): Float = rangeFineTuneTimelineRate(horizontalPull, verticalPull) *
    durationSeconds.coerceAtLeast(0f) *
    dtSeconds.coerceAtLeast(0f)

/** The signed source seconds advanced per elapsed second at this pull, before frame caps. */
fun rangeFineTuneShuttleRate(
    horizontalPull: Float,
    verticalPull: Float,
    durationSeconds: Float,
): Float {
    val duration = durationSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    if (duration <= 0f) return 0f
    return rangeFineTuneTimelineRate(
        horizontalPull = rangeFineTuneSeekPull(horizontalPull),
        verticalPull = verticalPull,
    ) * duration
}

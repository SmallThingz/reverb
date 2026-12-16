package app.smallthingz.reverb

internal fun interface FineSeekQuantizer {
    fun quantize(value: Double): Double
}

/** Retain only this gesture's rounding remainder; clamped motion never becomes reverse debt. */
internal class FineSeekPosition<T : Any> {
    private var target: T? = null
    private var precise = 0.0
    private var applied = Double.NaN
    private var lower = Double.NaN
    private var upper = Double.NaN

    fun reset() {
        target = null
        applied = Double.NaN
    }

    fun project(target: T, current: Double, delta: Double, minimum: Double, maximum: Double): Double {
        val origin = if (this.target == target && applied == current && lower == minimum && upper == maximum) {
            precise
        } else {
            current
        }
        return (origin + (delta.takeIf { it.isFinite() } ?: 0.0)).coerceIn(minimum, maximum)
    }

    fun advance(
        target: T,
        current: Double,
        delta: Double,
        minimum: Double,
        maximum: Double,
        quantize: FineSeekQuantizer,
    ): Double {
        val requested = project(target, current, delta, minimum, maximum)
        val result = quantize.quantize(requested).coerceIn(minimum, maximum)
        this.target = target
        precise = requested
        applied = result
        lower = minimum
        upper = maximum
        return result
    }
}

internal fun adjustRangeFineSeekPosition(
    position: FineSeekPosition<RangeEditTarget>,
    values: RangeEditValues,
    target: RangeEditTarget,
    deltaSeconds: Float,
    durationSeconds: Float,
): RangeEditUpdate {
    val limits = rangeBounds(durationSeconds, target)
    if (!limits.valid) return RangeEditUpdate(values)
    val requested = position.advance(
        target, editTargetValue(values, target).toDouble(), deltaSeconds.toDouble(),
        limits.start.toDouble(), limits.end.toDouble(),
        quantize = { it.toFloat().toDouble() },
    )
    return adjustRangeEditTarget(values, target, requested.toFloat(), durationSeconds)
}

internal fun projectRangeFineSeekPosition(
    position: FineSeekPosition<RangeEditTarget>,
    values: RangeEditValues,
    target: RangeEditTarget,
    pendingDeltaSeconds: Float,
    durationSeconds: Float,
): Double {
    val limits = rangeBounds(durationSeconds, target)
    if (!limits.valid) return editTargetValue(values, target).toDouble()
    return position.project(
        target, editTargetValue(values, target).toDouble(), pendingDeltaSeconds.toDouble(),
        limits.start.toDouble(), limits.end.toDouble(),
    )
}

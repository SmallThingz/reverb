package app.smallthingz.reverb

import kotlin.math.roundToInt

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

/** Only the gesture identity and the raw sample survive between frames. */
internal class InlineFineSeekPosition {
    private var lastTarget: InlineFineSeekTarget? = null
    private var lastDuration = 0
    private var sample = 0L

    fun reset() { lastTarget = null }

    fun project(target: InlineFineSeekTarget, current: Int, duration: Int, seconds: Float, commit: Boolean): Double {
        val length = duration.coerceAtLeast(1)
        val carry = if (lastTarget == target && lastDuration == length) sample else Double.NaN.toRawBits()
        val next = InlineSeek.project(InlineSeek.FINE, target, duration, (carry ushr 32).toInt(),
            carry.toInt(), current, seconds.toRawBits())
        if (commit) {
            lastTarget = target
            lastDuration = length
            sample = next
        }
        return Double.fromBits(next)
    }

    inline fun <R> advance(target: InlineFineSeekTarget, cursor: Int, start: Int, end: Int, duration: Int,
        seconds: Float, apply: (Int, Int, Int) -> R): R {
        val current = when (target) {
            InlineFineSeekTarget.PLAYHEAD -> cursor
            InlineFineSeekTarget.TRIM_START -> start
            InlineFineSeekTarget.TRIM_END -> end
        }
        val requested = project(target, current, duration, seconds, commit = true).roundToInt()
        if (target == InlineFineSeekTarget.PLAYHEAD && cursor in 0..duration && start in 0..end && end <= duration) {
            return apply(requested, start, end)
        }
        // Retain the old normalization for malformed or just-shortened revisions.
        val delta = requested - current
        val bounds = InlineSeek.project(InlineSeek.STEP, target, duration, start, end, delta)
        val next = if (target == InlineFineSeekTarget.PLAYHEAD)
            InlineSeek.project(InlineSeek.CURSOR, target, duration, value = cursor, aux = delta).toInt()
        else cursor.coerceIn(0, duration.coerceAtLeast(1))
        return apply(next, (bounds shr 32).toInt(), bounds.toInt())
    }
}

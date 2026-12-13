package app.smallthingz.reverb

import smallthingz.ui.common.UiInputGesture

/** Reachable endpoint bounds use the same minimum gap and corner pushing as pointer edits. */
internal fun rangeEndpointLimits(
    durationSeconds: Float,
    target: RangeEditTarget,
): ClosedFloatingPointRange<Float>? {
    val bounds = rangeBounds(durationSeconds, target)
    return if (bounds.valid) bounds.start..bounds.end else null
}

/** Selection and discrete edits share live admission; rejection never pauses a newer owner. */
internal fun runRangeEndpointAction(
    values: RangeEditValues,
    durationSeconds: Float,
    target: RangeEditTarget,
    requestedSeconds: Double?,
    gesture: UiInputGesture,
    pause: () -> Unit,
    apply: (RangeEditUpdate) -> Unit,
): Boolean {
    val limits = rangeBounds(durationSeconds, target)
    if (!limits.valid) return false
    if (!values.startSeconds.isFinite() || !values.endSeconds.isFinite()) return false
    if (requestedSeconds != null && !requestedSeconds.isFinite()) return false
    val update = if (requestedSeconds == null) {
        RangeEditUpdate(values)
    } else {
        adjustRangeEditTarget(
            values = values,
            target = target,
            requestedSeconds = requestedSeconds
                .coerceIn(limits.start.toDouble(), limits.end.toDouble()).toFloat(),
            durationSeconds = durationSeconds,
        )
    }
    return gesture.perform {
        pause()
        apply(update)
    }
}

internal typealias RangeEndpointKeyOwner = smallthingz.ui.reverb.RangeEndpointKeyOwner<RangeInputGesture>

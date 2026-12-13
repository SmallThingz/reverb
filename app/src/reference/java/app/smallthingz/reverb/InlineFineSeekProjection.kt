package app.smallthingz.reverb

// Value-based entry points retained only for the released renderer and its fixtures.
internal fun adjustInlineFineSeekPosition(
    position: InlineFineSeekPosition,
    values: InlineFineSeekValues,
    target: InlineFineSeekTarget,
    deltaSeconds: Float,
    durationMillis: Int,
): InlineFineSeekValues = position.advance(target, values.cursorMillis, values.startMillis,
    values.endMillis, durationMillis, deltaSeconds, ::InlineFineSeekValues)

internal fun projectInlineFineSeekPosition(
    position: InlineFineSeekPosition,
    values: InlineFineSeekValues,
    target: InlineFineSeekTarget,
    pendingDeltaSeconds: Float,
    durationMillis: Int,
): Double {
    val current = when (target) {
        InlineFineSeekTarget.PLAYHEAD -> values.cursorMillis
        InlineFineSeekTarget.TRIM_START -> values.startMillis
        InlineFineSeekTarget.TRIM_END -> values.endMillis
    }
    return position.project(target, current, durationMillis, pendingDeltaSeconds, commit = false) / 1_000.0
}

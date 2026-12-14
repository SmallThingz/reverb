package app.smallthingz.reverb

/** Discrete accessible/key edits use the same pinned target transaction as the native dial. */
internal fun runRangeDurationAction(
    requestedSeconds: Double,
    maximumSeconds: Double,
    ready: Boolean,
    begin: () -> Unit,
    commit: (Float) -> Unit,
    end: () -> Unit,
): Boolean {
    if (!ready) return false
    val seconds = CapturePolicy.durationRequest(requestedSeconds, maximumSeconds)
    if (seconds.isNaN()) return false
    begin()
    try {
        commit(seconds)
    } finally {
        end()
    }
    return true
}

/** Float endpoints must stay inside the exact payload cap after addition/subtraction rounds. */
internal fun boundRangeDurationActionValues(
    values: RangeEditValues,
    target: RangeEditTarget,
    maximumSeconds: Double,
    snapshotDurationSeconds: Double? = null,
): RangeEditValues {
    val end = target == RangeEditTarget.END
    val edge = CapturePolicy.durationBoundary(snapshotDurationSeconds != null, snapshotDurationSeconds ?: 0.0,
        values.startSeconds, values.endSeconds, maximumSeconds, end)
    if (edge.isNaN()) return values
    return if (end) RangeEditValues(values.startSeconds, edge) else RangeEditValues(edge, values.endSeconds)
}

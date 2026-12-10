package app.smallthingz.reverb

internal fun homeRangeMinimumSeconds(durationSeconds: Double): Float = minOf(.05f, durationSeconds.toFloat())

/** The service consumes Float endpoints and resolves the terminal coordinate to the exact pinned end. */
internal fun homeRangeEndpointsValid(durationSeconds: Double, start: Double, end: Double): Boolean {
    if (!durationSeconds.isFinite() || start < 0 || !(start < end && end <= durationSeconds)) return false
    val first = start.toFloat()
    val last = end.toFloat()
    val gap = homeRangeMinimumSeconds(durationSeconds)
    // Editing either boundary can produce the last representable interval at the 50ms limit.
    return (last >= first + gap || first <= last - gap) &&
        rangeSelectionDurationExactSeconds(first, last, durationSeconds) > 0
}

internal fun homeRangeEndpointLimits(duration: Double, editingEnd: Boolean): ClosedFloatingPointRange<Double> {
    val terminal = duration.toFloat()
    val gap = homeRangeMinimumSeconds(duration)
    return if (editingEnd) minOf(duration, gap.toDouble())..duration
    else 0.0..minOf(terminal - gap, Math.nextDown(terminal)).coerceAtLeast(0f).toDouble()
}

/** Preserve the opposite endpoint unless the moving Float crosses its permitted boundary. */
internal fun homeRangeMovedEndpoints(duration: Double, editingEnd: Boolean, requested: Double,
                                    start: Double, end: Double): Pair<Double, Double> {
    val terminal = duration.toFloat()
    val gap = homeRangeMinimumSeconds(duration)
    val moved = requested.coerceIn(homeRangeEndpointLimits(duration, editingEnd)).toFloat()
    fun seconds(value: Float) = if (value == terminal) duration else value.toDouble()
    return if (editingEnd) {
        val first = start.toFloat()
        val crosses = moved <= first || moved < first + gap
        val lower = if (crosses) seconds(minOf(moved - gap, Math.nextDown(moved)).coerceAtLeast(0f)) else start
        lower to seconds(moved)
    } else {
        val last = end.toFloat()
        val crosses = moved >= last || moved > last - gap
        val upper = if (crosses) seconds(maxOf(moved + gap, Math.nextUp(moved)).coerceAtMost(terminal)) else end
        seconds(moved) to upper
    }
}

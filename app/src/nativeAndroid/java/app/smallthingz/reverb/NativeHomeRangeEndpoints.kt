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

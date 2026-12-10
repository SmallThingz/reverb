package app.smallthingz.reverb

/** The published bounds change with the endpoint. The begin callback belongs to one draft. */
internal data class NativeHomeDurationModel(
    val seconds: Double,
    val maximum: Double,
    val begin: () -> NativeHomeDurationEdit?,
)

/** Null ends a cancelled edit. Home checks the edit identity again at settlement. */
internal fun interface NativeHomeDurationEdit {
    fun finish(seconds: Double?)
}

internal class NativeHomeDurationBounds(
    val available: Double, val start: Float, val end: Float, val editingEnd: Boolean, cap: Double,
) {
    private val first = rangeSnapshotStartSeconds(available, start, end)
    private val last = rangeSnapshotEndSeconds(available, start, end)
    val seconds = last - first
    val maximum = minOf(cap, if (editingEnd) available - first else last)

    /** Choose the closest service-representable endpoint inside the exact cap. */
    fun resizedEndpoint(request: Double): Double? {
        if (!request.isFinite() || !maximum.isFinite() || maximum <= 0.0) return null
        val minimum = minOf(homeRangeMinimumSeconds(available).toDouble(), maximum)
        val amount = request.coerceIn(minimum, maximum)
        if (editingEnd) {
            var candidate = (first + amount).coerceAtMost(available).toFloat()
            if (candidate <= start) candidate = Math.nextUp(start)
            if (rangeSelectionDurationExactSeconds(start, candidate, available) > maximum)
                candidate = Math.nextDown(candidate)
            return rangeSnapshotEndSeconds(available, start, candidate).takeIf { it > first }
        }
        var candidate = (last - amount).coerceAtLeast(0.0).toFloat()
        if (candidate >= end) candidate = Math.nextDown(end)
        if (rangeSelectionDurationExactSeconds(candidate, end, available) > maximum)
            candidate = Math.nextUp(candidate)
        return rangeSnapshotStartSeconds(available, candidate, end).takeIf { it < last }
    }
}

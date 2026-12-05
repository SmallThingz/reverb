package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds

internal class NativeHomeDurationBounds(
    val available: Double, val start: Float, val end: Float, val editingEnd: Boolean, cap: Double,
) {
    val seconds: Double
    val maximum: Double

    init {
        val first = rangeSnapshotStartSeconds(available, start, end)
        val last = rangeSnapshotEndSeconds(available, start, end)
        seconds = last - first
        maximum = minOf(cap, if (editingEnd) available - first else last)
    }

    /** Choose the closest service-representable endpoint inside the exact cap. */
    fun resizedEndpoint(request: Double): Double? =
        HomeRangeMath.resizedEndpoint(available, start, end, editingEnd, maximum, request)
            .takeUnless { it.isNaN() }
}

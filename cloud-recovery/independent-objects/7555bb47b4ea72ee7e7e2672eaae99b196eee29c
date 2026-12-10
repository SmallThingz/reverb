package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds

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

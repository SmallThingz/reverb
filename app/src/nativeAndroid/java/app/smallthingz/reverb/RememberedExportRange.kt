package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import kotlin.math.roundToLong

internal data class RememberedRangeExport(
    val selectionLengthMillis: Long,
    val endOffsetMillis: Long,
)

internal data class RestoredRangeExport(
    val startSeconds: Float,
    val endSeconds: Float,
)

internal fun restoreRememberedRangeExport(
    availableSeconds: Float,
    remembered: RememberedRangeExport?,
): RestoredRangeExport {
    val available = if (!availableSeconds.isFinite() || availableSeconds < 0f) 0f else availableSeconds
    if (available <= 0f || remembered == null ||
        remembered.selectionLengthMillis <= 0L || remembered.endOffsetMillis < 0L ||
        remembered.selectionLengthMillis.toDouble() / 1_000.0 >= available.toDouble()
    ) {
        return RestoredRangeExport(0f, available)
    }
    val restored = HomeRangeMath.restoreRememberedRange(available, remembered.selectionLengthMillis, remembered.endOffsetMillis)
    return RestoredRangeExport(Float.fromBits((restored ushr 32).toInt()), Float.fromBits(restored.toInt()))
}

internal fun rememberedRangeExportFromSavedRange(
    availableSeconds: Double,
    startSeconds: Float,
    endSeconds: Float,
    actualSelectionMillis: Long? = null,
): RememberedRangeExport? {
    val available = availableSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: return null
    if (!startSeconds.isFinite() || !endSeconds.isFinite() || available <= 0.0) return null
    val start = rangeSnapshotStartSeconds(available, startSeconds, endSeconds)
    val end = rangeSnapshotEndSeconds(available, startSeconds, endSeconds)
    val requestedSelectionMillis = ((end - start) * 1_000.0).roundToLong()
    if (requestedSelectionMillis <= 0L) return null
    val availableMillis = (available * 1_000.0).roundToLong().coerceAtLeast(1L)
    val selectionMillis = actualSelectionMillis
        ?.takeIf { it > 0L }
        ?.coerceAtMost(availableMillis)
        ?: requestedSelectionMillis
    val endOffsetMillis = ((available - end) * 1_000.0).roundToLong().coerceAtLeast(0L)
    return RememberedRangeExport(selectionMillis, endOffsetMillis)
}

internal fun rangeSelectionDurationExactSeconds(
    startSeconds: Float,
    endSeconds: Float,
): Double {
    if (!startSeconds.isFinite() || !endSeconds.isFinite()) return 0.0
    return (endSeconds.toDouble() - startSeconds.toDouble()).coerceAtLeast(0.0)
}

internal fun rangeSelectionDurationExactSeconds(
    startSeconds: Float,
    endSeconds: Float,
    availableSeconds: Double,
): Double {
    return HomeRangeMath.snapshotLength(availableSeconds, startSeconds, endSeconds)
}

internal fun rangeExportSelectionWithinLimit(
    selectedDurationSeconds: Double,
    maximumDurationSeconds: Double,
): Boolean = selectedDurationSeconds.isFinite() &&
    maximumDurationSeconds.isFinite() &&
    selectedDurationSeconds > 0.0 &&
    maximumDurationSeconds >= 0.0 &&
    selectedDurationSeconds <= maximumDurationSeconds

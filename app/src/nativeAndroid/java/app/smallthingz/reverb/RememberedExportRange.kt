package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import kotlin.math.roundToLong

internal data class RangeEditValues(
    val startSeconds: Float,
    val endSeconds: Float,
)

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
    val available = availableSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
    if (available <= 0f || remembered == null ||
        remembered.selectionLengthMillis <= 0L || remembered.endOffsetMillis < 0L
    ) {
        return RestoredRangeExport(0f, available)
    }
    val selectionSeconds = remembered.selectionLengthMillis.toDouble() / 1_000.0
    if (selectionSeconds >= available.toDouble()) {
        return RestoredRangeExport(0f, available)
    }
    val maxEndOffsetSeconds = available.toDouble() - selectionSeconds
    val endOffsetSeconds = (remembered.endOffsetMillis.toDouble() / 1_000.0)
        .coerceIn(0.0, maxEndOffsetSeconds)
    val end = available.toDouble() - endOffsetSeconds
    val start = (end - selectionSeconds).coerceAtLeast(0.0)
    // Keep the remembered end when Float conversion collapses a valid short selection.
    val values = ensurePositiveRangeSelection(
        values = RangeEditValues(start.toFloat(), end.toFloat()),
        durationSeconds = available,
        minimumRange = selectionSeconds.toFloat(),
        preferMovingStart = true,
    )
    return RestoredRangeExport(values.startSeconds, values.endSeconds)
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

// At long offsets the 50 ms gap can round to zero. Repair only collapsed results,
// preserving the intended fixed endpoint where a neighbouring Float is available.
private fun ensurePositiveRangeSelection(
    values: RangeEditValues,
    durationSeconds: Float,
    minimumRange: Float,
    preferMovingStart: Boolean,
): RangeEditValues {
    val start = values.startSeconds
    val end = values.endSeconds
    if (durationSeconds <= 0f || !start.isFinite() || !end.isFinite() || start < end) return values
    return if ((preferMovingStart && end > 0f) || start >= durationSeconds) {
        val earlier = (end - minimumRange).coerceAtLeast(0f)
        RangeEditValues(if (earlier < end) earlier else java.lang.Math.nextDown(end), end)
    } else {
        val later = (start + minimumRange).coerceAtMost(durationSeconds)
        RangeEditValues(start, if (later > start) later else java.lang.Math.nextUp(start))
    }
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

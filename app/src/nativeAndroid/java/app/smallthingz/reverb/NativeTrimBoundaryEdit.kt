package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlayerTime.parseNativeLibraryTimeInput

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

private fun trimHandleLimits(duration: Int, isStart: Boolean): IntRange {
    val gap = minOf(50, duration)
    return if (isStart) 0..(duration - gap) else gap..duration
}

/** Parse a single edited handle. Like dragging, crossing the other handle moves it
 * just far enough to keep the minimum interval. NativeLibraryRange owns that move. */
internal fun nativeTrimBoundaryEdit(input: String, duration: Int, isStart: Boolean): Int? {
    if (duration <= 0) return null
    val text = input.trim()
    // Exact-time editors accept integer milliseconds and the displayed clock format.
    // Clamp wide integer requests before narrowing to preserve the chosen edge.
    val requested = text.toLongOrNull() ?: parseNativeLibraryTimeInput(text)?.toLong() ?: return null
    val limits = trimHandleLimits(duration, isStart)
    return requested.coerceIn(limits.first.toLong(), limits.last.toLong()).toInt()
}

/** Android advertises seconds as Floats. The two advertised ends still identify exact
 * source milliseconds, even where adjacent milliseconds share one Float. */
internal data class NativeTrimBoundaryProgress(
    val duration: Int,
    val isStart: Boolean,
    val currentMillis: Int,
    val applyMillis: (Int) -> Boolean,
) {
    @Suppress("DEPRECATION")
    fun populate(info: AccessibilityNodeInfo) {
        if (duration <= 0) return
        val limits = trimHandleLimits(duration, isStart)
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            limits.first / 1000f, limits.last / 1000f, currentMillis.coerceIn(limits) / 1000f)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
    }

    @Suppress("DEPRECATION")
    fun perform(args: Bundle?): Boolean {
        val seconds = args?.get(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) as? Float ?: return false
        if (duration <= 0 || !seconds.isFinite()) return false
        val limits = trimHandleLimits(duration, isStart)
        val millis = when {
            seconds <= limits.first / 1000f -> limits.first
            seconds >= limits.last / 1000f -> limits.last
            else -> (seconds.toDouble() * 1000).roundToInt().coerceIn(limits)
        }
        return applyMillis(millis)
    }
}

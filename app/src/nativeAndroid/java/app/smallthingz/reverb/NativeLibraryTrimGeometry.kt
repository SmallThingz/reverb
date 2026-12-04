package app.smallthingz.reverb

import kotlin.math.abs

internal fun nativeTrimTargetsStart(pointer: Int, start: Int, end: Int, threshold: Int, activeStart: Boolean): Boolean {
    val fromStart = abs(pointer - start)
    val fromEnd = abs(pointer - end)
    return when {
        fromStart <= threshold && fromStart <= fromEnd -> true
        fromEnd <= threshold -> false
        else -> activeStart
    }
}

internal fun nativeTrimBounds(lower: Int, upper: Int, duration: Int, activeStart: Boolean): IntRange {
    val gap = minOf(50, duration)
    return if (activeStart) {
        val start = lower.coerceIn(0, duration - gap)
        start..upper.coerceIn(start + gap, duration)
    } else {
        val end = upper.coerceIn(gap, duration)
        lower.coerceIn(0, end - gap)..end
    }
}

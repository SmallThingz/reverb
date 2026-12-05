package app.smallthingz.reverb

import kotlin.math.floor

internal fun recorderDurationText(seconds: Long): String {
    val total = seconds.coerceAtLeast(0)
    val hours = total / 3600
    val minutes = (total % 3600 / 60).toInt()
    val remainder = (total % 60).toInt()
    return buildString {
        if (hours > 0) {
            append(hours).append(':')
            if (minutes < 10) append('0')
        }
        append(minutes).append(':')
        if (remainder < 10) append('0')
        append(remainder)
    }
}

internal fun formatRangeTimeInput(seconds: Double): String {
    val safeSeconds = if (seconds.isFinite()) seconds.coerceAtLeast(0.0) else 0.0
    // Display exactly tenths, and floor rather than round so the rendered end time can
    // never jump beyond the actual retained audio boundary.
    val totalTenths = floor(safeSeconds * 10.0).toLong()
    val totalSeconds = totalTenths / 10L
    val tenth = (totalTenths % 10L).toInt()
    val hours = totalSeconds / 3_600L
    val minutes = ((totalSeconds % 3_600L) / 60L).toInt()
    val secs = (totalSeconds % 60L).toInt()
    val base = if (hours > 0L) {
        "$hours:${minutes.toString().padStart(2, '0')}:${secs.toString().padStart(2, '0')}"
    } else {
        "${minutes}:${secs.toString().padStart(2, '0')}"
    }
    return "$base.$tenth"
}

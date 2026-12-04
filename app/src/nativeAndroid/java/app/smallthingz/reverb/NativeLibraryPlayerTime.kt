package app.smallthingz.reverb

internal fun nativeLibraryPlayerTimeUnit(millis: Int, trim: Boolean): Long {
    val millisPerUnit = if (trim) 100L else 1000L
    return millis.coerceAtLeast(0) / millisPerUnit
}

internal fun nativeLibraryPlayerTimeText(unit: Long, trim: Boolean): String {
    val time = unit.coerceAtLeast(0L)
    if (!trim) return recorderDurationText(time)
    return "${recorderDurationText(time / 10)}.${time % 10}"
}

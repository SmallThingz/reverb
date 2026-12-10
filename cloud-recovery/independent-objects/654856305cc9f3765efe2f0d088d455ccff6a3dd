package app.smallthingz.reverb

internal fun nativeLibraryTimeInput(millis: Int): String {
    val time = recorderDurationText(millis / 1_000L)
    val remainder = millis % 1_000
    return if (remainder == 0) time else "$time.${remainder.toString().padStart(3, '0').trimEnd('0')}"
}

private val libraryClock = Regex("""(?:(\p{Nd}{1,3}):)?(\p{Nd}{1,2}):(\p{Nd}{2})(?:[.,٫](\p{Nd}{1,3}))?""")

internal fun parseNativeLibraryTimeInput(text: String): Int? {
    val input = text.trim()
    // Earlier saved editor drafts and direct numeric entry use milliseconds.
    if (input.isNotEmpty() && input.all(Char::isDigit)) return input.toIntOrNull()
    val match = libraryClock.matchEntire(input) ?: return null
    val (hours, minutes, seconds, fraction) = match.destructured
    val m = minutes.toInt()
    val s = seconds.toInt()
    if (s >= 60 || (hours.isNotEmpty() && m >= 60)) return null
    val total = ((hours.toLongOrNull() ?: 0L) * 3_600 + m * 60 + s) * 1_000 +
        fraction.padEnd(3, '0').toInt()
    return total.takeIf { it <= Int.MAX_VALUE }?.toInt()
}

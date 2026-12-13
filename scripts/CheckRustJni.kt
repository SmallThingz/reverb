package app.smallthingz.reverb

// Host-only oracle of the four pre-migration NativeLibraryController entry points.
private fun checkRoutes() = with(LibraryRouter) {
    for (bits in 0..127) {
        fun has(mask: Int) = bits and mask != 0
        val tap = when {
            has(1 or 2) -> IGNORE
            has(4) -> DISMISS_INFO
            has(8) -> IGNORE
            has(32) -> CLOSE_TOGGLE
            has(64) -> CLOSE_COLLAPSE
            else -> CLOSE_EXPAND
        }
        val hold = when {
            has(2 or 4 or 8 or 16) -> IGNORE
            has(32) && has(1) -> IGNORE // toggleSelection rechecks trim ownership
            has(32) -> TOGGLE
            else -> OPEN_MENU
        }
        check(route(TAP, bits) == tap)
        check(route(LEADING_HOLD, bits) == if (has(15)) IGNORE else CLOSE_COLLAPSE_TOGGLE)
        check(route(HOLD, bits) == hold)
        check(route(SELECT_FROM_MENU, bits) == if (has(1 or 8)) IGNORE else CLOSE_COLLAPSE_SELECT)
    }
}

fun main() {
    checkRoutes()
    var counts = 0
    ShuttlePcmNative.openRun().use {
        for ((frames, outputs) in listOf(4 to 1, 7 to 2, 31 to 31, 257 to 234,
            2534 to 2304, 6912 to 2304, 6913 to 2306)) {
            for (channels in 1..2) for (reverse in listOf(false, true)) {
                val first = 13
                val input = ByteArray((frames + 26) * channels * 2) { (it * 73 + it / 3).toByte() }
                val step = if (outputs == 1) 3.0 else (frames - 1).toDouble() / (outputs - 1)
                val reference = PcmRateConverter(frames, step) { frame, channel ->
                    val oriented = if (reverse) frames - 1 - frame else frame
                    val i = ((first + oriented) * channels + channel) * 2
                    ((input[i].toInt() and 255) or (input[i + 1].toInt() shl 8)).toFloat()
                }
                for (n in listOf(outputs, minOf(17, outputs)).distinct()) {
                    val actual = ShuttlePcmNative.filter(input, first, frames, channels, reverse, outputs, n, step)
                    check(actual.size == n * channels)
                    for (i in actual.indices) {
                        val position = if (outputs == 1) (frames / 2).toDouble()
                            else (i / channels).toDouble() * (frames - 1) / (outputs - 1)
                        check(actual[i].toRawBits() == reference.sample(position, i % channels).toRawBits())
                        counts++
                    }
                }
            }
        }
    }
    println("512 Library gestures and $counts raw FIR floats matched")
}

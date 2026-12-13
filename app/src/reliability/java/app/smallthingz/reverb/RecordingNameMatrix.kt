package app.smallthingz.reverb

import android.os.Debug

/** Uses synthetic names only. No filesystem enumeration, media, or account access. */
internal fun verifyRecordingNameMatrix(report: StringBuilder) {
    val names = Array(2048) { i ->
        when (i % 8) {
            0 -> "1970-01-01 $i.wav"
            1 -> "été 東京 🎙 $i.FLAC"
            2 -> "nested/$i.wav"
            3 -> "Reverb-Partial-$i.wav"
            4 -> ".reverb-delete-$i.wav"
            5 -> "broken\uD800$i.wav"
            6 -> "reverb-partİal-$i.flac"
            else -> "unknown-$i.flac.txt"
        }
    }
    val ext = ExportFormat.entries.map { it.extension }
    fun oldSupported(name: String): Boolean {
        if (name.startsWith("reverb-partial-")) return false
        val start = name.lastIndexOf('.') + 1
        if (start == 0) return "" in ext
        for (index in start until name.length) {
            if (name[index] > '\u007f') return name.substringAfterLast('.', "").lowercase() in ext
        }
        val length = name.length - start
        for (index in ext.indices) {
            val extension = ext[index]
            if (extension.length != length) continue
            var matches = true
            for (offset in extension.indices) {
                val char = name[start + offset]
                val lower = if (char in 'A'..'Z') char + ('a' - 'A') else char
                if (lower != extension[offset]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }
    fun old(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' } &&
            name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == name &&
            oldSupported(name) &&
            !name.startsWith("reverb-partial-", ignoreCase = true) &&
            !name.startsWith(".reverb-delete-", ignoreCase = true)
    names.forEach { check(old(it) == isDiscoverableFileRecordingName(it)) }
    val reference = IntArray(2)
    val times = Array(2) { LongArray(10) }
    for (trial in 0 until 20) {
        val native = (trial / 2 + trial) % 2
        val from = Debug.threadCpuTimeNanos()
        var retained = 0
        repeat(12) {
            for (name in names) if (if (native == 0) old(name) else isDiscoverableFileRecordingName(name)) retained++
        }
        times[native][reference[native]++] = Debug.threadCpuTimeNanos() - from
        check(retained == names.size / 4 * 12)
    }
    for ((i, stamp) in listOf("previous", "rust").withIndex()) {
        val time = times[i].drop(2).sorted()[4]
        report.appendLine("recording_name_matrix implementation=$stamp median_cpu_ns_per_name=${time / (names.size * 12)}")
    }
    report.appendLine("PASS recording_name_matrix checked=${names.size}")
}

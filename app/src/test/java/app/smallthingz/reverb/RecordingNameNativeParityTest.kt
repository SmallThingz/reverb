package app.smallthingz.reverb

import java.io.IOException
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RecordingNameNativeParityTest {
    private fun oldDirect(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' } &&
            name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == name

    private fun oldSupported(name: String): Boolean =
        !name.startsWith("reverb-partial-") &&
            ExportFormat.entries.any { it.extension == name.substringAfterLast('.', "").lowercase() }

    private fun assertPolicy(name: String) {
        val direct = oldDirect(name)
        val supported = oldSupported(name)
        assertEquals(direct, isDirectChildBasename(name))
        assertEquals(supported, isSupportedRecordingName(name))
        assertEquals(direct && supported, isDirectChildRecordingName(name))
        assertEquals(direct && supported &&
            !name.startsWith("reverb-partial-", ignoreCase = true) &&
            !name.startsWith(".reverb-delete-", ignoreCase = true),
            isDiscoverableFileRecordingName(name))
    }

    @Test
    fun admitsTheSameBasenamesAndArtifactNamespacesForEveryBmpUnit() {
        listOf("", ".", "..", ".WAV", ".flac", "😀.wav", "long".repeat(512) + ".wav",
            "skip/", "prefix\\x.wav", "Reverb-Partial-artifact.WAV", ".Reverb-Delete-owned.flac",
            "reverb-partıal-artifact.WAV", "reverb-partİal-artifact.WAV", "not.wav/trailing").forEach(::assertPolicy)
        for (raw in 0..0xffff) {
            val unit = raw.toChar()
            assertPolicy(unit.toString())
            assertPolicy("$unit.WaV")
            assertPolicy("example.fl${unit}c")
            assertPolicy("reverb-part${unit}al-x.wav")
            assertPolicy(".reverb-de${unit}ete-x.flac")
        }
    }

    private fun oldGenerated(base: String, suffix: String, extension: String, reserve: Boolean): String {
        val ending = suffix + extension
        val available = 255 - (if (reserve) 13 else 0) - ending.toByteArray(Charsets.UTF_8).size
        if (available <= 0) throw IOException()
        var index = 0
        var bytes = 0
        while (index < base.length) {
            val point = base.codePointAt(index)
            val width = when { point <= 0x7f -> 1; point <= 0x7ff -> 2; point <= 0xffff -> 3; else -> 4 }
            if (bytes + width > available) break
            bytes += width
            index += Character.charCount(point)
        }
        return base.substring(0, index) + ending
    }

    @Test
    fun preservesUtf16PairsAndUtf8BudgetsEvenAtTheSuffixBoundary() {
        val r = Random(43)
        val alphabet = charArrayOf('a', '\u0000', '\u0080', '\u07ff', '\u0800', '\u3000',
            '\uD800', '\uDBFF', '\uDC00', '\uDFFF')
        fun random(length: Int): String = CharArray(length) { alphabet[r.nextInt(alphabet.size)] }.concatToString()
        val suffixes = listOf("" to "", "\uD800" to "\uDFFF", "a".repeat(254) to "", "a".repeat(255) to "",
            ("z".repeat(241) + "\uD800") to "\uDFFF", "\uDFFF" to "a".repeat(240))
        for (i in 0 until 8192) {
            val base = random(r.nextInt(410))
            val (suffix, extension) = if (i < suffixes.size * 2) suffixes[i / 2]
                else random(r.nextInt(65)) to random(r.nextInt(65))
            val reserve = i % 2 == 0
            val old = runCatching { oldGenerated(base, suffix, extension, reserve) }
            if (old.isFailure) assertThrows(IOException::class.java) {
                generatedRecordingDisplayName(base, suffix, extension, reserve)
            } else assertEquals(old.getOrThrow(), generatedRecordingDisplayName(base, suffix, extension, reserve))
        }
    }
}

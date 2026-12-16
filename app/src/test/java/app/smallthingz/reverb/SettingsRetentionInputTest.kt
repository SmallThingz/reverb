package app.smallthingz.reverb

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsRetentionInputTest {
    private fun legacy(size: Boolean, raw: String): Long =
        if (!size) parseRetentionTimeSeconds(raw)?.toLong() ?: -1L
        else parseRetentionSizeMib(raw)?.takeIf { it >= 0.0 }?.let(::rawMegabytesToBytes) ?: -1L

    private fun check(raw: String) {
        for (size in listOf(false, true)) {
            val old = legacy(size, raw)
            val parsed = settingsRetentionInput(size, raw)
            if (old != parsed) assertEquals("size=$size, utf16=${raw.map(Char::code)}", old, parsed)
        }
    }

    @Test fun rawTextAndSaturationMatchLegacy() {
        for (s in listOf("", " ", "-", "+", ".", "1:", ":0", "1:2:", ":2:3", "1:2:3:4",
            "1:60", "0:59:59", "1: 5", "1:-0", "1:+5", "1:٠٥", "１２:３４", "߁:߅",
            "596523:14:07", "596523:14:08", "35791394:7", "1.5", "1,5", ".1d", "1.D", "1e+12F",
            "0.000000476837158203125", "0.00000047683715820312499", "1_000", "NaN", "+Infinity",
            "0x1.4p+4", "0X1,fp-5D", "-0x0p+0", "0x1p1024", "0x1p-1075", "1e-999999", "1e+999999",
            "-1e-999999", "-0.0", "+0e+25", "1.7976931348623157e308", "1e30", "0.001",
            "\u00001.5\u001b", "\u0000\u00a01.5\u001b", "\u20071,5\u001f", "1\u0000.5",
            "1\ud800.5", "1\udc00.5", "0".repeat(511) + "12e-1", "0".repeat(511) + "1:05")) {
            check(s)
        }
        for (unit in 0..0xffff) {
            check("${unit.toChar()}:00") // Kotlin's exact BMP Character.digit behavior
            check("${unit.toChar()}1,5${unit.toChar()}") // Kotlin and JVM edge whitespace
        }
        val rng = Random(7141)
        repeat(20_000) {
            val s = buildString {
                val alphabet = "0123456789-+.,:efDFxpMP \t"
                repeat(rng.nextInt(1, 35)) { append(alphabet[rng.nextInt(alphabet.length)]) }
            }
            check(s)
            val bits = rng.nextLong()
            check(Double.fromBits(bits).toString())
        }
    }

    @Test fun exactFastDecimalAndPlatformBoundariesMatchLegacy() {
        val finitePivots = listOf(
            0.5 / 60, 1.5 / 60, 2.5 / 60, Int.MAX_VALUE.toDouble() / 60,
            0.5 / 1_048_576, 127.5 / 1_048_576, Long.MAX_VALUE.toDouble() / 1_048_576,
            java.lang.Double.MIN_NORMAL, Double.MAX_VALUE,
        )
        for (pivot in finitePivots) {
            for (neighbor in -8L..8L) {
                val n = Double.fromBits(pivot.toRawBits() + neighbor)
                check(n.toString())
                if (n.isFinite()) check(java.math.BigDecimal(n).toPlainString())
            }
        }

        val lexicalEdges = listOf(
            "0.024999999999999", "0.025", "0.025000000000001",
            "35791394.1166666", "35791394.1166667", "35791394.1166668",
            "0.000000476837158", "0.000000476837159", "0.000000476837158203125",
            "8796093022207.99", "8796093022208.0", "8796093022208.01",
            "-0.000000000000000", "-0.000000000000001", "-0.0000000000000000",
            "-1e-324", "-2.4703282292062327e-324", "-2.4703282292062328e-324",
            "-3e-324", "0x0.0000000000001p-1022", "0x1p-1075", "1.23456789012345",
            "1.234567890123456", "+0".padEnd(95, '0') + "1",
        )
        lexicalEdges.forEach(::check)

        assertEquals(0L, LibraryRouter.retentionInput(true, "0.000000476837158"))
        assertEquals(1L, LibraryRouter.retentionInput(true, "0.000000476837159"))
        assertEquals(Long.MAX_VALUE, LibraryRouter.retentionInput(true, "999999999999999"))
        assertEquals(0L, LibraryRouter.retentionInput(true, "-0.000000000000000"))
        for (raw in listOf("1e0", "1f", "0x1p0", "0.0000000000000000", "9999999999999999", "1..0")) {
            assertEquals(-2L, LibraryRouter.retentionInput(true, raw))
        }
    }

    @Test fun cacheUsesCurrentTextIdentityNotModeOrLastParsedValue() {
        val calls = mutableListOf<Pair<Boolean, String>>()
        val inputs = SettingsRetentionFields { size, s ->
            calls += size to s
            settingsRetentionInput(size, s)
        }
        val time = "1:05"
        val size = "1,11"
        assertEquals(65L, inputs.amount(false, true, time))
        assertEquals(1_163_919L, inputs.amount(true, true, size))
        assertEquals(65L, inputs.amount(false, true, time))
        assertEquals(-1L, inputs.amount(false, false, "invalid"))
        assertEquals(-1L, inputs.amount(false, false, "invalid"))
        assertEquals(3, calls.size)
        val invalid = "1:"
        assertEquals(-1L, inputs.amount(false, true, invalid))
        assertEquals(65L, inputs.amount(false, true, time))
        assertEquals(5, calls.size)
    }
}

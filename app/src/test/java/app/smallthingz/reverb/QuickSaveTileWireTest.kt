package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class QuickSaveTileWireTest {
    private val a = "a".repeat(32)
    private val b = "b".repeat(32)
    private val c = "c".repeat(32)

    @Test fun legacyNumbersSortNumericallyAndPreserveTheExactUnitAndBuffer() {
        val raw = "1\n+０７|$a|-0|٢٤|HOURS\n-0|$b|+1|00060|SECONDS"
        val options = decodeQuickSaveTileOptions(raw)
        assertEquals(listOf(60, 86400), options.map { it.seconds })
        assertEquals("1\n0|$b|1|60|SECONDS\n7|$a|0|24|HOURS", encodeQuickSaveTileOptions(options))
        val padded = "1\n" + "0".repeat(1025 - raw.length) + raw.removePrefix("1\n").removePrefix("+")
        assertEquals(options, decodeQuickSaveTileOptions(padded))
        assertThrows(IllegalArgumentException::class.java) { decodeQuickSaveTileOptions(raw.replace(a, b)) }
        assertThrows(IllegalArgumentException::class.java) { decodeQuickSaveTileOptions(raw.replace("|+1|", "|4294967297|")) }
        assertThrows(IllegalArgumentException::class.java) { decodeQuickSaveTileOptions(raw.replace("٢٤", "25")) }
    }

    @Test fun duplicateIdentitiesAreRejectedIndependentlyOfSlotAndTombstones() {
        val first = "1\n6|USED\n2|$a|$b|ADDED"
        for (suffix in listOf("3|$c|$b|UNKNOWN", "5|$a|$c|NOT_ADDED", "2|USED", "0|USED|", "3|$a|USED")) {
            assertThrows(IllegalArgumentException::class.java) { decodeQuickSaveTileAddedStates("$first\n$suffix") }
        }
        val history = decodeQuickSaveTileAddedStates("$first\n3|$b|$a|UNKNOWN")
        assertEquals(listOf(6, 2, 3), history.usedSlots.toList())
        assertEquals("1\n2|$a|$b|ADDED\n3|$b|$a|UNKNOWN\n6|USED", encodeQuickSaveTileAddedStates(history))
    }

    @Test fun unlockAndObservationRevalidateAllOwnershipFacts() {
        for (bits in 0..15) assertEquals(bits == 7, CapturePolicy.quickTileCurrent(Long.MIN_VALUE,
            if (bits and 1 != 0) Long.MIN_VALUE else 0, bits and 2 != 0, bits and 4 != 0, bits and 8 != 0))
    }
}

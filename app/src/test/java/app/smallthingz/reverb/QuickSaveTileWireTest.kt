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

    @Test fun canonicalWritersKeepLegacyNamesAndRejectDuplicateIdentities() {
        val left = QuickSaveTileOption(7, a, ReverbService.BufferSlot.ONE_SHOT, 9, QuickSaveUnit.SECONDS)
        val right = QuickSaveTileOption(0, b, ReverbService.BufferSlot.LOOPING, 24, QuickSaveUnit.HOURS)
        assertEquals("1\n0|$b|1|24|HOURS\n7|$a|0|9|SECONDS", encodeQuickSaveTileOptions(listOf(left, right)))
        assertThrows(IllegalArgumentException::class.java) { encodeQuickSaveTileOptions(listOf(left, left)) }
        assertThrows(IllegalArgumentException::class.java) {
            encodeQuickSaveTileOptions(listOf(left, right.copy(revision = a)))
        }
        val observation = QuickSaveTileAddedObservation(a, b, QuickSaveTileAddedState.UNKNOWN)
        val history = QuickSaveTileAddedHistory(mapOf(7 to observation), linkedSetOf(7, 6, 1))
        assertEquals("1\n1|USED\n6|USED\n7|$a|$b|UNKNOWN", encodeQuickSaveTileAddedStates(history))
        for (duplicate in listOf(observation.copy(lifetimeId = c), observation.copy(revision = c))) {
            assertThrows(IllegalArgumentException::class.java) {
                encodeQuickSaveTileAddedStates(history.copy(observations = mapOf(7 to observation, 1 to duplicate)))
            }
        }
        assertEquals("1", encodeQuickSaveTileOptions(emptyList()))
        assertEquals("1", encodeQuickSaveTileAddedStates(QuickSaveTileAddedHistory(emptyMap(), emptySet())))
    }

    @Test fun allEightHistorySlotsPreserveEmbeddedZeroTagsAndTombstones() {
        val states = QuickSaveTileAddedState.entries
        val observations = (0..7).associateWith {
            QuickSaveTileAddedObservation(it.toString().repeat(32), (7 - it).toString().repeat(32), states[it % 3])
        }
        for (mask in 0..255) {
            val history = QuickSaveTileAddedHistory(
                observations.filterKeys { mask and (1 shl it) != 0 }, (7 downTo 0).toSet(),
            )
            val wire = encodeQuickSaveTileAddedStates(history)
            assertEquals(history, decodeQuickSaveTileAddedStates(wire))
            assertEquals((0..7).toList(), decodeQuickSaveTileAddedStates(wire).usedSlots.toList())
        }
    }
}

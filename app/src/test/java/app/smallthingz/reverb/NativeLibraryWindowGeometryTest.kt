package app.smallthingz.reverb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeLibraryWindowGeometryTest {
    private val catalog = NativeLibraryWindowHost()
    private val rows = listOf("day", "recording.a", "recording.b", "recording.c")

    private fun publish(ids: List<String>, starts: IntArray, scrollY: Int = 0): Int? {
        val slots = ids.map { NativeLibrarySlot(it, "library-recording") }
        catalog.publish(NativeLibraryWindow(1, slots, 0, ids.size, emptyMap()) { _, _, _ -> })
        return catalog.measured(starts, 0, scrollY)
    }

    @Test fun partialPhysicalRowRoundTripsBelowScrollablePreamble() {
        publish(rows, intArrayOf(180, 230, 292, 354, 416))
        assertArrayEquals(intArrayOf(1, 17), catalog.position(rows, 247, false))
        assertEquals(247, catalog.restoreY(rows, 1, 17, false))
        assertEquals(292, catalog.restoreY(rows, 2, 0, false))
        assertArrayEquals(intArrayOf(0, 0), catalog.position(rows, 75, false))
        assertEquals(0, catalog.restoreY(rows, 0, 0, false))
        assertEquals(187, catalog.restoreY(rows, 0, 7, false))
        assertNull(catalog.restoreY(rows.reversed(), 1, 17, false))
    }

    @Test fun insertionBelowThePhysicalAnchorKeepsThePartialRowAtTheSamePixel() {
        publish(rows, intArrayOf(180, 230, 292, 354, 416))
        val inserted = rows.toMutableList().apply { add(2, "new") }
        assertNull(publish(inserted, intArrayOf(180, 230, 292, 354, 416, 478), 247))
        assertArrayEquals(intArrayOf(1, 17), catalog.position(inserted, 247, false))
        val before = inserted.toMutableList().apply { add(1, "earlier") }
        assertEquals(309, publish(before, intArrayOf(180, 230, 292, 354, 416, 478, 540), 247))
        assertArrayEquals(intArrayOf(2, 17), catalog.position(before, 309, false))
        val movedPreamble = intArrayOf(200, 250, 312, 374, 436, 498, 560)
        assertEquals(329, publish(before, movedPreamble, 309))
    }

    @Test fun emptyBranchHasAnIndependentAbsolutePixelOffset() {
        publish(emptyList(), intArrayOf(180))
        val status = listOf("library.status")
        assertArrayEquals(intArrayOf(0, 37), catalog.position(status, 37, true))
        assertEquals(37, catalog.restoreY(status, 0, 37, true))
        assertNull(catalog.position(status, 37, false))
        assertNull(catalog.restoreY(rows, 1, 37, true))
    }
}

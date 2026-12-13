package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.LibraryRouter
import app.smallthingz.reverb.QuickSaveTileAddedObservation
import app.smallthingz.reverb.QuickSaveTileAddedState
import app.smallthingz.reverb.QuickSaveTileOption
import app.smallthingz.reverb.TileSectionChrome
import app.smallthingz.reverb.quickSaveTileAddedState
import app.smallthingz.reverb.tileObservationFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class QuickTileRowCacheTest {
    private class Row(val option: QuickSaveTileOption)
    private fun option(slot: Int, revision: Char) = QuickSaveTileOption(slot, revision.toString().repeat(32))

    @Test
    fun oneSectionProjectsAllSlotsAndNeverTrustsARecycledObservation() {
        val rows = List(8) { option(7 - it, 'a') }
        val states = QuickSaveTileAddedState.entries
        val observations = mutableMapOf<Int, QuickSaveTileAddedObservation>()
        // Rotate three matching, three mismatched and one missing state across every slot.
        for (seed in 0..6) {
            observations.clear()
            for (row in rows) {
                val kind = (seed + row.slot) % 7
                if (kind == 6) continue
                observations[row.slot] = QuickSaveTileAddedObservation(
                    if (kind < 3) row.revision else "b".repeat(32), row.revision, states[kind % 3])
            }
            val facts = tileObservationFacts(rows, observations)
            for (flags in 0..255) {
                val chrome = TileSectionChrome(LibraryRouter.duration(0x51540000, 8, 8, facts or flags))
                assertEquals(LibraryRouter.duration(0x51540000, 8, 8, flags), chrome.bits and 255)
                for (row in rows) {
                    val added = quickSaveTileAddedState(row, observations)
                    assertEquals(added != QuickSaveTileAddedState.ADDED, chrome.showPin(row.slot))
                    assertEquals(added == QuickSaveTileAddedState.NOT_ADDED, chrome.showAdd(row.slot))
                }
            }
        }
    }

    @Test
    fun reorderAndSameRevisionEditsReuseRowsWhileReplacementRetiresOldRevision() {
        val created = mutableListOf<Row>()
        val retired = mutableListOf<Row>()
        val cache = QuickTileRowCache(create = { Row(it).also(created::add) }, retire = retired::add)
        val a = option(7, 'a')
        val b = option(2, 'b')
        cache.retain(listOf(a, b))
        val firstA = cache.getOrCreate(a)
        val firstB = cache.getOrCreate(b)
        cache.retain(listOf(b, a))
        assertEquals(listOf(firstB, firstA), listOf(b, a).map(cache::getOrCreate))
        assertEquals(emptyList<Row>(), retired)
        val presentationOnly = a.copy(amount = 3)
        cache.retain(listOf(b, presentationOnly))
        assertSame(firstA, cache.getOrCreate(presentationOnly))
        assertEquals(2, created.size)

        val replacement = option(2, 'c')
        cache.retain(listOf(replacement, a))
        assertEquals(listOf(firstB), retired)
        val newB = cache.getOrCreate(replacement)
        assertNotSame(firstB, newB)
        assertSame(firstA, cache.getOrCreate(a))
        cache.close()
        assertEquals(listOf(firstB, firstA, newB), retired)
        cache.close()
        assertEquals(3, retired.size)
    }

    @Test
    fun removalsKeepOriginalCreationOrderAcrossDisplayedReordering() {
        val retired = mutableListOf<Row>()
        val cache = QuickTileRowCache(create = ::Row, retire = retired::add)
        val options = listOf(option(7, 'a'), option(0, 'b'), option(4, 'c'))
        cache.retain(options)
        val rows = options.map(cache::getOrCreate)
        cache.retain(options.reversed())
        assertEquals(rows.reversed(), options.reversed().map(cache::getOrCreate))
        cache.retain(emptyList())
        assertEquals(rows, retired)
        cache.close()
        assertEquals(rows, retired)
    }

    @Test
    fun invalidDuplicateSlotsCannotPartiallyRetireTheCurrentRows() {
        val retired = mutableListOf<Row>()
        val cache = QuickTileRowCache(create = ::Row, retire = retired::add)
        val original = option(3, 'a')
        cache.retain(listOf(original))
        val row = cache.getOrCreate(original)
        assertThrows(IllegalArgumentException::class.java) {
            cache.retain(listOf(original, option(3, 'b')))
        }
        assertEquals(emptyList<Row>(), retired)
        assertSame(row, cache.getOrCreate(original))
        cache.close()
        assertEquals(listOf(row), retired)
    }
}

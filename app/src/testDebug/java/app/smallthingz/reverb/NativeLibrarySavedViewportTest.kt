package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibrarySavedViewportTest {
    private fun legacy(reveal: String? = null) = Bundle().apply {
        putBundle("library_position", Bundle().apply {
            putIntArray("list", intArrayOf(7, 31))
            putInt("empty", 90)
            reveal?.let { putString("pending_reveal", it) }
        })
    }

    @Test fun independentlyRestoresPopulatedAndEmptyBranchesInEitherOrder() {
        for (emptyFirst in listOf(true, false)) LibraryScreenFixture().use { f ->
            val records = List(15) { f.recording("item$it") }
            f.screen.restoreState(legacy())
            f.catalog = if (emptyFirst) emptyList() else records
            f.start()
            val first = checkNotNull(f.page().libraryWindow)
            val populated = if (!emptyFirst) first.slots[7].id to 31 else null
            assertEquals(if (emptyFirst) "library.status" to 90 else populated, f.placements.single())
            val saved = checkNotNull(f.screen.saveState().getBundle("library_position"))
            assertArrayEquals(intArrayOf(7, 31), saved.getIntArray("list"))
            assertEquals(90, saved.getInt("empty"))
            f.catalog = if (emptyFirst) records else emptyList()
            f.tap("library.refresh")
            val second = checkNotNull(f.page().libraryWindow)
            assertEquals(if (emptyFirst) second.slots[7].id to 31 else "library.status" to 90, f.placements.last())
            assertEquals(2, f.placements.size)
        }
    }

    @Test fun recreationAnchorsToExactRevisionAfterInsertionAndUsesOrdinalForReplacement() {
        val saved = LibraryScreenFixture().use { f ->
            f.start()
            val target = f.row(f.b)
            val slots = checkNotNull(f.page().libraryWindow).slots
            f.measured = intArrayOf(slots.indexOfFirst { it.id == target.id }, 17)
            f.scanGate = CompletableDeferred()
            f.tap("library.refresh")
            f.page()
            f.screen.saveState()
        }
        for (replaced in listOf(false, true)) LibraryScreenFixture().use { f ->
            val before = f.recording("Inserted")
            val target = if (replaced) f.b.copy(fileIdentity = "different-inode") else f.b
            f.catalog = listOf(before, f.a, target)
            f.screen.restoreState(saved)
            f.start()
            val expected = f.row(if (replaced) f.a else target)
            assertEquals(expected.id to 17, f.placements.single())
            assertTrue(f.starts.isEmpty())
            assertTrue(f.details.isEmpty())
        }
    }

    @Test fun migratedRevealWaitsForReconciliationAndOverridesStaleOrdinalWithoutTransport() = LibraryScreenFixture().use { f ->
        f.catalog = List(20) { f.recording("item$it") }
        val target = f.catalog[12]
        val gate = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = gate
        f.screen.restoreState(legacy(target.id))
        f.start()
        f.page()
        assertTrue(f.placements.isEmpty())
        assertEquals(target.id, f.screen.saveState().getBundle("library_position")?.getString("pending_reveal"))
        gate.complete(f.catalog.reversed())
        f.idle()
        assertEquals(f.row(target).id to 0, f.placements.single())
        assertFalse(checkNotNull(f.screen.saveState().getBundle("library_position")).containsKey("pending_reveal"))
        assertTrue(f.details.isEmpty())
        assertTrue(f.starts.isEmpty())
    }

    @Test fun missingSavedRevealDoesNotConsumePlayingRowsSingleRevealOrStartItsTransport() = LibraryScreenFixture().use { f ->
        f.catalog = listOf(f.b)
        f.transport.value = RecordingPlaybackState(recording = f.b, playing = true, positionMillis = 500, generation = 3)
        f.screen.restoreState(legacy(f.a.id))
        val verified = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = verified
        f.start()
        val detail = f.details.single()
        assertTrue(f.page().items.any { it.kind == "library-range" })
        assertFalse(f.page().editorsReady)
        assertTrue(detail.waveformReads.isEmpty())
        assertTrue(f.placements.isEmpty())
        verified.complete(f.catalog)
        f.idle()
        val page = f.page()
        val window = checkNotNull(page.libraryWindow)
        val expandedSlot = window.slots[window.itemRows.getValue(detail.id)]
        assertEquals(expandedSlot.id to 0, f.placements.single())
        val placements = f.placements.toList()
        f.page()
        assertEquals(placements, f.placements)
        assertSame(detail, f.details.single())
        assertEquals(listOf(f.b), detail.waveformReads)
        assertTrue(detail.seeks.isEmpty())
        assertTrue(f.starts.isEmpty())
    }
}

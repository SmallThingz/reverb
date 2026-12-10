package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Bundle
import app.smallthingz.reverb.NativeIncidentsOwnerFixture
import app.smallthingz.reverb.RecordingIncident
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeIncidentsSavedPositionTest {
    private val history = List(12) { RecordingIncident(10_000L + it * 1_000L) }
    private val restored get() = Bundle().apply { putIntArray("incidents_position", intArrayOf(7, 31)) }
    private fun NativeIncidentsOwnerFixture.savedPosition() = screen.saveState().getIntArray("incidents_position")

    @Test fun unconsumedRestoreSurvivesLoadingAndSaveBeforeFirstLayout() = NativeIncidentsOwnerFixture().use { f ->
        val read = CompletableDeferred<Unit>()
        f.store.pending = read
        f.store.records = history
        f.open(restored)
        assertTrue(f.screen.page().items.any { it.id == "status" })
        assertTrue(f.placements.isEmpty())
        assertArrayEquals(intArrayOf(7, 31), f.savedPosition())

        read.complete(Unit)
        f.idle()
        f.screen.page()
        assertEquals(listOf(7 to 31), f.placements)
        assertArrayEquals(intArrayOf(7, 31), f.savedPosition())
        f.measured = intArrayOf(7, 31)
        f.publish(history.map { it.copy(acknowledgedAtMillis = 40_000L) })
        assertEquals(listOf(7 to 31), f.placements)
        f.measured = intArrayOf(8, 9)
        val saved = f.screen.saveState()
        assertArrayEquals(intArrayOf(8, 9), saved.getIntArray("incidents_position"))
        assertEquals(f.boundRows[8], saved.getString("incident_anchor"))
    }

    @Test fun emptyOrUnmountRetiresConsumedPositionEvenBeforeFirstPlacement() = NativeIncidentsOwnerFixture().use { f ->
        f.store.records = history
        f.open(restored)
        assertEquals(listOf(7 to 31), f.placements)
        f.publish(emptyList())
        assertTrue(f.screen.page().items.any { it.id == "empty" })
        assertNull(f.savedPosition())
        f.publish(history)
        assertEquals(listOf(7 to 31, 0 to 0), f.placements)
        assertArrayEquals(intArrayOf(0, 0), f.savedPosition())
    }

    @Test fun shorterRestoredHistoryClampsOnlyForActualPlacement() = NativeIncidentsOwnerFixture().use { f ->
        f.store.records = emptyList()
        f.open(restored)
        assertTrue(f.placements.isEmpty())
        assertArrayEquals(intArrayOf(7, 31), f.savedPosition())
        f.publish(history.take(1))
        assertEquals(3, f.boundRows.size) // Day, group and occurrence.
        assertEquals(listOf(2 to 0), f.placements)
        assertArrayEquals(intArrayOf(7, 31), f.savedPosition())
        f.measured = intArrayOf(1, 17) // Short content backfills the preceding row.
        assertArrayEquals(intArrayOf(1, 17), f.savedPosition())
        f.screen.page()
        assertEquals(listOf(2 to 0), f.placements)
    }

    @Test fun ordinaryReopenDoesNotReuseEarlierLiveAnchor() = NativeIncidentsOwnerFixture().use { f ->
        f.store.records = history + RecordingIncident(90_000_000L)
        f.open()
        f.window.settle()
        assertEquals(listOf(0 to 0), f.placements)
        f.measured = intArrayOf(4, 12)
        f.tap("filter.day")
        assertTrue(f.screen.page().items.any { it.id == "filter.all" })
        f.measured = intArrayOf(0, 0) // The shorter chooser can have its own physical scroll.
        assertArrayEquals(intArrayOf(4, 12), f.savedPosition())
        assertTrue(f.screen.back())
        f.screen.page()
        assertEquals(listOf(0 to 0, 4 to 12), f.placements)

        f.measured = intArrayOf(4, 12)
        f.screen.stop() // Activity background, same route.
        assertArrayEquals(intArrayOf(4, 12), f.savedPosition())
        f.screen.start()
        f.screen.page()
        assertEquals(listOf(0 to 0, 4 to 12, 4 to 12), f.placements)
        val retired = f.screen
        f.leave()
        f.measured = intArrayOf(9, 90)
        assertNull(retired.saveState().getIntArray("incidents_position"))
        f.window.settle()
        f.open()
        assertEquals(0 to 0, f.placements.last())
        assertArrayEquals(intArrayOf(0, 0), f.savedPosition())
    }
}

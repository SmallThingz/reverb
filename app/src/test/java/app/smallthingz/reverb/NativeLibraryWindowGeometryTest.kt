package app.smallthingz.reverb

import android.app.Application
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
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class NativeLibraryWindowGeometryTest {
    private val rows = listOf("day", "recording.a", "recording.b", "recording.c")

    private fun MountedLibraryWindow.render(state: NativeLibraryWindowState, ids: List<String>, headers: Int = 1) {
        val slots = ids.map { NativeLibrarySlot(it, if (it == "day") "heading" else "library-recording") }
        state.replace(slots)
        val items = List(headers) { NativeItem("intro.$it", "Introduction", kind = "text") } +
            slots.map { NativeItem(it.id, it.id, kind = it.kind) }
        val model = NativeLibraryWindow(state.revision, state.slots, state.first, state.endExclusive,
            ids.withIndex().associate { it.value to it.index }, { _, _, _ -> }, {}, state, state.ids)
        present(model, items)
    }

    @Test fun partialPhysicalRowRoundTripsBelowScrollablePreamble() {
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            frame.render(state, rows)
            val host = frame.host
            fun top(i: Int) = checkNotNull(host.measuredTop(rows[i]))
            val y = top(1) + 17
            assertEquals(y, frame.scrollTo(y))
            assertArrayEquals(intArrayOf(1, 17), host.position(rows, frame.scrollY, false))
            assertEquals(y, host.restoreY(rows, 1, 17, false))
            assertEquals(top(2), host.restoreY(rows, 2, 0, false))
            assertTrue(top(0) > 0)
            assertArrayEquals(intArrayOf(0, 0), host.position(rows, top(0) - 1, false))
            assertEquals(0, host.restoreY(rows, 0, 0, false))
            assertEquals(top(0) + 7, host.restoreY(rows, 0, 7, false))
            assertNull(host.restoreY(rows.reversed(), 1, 17, false))
        } }
    }

    @Test fun insertionBelowThePhysicalAnchorKeepsThePartialRowAtTheSamePixel() {
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            frame.render(state, rows)
            fun anchorY() = checkNotNull(frame.host.measuredTop("recording.a")) + 17
            val initial = anchorY()
            assertEquals(initial, frame.scrollTo(initial))
            val below = rows.toMutableList().apply { add(2, "new") }
            frame.render(state, below)
            assertEquals(initial, frame.scrollY)
            assertArrayEquals(intArrayOf(1, 17), frame.host.position(below, frame.scrollY, false))

            val before = below.toMutableList().apply { add(1, "earlier") }
            frame.render(state, before)
            val moved = anchorY()
            assertTrue(moved > initial)
            assertEquals(moved, frame.scrollY)
            assertArrayEquals(intArrayOf(2, 17), frame.host.position(before, frame.scrollY, false))

            frame.render(state, before, headers = 2)
            assertTrue(anchorY() > moved)
            assertEquals(anchorY(), frame.scrollY)
            assertArrayEquals(intArrayOf(2, 17), frame.host.position(before, frame.scrollY, false))
        } }
    }

    @Test fun emptyBranchHasAnIndependentAbsolutePixelOffset() {
        val host = NativeLibraryWindowHost()
        host.publish(NativeLibraryWindow(0, emptyList(), 0, 0, emptyMap(), { _, _, _ -> }))
        val status = listOf("library.status")
        assertArrayEquals(intArrayOf(0, 37), host.position(status, 37, true))
        assertEquals(37, host.restoreY(status, 0, 37, true))
        assertNull(host.position(status, 37, false))
        assertNull(host.restoreY(rows, 1, 37, true))
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeIncidentViewportState
import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeIncidentViewportStateTest {
    private class Host : NativeScreenHost {
        override val activity: ComponentActivity get() = error("No Activity needed")
        override var isCurrentRoute = true
        var measured: IntArray? = null
        val requests = mutableListOf<Pair<Int, Int>>()
        override fun viewportPosition(rows: List<String>) = measured
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) {
            requests += index to offset
            measured = null
        }
        override fun navigate(route: String) = error("Unexpected navigation")
        override fun invalidate() {}
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
    }

    private fun restored(anchor: String? = null) = NativeIncidentViewportState().apply {
        restore(Bundle().apply {
            putIntArray("incidents_position", intArrayOf(7, 31))
            putString("incident_anchor", anchor)
        })
    }
    private fun NativeIncidentViewportState.saved() = Bundle().also(::save)

    @Test fun initialEmptyThenShorterCatalogWaitsForPhysicalBackfill() {
        val host = Host()
        val state = restored()
        state.bind(emptyList(), host)
        assertEquals(emptyList<Pair<Int, Int>>(), host.requests)
        val rows = listOf("a", "b", "c")
        state.bind(rows, host)
        state.bind(rows, host)
        state.capture(host)
        assertEquals(listOf(2 to 0), host.requests)
        assertArrayEquals(intArrayOf(7, 31), state.saved().getIntArray("incidents_position"))
        host.measured = intArrayOf(1, 17)
        state.capture(host)
        assertArrayEquals(intArrayOf(1, 17), state.saved().getIntArray("incidents_position"))
        assertEquals("b", state.saved().getString("incident_anchor"))
    }

    @Test fun stopBeforePlacementReissuesAnchorAfterResumeAndKeepsItsOffset() {
        val host = Host()
        val state = restored("b")
        state.bind(listOf("a", "b", "c"), host)
        state.stop(host, host.isCurrentRoute)
        assertArrayEquals(intArrayOf(7, 31), state.saved().getIntArray("incidents_position"))
        state.bind(emptyList(), host)
        state.bind(listOf("b", "a"), host)
        assertEquals(listOf(1 to 31, 0 to 31), host.requests)
    }

    @Test fun shorterDateChooserDoesNotReplaceVisibleHistoryAnchorOnSameRoute() {
        val host = Host()
        val state = restored()
        val history = List(12) { "row.$it" }
        state.bind(history, host)
        // The user scrolls after restoration. Chooser entry must capture the current placement.
        host.measured = intArrayOf(6, 19)
        state.stop(host, host.isCurrentRoute)

        // The chooser replaces history in the same window and fits without scrolling.
        host.measured = intArrayOf(0, 0)
        state.capture(host)
        val duringChooser = state.saved()
        assertArrayEquals(intArrayOf(6, 19), duringChooser.getIntArray("incidents_position"))
        assertEquals("row.6", duringChooser.getString("incident_anchor"))

        state.bind(history, host)
        state.bind(history, host)
        assertEquals(listOf(7 to 31, 6 to 19), host.requests)
        assertArrayEquals(intArrayOf(6, 19), state.saved().getIntArray("incidents_position"))
    }

    @Test fun emptiedListAndRetiredRouteCannotReviveOldAnchorOnReopen() {
        for (routeLeft in listOf(false, true)) {
            val host = Host()
            val state = restored()
            val rows = listOf("a", "b", "c")
            state.bind(rows, host)
            if (routeLeft) {
                host.isCurrentRoute = false
                state.stop(host, host.isCurrentRoute)
            } else state.bind(emptyList(), host)
            host.measured = intArrayOf(1, 17)
            state.capture(host)
            assertNull(state.saved().getIntArray("incidents_position"))
            host.isCurrentRoute = true
            state.bind(rows, host)
            assertEquals(listOf(2 to 0, 0 to 0), host.requests)
        }
    }

    @Test fun restoredMeasuredAndSavedPairsNeverAliasTheLogicalAnchor() {
        val state = NativeIncidentViewportState()
        val host = Host()
        val rows = listOf("a", "b", "c")
        val input = Bundle().apply {
            putIntArray("incidents_position", intArrayOf(1, 23))
            putString("incident_anchor", "b")
        }
        state.restore(input)
        requireNotNull(input.getIntArray("incidents_position")).fill(99)
        state.bind(rows, host)
        state.bind(rows.toMutableList(), host)
        assertEquals(listOf(1 to 23), host.requests)
        assertArrayEquals(intArrayOf(1, 23), state.saved().getIntArray("incidents_position"))

        val measured = intArrayOf(2, 17)
        host.measured = measured
        state.capture(host)
        host.measured = null // The next bind cannot reconfirm or replace this capture.
        measured.fill(88)
        val output = state.saved()
        assertArrayEquals(intArrayOf(2, 17), output.getIntArray("incidents_position"))
        assertEquals("c", output.getString("incident_anchor"))
        requireNotNull(output.getIntArray("incidents_position")).fill(77)
        state.bind(listOf("c", "a", "b"), host)
        assertEquals(listOf(1 to 23, 0 to 17), host.requests)
        // A requested placement isn't a measured placement yet.
        assertArrayEquals(intArrayOf(2, 17), state.saved().getIntArray("incidents_position"))
        host.measured = intArrayOf(0, 11)
        state.capture(host)
        val confirmed = state.saved()
        assertArrayEquals(intArrayOf(0, 11), confirmed.getIntArray("incidents_position"))
        assertEquals("c", confirmed.getString("incident_anchor"))

        for (invalid in listOf(null, intArrayOf(1), intArrayOf(-1, 4), intArrayOf(0, -1))) {
            state.restore(confirmed)
            state.restore(Bundle().apply {
                putIntArray("incidents_position", invalid)
                putString("incident_anchor", "b")
            })
            val empty = state.saved() // Fresh Bundle: no requirement to remove caller-owned keys.
            assertNull(empty.getIntArray("incidents_position"))
            assertNull(empty.getString("incident_anchor"))
            state.bind(rows, host)
            assertEquals(0 to 0, host.requests.last())
        }
    }
}

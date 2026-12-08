package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DebugUiControlsTest {
    @Test fun observationUsesEnabledNativeButtonsAndIgnoresDisplayLabels() {
        val settings = DebugUiControl.SETTINGS
        val entries = NativeFormEntries("Home", NativePage)
        var clicks = 0
        entries.button(settings.nativeId, "Translated title") { clicks++ }
        entries.button("erase", DebugUiControl.INCIDENTS.id) { error("Unexpected dispatch") }
        val page = inspectNativePage(entries.page(), "home", "Select all")
        assertEquals(0, clicks)
        assertEquals("Home", page.pageTitle)
        assertEquals(listOf(settings.id), page.controls.filter { it.status == DebugUiStatus.READY }.map { it.id })
        assertNull(DebugUiControl.fromId("erase"))
        fun activate(token: String) = activateObservedControl(settings, token, { page.copy(generation = "current") }) { id, value ->
            assertEquals("nav:settings", id)
            assertEquals("", value)
            entries.action(id, value)
            true
        }
        assertEquals(DebugUiStatus.STALE_OBSERVATION, activate("old").status)
        assertEquals(0, clicks)
        assertEquals(DebugUiStatus.DISPATCHED, activate("current").status)
        assertEquals(1, clicks)
    }

    @Test fun duplicateDisabledAndReadOnlyItemsFailClosed() {
        val control = DebugUiControl.SETTINGS
        val item = NativeItem(control.nativeId, "Settings")
        fun status(vararg items: NativeItem) = inspectNativePage(NativePage("Home", items.toList()), "home", "Select all")
            .controls.single { it.id == control.id }.status
        assertEquals(DebugUiStatus.AMBIGUOUS, status(item, item.copy(enabled = false)))
        assertEquals(DebugUiStatus.DISABLED, status(item.copy(enabled = false)))
        assertEquals(DebugUiStatus.NO_ACCESSIBLE_ACTION, status(item.copy(kind = "text")))
        assertEquals(DebugUiStatus.NOT_PRESENT, status())
    }

    @Test fun allSelectedHeaderCannotToggleSelectionOff() {
        val control = DebugUiControl.INCIDENTS_SELECT_ALL
        val item = NativeItem("selection.all", "Deselect all")
        val state = inspectNativePage(NativePage("Incidents", listOf(item)), "incidents", "Select all")
        val result = activateObservedControl(control, "token", { state.copy(generation = "token") }) { _, _ ->
            error("Deselect all must be unreachable")
        }
        assertEquals(DebugUiStatus.NOT_PRESENT, result.status)
    }

    @Test fun incidentsBindingsRequireIncidentsRoute() {
        val page = NativePage("Translated title", listOf(
            NativeItem("selection.start", "Select"), NativeItem("selection.all", "Select all")))
        val library = inspectNativePage(page, "library", "Select all")
        assertNull(library.incidentsSelecting)
        assertEquals(emptyList<String>(), library.controls.filter { it.status == DebugUiStatus.READY }.map { it.id })
        val incidents = inspectNativePage(page, "incidents", "Select all")
        assertEquals(false, incidents.incidentsSelecting)
        assertEquals(listOf("incidents.selection.enter", "incidents.selection.all"),
            incidents.controls.filter { it.status == DebugUiStatus.READY }.map { it.id })
    }

    @Test fun libraryReportsOnlyAdvertisedScrollDirectionAndOffset() {
        val page = NativePage("Library", emptyList())
        val state = inspectNativePage(page, "library", "Select all", DebugUiScroll(120, false, true))
        assertEquals(120, state.libraryScrollOffset)
        assertEquals(DebugUiStatus.NO_ACCESSIBLE_ACTION, state.controls.single { it.id == "library.scroll.forward" }.status)
        assertEquals(DebugUiStatus.READY, state.controls.single { it.id == "library.scroll.backward" }.status)
    }

    @Test fun confirmationSheetBlocksUnderlyingNavigationAndScroll() {
        val cancel = NativeItem("cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Confirm", "", listOf(cancel), cancel.id)
        val page = NativePage("Library", listOf(NativeItem("nav:settings", "Settings")), sheet = sheet)
        val snapshot = inspectNativePage(page, "library", "Select all", DebugUiScroll(42, true, true))
        assertEquals(DebugUiStatus.SURFACE_BLOCKED, snapshot.status)
        assertEquals(setOf(DebugUiStatus.SURFACE_BLOCKED), snapshot.controls.map { it.status }.toSet())
        assertNull(snapshot.libraryScrollOffset)
    }
}

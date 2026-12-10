package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import org.junit.Before
import org.junit.After
import org.robolectric.Shadows.shadowOf
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Catalog fixtures control their own metadata and refresh result. The production
// Application also hydrates the durable-save journal on a separate thread.
@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class NativeLibraryRecordingPageTest {
    private var restored: Pair<String, Int>? = null
    private val host = object : NativeScreenHost {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override fun navigate(route: String) = error(route)
        override fun invalidate() {}
        override fun restoreViewport(rows: List<String>, index: Int, offset: Int) { restored = rows[index] to offset }
        override fun previewTheme(mode: AppThemeMode?) {}
        override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
        override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permissions")
    }
    private var catalog = emptyList<RecordingEntity>()
    private var failure: Exception? = null
    private var started = false
    private val screen = NativeLibraryScreen(host, knownRecordings = { catalog }, refreshRecordings = {
        failure?.let { throw it }
        catalog
    })

    @Before fun readyEmptySaveJournal() {
        // These catalogs have no saving or recovering jobs. Establish both journal
        // inputs before start() subscribes and decides whether to retry recovery.
        DurableSaveJobs.reconcileAuthoritativeJobs(emptySet())
        DurableSaveJobs.recovered()
        assertTrue(DurableSaveJobs.state.value.isEmpty())
    }

    @After fun close() = screen.close()
    private val records = (1..85).map { n ->
        RecordingEntity("id-$n", "Recording $n.wav", "audio/wav", 1_700_000_000_000L + n,
            62_000L, 4096L, "PCM", RecordingStorageType.FILE, "/library", fileIdentity = "asset-$n")
    }

    // invalidate() deliberately leaves the mounted page alone, so its old callbacks
    // can run after the authoritative refresh but before the next page publication.
    private fun seed(rows: List<RecordingEntity>) {
        catalog = rows
        if (started) screen.action("library.refresh", "") else {
            started = true
            screen.start()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertNoRecordingAction(items: List<NativeItem>) {
        assertNull(screen.page().anchoredMenu)
        assertFalse(items.any { it.kind == "library-recording-selected" || it.id == "library.selection.count" ||
            it.id.endsWith(".name") || it.id.endsWith(".rename") })
    }

    private fun move(first: Int, end: Int) {
        val window = checkNotNull(screen.page().libraryWindow)
        window.request(window.revision, first, end)
    }

    @Test fun boundaryRowsCrossDayHeaderInBothDirections() {
        val dated = records.mapIndexed { i, record ->
            if (i < 38) record else record.copy(startedAtMillis = record.startedAtMillis + 86_400_000L)
        }
        seed(dated)
        val sections = buildLibraryListItems(host.activity, dated)
        assertBoundaryWindows(sections)
    }

    @Test fun inlineRecoveryAndRetryCountTowardBoundaryIndices() {
        val dated = records.mapIndexed { i, record ->
            if (i < 36) record else record.copy(startedAtMillis = record.startedAtMillis + 86_400_000L)
        }
        seed(dated)
        screen.page()
        failure = IllegalStateException("catalog offline")
        seed(dated)
        val prefix = listOf(
            LibraryListItem.SaveRecoveryStatus("catalog offline", catalog = true),
            LibraryListItem.RetryFailedSaves,
        )
        val slots = checkNotNull(screen.page().libraryWindow).slots
        assertEquals(prefix.map(::libraryListItemKey), slots.take(2).map { it.id })
        assertBoundaryWindows(prefix + buildLibraryListItems(host.activity, dated))
    }

    private fun assertBoundaryWindows(sections: List<LibraryListItem>) {
        val slots = checkNotNull(screen.page().libraryWindow).slots
        assertEquals(sections.size, slots.size)
        val heading = sections[39] as LibraryListItem.Header
        assertEquals(libraryListItemKey(heading), slots[39].id)
        for (start in listOf(38, 39, 40, 41, 40, 39, 38)) {
            move(start, start + 3)
            val page = screen.page()
            val window = checkNotNull(page.libraryWindow)
            val mounted = page.items.filter { it.id in window.itemRows }
            assertEquals((start until start + 3).toList(), mounted.map { window.itemRows[it.id] })
            for ((offset, item) in mounted.withIndex()) {
                when (val section = sections[start + offset]) {
                    is LibraryListItem.Header -> assertEquals(libraryListItemKey(section), item.id)
                    is LibraryListItem.Recording -> assertEquals(section.recording.displayName, item.label)
                    else -> fail("Unexpected section")
                }
            }
            assertFalse(page.items.any { it.id.startsWith("library.next.") || it.id.startsWith("library.previous.") })
        }
    }

    @Test fun tenThousandRecordingsHydrateOnlyRequestedRows() {
        val rows = List(10_000) { i -> records.first().copy(id = "id-$i", fileIdentity = "asset-$i", displayName = "$i.wav") }
        seed(rows)
        val initial = checkNotNull(screen.page().libraryWindow)
        assertEquals(10_001, initial.slots.size)
        assertTrue(initial.itemRows.size < 100)
        for (start in listOf(9_980, 4_000, 1, 9_980)) {
            move(start, start + 20)
            val page = screen.page()
            val hydrated = page.items.filter { it.kind == "library-recording" }
            assertEquals(rows.subList(start - 1, start + 19).map { it.displayName }, hydrated.map { it.label })
        }
    }

    @Test fun restoredBoundaryHeaderKeepsItsPartialOffset() {
        val dated = records.mapIndexed { index, record ->
            if (index < 38) record else record.copy(startedAtMillis = record.startedAtMillis + 86_400_000L)
        }
        screen.restoreState(Bundle().apply {
            putBundle("library_position", Bundle().apply { putIntArray("list", intArrayOf(39, 7)) })
        })
        seed(dated)
        screen.page()
        assertEquals(libraryListItemKey(buildLibraryListItems(host.activity, dated)[39]) to 7, restored)
    }

    @Test fun catalogFailureHasRetryAndSuppressesPreviouslyLoadedEmptyMessage() {
        seed(emptyList())
        val empty = host.activity.getString(R.string.reverb_library_empty)
        assertEquals(empty, screen.page().items.single { it.id == "library.status" }.label)
        val failure = host.activity.getString(R.string.recordings_refresh_failed)
        this.failure = IllegalStateException("catalog offline")
        seed(emptyList())
        val page = screen.page().items
        assertTrue(page.any { it.label.contains(failure) })
        assertTrue(page.any { it.enabled && it.label == host.activity.getString(R.string.library_retry) })
        assertFalse(page.any { it.label == empty })
    }

    @Test fun selectionFollowsOnlyExplicitlyMarkedRowsAcrossWindows() {
        seed(records)
        val first = screen.page().items
        val a = first.first { it.kind == "library-recording" }
        screen.action(a.id, "select")
        move(40, 65)
        val second = screen.page().items
        assertTrue(second.none { it.kind == "library-recording-selected" })
        val b = second.first { it.kind == "library-recording" }
        screen.action(b.id, "")
        val both = screen.page().items
        assertEquals(listOf(b.id), both.filter { it.kind == "library-recording-selected" }.map { it.id })
        assertEquals(host.activity.resources.getQuantityString(R.plurals.recordings_selected, 2, 2),
            both.single { it.id == "library.selection.count" }.label)
        move(0, 32)
        assertEquals(listOf(a.id), screen.page().items.filter { it.kind == "library-recording-selected" }.map { it.id })
        assertTrue(screen.back())
        assertNoRecordingAction(screen.page().items)
    }

    @Test
    @Config(qualifiers = "ar")
    fun selectionCountIncludesAnOffscreenRecording() {
        seed(records)
        var page = screen.page().items
        val first = page.first { it.kind == "library-recording" }
        screen.action(first.id, "select")
        move(40, 65)
        page = screen.page().items
        assertFalse(page.any { it.id == first.id })
        screen.action(page.first { it.kind == "library-recording" }.id, "")
        page = screen.page().items
        assertEquals(1, page.count { it.kind == "library-recording-selected" })
        assertEquals("تم تحديد عنصرين", page.single { it.id == "library.selection.count" }.label)
    }

    @Test fun oldRecordingActionsCannotReachReplacementOrAnotherWindow() {
        seed(records)
        val first = screen.page().items
        val old = first.first { it.kind == "library-recording" }
        move(40, 65)
        for (gesture in listOf("", "long-press", "select")) screen.action(old.id, gesture)
        val second = screen.page().items
        assertFalse(second.any { it.id == old.id })
        assertNoRecordingAction(second)
        move(0, 32)
        val again = screen.page().items.single { it.id == old.id }
        val replaced = records.map { if (it.displayName == again.label) it.copy(sizeBytes = it.sizeBytes + 1) else it }
        seed(replaced)
        for (gesture in listOf("", "long-press", "select")) screen.action(old.id, gesture)
        val updated = screen.page().items
        assertNoRecordingAction(updated)
        val live = updated.single { it.label == old.label }
        assertNotEquals(old.id, live.id)
        screen.action(live.id, "long-press")
        val opened = screen.page()
        val menu = checkNotNull(opened.anchoredMenu)
        val expected = listOf("select", "rename", "info", "share", "trim", "delete").map { live.id + "." + it }
        assertEquals(6, menu.actions.size)
        assertEquals(expected.toSet(), menu.actions.map { it.id }.toSet())
        assertEquals(host.activity.getString(R.string.rename_recording), menu.actions.single { it.id == live.id + ".rename" }.label)
        val dismissId = requireNotNull(menu.dismissId) { "Recording menu must supply a dismiss action" }
        assertFalse(menu.actions.any { it.id == dismissId })
        assertFalse(opened.items.any { it.id in expected || it.id == dismissId })
        screen.action(dismissId, "")
        assertNull(screen.page().anchoredMenu)
        screen.action(live.id, "select")
        assertEquals("library-recording-selected", screen.page().items.single { it.id == live.id }.kind)
    }
}

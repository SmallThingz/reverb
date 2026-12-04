package app.smallthingz.reverb

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import org.junit.After
import org.robolectric.Shadows.shadowOf
import androidx.activity.ComponentActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class NativeLibraryRecordingPageTest {
    private val host = object : NativeScreenHost {
        override val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        override fun navigate(route: String) = error(route)
        override fun invalidate() {}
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
        assertFalse(items.any { it.kind == "library-recording-selected" || it.id == "library.selection.count" ||
            it.id.endsWith(".name") || it.id.endsWith(".rename") })
    }

    @Test fun pageBoundariesRetainDateContextAndMoveAnOrphanHeader() {
        // Header + 38 recordings place the second day's header at slot 39.
        val dated = records.mapIndexed { index, record ->
            if (index < 38) record else record.copy(startedAtMillis = record.startedAtMillis + 86_400_000L)
        }
        seed(dated)
        val days = buildLibraryListItems(host.activity, dated).filterIsInstance<LibraryListItem.Header>()
        fun assertDay(page: List<NativeItem>, day: LibraryListItem.Header) {
            assertEquals(listOf(libraryListItemKey(day)), page.filter { it.kind == "heading" }.map { it.id })
            assertTrue(page.indexOfFirst { it.kind == "heading" } < page.indexOfFirst { it.kind == "library-recording" })
        }
        var page = screen.page().items
        assertDay(page, days.first())
        val seen = mutableListOf<String>()
        repeat(3) { index ->
            if (index > 0) assertDay(page, days.last())
            seen += page.filter { it.kind == "library-recording" }.map { it.label }
            if (index < 2) {
                screen.action(page.single { it.id.startsWith("library.next.") }.id, "")
                page = screen.page().items
            }
        }
        assertEquals(dated.map { it.displayName }, seen)
    }

    @Test fun restoredTrailingHeaderUsesThePageWhereTheHeaderIsShown() {
        val dated = records.mapIndexed { index, record ->
            if (index < 38) record else record.copy(startedAtMillis = record.startedAtMillis + 86_400_000L)
        }
        screen.restoreState(Bundle().apply {
            putBundle("library_position", Bundle().apply { putIntArray("list", intArrayOf(39, 7)) })
        })
        seed(dated)
        val page = screen.page().items
        assertEquals(dated[38].displayName, page.first { it.kind == "library-recording" }.label)
        assertEquals(libraryListItemKey(buildLibraryListItems(host.activity, dated)[39]), page.single { it.kind == "heading" }.id)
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

    @Test fun selectionFollowsOnlyExplicitlyMarkedRowsAcrossPages() {
        seed(records)
        val first = screen.page().items
        val a = first.first { it.kind == "library-recording" }
        screen.action(a.id, "select")
        val next = screen.page().items.single { it.id.startsWith("library.next.") }
        screen.action(next.id, "")
        val second = screen.page().items
        assertTrue(second.none { it.kind == "library-recording-selected" })
        val b = second.first { it.kind == "library-recording" }
        screen.action(b.id, "")
        val both = screen.page().items
        assertEquals(listOf(b.id), both.filter { it.kind == "library-recording-selected" }.map { it.id })
        assertEquals(host.activity.resources.getQuantityString(R.plurals.recordings_selected, 2, 2),
            both.single { it.id == "library.selection.count" }.label)
        screen.action(both.single { it.id.startsWith("library.previous.") }.id, "")
        assertEquals(listOf(a.id), screen.page().items.filter { it.kind == "library-recording-selected" }.map { it.id })
        assertTrue(screen.back())
        assertNoRecordingAction(screen.page().items)
    }

    @Test
    @Config(qualifiers = "ar")
    fun selectionCountIncludesTheRecordingOnThePreviousPage() {
        seed(records)
        var page = screen.page().items
        val first = page.first { it.kind == "library-recording" }
        screen.action(first.id, "select")
        page = screen.page().items
        screen.action(page.single { it.id.startsWith("library.next.") }.id, "")
        page = screen.page().items
        assertFalse(page.any { it.id == first.id })
        screen.action(page.first { it.kind == "library-recording" }.id, "")
        page = screen.page().items
        assertEquals(1, page.count { it.kind == "library-recording-selected" })
        assertEquals("تم تحديد عنصرين", page.single { it.id == "library.selection.count" }.label)
    }

    @Test fun oldRecordingActionsCannotReachReplacementOrAnotherPage() {
        seed(records)
        val first = screen.page().items
        val old = first.first { it.kind == "library-recording" }
        val next = first.single { it.id.startsWith("library.next.") }
        screen.action(next.id, "")
        for (gesture in listOf("", "long-press", "select")) screen.action(old.id, gesture)
        val second = screen.page().items
        assertFalse(second.any { it.id == old.id })
        assertNoRecordingAction(second)
        screen.action(second.single { it.id.startsWith("library.previous.") }.id, "")
        val again = screen.page().items.single { it.id == old.id }
        val replaced = records.map { if (it.displayName == again.label) it.copy(sizeBytes = it.sizeBytes + 1) else it }
        seed(replaced)
        for (gesture in listOf("", "long-press", "select")) screen.action(old.id, gesture)
        val updated = screen.page().items
        assertNoRecordingAction(updated)
        val live = updated.single { it.label == old.label }
        assertNotEquals(old.id, live.id)
        screen.action(live.id, "long-press")
        val menu = screen.page().items
        assertEquals(host.activity.getString(R.string.rename_recording), menu.single { it.id == live.id + ".rename" }.label)
        assertEquals(host.activity.getString(R.string.common_cancel), menu.single { it.id == live.id + ".cancel" }.label)
        screen.action(live.id + ".cancel", "")
        screen.page()
        screen.action(live.id, "select")
        assertEquals("library-recording-selected", screen.page().items.single { it.id == live.id }.kind)
    }
}

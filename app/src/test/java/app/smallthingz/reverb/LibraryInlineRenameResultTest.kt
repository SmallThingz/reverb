package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import android.view.View
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryInlineRenameResultTest {
    @Test fun acceptedACompletionCannotReplaceBWhenAnotherEditorIsCurrent() = withCatalog { f, original, observed ->
        f.catalog = listOf(original, f.b)
        f.start()
        f.menu(f.b, "rename")
        f.tap(f.nameField().id, "B's unfinished name")
        val savedB = f.screen.saveState()
        val editorKey = checkNotNull(f.nameField().editorRestoreKey)
        assertTrue(f.screen.back())

        val completion = f.submitRename(original)
        f.screen.restoreState(savedB)
        f.idle()
        assertEquals(editorKey, f.nameField().editorRestoreKey)
        val renamed = original.copy(id = "renamed-A", displayName = "new.wav")
        val refresh = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = refresh
        completion.complete(renamed)
        f.idle()

        // The next scan has started but cannot supply the renamed row or repair a lost B draft.
        assertFalse(f.page().editorsReady)
        assertEquals(listOf(renamed.displayName, f.b.displayName), f.visibleNames())
        assertEquals(savedB.getString("editor_owner"), f.screen.saveState().getString("editor_owner"))
        assertEquals("B's unfinished name", f.nameField().value)
        assertEquals(f.b.id, f.screen.saveState().getString("id"))
        assertNull(f.page().sheet)

        assertTrue(f.screen.back())
        f.assertInfoTarget(f.b, observed)
        f.assertInfoTarget(renamed, observed)
        refresh.complete(listOf(renamed, f.b))
        f.idle()
        assertEquals(listOf(renamed.displayName, f.b.displayName), f.visibleNames())
    }

    @Test fun completionCannotOverwriteReusedIdentityOrReinsertAnAbsentTarget() {
        for (removed in listOf(false, true)) withCatalog { f, original, observed ->
            f.catalog = listOf(original)
            f.start()
            val completion = f.submitRename(original)
            val replaced = original.copy(sizeBytes = 99L)
            f.catalog = if (removed) emptyList() else listOf(replaced)
            f.screen.restoreState(Bundle())
            f.idle()
            assertNull(f.screen.saveState().getString("id"))

            val refresh = CompletableDeferred<List<RecordingEntity>>()
            f.scanGate = refresh
            completion.complete(original.copy(id = "renamed-A", displayName = "new.wav"))
            f.idle()
            assertEquals(f.catalog.map { it.displayName }, f.visibleNames())
            if (!removed) f.assertInfoTarget(replaced, observed)
            assertNull(f.page().sheet)

            refresh.complete(f.catalog)
            f.idle()
            assertEquals(f.catalog.map { it.displayName }, f.visibleNames())
        }
    }

    private fun withCatalog(test: (LibraryScreenFixture, RecordingEntity, List<RecordingEntity>) -> Unit) {
        val observed = mutableListOf<RecordingEntity>()
        // Released catalogs can contain document rows without a stored identity. Their metadata
        // distinguishes reuse of the same document id while the accepted transaction is in flight.
        val original = RecordingEntity("A", "A.wav", "audio/wav", 1L, 2L, 3L,
            "PCM", RecordingStorageType.DOCUMENT, "directory")
        // The legacy Robolectric window session decides physical visibility when the Activity is added.
        val option = "robolectric.areWindowsMarkedVisible"
        val previous = System.setProperty(option, "true")
        val fixture = try {
            LibraryScreenFixture(Dispatchers.Main.immediate) { _, row ->
                observed += row
                row.id
            }
        } finally {
            if (previous == null) System.clearProperty(option) else System.setProperty(option, previous)
        }
        fixture.use { test(it, original, observed) }
    }

    private fun LibraryScreenFixture.nameField() = page().items.single { it.id.endsWith(".name-edit") }

    private fun LibraryScreenFixture.visibleNames() = page().items.filter {
        it.kind.startsWith("library-recording") || (it.kind == "heading" && it.id.endsWith(".name"))
    }.map { it.label }

    private fun LibraryScreenFixture.submitRename(original: RecordingEntity): CompletableDeferred<RecordingEntity?> {
        val result = CompletableDeferred<RecordingEntity?>()
        val requests = mutableListOf<Pair<RecordingEntity, String>>()
        renameRecording = { _, target, name ->
            requests += target to name
            result.await()
        }
        menu(original, "rename")
        tap(nameField().id, "new")
        tap(page().items.single { it.id.endsWith(".save") }.id)
        val (target, name) = requests.single()
        assertSame(original, target)
        assertEquals("new", name)
        return result
    }

    private fun LibraryScreenFixture.assertInfoTarget(record: RecordingEntity, observed: List<RecordingEntity>) {
        val before = observed.size
        menu(record, "info")
        val shown = page()
        val location = shown.items.single { it.id.endsWith(".location") }
        val window = requireNotNull(shown.libraryWindow)
        assertTrue(window.itemRows.getValue(location.id) in window.first until window.endExclusive)
        assertEquals(before, observed.size)
        assertEquals(host.activity.getString(R.string.recording_details_loading), location.value)
        val label = TextView(host.activity).apply { tag = location.id; text = location.value }
        host.activity.setContentView(label)
        assertTrue(label.isAttachedToWindow && label.isShown && label.windowVisibility == View.VISIBLE)
        requireNotNull(shown.libraryInfo).mount(label)
        idle()
        assertEquals(before + 1, observed.size)
        assertSame(record, observed.last())
        assertEquals(record.id, page().items.single { it.id.endsWith(".location") }.value)
        assertTrue(screen.back())
    }
}

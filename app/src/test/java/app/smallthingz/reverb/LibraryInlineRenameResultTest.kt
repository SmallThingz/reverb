package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackEvent
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import android.os.Bundle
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
        assertEquals(listOf(renamed.displayName), f.visibleNames())
        f.assertRenameSlot(f.b)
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

    @Test fun detachedSuccessQueuesOnlyLocalizedStatusOnce() = withCatalog { f, original, _ ->
        f.catalog = listOf(original)
        f.start()
        val completion = f.submitRename(original)
        val status = f.host.activity.getString(R.string.rename_recording_succeeded)
        val scans = f.scans
        withTerminalFeedback { added ->
            f.screen.close()
            assertTrue(added().isEmpty())
            assertTrue(completion.complete(original.copy(displayName = "PRIVATE-returned-name.wav")))
            f.idle()
            val event = added().single()
            assertEquals(status, event.message)
            assertEquals(FeedbackTone.SUCCESS, event.tone)
            f.screen.close()
            f.idle()
            assertSame(event, added().single())
            assertEquals(scans, f.scans)
        }
    }

    @Test fun uncertainCompletionRetiresEditorAcrossUnchangedRefreshAndRejectsOldDone() = withCatalog { f, original, _ ->
        f.catalog = listOf(original)
        f.start()
        val requests = mutableListOf<Pair<RecordingEntity, String>>()
        val completion = f.submitRename(original, requests)
        val oldDone = f.page().items.single { it.id.endsWith(".save") }.id
        val scans = f.scans
        val refresh = CompletableDeferred<List<RecordingEntity>>()
        f.scanGate = refresh
        withTerminalFeedback { added ->
            assertTrue(completion.completeExceptionally(RecordingRenameStateUncertainException("PRIVATE-cause")))
            f.idle()
            assertTrue(f.scans > scans)
            assertFalse(f.page().items.any { it.id.endsWith(".name-edit") })
            assertNull(f.page().sheet)
            val event = added().single()
            assertEquals(f.host.activity.getString(R.string.rename_recording_uncertain), event.message)
            assertEquals(FeedbackTone.ERROR, event.tone)

            refresh.complete(listOf(original))
            f.idle()
            assertEquals(listOf(original.displayName), f.visibleNames())
            assertNull(f.screen.saveState().getString("editor_owner"))
            assertFalse(f.page().items.any { it.id == oldDone || it.id.endsWith(".name-edit") })
            f.screen.action(oldDone, "")
            f.idle()
            assertEquals(listOf(original to "new"), requests)
            assertSame(event, added().single())
        }
    }

    @Test fun copiedSnapshotCannotReopenAnAcceptedRenameButKeepsUnsubmittedDraft() {
        for (submitted in listOf(false, true)) withTerminalFeedback { added ->
            val draft = "same draft for both owners"
            val requests = mutableListOf<Pair<RecordingEntity, String>>()
            lateinit var snapshot: Bundle
            lateinit var stable: RecordingEntity
            lateinit var editor: String
            withCatalog { old, template, _ ->
                stable = template.copy(fileIdentity = "synthetic-stable-A")
                old.catalog = listOf(stable)
                old.start()
                val completion = CompletableDeferred<RecordingEntity?>()
                old.renameRecording = { _, target, name ->
                    requests += target to name
                    completion.await()
                }
                old.menu(stable, "rename")
                old.tap(old.nameField().id, draft)
                editor = checkNotNull(old.nameField().editorRestoreKey)
                val done = old.page().items.single { it.id.endsWith(".save") && it.enabled }
                if (submitted) old.tap(done.id)
                assertEquals(if (submitted) listOf(stable to draft) else emptyList(), requests)
                assertEquals(draft, old.nameField().value)
                old.measured = intArrayOf(0, 19)
                snapshot = Bundle(old.screen.saveState())
                assertArrayEquals(intArrayOf(0, 19), snapshot.getBundle("library_position")?.getIntArray("list"))
                old.screen.close()
                if (submitted) {
                    assertTrue(completion.completeExceptionally(RecordingRenameStateUncertainException("synthetic")))
                    old.idle()
                    assertEquals(old.host.activity.getString(R.string.rename_recording_uncertain), added().single().message)
                }
            }
            withCatalog { fresh, _, _ ->
                fresh.catalog = listOf(stable.copy())
                var replays = 0
                fresh.renameRecording = { _, _, _ -> replays++; null }
                fresh.screen.restoreState(snapshot)
                fresh.start()
                val page = fresh.page()
                assertTrue(fresh.scans > 0)
                if (submitted) {
                    assertEquals(listOf(stable.displayName), fresh.visibleNames())
                    assertFalse(page.items.any { it.id.endsWith(".name-edit") || it.id.endsWith(".save") })
                    assertNull(fresh.screen.saveState().getString("editor_owner"))
                    assertTrue(fresh.placements.any { it.second == 19 })
                } else {
                    fresh.assertRenameSlot(stable)
                    assertEquals(editor, fresh.nameField().editorRestoreKey)
                    assertEquals(draft, fresh.nameField().value)
                    assertTrue(page.items.any { it.id.endsWith(".save") && it.enabled })
                }
                assertEquals(0, replays)
            }
        }
    }

    // Snapshot identities, not text/IDs: never drain or acknowledge an earlier terminal.
    private fun withTerminalFeedback(check: (() -> List<FeedbackEvent>) -> Unit) {
        val before = AppFeedbackCenter.events.value
        fun added() = AppFeedbackCenter.events.value.filter { event -> before.none { it === event } }
        try {
            check(::added)
        } finally {
            for (event in added()) AppFeedbackCenter.acknowledgeDisplayed(event)
        }
    }

    private fun withCatalog(test: (LibraryScreenFixture, RecordingEntity, List<RecordingEntity>) -> Unit) {
        val observed = mutableListOf<RecordingEntity>()
        // Released catalogs can contain document rows without a stored identity. Their metadata
        // distinguishes reuse of the same document id while the accepted transaction is in flight.
        val original = RecordingEntity("A", "A.wav", "audio/wav", 1L, 2L, 3L,
            "PCM", RecordingStorageType.DOCUMENT, "directory")
        LibraryScreenFixture(Dispatchers.Main.immediate) { _, row ->
            observed += row
            row.id
        }.use { test(it, original, observed) }
    }

    private fun LibraryScreenFixture.nameField() = page().items.single { it.id.endsWith(".name-edit") }

    private fun LibraryScreenFixture.assertRenameSlot(expected: RecordingEntity) {
        val page = page()
        val field = page.items.single { it.id.endsWith(".name-edit") }
        val key = field.id.removeSuffix(".name-edit")
        val window = requireNotNull(page.libraryWindow)
        assertEquals(key + ".open", window.slots[window.itemRows.getValue(field.id)].id)
        val saved = screen.saveState()
        assertEquals(expected.id, saved.getString("id"))
        assertEquals(expected.fileIdentity, saved.getString("identity"))
        assertEquals(expected.sizeBytes, saved.getLong("size"))
        assertEquals(expected.durationMillis, saved.getLong("duration"))
    }

    private fun LibraryScreenFixture.visibleNames() = page().items.filter {
        it.kind.startsWith("library-recording") || (it.kind == "heading" && it.id.endsWith(".name"))
    }.map { it.label }

    private fun LibraryScreenFixture.submitRename(
        original: RecordingEntity,
        requests: MutableList<Pair<RecordingEntity, String>> = mutableListOf(),
    ): CompletableDeferred<RecordingEntity?> {
        val result = CompletableDeferred<RecordingEntity?>()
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
        mountInfoLocation()
        idle()
        assertEquals(before + 1, observed.size)
        assertSame(record, observed.last())
        assertEquals(record.id, page().items.single { it.id.endsWith(".location") }.value)
        assertTrue(screen.back())
    }
}

package app.smallthingz.reverb

import android.app.Application
import android.os.Bundle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryAnchoredMenuAdmissionTest {
    @Test fun menuRenameWaitsForCallerFocusAndConsumesTheSameRequestOnlyOnce() = LibraryScreenFixture().use { f ->
        f.start()
        val row = f.row(f.a).id
        f.tap(row, "long-press")
        f.owner.windowFocusChanged(false)
        f.tap("$row.rename")
        val page = f.page()
        val request = checkNotNull(page.libraryRenameFocus)
        assertEquals(page.items.single { it.id.endsWith(".name-edit") }.id, request.fieldId)
        assertFalse(request.tryAcquire { error("Caller lacks focus") })
        assertSame(request, f.page().libraryRenameFocus)
        f.owner.windowFocusChanged(true)
        f.idle()
        assertFalse(request.tryAcquire { false })
        assertSame(request, f.page().libraryRenameFocus)
        assertTrue(request.tryAcquire {
            assertFalse(request.tryAcquire { error("Reentrant acquisition") })
            true
        })
        assertFalse(request.tryAcquire { error("Already acquired") })
        assertNull(f.page().libraryRenameFocus)

        assertTrue(f.screen.back())
        f.menu(f.a, "rename")
        val reopened = checkNotNull(f.page().libraryRenameFocus)
        assertNotSame(request, reopened)
        assertFalse(request.tryAcquire { error("Retired session") })
        f.screen.stop()
        f.start()
        assertFalse(reopened.tryAcquire { error("Restored session") })
        assertNull(f.page().libraryRenameFocus)
        assertTrue(f.page().items.any { it.id.endsWith(".name-edit") })
    }

    @Test fun acquiringFocusCannotSpendAReplacementRenameRequest() = LibraryScreenFixture().use { f ->
        f.start()
        f.menu(f.a, "rename")
        val original = checkNotNull(f.page().libraryRenameFocus)
        assertFalse(original.tryAcquire {
            assertTrue(f.screen.back())
            f.menu(f.a, "rename")
            true
        })
        val replacement = checkNotNull(f.page().libraryRenameFocus)
        assertNotSame(original, replacement)
        assertTrue(replacement.tryAcquire { true })
    }

    @Test fun onlyTheCurrentExpandedRenamePressCanAcquireFocus() = LibraryScreenFixture().use { f ->
        f.transport.value = RecordingPlaybackState(recording = f.a, playing = true, generation = 1)
        f.start()
        val first = f.details.single()
        val oldRename = f.page().items.single { it.id.endsWith(".rename") }.id
        assertTrue(f.screen.back())
        var delivered = false
        f.screen.openSavedRecording(RecordingPlaybackRequest("reopen", f.a.id, f.a.storageType, f.a.fileIdentity)) {
            delivered = true
        }
        f.idle()
        assertTrue(delivered)
        assertNotSame(first, f.details.last())
        f.screen.action(oldRename, "")
        val player = f.page()
        assertNull(player.libraryRenameFocus)
        f.tap(player.items.single { it.id.endsWith(".rename") }.id)
        val page = f.page()
        val request = checkNotNull(page.libraryRenameFocus)
        assertEquals(page.items.single { it.id.endsWith(".name-edit") }.id, request.fieldId)
        assertSame(request, f.page().libraryRenameFocus)
        assertTrue(request.tryAcquire { true })
        assertFalse(request.tryAcquire { error("Already acquired") })
        assertNull(f.page().libraryRenameFocus)
    }

    @Test fun heldRecordingRejectsPreviouslyEnabledActionAndKeepsOutsideDismissal() = LibraryScreenFixture().use { f ->
        f.start()
        val anchor = f.row(f.a).id
        val other = f.row(f.b).id
        f.tap(anchor, "long-press")
        val page = f.page()
        val menu = checkNotNull(page.anchoredMenu)
        val actionIds = listOf("rename", "info", "share", "trim", "delete", "select").map { "$anchor.$it" }
        assertEquals(anchor, menu.anchorId)
        assertEquals(actionIds, menu.actions.map { it.id })
        assertEquals("$anchor.cancel", menu.dismissId)
        assertFalse(page.items.any { it.id in actionIds || it.id == menu.dismissId })
        assertTrue(menu.actions.single { it.id == "$anchor.rename" }.enabled)

        val mutation = checkNotNull(recordingMutations.tryBegin(f.a.id))
        try {
            f.screen.action("$anchor.rename", "")
            f.screen.action(other, "select")
            val held = f.page()
            assertFalse(held.items.any { it.id == "library.selection.count" })
            assertNull(f.screen.saveState().getString("id"))
            assertNull(held.libraryRenameFocus)
            assertEquals(anchor, held.anchoredMenu?.anchorId)
            assertTrue(checkNotNull(held.anchoredMenu).actions.none { it.enabled })
            f.screen.action(checkNotNull(menu.dismissId), "")
            assertNull(f.page().anchoredMenu)
        } finally { recordingMutations.finish(mutation) }
    }

    @Test fun staleMenuCannotActOnReplacementOrDismissTheNewRowsMenu() = LibraryScreenFixture().use { f ->
        f.start()
        val original = f.row(f.a).id
        f.tap(original, "long-press")
        val old = checkNotNull(f.page().anchoredMenu)
        val replacement = f.a.copy(sizeBytes = f.a.sizeBytes + 1)
        f.catalog = listOf(replacement, f.b)
        f.screen.restoreState(Bundle())
        f.idle()
        // Invoke the callback that was published before the new catalog reached the window.
        f.screen.action("$original.rename", "")
        assertNull(f.page().anchoredMenu)
        assertNull(f.screen.saveState().getString("id"))

        val current = f.row(replacement).id
        assertNotEquals(original, current)
        f.tap(current, "long-press")
        f.page()
        f.screen.action(checkNotNull(old.dismissId), "")
        assertEquals(current, f.page().anchoredMenu?.anchorId)
        f.screen.action("$current.rename", "")
        assertNull(f.page().anchoredMenu)
        assertEquals(replacement.id, f.screen.saveState().getString("id"))
        assertEquals(replacement.sizeBytes, f.screen.saveState().getLong("size"))
    }
}

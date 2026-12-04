package app.smallthingz.reverb

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.util.ReflectionHelpers

class NativeLibraryTrimSaveOwnershipTest : InlineLibraryPlaybackFixture() {
    private fun enterTrim(): NativeLibraryRange {
        val editor = open(a)
        expectStart(a)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        frame()
        return editor
    }

    @Test fun otherRowsCannotDisplaceCommittedTrimBeforeItsInlineResult() {
        val other = rowId(b)
        library.action(other, "long-press")
        val menu = requireNotNull(library.page().anchoredMenu)
        val commands = menu.actions.associateBy { it.id.substringAfterLast('.') }
        assertTrue(commands.keys.containsAll(listOf("info", "rename", "trim", "select", "delete")))
        library.action(requireNotNull(menu.dismissId), "")
        val editor = enterTrim()
        val cancel = actionId("cancel")
        action("save")
        val write = requireNotNull(InlineTrimWriterShadow.held)
        assertSame(activity.applicationContext, write.context)
        assertEquals(a, write.row)
        assertEquals(0 to 2000, write.from to write.until)
        fun assertLocked() {
            library.action(other, "")
            library.action(other, "select")
            assertSame(editor, detail)
            assertFalse(library.page().items.any { it.id.startsWith("library.selection.") })
            library.action(other, "long-press")
            val menuWhileSaving = requireNotNull(library.page().anchoredMenu)
            assertEquals(other, menuWhileSaving.anchorId)
            assertTrue(menuWhileSaving.actions.map { it.id }.containsAll(commands.values.map { it.id }))
            menuWhileSaving.actions.forEach {
                assertFalse(it.id, it.enabled)
                library.action(it.id, "")
            }
            library.action(requireNotNull(menuWhileSaving.dismissId), "")
            assertNull(library.page().anchoredMenu)
            library.action(cancel, "")
            assertTrue(library.back())
            val page = library.page()
            assertNull(library.currentDetailBack())
            assertSame(editor, detail)
            assertTrue(editor.trimming)
            assertNull(page.sheet)
            assertFalse(page.items.any { it.id.startsWith("library.selection.") || it.id.endsWith(".name-edit") || it.id.endsWith(".codec") })
            assertTrue(page.items.single { it.id == other }.enabled)
            assertFalse(page.items.single { it.id == cancel }.enabled)
            assertFalse(page.items.single { it.id.endsWith(".save") }.enabled)
            assertFalse(page.items.any { it.id == "library.notice" })
            assertSame(write, InlineTrimWriterShadow.held)
        }
        assertFalse(recordingMutations.isActive(a.id))
        assertLocked()
        write.acquireReservation()
        assertNull(recordingMutations.tryBegin(a.id))
        assertLocked()
        write.releaseReservation()
        assertFalse(recordingMutations.isActive(a.id))
        assertLocked()

        val copy = a.copy(id = a.id + ".trim", displayName = "Accepted copy.wav")
        write.succeed(copy)
        idle()
        assertEquals(copy.displayName, library.page().items.single { it.id == "library.notice" }.label)
        assertSame(editor, detail)
        assertFalse(editor.trimming)
        assertNull(InlineTrimWriterShadow.held)
        assertEquals(b, open(b).row)
    }

    @Test fun disposingTheRowReleasesOnlyTheLocalLockWhileAcceptedSaveFinishes() {
        enterTrim()
        action("save")
        val write = requireNotNull(InlineTrimWriterShadow.held)
        write.acquireReservation()
        val previous = AppFeedbackCenter.events.value.map { it.id }.toSet()
        // Authoritative catalog retirement physically disposes the editor during the write.
        refreshCatalog(b)
        assertNull(detail)
        val replacement = open(b)
        assertTrue(recordingMutations.isActive(a.id))
        assertNull(recordingMutations.tryBegin(a.id))
        val failure = IOException("held trim writer failed")
        write.fail(failure)
        idle()
        assertFalse(recordingMutations.isActive(a.id))
        assertSame(replacement, detail)
        assertNull(library.page().sheet)
        val event = AppFeedbackCenter.events.value.single { it.id !in previous }
        try {
            assertEquals(FeedbackTone.ERROR, event.tone)
            assertEquals(recordingTrimFailureMessage(activity, failure), event.message)
        } finally { AppFeedbackCenter.acknowledge(event.id) }
    }

    @Test fun aSaveActionFromTheOldExpansionCannotCommitBeforeItsNextBind() {
        enterTrim()
        val id = actionId("save")
        val handlers = ReflectionHelpers.getField<Map<String, (String) -> Unit>>(library, "actions")
        val staleSave = handlers.getValue(id)
        action("cancel")
        val other = rowId(b)
        library.action(other, "")
        // Invoke the actual retained handler before the replacement has published its page.
        staleSave("")
        assertNull(InlineTrimWriterShadow.held)
        assertEquals(b, requireNotNull(detail).row)
    }
}

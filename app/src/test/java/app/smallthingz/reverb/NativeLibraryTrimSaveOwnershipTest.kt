package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone

import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import android.app.NotificationManager
import android.content.Context
import android.view.View
import androidx.lifecycle.Lifecycle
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

        val copy = a.copy(id = a.id + ".trim", fileIdentity = "accepted-copy", displayName = "Accepted copy.wav")
        assertEquals("library", activity.nativeScreenRoute())
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        assertSame(editor, detail)
        assertEquals(a, editor.row)
        assertTrue(editor.view.isAttachedToWindow && editor.view.isShown)
        assertEquals("Library window at provider completion", View.VISIBLE, editor.view.windowVisibility)
        val slot = ReflectionHelpers.getField<NativeInlineTrimSave<RecordingEntity>>(library, "trimSave")
        val receiver = requireNotNull(slot.active)
        // Observe admission synchronously. The real fallback posts on a separate IO scope.
        val fileReady = ReflectionHelpers.getField<(RecordingEntity) -> Unit>(receiver, "onDetachedSuccess")
        val detached = mutableListOf<RecordingEntity>()
        val observeDetached: (RecordingEntity) -> Unit = { recording ->
            detached += recording
            fileReady(recording)
        }
        ReflectionHelpers.setField(receiver, "onDetachedSuccess", observeDetached)
        val readCatalog = ReflectionHelpers.getField<suspend (Context) -> List<RecordingEntity>>(library, "refreshRecordings")
        val locksAtRefresh = mutableListOf<Pair<Boolean, Boolean>>()
        val observeRefresh: suspend (Context) -> List<RecordingEntity> = { context ->
            locksAtRefresh += (slot.active != null) to recordingMutations.isActive(a.id)
            readCatalog(context) + copy
        }
        ReflectionHelpers.setField(library, "refreshRecordings", observeRefresh)
        val priorFeedback = AppFeedbackCenter.events.value.map { it.id }.toSet()
        write.succeed(copy)
        idle()
        assertNull(InlineTrimWriterShadow.held)
        assertNull("Terminal receiver released the expansion lock", slot.active)
        assertFalse(recordingMutations.isActive(a.id))
        assertSame(editor, detail)
        assertFalse(editor.trimming)
        assertEquals("One authoritative refresh after releasing the local lock and provider reservation",
            listOf(false to false), locksAtRefresh)
        val catalog = requireNotNull(library.page().libraryWindow)
        catalog.request(catalog.revision, 0, catalog.slots.size)
        val result = library.page()
        assertFalse("Visible trim completion is silent", result.items.any { it.id == "library.notice" })
        assertTrue("Reconciled copy is an available recording", result.items.single {
            it.kind == "library-recording" && it.label == copy.displayName
        }.enabled)
        assertEquals("Visible copy routed to the detached receiver", emptyList<RecordingEntity>(), detached)
        val manager = requireNotNull(activity.getSystemService(NotificationManager::class.java))
        assertFalse("Unexpected notification for the visible copy",
            manager.activeNotifications.any { it.tag == recordingSavedNotificationTag(copy.id) })
        assertTrue("Unexpected queued trim feedback", AppFeedbackCenter.events.value.none { it.id !in priorFeedback })
        assertEquals(b, open(b).row)
        library.action(rowId(copy), "")
        assertEquals(copy, requireNotNull(detail).row)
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

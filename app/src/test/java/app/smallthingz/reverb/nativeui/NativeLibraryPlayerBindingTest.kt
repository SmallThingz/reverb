package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import android.app.NotificationManager
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.InlineTrimWriterShadow
import app.smallthingz.nativecomponents.reverb.InlineTrimUiCallbackGate
import app.smallthingz.nativecomponents.reverb.NativeInlineTrimSave
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.reverb.PlaybackSessionOsShadow
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingPlayback
import app.smallthingz.reverb.recordingMutations
import app.smallthingz.reverb.recordingSavedNotificationTag
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

class NativeLibraryPlayerBindingTest : InlineLibraryPlaybackFixture() {
    @Test
    fun initialDetachedBind_preservesUnusedGrantUntilFirstAttachment() {
        val row = rowId(a)
        library.action(row, "")
        val admitted = checkNotNull(detail)
        repeat(2) {
            frame()
            assertSame(admitted, detail)
            assertFalse(admitted.view.isAttachedToWindow)
            noStart()
        }
        mount(admitted)
        expectStart(a)
        reattach(admitted)
        noStart()
    }

    @Test
    @Config(shadows = [PlaybackSessionOsShadow::class])
    fun existingController_detachStillPausesAndKeepsAcceptedTrimReceiver() = withPlayer { row, range, media, seeks ->
        val parent = range.view.parent as ViewGroup
        RecordingPlayback.seek(row, 1000, true)
        assertTrue(seeks.pending)
        idle()
        val gesture = checkNotNull(range.beginFineSeek(1f) { true })
        val shuttle = InlineRecordingPreviewShadow.shuttles.single()
        shuttle.started()
        parent.removeView(range.view)
        assertSame(range, detail)
        assertTrue(shuttle.stopped)
        assertFalse(gesture.finish())
        assertTrue(seeks.pending)
        media.invokeSeekCompleteListener()
        idle()
        assertFalse(seeks.pending)
        assertFalse(media.isReallyPlaying || live.wantsPlayback)
        mount(range)
        noStart()

        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(range.duration)
        action("save")
        val write = checkNotNull(InlineTrimWriterShadow.held)
        val receipt = checkNotNull(InlineTrimWriterShadow.pending)
        write.acquireReservation()
        assertTrue(recordingMutations.isActive(row.id))
        val trim = ReflectionHelpers.getField<NativeInlineTrimSave<RecordingEntity>>(library, "trimSave")
        val receiver = checkNotNull(trim.active)
        val callbacks = ReflectionHelpers.getField<InlineTrimUiCallbackGate<RecordingEntity>>(receiver, "uiCallbacks")
        parent.removeView(range.view)
        assertSame(receipt, InlineTrimWriterShadow.pending)
        assertSame(receiver, trim.active)
        assertFalse(ReflectionHelpers.getField<Boolean>(callbacks, "visible"))
        mount(range)
        assertTrue(ReflectionHelpers.getField<Boolean>(callbacks, "visible"))
        assertSame(range, detail)
        assertTrue("The saved row must be attached and shown", range.view.isAttachedToWindow && range.view.isShown)
        assertEquals("Window visibility at trim completion", View.VISIBLE, range.view.windowVisibility)
        val copy = row.copy(id = row.id + ".trim", displayName = "Trimmed copy.wav", fileIdentity = "trim-copy")
        val oldSlots = checkNotNull(library.page().libraryWindow).slots.map { it.id }.toSet()
        val readCatalog = ReflectionHelpers.getField<suspend (Context) -> List<RecordingEntity>>(library, "refreshRecordings")
        var refreshes = 0
        val readAfterSave: suspend (Context) -> List<RecordingEntity> = { context ->
            refreshes++
            assertNull("Release the local save lock before refresh", trim.active)
            assertFalse("Release the source reservation before refresh", recordingMutations.isActive(row.id))
            assertSame(range, detail)
            assertFalse(library.page().items.any { it.id == "library.notice" })
            listOf(copy) + readCatalog(context)
        }
        ReflectionHelpers.setField(library, "refreshRecordings", readAfterSave)

        // fileReady schedules notification or feedback on IO. Observe dispatch before that handoff.
        val fileReady = ReflectionHelpers.getField<(RecordingEntity) -> Unit>(receiver, "onDetachedSuccess")
        val fallbackCalls = mutableListOf<RecordingEntity>()
        val observeFileReady: (RecordingEntity) -> Unit = { saved ->
            fallbackCalls.add(saved)
            fileReady(saved)
        }
        ReflectionHelpers.setField(receiver, "onDetachedSuccess", observeFileReady)
        val priorFeedback = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val notifications = checkNotNull(activity.getSystemService(NotificationManager::class.java))

        write.succeed(copy)
        idle()
        assertNull(InlineTrimWriterShadow.pending)
        assertNull(trim.active)
        assertFalse(range.trimming)
        assertSame(range, detail)
        assertEquals(row, range.row)
        assertSame(parent, range.view.parent)
        assertEquals("The completed write must refresh the catalog", 1, refreshes)
        receiver.terminal(Result.success(copy))
        idle()
        assertEquals("One catalog refresh for the accepted copy", 1, refreshes)

        val catalog = checkNotNull(library.page().libraryWindow)
        val added = catalog.slots.withIndex().single { it.value.kind == "library-recording" && it.value.id !in oldSlots }
        catalog.request(catalog.revision, added.index, added.index + 1)
        val page = library.page()
        assertEquals(copy.displayName, page.items.single { it.id == added.value.id }.label)
        assertSame(range, detail)
        assertFalse(page.items.any { it.id == "library.notice" })
        assertTrue("Visible completion invoked fileReady: $fallbackCalls", fallbackCalls.isEmpty())
        assertFalse(notifications.activeNotifications.any { it.tag == recordingSavedNotificationTag(copy.id) })
        assertTrue(AppFeedbackCenter.events.value.all { it.id in priorFeedback })
        noStart()
    }

    @Test
    @Config(shadows = [PlaybackSessionOsShadow::class])
    fun recycledController_doesNotReplayConsumedExpansionOnAttachment() = withPlayer { row, first, media, _ ->
        val generation = live.generation
        val occupiedSlot = library.page().items.single { it.kind == "library-range" }.id
        val secondParent = FrameLayout(activity)
        (first.view.parent as ViewGroup).addView(secondParent)
        RangeViewSlots.mount(secondParent, occupiedSlot, 0, 0, 600, 64)
        assertSame(secondParent, first.view.parent)
        noStart()

        // A catalog revision replaces the physical view while the same row remains expanded.
        refreshCatalog(row.copy(lastSeenAtMillis = row.lastSeenAtMillis + 1))
        val replacement = checkNotNull(detail)
        assertNotSame(first, replacement)
        assertNull(first.view.parent)
        RangeViewSlots.mount(secondParent, occupiedSlot, 0, 0, 600, 64)
        assertEquals(0, secondParent.childCount)
        mount(replacement)
        assertTrue(replacement.view.isAttachedToWindow)
        noStart()
        action("collapse")
        assertNull(replacement.view.parent)
        assertNull(detail)
        assertEquals(generation, live.generation)
        assertTrue(live.matches(row) && live.playing && media.isReallyPlaying)
        noStart()
    }
}

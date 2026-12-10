package app.smallthingz.reverb

import android.os.SystemClock
import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

class InlinePlaybackRowAuthorityTest : InlineLibraryPlaybackFixture() {
    @Test fun playbackControlsCannotWriteOrCollapseAfterTrimEntryBeforeNextFrame() {
        val player = open(a)
        expectStart(a)
        val published = checkNotNull(activity.nativeScreenPage())
        val trim = published.items.single { it.id.endsWith(".trim") }.id
        val seek = published.items.single { it.id.endsWith(".seek") }.id
        val collapse = published.items.single { it.id.endsWith(".collapse") }.id

        assertTrue(activity.dispatchNativeAction(trim, ""))
        assertTrue(player.trimming)
        // Both controls belong to the ordinary player that was on screen at touch-down.
        activity.dispatchNativeAction(seek, "0:01.500")
        val drafts = checkNotNull(library.saveState().getBundle("times"))
        activity.dispatchNativeAction(collapse, "")
        assertSame("A retired playback control closed the live trim editor", player, detail)
        assertTrue(player.trimming)
        assertFalse("A retired seek field wrote into the trim draft", drafts.containsKey("seek"))

        frame()
        val cancel = checkNotNull(activity.nativeScreenPage()).items.single { it.id.endsWith(".cancel") }
        assertTrue(activity.dispatchNativeAction(cancel.id, ""))
        assertSame(player, detail)
        assertFalse(player.trimming)
        noStart()
    }

    @Test fun outgoingControlsCannotEditOrCloseSameRecordingReopenedBeforeNextFrame() {
        val first = open(a)
        expectStart(a)
        val outgoing = checkNotNull(activity.nativeScreenPage())
        val seek = outgoing.items.single { it.id.endsWith(".seek") }.id
        val collapse = outgoing.items.single { it.id.endsWith(".collapse") }.id
        assertTrue(activity.dispatchNativeAction(collapse, ""))
        assertNull(detail)
        // The fixture's catalog completes on Main.immediate. Leave the next presentation frame pending.
        openFromNotification(a)
        val reopened = checkNotNull(detail) { "Notification did not reopen the detail" }
        assertNotSame(first, reopened)
        assertEquals(a, reopened.row)
        expectStart(a)

        activity.dispatchNativeAction(seek, "0:01.500")
        val drafts = checkNotNull(library.saveState().getBundle("times"))
        activity.dispatchNativeAction(collapse, "")
        assertSame("An outgoing control closed the replacement expansion", reopened, detail)
        assertFalse("A retired field changed the replacement draft", drafts.containsKey("seek"))

        frame()
        val fresh = checkNotNull(activity.nativeScreenPage())
        val freshSeek = fresh.items.single { it.id.endsWith(".seek") }.id
        assertTrue(activity.dispatchNativeAction(freshSeek, "0:00.750"))
        assertEquals("0:00.750", library.saveState().getBundle("times")?.getString("seek"))
        val freshCollapse = fresh.items.single { it.id.endsWith(".collapse") }.id
        assertTrue(activity.dispatchNativeAction(freshCollapse, ""))
        assertNull(detail)
        noStart()
    }

    @Test fun collapseBeforeRecomposition_rejectsRetainedPreparedAndSeekStartHandoffs() {
        val first = open(a)
        expectStart(a)
        val paused = retained(a, 400)
        publish(paused)
        touch(first, MotionEvent.ACTION_DOWN, 100f)
        library.action(actionId("collapse"), "")
        touch(first, MotionEvent.ACTION_UP, 800f)
        assertFalse(first.touchedPosition)
        assertEquals(paused, live)
        assertNull(detail)

        val second = open(a)
        expectStart(a)
        action("trim")
        val read = InlineRecordingPreviewShadow.preparations.single()
        assertTrue(library.back()) // leave trim
        assertTrue(library.back()) // collapse, before frame publication
        read.ready(2000)
        read.failed(IllegalStateException("late preparation"))
        assertFalse(second.prepared)
        assertNull(detail)
        assertNull(library.page().sheet)
        assertTrue(InlineRecordingPreviewShadow.previews.isEmpty())
        noStart()
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun collapseEffect_pausesAndRevokesAllResumeIntentWithoutDiscardingPendingSeek() = withPlayer { row, range, media, queue ->
        range.seek(1000)
        assertTrue(queue.pending && queue.resume && live.wantsPlayback)
        assertEquals(1000, media.pendingSeek)
        action("collapse")
        // Saved-file transport belongs to the service even while its row is collapsed.
        assertFalse(RecordingPlayback.positionObserved())
        assertTrue(queue.pending && live.wantsPlayback)
        RecordingPlayback.pause(row)
        assertTrue(queue.pending)
        assertFalse(queue.resume || live.wantsPlayback)
        media.invokeSeekCompleteListener()
        idle()
        assertFalse(queue.pending || queue.resume || live.playing || media.isReallyPlaying)
        assertEquals(1000, media.currentPositionRaw)
        assertNull(detail)
        noStart()

        // Trim audio, in contrast, belongs to its detail and must retire with that detail.
        val trimmed = open(row)
        expectStart(row)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        action("play")
        val playback = ReflectionHelpers.getField<TimelineAudioPreviewController>(trimmed, "preview")
        val pending = InlineRecordingPreviewShadow.previews.single()
        assertTrue(trimmed.previewPlaying)
        library.stop()
        assertTrue(ReflectionHelpers.getField<Boolean>(playback, "closed"))
        val cursor = trimmed.cursor
        pending.progress(PreviewPlaybackSample(.75, 100L, 1.0))
        pending.finished()
        pending.failed(IllegalStateException("retired trim preview"))
        assertEquals(cursor, trimmed.cursor)
        assertNull(detail)
        assertNull(library.page().sheet)
        assertFalse(live.playing || live.wantsPlayback)
        noStart()
    }

    @Test fun replacement_keepsFreshRowUsableWhileOutgoingRowIsStillComposed() {
        val outgoing = open(a)
        expectStart(a)
        publish(retained(a, 250))
        assertTrue("A did not accept DOWN", touch(outgoing, MotionEvent.ACTION_DOWN, 100f))
        assertTrue(outgoing.gestureActive)
        val incoming = open(b)
        expectStart(b)
        assertFalse(outgoing.gestureActive)
        val next = retained(b, 500, generation = 8)
        publish(next)
        assertTrue("B did not accept DOWN", touch(incoming, MotionEvent.ACTION_DOWN, 300f))
        assertTrue(incoming.gestureActive)
        touch(outgoing, MotionEvent.ACTION_UP, 990f)
        assertEquals(next, live)
        assertFalse(outgoing.touchedPosition)
        assertFalse(outgoing.gestureActive)
        assertTrue("A's stale UP retired B's gesture", incoming.gestureActive)
        assertTrue("B did not accept UP", touch(incoming, MotionEvent.ACTION_UP, 700f))
        assertSame(incoming, detail)
        assertFalse(incoming.gestureActive)
        assertTrue(incoming.touchedPosition)
        assertEquals(1400, live.positionMillis)
        assertEquals(next.transportIntentRevision + 1, live.transportIntentRevision)
        noStart()
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun rapidReexpand_hasNewIdentityAndDrainsOldSeekBeforeFreshResume() = withPlayer { row, original, media, queue ->
        val generation = live.generation
        original.seek(1000)
        assertTrue(queue.pending)
        open(b)
        expectStart(b) // Hold the replacement launch outside the service.
        val fresh = open(row)
        assertNotSame(original, fresh)
        assertSame(row, fresh.row)
        assertEquals(generation, live.generation)
        noStart() // Same pending service seek already owns the source.

        fresh.seek(1750)
        assertTrue(queue.pending && queue.resume)
        assertEquals(1000, media.pendingSeek)
        media.invokeSeekCompleteListener()
        idle()
        assertTrue("The newer seek still needs its own completion", queue.pending)
        assertEquals(1000, media.currentPositionRaw)
        assertEquals(1750, media.pendingSeek)
        assertFalse(live.playing || media.isReallyPlaying)
        val beforeCompletion = SystemClock.uptimeMillis()
        media.invokeSeekCompleteListener()
        // The shadow applies the queued seek before notifying the service. Once the
        // service resumes audio its raw cursor includes the elapsed playback time.
        assertEquals(1750, ReflectionHelpers.getField<Int>(media, "startOffset"))
        idle()
        assertFalse(queue.pending || queue.resume)
        assertEquals(-1, media.pendingSeek)
        assertTrue(live.playing && media.isReallyPlaying)
        val resumedAt = ReflectionHelpers.getField<Long>(media, "startTime")
        val now = SystemClock.uptimeMillis()
        assertTrue(resumedAt in beforeCompletion..now)
        assertEquals(1750L + (now - resumedAt), media.currentPositionRaw.toLong())
        assertEquals(generation, live.generation)
        assertSame(fresh, detail)
        noStart()
    }

    @Test fun queuedResumeCannotBorrowCurrentExpansionWhenItsAdmittedOwnerHasRetired() {
        val first = open(a)
        val heldA = checkNotNull(nextIntent())
        open(b)
        val heldB = checkNotNull(nextIntent())
        val reopened = open(a)
        val fresh = checkNotNull(nextIntent())
        assertNotSame(first, reopened)
        assertNull(takeStart(heldA))
        assertNull(takeStart(heldB))
        assertTrue(RecordingPlayback.hasPendingStart())
        assertEquals(a, checkNotNull(takeStart(fresh)).recording)
        assertNull(takeStart(fresh))
        val paused = retained(a, 500, generation = 17)
        publish(paused)
        touch(reopened, MotionEvent.ACTION_UP, 900f) // No admitted DOWN on the fresh row.
        assertEquals(paused, live)
        assertFalse(reopened.touchedPosition)
        noStart()
    }

    @Test fun hiddenCurrentExpansionDoesNotManufactureAnotherAutoplayIntent() {
        val original = open(a)
        expectStart(a)
        val playing = retained(a, 1150).copy(prepared = true, wantsPlayback = true, playing = true)
        publish(playing)
        library.stop()
        assertNull(detail)
        assertFalse(RecordingPlayback.positionObserved())
        assertEquals(playing, live)
        library.start()
        idle()
        val restored = checkNotNull(detail)
        assertNotSame(original, restored)
        assertFalse(RecordingPlayback.positionObserved())
        mount(restored)
        idle()
        assertEquals(1150, restored.cursor)
        assertTrue(RecordingPlayback.positionObserved())
        reattach(restored)
        assertEquals(playing, live)
        noStart()
    }

    @Test fun latePreparationAfterCollapse_cannotConsumeAutoplayAndFreshExpansionCanStart() {
        val outgoing = open(a)
        expectStart(a)
        action("trim")
        val old = InlineRecordingPreviewShadow.preparations.single()
        assertTrue(library.back())
        assertTrue(library.back())
        val fresh = open(a)
        expectStart(a)
        action("trim")
        val current = InlineRecordingPreviewShadow.preparations.last()
        assertNotSame(old, current)
        old.ready(777)
        assertFalse(fresh.prepared)
        assertFalse(outgoing.prepared)
        assertTrue(InlineRecordingPreviewShadow.previews.isEmpty())
        current.ready(2000)
        action("play")
        val preview = InlineRecordingPreviewShadow.previews.single()
        assertEquals(a, preview.row)
        assertEquals(0 to 2000, preview.from to preview.until)
        assertTrue(fresh.previewPlaying)
        preview.finished()
        assertFalse(fresh.previewPlaying)
        assertEquals(2000, fresh.cursor)
        noStart()
    }
}

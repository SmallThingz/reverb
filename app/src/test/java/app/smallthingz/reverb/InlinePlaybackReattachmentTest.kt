package app.smallthingz.reverb

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class InlinePlaybackReattachmentTest : InlineLibraryPlaybackFixture() {
    @Test fun pausedRow_reattachmentCannotGrantAnotherInitialSeek() {
        val original = open(a)
        assertNull(expectStart(a).positionMillis)
        val paused = retained(a, 875).copy(prepared = true)
        publish(paused)
        reattach(original)
        assertEquals(875, original.cursor)
        assertEquals(paused, live)
        noStart()

        // A saved time editor also recreates a physical detail on the next activation.
        action("seek", "0:01")
        library.stop()
        library.start()
        idle()
        val restored = checkNotNull(detail)
        assertNotSame(original, restored)
        assertEquals(875, restored.cursor)
        assertEquals("0:01", library.page().items.single { it.id.endsWith(".seek") }.value)
        assertEquals(paused, live)
        noStart()
    }

    @Test fun completedRow_reattachmentCannotReplayFromTheBeginning() {
        val range = open(a)
        expectStart(a)
        publish(retained(a, 2000).copy(prepared = true))
        reattach(range)
        assertEquals(range.duration, range.cursor)
        assertFalse(live.playing || live.wantsPlayback)
        noStart()
        library.stop()
        library.start()
        idle()
        assertNull("A finished service session must not automatically reopen the player", detail)
        assertEquals(2000, live.positionMillis)
        noStart()
    }

    @Test fun hiddenPendingSeek_reattachmentCannotRecreateRevokedResume() {
        publish(retained(a, 450))
        val range = open(a)
        expectStart(a)
        touch(range, MotionEvent.ACTION_DOWN, 250f)
        // A real external pause revokes the gesture's transport revision before its UP.
        RecordingPlayback.pause(a)
        val paused = live
        assertEquals(450, paused.positionMillis)
        reattach(range)
        touch(range, MotionEvent.ACTION_UP, 800f)
        assertFalse(range.touchedPosition)
        assertEquals(paused, live)

        // Also hold the exact foreground-service start across hide/reopen.
        action("play")
        val held = checkNotNull(nextIntent())
        assertTrue(RecordingPlayback.hasPendingStart())
        library.stop()
        RecordingPlayback.pause(a)
        assertNull(takeStart(held))
        library.start()
        idle()
        assertNull(detail)
        assertFalse(live.wantsPlayback)
        assertEquals(450, live.positionMillis)
        noStart()
    }

    @Test fun trimEntryBeforeAutoplay_consumesExpansionGrantAcrossReattachment() {
        val range = open(a)
        val held = checkNotNull(nextIntent())
        assertTrue(RecordingPlayback.hasPendingStart())
        action("trim")
        assertNull(takeStart(held))
        assertTrue(range.trimming)
        assertFalse(range.prepared)
        reattach(range)
        assertFalse(range.prepared)
        val oldRead = InlineRecordingPreviewShadow.preparations.single()
        library.stop()
        library.start()
        idle()
        val restored = checkNotNull(detail)
        assertNotSame(range, restored)
        assertTrue(restored.trimming)
        oldRead.ready(2000)
        assertFalse(restored.prepared)
        InlineRecordingPreviewShadow.preparations.last().ready(2000)
        assertTrue(restored.prepared)
        assertFalse(restored.previewPlaying)
        assertTrue(InlineRecordingPreviewShadow.previews.isEmpty())
        noStart()
    }

    @Test fun freshExpansion_stillDefersWhileHiddenThenAutoplaysOnce() {
        val original = open(a)
        expectStart(a)
        action("collapse")
        val id = rowId(a)
        library.stop()
        library.action(id, "")
        assertNull(detail)
        noStart()
        library.start()
        idle()

        val lock = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            val blocked = library.page().items.single { it.label == a.displayName }
            assertFalse(blocked.enabled)
            library.action(blocked.id, "")
            assertNull(detail)
            noStart()
        } finally { recordingMutations.finish(lock) }

        val fresh = open(a)
        assertNotSame(original, fresh)
        expectStart(a)
        // Prepare and mount simply bind controls. Only the explicit open admitted a Start.
        publish(retained(a, 0).copy(prepared = true, playing = true, wantsPlayback = true))
        reattach(fresh)
        frame()
        assertSame(fresh, detail)
        noStart()
    }
}

package app.smallthingz.reverb

import android.media.MediaPlayer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.util.ReflectionHelpers

@Config(shadows = [PlaybackSessionOsShadow::class])
class RecordingInlinePlayerLifecycleTest : InlineLibraryPlaybackFixture() {
    @Test fun hideOrPause_revokesBothWaveformAndPendingSeekResume() {
        for (pauseActivity in listOf(false, true)) withPlayer { row, range, media, queue ->
            RecordingPlayback.seek(row, 1000, true)
            idle()
            assertTrue(queue.pending && queue.resume)
            assertEquals(1000, media.pendingSeek)
            assertTrue("The prepared service must admit this row's scrub", RecordingPlayback.canScrub(row))
            assertEquals(View.VISIBLE, range.view.windowVisibility)
            assertTrue("The mounted waveform must admit DOWN", touch(range, MotionEvent.ACTION_DOWN, 250f))
            assertTrue(range.gestureActive)
            assertFalse(range.touchedPosition)
            if (pauseActivity) controller.pause() else (range.view.parent as ViewGroup).removeView(range.view)
            try {
                assertFalse(range.view.hostResumed)
                assertFalse(range.gestureActive)
                touch(range, MotionEvent.ACTION_UP, 800f)
                assertFalse(range.touchedPosition)
                assertFalse(queue.resume)
                assertTrue(queue.pending)
                assertEquals(1000, media.pendingSeek)
                media.invokeSeekCompleteListener()
                idle()
                assertEquals(1000, media.currentPositionRaw)
                assertFalse(queue.pending || queue.resume || media.isReallyPlaying || live.wantsPlayback)
            } finally { if (pauseActivity) controller.resume() }
        }
    }

    @Test fun initialPlayback_waitsWhileHiddenOrEditing() {
        library.action(rowId(a), "")
        val hidden = checkNotNull(detail)
        assertFalse(hidden.view.isAttachedToWindow)
        noStart()
        action("trim")
        assertTrue(hidden.trimming)
        mount(hidden)
        noStart()
        pressAttachedDetailBack()
        assertFalse(hidden.trimming)
        pressAttachedDetailBack()
        assertNull(detail)
        library.action(rowId(b), "")
        val ready = checkNotNull(detail)
        noStart()
        mount(ready)
        expectStart(b)
        reattach(ready)
        noStart()
    }

    // Deliver the very listener installed by the service even after release clears the platform slot.
    private fun listener(player: MediaPlayer, shadow: ShadowMediaPlayer): MediaPlayer.OnSeekCompleteListener {
        for (holder in listOf(shadow, player)) {
            for (field in holder.javaClass.declaredFields.filter { it.type == MediaPlayer.OnSeekCompleteListener::class.java }) {
                field.isAccessible = true
                (field.get(holder) as? MediaPlayer.OnSeekCompleteListener)?.let { return it }
            }
        }
        error("Service player has no seek completion listener")
    }

    @Test fun mediaPlayerCallback_requiresExactLivePlayerOwnership() = withPlayer { row, _, media, queue ->
        val service = ReflectionHelpers.getField<RecordingPlaybackService>(RecordingPlayback, "service")
        val player = ReflectionHelpers.getField<MediaPlayer>(service, "player")
        val completion = listener(player, media)
        val other = MediaPlayer()
        try {
            RecordingPlayback.seek(row, 1000, false)
            val held = live
            completion.onSeekComplete(other)
            assertSame(held, live)
            assertTrue(queue.pending)
            media.invokeSeekCompleteListener()
            assertFalse(queue.pending)
            assertEquals(1000, live.positionMillis)
            RecordingPlayback.stop(row)
            val released = live
            completion.onSeekComplete(player)
            assertSame(released, live)
            service.onDestroy()
            val disposed = live
            completion.onSeekComplete(player)
            assertSame(disposed, live)
        } finally { other.release() }
    }

    @Test fun oldPlayerCallback_staysRejectedAfterNewRevisionClearsSharedReleasedFlag() =
        withPlayer { row, _, oldMedia, queue ->
            val service = ReflectionHelpers.getField<RecordingPlaybackService>(RecordingPlayback, "service")
            val old = ReflectionHelpers.getField<MediaPlayer>(service, "player")
            val completion = listener(old, oldMedia)
            val generation = live.generation
            RecordingPlayback.stop(row)
            assertTrue(RecordingPlayback.play(activity, row))
            service.onStartCommand(checkNotNull(nextIntent()), 0, 2)
            val replacement = prepareServicePlayer(service)
            val current = ReflectionHelpers.getField<MediaPlayer>(service, "player")
            assertNotSame(old, current)
            assertNotEquals(generation, live.generation)
            RecordingPlayback.seek(row, 1250, false)
            val held = live
            // The old generation must be rejected even if Android supplies the new player.
            for (candidate in listOf(old, current)) {
                completion.onSeekComplete(candidate)
                assertSame(held, live)
                assertTrue(queue.pending)
                assertEquals(1250, replacement.pendingSeek)
            }
            replacement.invokeSeekCompleteListener()
            assertFalse(queue.pending)
            assertEquals(1250, live.positionMillis)
            noStart()
        }
}

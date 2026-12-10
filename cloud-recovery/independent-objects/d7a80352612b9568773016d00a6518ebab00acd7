package app.smallthingz.reverb

import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.util.ReflectionHelpers
import kotlin.math.roundToInt

/** Hold audio-worker notifications while exercising the Library range and service seek queue. */
@Config(shadows = [PlaybackSessionOsShadow::class])
class LibraryFineSeekTransportTest : InlineLibraryPlaybackFixture() {
    private fun begin(range: NativeLibraryRange): Pair<NativeFineSeekGesture, InlineRecordingPreviewShadow.Shuttle> {
        assertTrue(range.view.isAttachedToWindow && RecordingPlayback.canScrub(range.row))
        val count = InlineRecordingPreviewShadow.shuttles.size
        val item = library.page().items.single { it.id == range.id + ".fine-seek" }
        val model = requireNotNull(item.fineSeek)
        assertEquals("fine-seek", item.kind)
        assertTrue(model.compact)
        assertTrue(item.enabled && model.enabled)
        val gesture = requireNotNull(model.begin(1f))
        assertEquals(count + 1, InlineRecordingPreviewShadow.shuttles.size)
        val shuttle = InlineRecordingPreviewShadow.shuttles.last()
        assertEquals(range.row, shuttle.recording)
        assertTrue(RecordingPlayback.isScrubCurrent(range.row, requireNotNull(shuttle.authority)))
        return gesture to shuttle
    }

    private fun commitQuarterSecond(gesture: NativeFineSeekGesture, range: NativeLibraryRange,
                                    shuttle: InlineRecordingPreviewShadow.Shuttle): Int {
        val original = (shuttle.initialSeconds * 1000).roundToInt()
        val delta = if (original + 250 <= range.duration) .25f else -.25f
        assertTrue(gesture.commit(delta, 0f))
        val target = original + (delta * 1000).roundToInt()
        assertEquals(target, range.cursor)
        return target
    }

    private fun completeSingleSeek(media: ShadowMediaPlayer, queue: InlinePlaybackSeekQueue, millis: Int, resume: Boolean) {
        assertTrue(queue.pending)
        assertEquals(resume, queue.resume)
        assertEquals(millis, media.pendingSeek)
        val beforeCompletion = SystemClock.uptimeMillis()
        media.invokeSeekCompleteListener()
        idle()
        // A second queued seek would be issued only after this first completion.
        assertFalse(queue.pending)
        assertEquals(-1, media.pendingSeek)
        assertEquals(resume, live.playing)
        assertEquals(resume, media.isReallyPlaying)
        // The pinned ShadowMediaPlayer advances from its seek offset using uptime after start().
        val elapsed = if (resume) {
            val startedAt = ReflectionHelpers.getField<Long>(media, "startTime")
            val now = SystemClock.uptimeMillis()
            assertTrue("Playback started at $startedAt, completion at $beforeCompletion, now $now",
                startedAt in beforeCompletion..now)
            now - startedAt
        } else 0L
        assertEquals(millis.toLong() + elapsed, media.currentPositionRaw.toLong())
    }

    @Test fun firstGrainSuspendsAndReleaseSeeksOnceWithCapturedIntent() = withPlayer { _, range, media, queue ->
        val (gesture, audio) = begin(range)
        val owner = requireNotNull(audio.authority)
        val generation = live.generation
        assertTrue(owner.resumePlayback && live.playing && media.isReallyPlaying)
        assertFalse(owner.playbackSuspended)
        audio.started()
        idle()
        assertTrue(owner.playbackSuspended)
        assertFalse(live.playing || media.isReallyPlaying || queue.pending)
        val target = commitQuarterSecond(gesture, range, audio)
        val pending = if (target + 125 <= range.duration) .125f else -.125f
        assertTrue(gesture.shuttle(-.5f, pending))
        val (projected, rate) = audio.updates.last()
        assertEquals(target / 1000.0 + pending, projected, .001)
        assertEquals(-.5f, rate, 0f)
        assertEquals(target, range.cursor)
        assertEquals(-1, media.pendingSeek)
        assertTrue(gesture.finish())
        assertFalse(gesture.finish())
        audio.failedAfterStart()
        completeSingleSeek(media, queue, target, resume = true)
        assertEquals(generation, live.generation)
        assertFalse(owner.active)
        noStart()
    }

    @Test fun failureAfterSuspensionRecoversOnceWhileTheGestureIsCurrent() = withPlayer { _, range, media, queue ->
        val generation = live.generation
        val (gesture, audio) = begin(range)
        audio.started()
        idle()
        assertTrue(requireNotNull(audio.authority).playbackSuspended)
        val target = commitQuarterSecond(gesture, range, audio)
        audio.failedAfterStart()
        idle()
        audio.failedAfterStart()
        assertFalse(gesture.finish())
        completeSingleSeek(media, queue, target, resume = true)
        assertEquals(generation, live.generation)
        noStart()
    }

    @Test fun externalPauseRetiresHeldInputAndLateAudioCallbacks() = withPlayer { row, range, media, queue ->
        val (old, audio) = begin(range)
        commitQuarterSecond(old, range, audio)
        RecordingPlayback.pause(row)
        idle()
        val paused = live
        assertFalse(paused.playing || paused.wantsPlayback || media.isReallyPlaying)
        audio.started()
        audio.failedAfterStart()
        assertFalse(old.shuttle(1f, .125f))
        assertFalse(old.commit(.25f, 0f))
        assertFalse(old.finish())
        old.cancel()
        idle()
        assertEquals(paused, live)
        assertFalse(queue.pending)
        assertEquals(-1, media.pendingSeek)

        val (fresh, freshAudio) = begin(range)
        assertFalse(requireNotNull(freshAudio.authority).resumePlayback)
        freshAudio.started()
        val target = commitQuarterSecond(fresh, range, freshAudio)
        assertTrue(fresh.finish())
        completeSingleSeek(media, queue, target, resume = false)
        noStart()
    }

    @Test fun lateCallbacksCannotSuspendOrSeekTheSameFileReopenedByTheService() = withPlayer { row, range, oldMedia, queue ->
        val (old, oldAudio) = begin(range)
        val generation = live.generation
        oldAudio.started()
        idle()
        assertTrue(requireNotNull(oldAudio.authority).playbackSuspended)
        assertFalse(oldMedia.isReallyPlaying)
        val service = ReflectionHelpers.getField<RecordingPlaybackService>(RecordingPlayback, "service")
        RecordingPlayback.stop(row)
        assertTrue(RecordingPlayback.play(activity, row))
        service.onStartCommand(requireNotNull(nextIntent()), 0, 2)
        val media = prepareServicePlayer(service)
        assertNotEquals(generation, live.generation)
        assertTrue(live.matches(row))
        val (fresh, audio) = begin(range)
        oldAudio.started()
        oldAudio.failedAfterStart()
        assertFalse(old.commit(.25f, 0f))
        assertFalse(old.finish())
        old.cancel()
        idle()
        assertFalse(audio.stopped || queue.pending)
        assertTrue(RecordingPlayback.isScrubCurrent(row, requireNotNull(audio.authority)))
        assertTrue(media.isReallyPlaying)
        assertEquals(-1, media.pendingSeek)
        audio.started()
        val target = commitQuarterSecond(fresh, range, audio)
        assertTrue(fresh.finish())
        completeSingleSeek(media, queue, target, resume = true)
        noStart()
    }

    @Test fun replacedRangeCannotRetireTheNewPuckOnTheSameLiveService() = withPlayer { row, outgoing, media, queue ->
        val (old, oldAudio) = begin(outgoing)
        val generation = live.generation
        refreshCatalog(row.copy(lastSeenAtMillis = row.lastSeenAtMillis + 1))
        val incoming = requireNotNull(detail)
        assertNotSame(outgoing, incoming)
        assertFalse(outgoing.view.isAttachedToWindow)
        mount(incoming)
        val (fresh, audio) = begin(incoming)
        oldAudio.started()
        oldAudio.failedAfterStart()
        old.cancel()
        assertFalse(old.finish())
        idle()
        assertEquals(generation, live.generation)
        assertTrue(media.isReallyPlaying)
        assertTrue(RecordingPlayback.isScrubCurrent(row, requireNotNull(audio.authority)))
        assertFalse(audio.stopped || queue.pending)
        audio.started()
        val target = commitQuarterSecond(fresh, incoming, audio)
        assertTrue(fresh.finish())
        completeSingleSeek(media, queue, target, resume = true)
        noStart()
    }

    @Test fun cancellationBeforeAndAfterAudioHandoffDiscardsTheDraft() = withPlayer { _, range, media, queue ->
        for (handoff in listOf(false, true)) {
            val (gesture, audio) = begin(range)
            if (handoff) audio.started()
            commitQuarterSecond(gesture, range, audio)
            gesture.cancel()
            assertTrue(audio.stopped)
            assertEquals(live.positionMillis, range.cursor)
            audio.started()
            audio.failedAfterStart()
            assertFalse(gesture.finish())
            idle()
            assertFalse(requireNotNull(audio.authority).active)
            assertEquals(!handoff, live.playing)
            assertEquals(!handoff, media.isReallyPlaying)
            assertFalse(queue.pending)
            assertEquals(-1, media.pendingSeek)
        }
        noStart()
    }
}

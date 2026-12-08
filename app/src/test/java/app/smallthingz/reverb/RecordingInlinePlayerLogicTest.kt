package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.runCleanupReportingThrowable
import android.os.SystemClock
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@Config(shadows = [PlaybackSessionOsShadow::class])
class RecordingInlinePlayerLogicTest : InlineLibraryPlaybackFixture() {
    @Test fun rapidSeeks_waitForLatestTargetBeforeResuming() = withPlayer(10_000) { row, _, media, queue ->
        RecordingPlayback.seek(row, 9000, false)
        assertEquals(9000, media.pendingSeek)
        RecordingPlayback.seek(row, 2000, true)
        RecordingPlayback.seek(row, 3000, true)
        assertEquals(9000, media.pendingSeek)
        assertTrue(queue.resume)
        media.invokeSeekCompleteListener()
        assertEquals(3000, media.pendingSeek)
        assertTrue(queue.pending)
        assertFalse(media.isReallyPlaying)
        val beforeCompletion = SystemClock.uptimeMillis()
        media.invokeSeekCompleteListener()
        assertEquals(3000, ReflectionHelpers.getField<Int>(media, "startOffset"))
        idle()
        assertFalse(queue.pending || queue.resume)
        assertEquals(-1, media.pendingSeek)
        assertTrue(media.isReallyPlaying && live.playing)
        val resumedAt = ReflectionHelpers.getField<Long>(media, "startTime")
        val now = SystemClock.uptimeMillis()
        assertTrue(resumedAt in beforeCompletion..now)
        assertEquals(3000L + (now - resumedAt), media.currentPositionRaw.toLong())
    }

    @Test fun pauseWhileSeekPending_doesNotResumeOnCompletion() = withPlayer { row, _, media, queue ->
        RecordingPlayback.seek(row, 1000, true)
        assertTrue(queue.pending && queue.resume)
        RecordingPlayback.pause(row)
        media.invokeSeekCompleteListener()
        idle()
        assertEquals(1000, media.currentPositionRaw)
        assertFalse(queue.resume || queue.pending || media.isReallyPlaying || live.wantsPlayback)
    }

    @Test fun teardown_discardsQueuedSeekAndResume() = withPlayer { row, _, media, queue ->
        RecordingPlayback.seek(row, 1000, true)
        RecordingPlayback.seek(row, 2000, true)
        assertEquals(1000, media.pendingSeek)
        assertTrue(queue.pending && queue.resume)
        RecordingPlayback.stop(row)
        assertFalse(queue.pending || queue.resume)
        assertNull(queue.completed())
        assertNull(live.recording)
        noStart()
    }

    @Test fun trimResume_auditionsBeforeEndInsteadOfStartingAtStopBoundary() {
        val row = a.copy(durationMillis = 10_000)
        refreshCatalog(row)
        val range = open(row)
        expectStart(row)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(10_000)
        fun audition(end: Int, atStart: Boolean, expected: Int) {
            action("start", "2000")
            action("end", end.toString())
            action("apply")
            val key = if (atStart) ".start" else ".end"
            val control = library.page().items.single { it.id.endsWith(key) }
            assertTrue(checkNotNull(control.trimBoundaryProgress).applyMillis(if (atStart) 2000 else end))
            val before = InlineRecordingPreviewShadow.previews.size
            action("play")
            assertTrue(range.previewPlaying)
            assertEquals(before + 1, InlineRecordingPreviewShadow.previews.size)
            val audio = InlineRecordingPreviewShadow.previews.last()
            assertEquals(row, audio.row)
            assertEquals(expected, audio.from)
            assertEquals(end, audio.until)
            action("play")
            assertFalse(range.previewPlaying)
        }
        audition(10_000, false, 7000)
        audition(2050, false, 2000)
        audition(10_000, true, 2000)
        noStart()
    }

    @Test fun playbackCleanupFailure_isReportedWithoutEscapingCleanup() {
        val failure = IOException("close failed")
        val reports = mutableListOf<Throwable>()
        runCleanupReportingThrowable({ throw failure }) { reports.add(it) }
        assertSame(failure, reports.single())
    }

    @Test fun playbackCleanupReporterFailure_cannotEscapeCleanup() {
        val failure = IOException("close failed")
        var reports = 0
        runCleanupReportingThrowable({ throw failure }) {
            assertSame(failure, it)
            reports++
            throw IllegalStateException("report failed")
        }
        assertEquals(1, reports)
    }

    @Test fun shuttleFailure_resumesOnlyWhenItHadTakenAudiblePlaybackOwnership() {
        for (stage in listOf("active", "before first grain", "paused playback", "paused host")) {
            withPlayer { row, range, media, queue ->
                if (stage == "paused playback") RecordingPlayback.pause(row)
                idle()
                val model = checkNotNull(library.page().items.single { it.id == range.id + ".fine-seek" }.fineSeek)
                val gesture = checkNotNull(model.begin(1f))
                val audio = InlineRecordingPreviewShadow.shuttles.last()
                val authority = checkNotNull(audio.authority)
                assertEquals(stage != "paused playback", authority.resumePlayback)
                if (stage != "before first grain") audio.started()
                assertEquals(stage == "active" || stage == "paused host", authority.playbackSuspended)
                if (stage == "paused host") controller.pause()
                try {
                    audio.failedAfterStart()
                    idle()
                    assertFalse(gesture.finish())
                    assertTrue(audio.stopped)
                    if (stage == "active") {
                        assertTrue(queue.pending && queue.resume)
                        media.invokeSeekCompleteListener()
                        idle()
                        assertTrue(live.playing && media.isReallyPlaying)
                    } else {
                        assertFalse(queue.pending || queue.resume)
                        assertEquals(-1, media.pendingSeek)
                        assertEquals(stage == "before first grain", media.isReallyPlaying)
                    }
                    noStart()
                } finally { if (stage == "paused host") controller.resume() }
            }
        }
    }
}

package app.smallthingz.reverb

import android.media.MediaPlayer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.util.ReflectionHelpers

class InlineOrdinaryGestureOwnershipTest : InlineLibraryPlaybackFixture() {
    private fun assertAdmittedDown(range: NativeLibraryRange, input: NativeMotionEvents, x: Float) {
        val view = range.view
        val current = detail === range
        val canScrub = RecordingPlayback.canScrub(range.row)
        val state = "current=$current attached=${view.isAttachedToWindow} shown=${view.isShown} " +
            "windowVisibility=${view.windowVisibility} focused=${view.hasWindowFocus()} enabled=${view.isEnabled} " +
            "hostResumed=${view.hostResumed} size=${view.width}x${view.height} trimming=${range.trimming} " +
            "duration=${range.duration} matches=${live.matches(range.row)} canScrub=$canScrub " +
            "prepared=${live.prepared} playing=${live.playing} generation=${live.generation}"
        assertTrue(state, current && canScrub && view.isAttachedToWindow && view.isShown &&
            view.windowVisibility == View.VISIBLE && view.hasWindowFocus() && view.isEnabled &&
            view.hostResumed && view.width == 1000 && view.height > 0 && !range.trimming)
        assertTrue("DOWN rejected: $state", input.one(MotionEvent.ACTION_DOWN, x, 20f))
        assertTrue("DOWN did not acquire the range gesture: $state", range.gestureActive)
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun sameRevisionReopenedCannotBeResumedByAnOlderGesture() = withPlayer { row, range, media, queue ->
        val generation = live.generation
        val input = NativeMotionEvents(range.view::dispatchTouchEvent)
        // Establish that an admitted DOWN/UP on this view reaches the service and resumes.
        assertAdmittedDown(range, input, 100f)
        assertTrue(input.one(MotionEvent.ACTION_UP, 600f, 20f))
        idle()
        assertTrue("pending=${queue.pending} resume=${queue.resume} playerSeek=${media.pendingSeek}",
            queue.pending && queue.resume)
        assertEquals(1200, media.pendingSeek)
        media.invokeSeekCompleteListener()
        idle()
        assertTrue(live.playing)

        assertAdmittedDown(range, input, 300f)
        val service = ReflectionHelpers.getField<RecordingPlaybackService>(RecordingPlayback, "service")
        RecordingPlayback.stop(row)
        assertTrue(RecordingPlayback.play(activity, row))
        service.onStartCommand(checkNotNull(nextIntent()), 0, 2)
        assertTrue(live.matches(row))
        assertNotEquals(generation, live.generation)
        val deadline = HostTestDeadline(8000)
        fun player(): MediaPlayer? = ReflectionHelpers.getField(service, "player")
        while (player() == null && deadline.hasTimeLeft()) { idle(); Thread.sleep(5) }
        val reopened = Shadow.extract<ShadowMediaPlayer>(checkNotNull(player()))
        reopened.setSeekDelay(-1)
        reopened.invokePreparedListener()
        idle()
        RecordingPlayback.pause(row)
        idle()
        val paused = live
        assertTrue(paused.prepared && !paused.playing && !paused.wantsPlayback)
        assertSame(range, detail)
        input.one(MotionEvent.ACTION_UP, 900f, 20f)
        idle()
        assertEquals(paused, live)
        assertFalse(queue.pending || queue.resume || reopened.isReallyPlaying)
        assertEquals(-1, reopened.pendingSeek)
        noStart()
    }

    @Test fun anotherRecordingCannotReceiveTheOldRowsSeekOrResume() {
        val range = open(a)
        val input = NativeMotionEvents(range.view::dispatchTouchEvent)
        expectStart(a)
        val owner = RecordingPlaybackService()
        RecordingPlayback.attach(owner)
        try {
            val first = retained(a, 250, generation = 14)
            RecordingPlayback.publish(owner, first)
            assertTrue(RecordingPlayback.canScrub(a))
            assertAdmittedDown(range, input, 200f)
            // Preserve the numeric generation and intent revision, change only the recording.
            val other = first.copy(recording = b, positionMillis = 500)
            RecordingPlayback.publish(owner, other)
            input.one(MotionEvent.ACTION_UP, 900f, 20f)
            assertFalse(range.touchedPosition)
            assertEquals(other, live)
            noStart()
        } finally {
            RecordingPlayback.detach(owner)
        }
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun detachedOrNeverStartedGestureHasNoPlaybackAuthority() = withPlayer { row, range, media, queue ->
        RecordingPlayback.pause(row)
        idle()
        val paused = live
        val input = NativeMotionEvents(range.view::dispatchTouchEvent)
        assertTrue(RecordingPlayback.canScrub(row))
        assertTrue(range.view.isAttachedToWindow)
        input.one(MotionEvent.ACTION_UP, 700f, 20f)
        assertFalse(range.touchedPosition)
        assertAdmittedDown(range, input, 400f)
        reattach(range)
        input.one(MotionEvent.ACTION_UP, 900f, 20f)
        assertFalse(range.touchedPosition)

        assertAdmittedDown(range, input, 400f)
        (range.view.parent as ViewGroup).removeView(range.view)
        assertFalse(range.view.isAttachedToWindow)
        input.one(MotionEvent.ACTION_UP, 900f, 20f)
        // A retained reference to this measured view cannot begin another service gesture.
        input.one(MotionEvent.ACTION_DOWN, 300f, 20f)
        input.one(MotionEvent.ACTION_UP, 800f, 20f)
        assertFalse(range.touchedPosition)
        input.one(MotionEvent.ACTION_DOWN, 300f, 20f)
        mount(range)
        assertTrue(range.view.isAttachedToWindow)
        input.one(MotionEvent.ACTION_UP, 800f, 20f)
        assertFalse(range.touchedPosition)

        // Android can deliver the final UP for a different pointer after the first finger lifts.
        val first = Contact(7, 120f, 20f)
        val second = Contact(11, 950f, 20f)
        assertAdmittedDown(range, input, first.x)
        input.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), first, second)
        input.event(MotionEvent.ACTION_POINTER_UP, first, second)
        input.event(MotionEvent.ACTION_UP, second)
        idle()
        assertFalse(range.touchedPosition)
        assertEquals(paused, live)
        assertFalse(queue.pending || queue.resume || media.isReallyPlaying)
        assertEquals(-1, media.pendingSeek)

        fun assertStaleReleaseAfter(interrupt: () -> Unit) {
            assertAdmittedDown(range, input, first.x)
            interrupt()
            assertTrue(range.view.isAttachedToWindow && range.view.isShown && range.view.isEnabled)
            input.event(MotionEvent.ACTION_UP, first.copy(x = 900f))
            idle()
            assertFalse(range.touchedPosition)
            assertEquals(paused, live)
            assertFalse(queue.pending || queue.resume || media.isReallyPlaying)
            assertEquals(-1, media.pendingSeek)
        }
        for (target in listOf(range.view, range.view.parent as ViewGroup)) {
            assertStaleReleaseAfter {
                target.visibility = View.INVISIBLE
                assertTrue(range.view.isAttachedToWindow)
                assertFalse(range.view.isShown)
                target.visibility = View.VISIBLE
            }
        }
        assertStaleReleaseAfter {
            range.view.isEnabled = false
            assertFalse(range.view.isEnabled)
            range.view.isEnabled = true
        }

        // A fresh single-finger sequence on the same reattached view owns one paused seek.
        assertAdmittedDown(range, input, first.x)
        assertTrue(input.event(MotionEvent.ACTION_UP, first.copy(x = 750f)))
        idle()
        assertTrue(range.touchedPosition)
        assertEquals(paused.generation, live.generation)
        assertTrue(queue.pending)
        assertFalse(queue.resume || live.wantsPlayback)
        assertEquals(1500, media.pendingSeek)
        media.invokeSeekCompleteListener()
        idle()
        assertFalse(queue.pending || live.playing || media.isReallyPlaying)
        assertEquals(1500, media.currentPositionRaw)
        noStart()
    }
}

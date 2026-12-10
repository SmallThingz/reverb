package app.smallthingz.reverb.nativeui

import android.view.MotionEvent
import android.view.ViewGroup
import app.smallthingz.reverb.Contact
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.InlineTrimWriterShadow
import app.smallthingz.reverb.NativeLibraryRange
import app.smallthingz.reverb.NativeMotionEvents
import app.smallthingz.reverb.PlaybackSessionOsShadow
import app.smallthingz.reverb.RecordingPlayback
import app.smallthingz.reverb.RecordingScrubAuthority
import app.smallthingz.reverb.RecordingScrubQuietHandle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

class InlineWaveformPointerOwnerTest : InlineLibraryPlaybackFixture() {
    private val down = MotionEvent.ACTION_DOWN
    private val move = MotionEvent.ACTION_MOVE
    private val up = MotionEvent.ACTION_UP
    private val contact = Contact(7, 120f, 20f)

    private fun retainedRange(): NativeLibraryRange {
        val range = open(a)
        expectStart(a)
        publish(retained(a, 250))
        assertTrue(RecordingPlayback.canScrub(a))
        return range
    }

    private fun input(range: NativeLibraryRange) = NativeMotionEvents(range.view::dispatchTouchEvent)

    @Test fun immediateDownConsumesThenNormalReleaseCommitsExactlyOnce() {
        val range = retainedRange()
        val stream = input(range)
        assertTrue(stream.event(down, contact))
        assertEquals(240, range.cursor)
        assertTrue(stream.event(move, contact.copy(x = 720f)))
        assertEquals(1440, range.cursor)
        assertEquals(250, live.positionMillis)
        val revision = live.transportIntentRevision
        stream.event(up, contact.copy(x = 720f))
        assertEquals(1440, live.positionMillis)
        stream.event(MotionEvent.ACTION_CANCEL, contact)
        stream.event(up, contact)
        assertEquals(revision + 1, live.transportIntentRevision)
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun consumedReleaseRevokesResumeButDoesNotDropTerminalSeek() = withPlayer { _, range, media, seeks ->
        val stream = input(range)
        assertTrue(stream.event(down, contact))
        assertTrue(stream.event(move, contact.copy(x = 720f)))
        stream.event(up, contact.copy(x = 950f), flags = MotionEvent.FLAG_CANCELED)
        idle()
        assertTrue(seeks.pending)
        assertFalse(seeks.resume)
        assertEquals(1440, media.pendingSeek)
        media.invokeSeekCompleteListener()
        idle()
        assertEquals(1440, media.currentPositionRaw)
        assertFalse(seeks.pending || live.playing || media.isReallyPlaying)
    }

    @Test fun replacingSourceCancelsOldOwnerBeforeInstallingNewActions() {
        val original = retainedRange()
        val old = input(original)
        assertTrue(old.event(down, contact))
        val revision = a.copy(lastSeenAtMillis = a.lastSeenAtMillis + 1)
        refreshCatalog(revision)
        val replacement = checkNotNull(detail)
        assertNotSame(original, replacement)
        mount(replacement)
        old.event(up, contact.copy(x = 900f))
        assertEquals(250, live.positionMillis)
        assertFalse(replacement.touchedPosition)
        val fresh = input(replacement)
        assertTrue(fresh.event(down, contact))
        assertTrue(fresh.event(up, contact.copy(x = 600f)))
        assertEquals(1200, live.positionMillis)
    }

    @Test fun sameKeyRefreshKeepsSourceHandlerButReadsLiveSaving() {
        val range = retainedRange()
        val stream = input(range)
        val calls = mutableListOf<String>()
        fun bind(name: String, saving: Boolean) {
            range.view.bindWaveformInput(false, { _, _ -> calls += "$name down"; !saving },
                { calls += "$name move" }, { _, resume -> calls += "$name finish $resume" })
        }
        bind("first", false)
        assertTrue(stream.event(down, contact))
        bind("latest", true)
        assertTrue(stream.event(move, contact.copy(x = 440f)))
        assertTrue(stream.event(up, contact))
        assertFalse(stream.event(down, contact))
        assertEquals(listOf("first down", "first move", "first finish true", "latest down"), calls)
    }

    @Test fun rejectedSavingDownWaitsForAllUpWithoutConsuming() {
        val range = retainedRange()
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        action("save")
        assertNotNull(InlineTrimWriterShadow.pending)
        val stream = input(range)
        assertFalse(stream.event(down, contact))
        InlineTrimWriterShadow.complete()
        idle()
        frame()
        assertSame(range, detail)
        assertFalse(range.trimming)
        publish(retained(a, 250))
        stream.event(move, contact.copy(x = 700f))
        stream.event(up, contact)
        assertEquals(250, live.positionMillis)
        assertTrue(stream.event(down, contact))
        assertTrue(stream.event(up, contact))
        assertEquals(240, live.positionMillis)
    }

    @Test fun disappearingPointerAndExplicitDetachEachFinishOnlyTheirOwnedGesture() {
        val range = retainedRange()
        val stream = input(range)
        val retired = mutableListOf<String>()
        fun observe(label: String) {
            val authority = ReflectionHelpers.getField<RecordingScrubAuthority>(range, "ordinaryGesture")
            assertTrue(authority.attach(object : RecordingScrubQuietHandle {
                override fun retire() { retired += "$label retire" }
                override fun requestQuiet() { retired += "$label quiet" }
            }))
        }
        assertTrue(stream.event(down, contact))
        observe("missing")
        stream.event(move, contact.copy(id = 9, x = 900f))
        stream.event(up, contact)
        assertEquals(250, live.positionMillis)
        assertFalse(range.touchedPosition)
        assertTrue(stream.event(down, contact))
        observe("detach")
        (range.view.parent as ViewGroup).removeView(range.view)
        stream.event(MotionEvent.ACTION_CANCEL, contact)
        mount(range)
        stream.event(up, contact)
        assertEquals(250, live.positionMillis)
        assertFalse(range.touchedPosition)
        assertEquals(listOf("missing retire", "missing quiet", "detach retire", "detach quiet"), retired)
    }

    @Test fun detachedHandlerIsRecreatedFromTheLatestBinding() {
        val range = retainedRange()
        val stream = input(range)
        assertTrue(stream.event(down, contact))
        val latest = mutableListOf<String>()
        range.view.bindWaveformInput(false, { _, _ -> latest += "down"; true },
            { latest += "move" }, { _, resume -> latest += "finish $resume" })
        reattach(range)
        stream.event(up, contact)
        assertTrue(latest.isEmpty())
        assertEquals(250, live.positionMillis)
        assertTrue(stream.event(down, contact))
        stream.event(up, contact)
        assertEquals(listOf("down", "finish true"), latest)
    }

    @Test fun secondaryMouseDownIsAdmittedWithoutPrimaryButtonRestriction() {
        val stream = input(retainedRange())
        val mouse = contact.copy(x = 360f)
        assertTrue(stream.event(down, mouse, mouse = true, buttons = MotionEvent.BUTTON_SECONDARY))
        stream.event(up, mouse, mouse = true)
        assertEquals(720, live.positionMillis)
    }

    @Test fun retainedReadinessAdmitsDownWithoutChangingPreparedPointerIdentity() {
        val range = retainedRange()
        assertFalse(live.prepared)
        val stream = input(range)
        assertTrue(stream.event(down, contact))
        frame()
        assertSame(range, detail)
        assertTrue(stream.event(move, contact.copy(x = 440f)))
        assertEquals(880, range.cursor)
        stream.event(up, contact.copy(x = 440f))
        assertEquals(880, live.positionMillis)
        assertFalse(live.prepared || live.playing)
    }

    @Config(shadows = [PlaybackSessionOsShadow::class])
    @Test fun preparedToRetainedIdleCancelsHeldPointerBeforeNewRetainedGesture() = withPlayer { row, range, _, queue ->
        val stream = input(range)
        assertTrue(live.prepared)
        assertTrue(stream.event(down, contact))
        RecordingPlayback.stop(row)
        publish(retained(row, 250))
        stream.event(move, contact.copy(x = 440f))
        stream.event(up, contact)
        assertEquals(250, live.positionMillis)
        assertFalse(queue.pending || queue.resume)
        assertTrue(stream.event(down, contact))
        stream.event(up, contact)
        assertEquals(240, live.positionMillis)
        assertFalse(live.playing || live.prepared)
    }
}

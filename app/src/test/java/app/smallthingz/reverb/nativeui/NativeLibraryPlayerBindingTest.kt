package app.smallthingz.reverb.nativeui

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.InlineTrimWriterShadow
import app.smallthingz.reverb.InlineTrimUiCallbackGate
import app.smallthingz.reverb.NativeInlineTrimSave
import app.smallthingz.reverb.NativeLibraryRangeSlots
import app.smallthingz.reverb.PlaybackSessionOsShadow
import app.smallthingz.reverb.RecordingPlayback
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
        val receipt = checkNotNull(InlineTrimWriterShadow.pending)
        val trim = ReflectionHelpers.getField<NativeInlineTrimSave>(library, "trimSave")
        val receiver = checkNotNull(trim.active)
        val callbacks = ReflectionHelpers.getField<InlineTrimUiCallbackGate>(receiver, "uiCallbacks")
        parent.removeView(range.view)
        assertSame(receipt, InlineTrimWriterShadow.pending)
        assertSame(receiver, trim.active)
        assertFalse(ReflectionHelpers.getField<Boolean>(callbacks, "visible"))
        mount(range)
        assertTrue(ReflectionHelpers.getField<Boolean>(callbacks, "visible"))
        assertSame(range, detail)
        assertTrue("The saved row must be attached and shown", range.view.isAttachedToWindow && range.view.isShown)
        assertEquals("Window visibility at trim completion", View.VISIBLE, range.view.windowVisibility)
        InlineTrimWriterShadow.complete()
        idle()
        assertNull(InlineTrimWriterShadow.pending)
        assertNull(trim.active)
        assertFalse(range.trimming)
        assertSame(range, detail)
        assertEquals("trim.wav", library.page().items.single { it.id == "library.notice" }.label)
        noStart()
    }

    @Test
    @Config(shadows = [PlaybackSessionOsShadow::class])
    fun recycledController_doesNotReplayConsumedExpansionOnAttachment() = withPlayer { row, first, media, _ ->
        val generation = live.generation
        val occupiedSlot = library.page().items.single { it.kind == "library-range" }.id
        val secondParent = FrameLayout(activity)
        (first.view.parent as ViewGroup).addView(secondParent)
        NativeLibraryRangeSlots.mount(secondParent, occupiedSlot, 0, 0, 600, 64)
        assertSame(secondParent, first.view.parent)
        noStart()

        // A catalog revision replaces the physical view while the same row remains expanded.
        refreshCatalog(row.copy(lastSeenAtMillis = row.lastSeenAtMillis + 1))
        val replacement = checkNotNull(detail)
        assertNotSame(first, replacement)
        assertNull(first.view.parent)
        NativeLibraryRangeSlots.mount(secondParent, occupiedSlot, 0, 0, 600, 64)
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

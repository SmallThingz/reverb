package app.smallthingz.reverb.nativeui

import android.content.Context
import android.view.Choreographer
import android.view.ViewGroup
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.InlineTrimWriterShadow
import app.smallthingz.reverb.NativeInlineTrimSave
import app.smallthingz.reverb.NativeLibraryDetail
import app.smallthingz.reverb.NativeLibraryRange
import app.smallthingz.reverb.NativeLibraryWaveformMotion
import app.smallthingz.reverb.RecordingEntity
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.util.ReflectionHelpers

class NativeLibraryPlayerLeaseTest : InlineLibraryPlaybackFixture() {
    @Test fun retainedLoadingLeaseStopsFramesOnDetachAndScreenInactivity() {
        // Park the decoder at the IO boundary. The physical view uses its normal display clock.
        val reads = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { reads.addLast(block) }
        }
        val factory: (Context, RecordingEntity, String, CoroutineScope, () -> Unit, (Throwable) -> Unit) -> NativeLibraryDetail =
            { context, row, id, scope, changed, failed -> NativeLibraryRange(context, row, id, scope, changed, failed, io) }
        ReflectionHelpers.setField(library, "openDetail", factory)
        library.action(rowId(a), "")
        val range = checkNotNull(detail)
        try {
            assertFalse(range.view.isAttachedToWindow)
            assertTrue(range.loadingWaveform && reads.isNotEmpty())
            val motion = ReflectionHelpers.getField<NativeLibraryWaveformMotion>(range.view, "waveformMotion")
            fun pending() = ReflectionHelpers.getField<Choreographer.FrameCallback?>(motion, "pending")
            assertFalse(motion.framePending)
            mount(range)
            expectStart(a)
            assertTrue(motion.framePending)
            action("trim")
            InlineRecordingPreviewShadow.preparations.single().ready(range.duration)
            action("save")
            val accepted = checkNotNull(InlineTrimWriterShadow.held)
            val trim = ReflectionHelpers.getField<NativeInlineTrimSave>(library, "trimSave")
            val receiver = checkNotNull(trim.active)
            val queued = checkNotNull(pending())
            (range.view.parent as ViewGroup).removeView(range.view)
            assertFalse(motion.framePending)
            queued.doFrame(1_000_000_000L)
            assertFalse(motion.framePending)
            assertSame(range, detail)
            assertSame(accepted, InlineTrimWriterShadow.held)
            assertSame(receiver, trim.active)
            mount(range)
            assertTrue(motion.framePending)
            assertNotSame(queued, pending())
            assertSame(range, detail)
            assertSame(receiver, trim.active)
            accepted.succeed()
            idle()
            assertFalse(range.trimming)
            assertNull(InlineTrimWriterShadow.held)
            assertNull(trim.active)
            assertSame(range, detail)
            controller.pause()
            assertFalse(motion.framePending)
            controller.resume()
            assertTrue(motion.framePending)
            val last = checkNotNull(pending())
            action("collapse")
            assertNull(detail)
            assertNull(range.view.parent)
            assertFalse(motion.framePending)
            last.doFrame(2_000_000_000L)
            assertFalse(motion.framePending)
            noStart()
        } finally {
            library.close()
            while (reads.isNotEmpty()) reads.removeFirst().run()
            idle()
        }
    }
}

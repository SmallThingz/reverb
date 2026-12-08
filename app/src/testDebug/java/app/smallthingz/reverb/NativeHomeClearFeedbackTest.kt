package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.FeedbackTone

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HomeClearServiceShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
class NativeHomeClearFeedbackTest : HomeRecorderFixture() {
    private fun ReverbService.clear(id: Long, phase: BufferClearPhase) {
        ReflectionHelpers.setField(this, "bufferClearStatus", BufferClearStatus(id, ReverbService.BufferSlot.ONE_SHOT, phase))
    }
    private fun ReverbService.report(message: String) {
        ReflectionHelpers.getField<RecorderErrorState>(this, "recorderErrors").report(message)
    }

    @Test fun failureWhileUnboundIsShownOnceOnResumeAndRetiredStateCannotConsumeIt() {
        val recorder = recorder()
        recorder.clear(7, BufferClearPhase.RUNNING)
        connect(recorder)
        val stale = Shadow.extract<HomeClearServiceShadow>(recorder).reads.single()
        val activePage = screen.page()
        val progressSheet = requireNotNull(activePage.sheet)
        assertEquals(7L, requireNotNull(progressSheet.clearProgress).operationId)
        val cancel = progressSheet.actions.single()
        assertEquals("clear.cancel.7", cancel.id)
        assertTrue(cancel.enabled)
        assertFalse(activePage.items.any { it.id == "clear.cancel.7" || it.id == "home.status" })
        screen.stop()
        assertTrue(activity.connections.isEmpty())
        assertEquals(BufferClearPhase.RUNNING, recorder.currentBufferClearStatus()?.phase)
        recorder.clear(7, BufferClearPhase.FAILED)
        recorder.report("Clear failed while Home was unbound")

        controller.pause()
        connect(recorder)
        stale.state(99, true, ReverbService.BufferSlot.LOOPING, 5f, 10, 5f, 10,
            true, false, true, RetentionMode.TIME, false)
        poll()
        assertNull(screen.page().sheet)
        assertTrue(screen.page().items.single { it.id == "home.select.one" }.checked)
        controller.resume()
        // Leave the new recorder-state read outstanding, as during storage initialization.
        poll()
        val sheet = requireNotNull(screen.page().sheet)
        assertEquals("Clear failed while Home was unbound", sheet.message)
        assertNull(sheet.clearProgress)
        assertFalse(sheet.actions.any { it.id == "clear.cancel.7" })
        screen.action(sheet.dismissId, "")
        poll()
        assertNull(screen.page().sheet)
        assertNull(recorder.consumePendingError())
    }

    @Test fun firstBindDrainsAnUnobservedFailureAndLaterOrdinaryServiceErrors() {
        val recorder = recorder()
        recorder.clear(5, BufferClearPhase.FAILED)
        recorder.report("Unobserved clear failure")
        connect(recorder)
        val sheet = requireNotNull(screen.page().sheet)
        assertEquals("Unobserved clear failure", sheet.message)
        screen.action(sheet.dismissId, "")
        poll()
        assertNull(screen.page().sheet)
        recorder.report("Recorder storage unavailable")
        poll()
        assertEquals("Recorder storage unavailable", screen.page().sheet?.message)
    }

    @Test fun onlyMatchingCancellationPostsOnceIncludingAcrossRebindToTheSameService() {
        val original = recorder()
        original.clear(10, BufferClearPhase.CANCELLING)
        connect(original)
        screen.stop()
        original.clear(10, BufferClearPhase.CANCELLED)
        connect(original)
        poll()
        val feedback = newEvents.single()
        assertEquals(activity.getString(R.string.clear_buffer_cancelled), feedback.message)
        assertEquals(FeedbackTone.INFO, feedback.tone)
        assertNull(screen.page().sheet)

        original.clear(11, BufferClearPhase.RUNNING)
        poll()
        screen.stop()
        val replacement = recorder()
        replacement.clear(11, BufferClearPhase.CANCELLED)
        connect(replacement)
        replacement.clear(12, BufferClearPhase.RUNNING)
        poll()
        replacement.clear(13, BufferClearPhase.CANCELLED)
        poll()
        assertEquals(listOf(feedback), newEvents)
    }
}

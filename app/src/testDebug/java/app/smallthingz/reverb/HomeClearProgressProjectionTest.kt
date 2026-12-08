package app.smallthingz.reverb

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en", application = Application::class)
class HomeClearProgressProjectionTest {
    @Test fun unknownZeroAndChunkProgressPublishDifferentIndicatorStates() {
        val app = RuntimeEnvironment.getApplication()
        val owner = Any()
        val status = BufferClearStatus(41L, ReverbService.BufferSlot.ONE_SHOT, BufferClearPhase.STARTING)
        fun sheet(value: BufferClearStatus) = requireNotNull(value.toHomeClearProgress(app, owner))
        val unknown = sheet(status)
        val payload = requireNotNull(unknown.clearProgress)
        assertSame(owner, payload.owner)
        assertEquals(41L, payload.operationId)
        assertNull(payload.fraction)
        assertEquals(app.getString(R.string.in_progress), payload.stateDescription)
        assertEquals(app.getString(R.string.clear_one_shot_progress_title), unknown.title)
        assertEquals(app.getString(R.string.clear_buffer_cancel_note), payload.note)
        val preparing = app.getString(R.string.clear_buffer_progress_starting)
        assertEquals(preparing, unknown.message)
        assertFalse(unknown.admits(unknown.dismissId))

        for ((remaining, percent) in listOf(4 to 0, 1 to 75, 0 to 100)) {
            val next = sheet(status.copy(totalChunks = 4, remainingChunks = remaining, phase = BufferClearPhase.RUNNING))
            val progress = requireNotNull(next.clearProgress)
            assertSame(owner, progress.owner)
            assertEquals(percent / 100f, requireNotNull(progress.fraction), 0f)
            assertEquals(app.getString(R.string.template_percent, percent), progress.stateDescription)
            assertEquals(preparing, next.message)
            assertEquals("clear.cancel.41", next.actions.single().id)
            assertEquals(app.getString(R.string.cancel), next.actions.single().label)
            assertTrue(next.actions.single().enabled)
        }
    }

    @Test fun byteDetailTruncatesButAccessibilityRoundsAndCancelKeepsItsIdentity() {
        val app = RuntimeEnvironment.getApplication()
        val owner = Any()
        // 12.6% by bytes versus 75% by chunks. Detail also displays the unmodified byte count in MiB.
        val mib = 1_048_576L
        val status = BufferClearStatus(19L, ReverbService.BufferSlot.LOOPING, BufferClearPhase.CANCELLING,
            totalBytes = 1000 * mib, remainingBytes = 874 * mib, totalChunks = 4, remainingChunks = 1)
        val sheet = requireNotNull(status.toHomeClearProgress(app, owner))
        val progress = requireNotNull(sheet.clearProgress)
        assertEquals(.126f, requireNotNull(progress.fraction), 0f)
        assertEquals(app.getString(R.string.clear_buffer_progress_detail, 12, "874.0 MiB"), sheet.message)
        assertEquals(app.getString(R.string.template_percent, 13), progress.stateDescription)
        assertEquals(app.getString(R.string.clear_loop_progress_title), sheet.title)
        assertEquals("clear.cancel.19", sheet.actions.single().id)
        assertEquals(app.getString(R.string.clear_buffer_cancelling), sheet.actions.single().label)
        assertFalse(sheet.admits("clear.cancel.19"))
    }

    @Test fun terminalSnapshotsCannotPublishAProgressSheetForAnotherOperation() {
        val app = RuntimeEnvironment.getApplication()
        val owner = Any()
        val active = BufferClearStatus(32L, ReverbService.BufferSlot.LOOPING, BufferClearPhase.RUNNING)
        for (terminal in listOf(BufferClearPhase.CANCELLED, BufferClearPhase.COMPLETED, BufferClearPhase.FAILED)) {
            assertNull(active.copy(operationId = 31L, phase = terminal).toHomeClearProgress(app, owner))
            assertNull(active.copy(phase = terminal).toHomeClearProgress(app, owner))
        }
        val live = requireNotNull(active.toHomeClearProgress(app, owner))
        assertSame(owner, requireNotNull(live.clearProgress).owner)
        assertFalse(live.admits("clear.cancel.31"))
        assertTrue(live.admits("clear.cancel.32"))
    }
}

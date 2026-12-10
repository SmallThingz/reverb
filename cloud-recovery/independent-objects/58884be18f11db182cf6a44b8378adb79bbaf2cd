package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Drive MainActivity's registered callback. Only the platform clock and trim-copy writer are held. */
class InlinePlaybackBackOwnerTest : InlineLibraryPlaybackFixture() {
    @Test fun currentRowBack_settlesBeforeCollapsing() {
        val original = open(a)
        expectStart(a)
        gesture(.4f)
        press()
        val clock = backAnimator()
        assertEquals(132L, clock.duration)
        clock.pause()
        clock.currentPlayTime = 131
        assertSame(original, detail)
        clock.end()
        assertNull(detail)
        frame()
        assertEquals("library", activity.nativeScreenRoute())
        noStart()
    }

    @Test fun replacementDuringSettle_oldBackCannotCollapseFreshPlayback() {
        open(a)
        expectStart(a)
        gesture(0f)
        press()
        val outgoing = backAnimator()
        outgoing.pause()
        val incoming = open(b)
        expectStart(b)
        outgoing.end()
        assertSame(incoming, detail)
        pressAttachedDetailBack()
        assertNull(detail)
        noStart()
    }

    @Test fun sameRecordingReopenedDuringSettle_cannotLendItsOwnerToOldBack() {
        fun slotId(owner: NativeLibraryRange): String {
            val window = checkNotNull(library.page().libraryWindow)
            return window.slots[window.itemRows.getValue(owner.id)].id
        }
        val slot = rowId(a)
        val original = open(a)
        assertEquals(slot, slotId(original))
        expectStart(a)
        gesture(.5f)
        press()
        val outgoing = backAnimator()
        outgoing.pause()
        open(b)
        expectStart(b)
        val reopened = open(a)
        expectStart(a)
        assertEquals(slot, slotId(reopened))
        assertEquals(original.row, reopened.row)
        assertNotEquals(original.id, reopened.id)
        assertNotSame(original, reopened)
        outgoing.end()
        assertSame(reopened, detail)
        pressAttachedDetailBack()
        assertNull(detail)
        noStart()
    }

    @Test fun retiredTrimBack_cannotExitTrimInRetainedReopenedRow() {
        val original = open(a)
        expectStart(a)
        action("trim")
        assertTrue(original.trimming)
        gesture(.5f)
        press()
        val outgoing = backAnimator()
        outgoing.pause()
        // Another input (e.g. an admitted notification) replaces the row during settlement.
        library.openSavedRecording(RecordingPlaybackRequest("replace", b.id, b.storageType, b.fileIdentity)) {}
        idle()
        expectStart(b)
        val reopened = open(a)
        expectStart(a)
        action("trim")
        outgoing.end()
        assertNotSame(original, reopened)
        assertSame(reopened, detail)
        assertTrue(reopened.trimming)
        pressAttachedDetailBack()
        assertSame(reopened, detail)
        assertFalse(reopened.trimming)
        noStart()
    }

    @Test fun collapseBeforeRecomposition_rejectsAlreadyCapturedTerminal() {
        open(a)
        expectStart(a)
        gesture(.5f)
        val id = actionId("collapse")
        library.action(id, "") // The Activity still has the outgoing presented page.
        assertNull(detail)
        press()
        frame()
        assertEquals("library", activity.nativeScreenRoute())
        assertTrue(library.previewsRouteBack)
        noStart()
    }

    @Test fun acceptedTrimSaveDuringSettle_remainsLockedAtTerminal() {
        val original = open(a)
        expectStart(a)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        gesture(.5f)
        press()
        val clock = backAnimator()
        clock.pause()
        action("save")
        assertNotNull(InlineTrimWriterShadow.pending)
        clock.end()
        assertSame(original, detail)
        assertTrue(original.trimming)
        assertFalse(library.previewsRouteBack)
        assertNull(library.currentDetailBack())
        assertFalse(library.page().items.single { it.id.endsWith(".save") }.enabled)
        InlineTrimWriterShadow.complete()
        idle()
        assertSame(original, detail)
        assertFalse(original.trimming)
        noStart()
    }

    @Test fun cancelledContinuation_cannotApplyBackToReplacement() {
        open(a)
        expectStart(a)
        gesture(.5f)
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        val rollback = backAnimator()
        assertEquals(160L, rollback.duration)
        rollback.pause()
        val incoming = open(b)
        expectStart(b)
        rollback.end()
        frame()
        assertSame(incoming, detail)
        assertEquals("library", activity.nativeScreenRoute())
        noStart()
    }
}

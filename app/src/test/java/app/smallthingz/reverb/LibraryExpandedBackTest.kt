package app.smallthingz.reverb

import android.os.Looper
import android.view.ViewGroup
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

class LibraryExpandedBackTest : InlineLibraryPlaybackFixture() {
    private fun player(row: RecordingEntity = a): NativeLibraryRange =
        open(row).also { expectStart(row) }

    private fun detach(range: NativeLibraryRange) {
        (range.view.parent as ViewGroup).removeView(range.view)
        assertFalse(range.view.isAttachedToWindow)
        assertSame(range, detail)
    }

    private fun assertCollapsed() {
        assertNull(detail)
        assertEquals("library", activity.nativeScreenRoute())
    }

    private fun nextBackClosesLibrary() {
        frame()
        press()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("home", activity.nativeScreenRoute())
    }

    @Test fun currentVisiblePlayer_keepsChildPriorityAndNextBackClosesLibrary() {
        val range = player()
        press()
        assertNull(range.view.parent)
        assertCollapsed()
        nextBackClosesLibrary()
    }

    @Test fun scrollDisposesExpandedRow_fallbackCollapsesOwnerBeforeLibraryBack() {
        val range = player()
        detach(range)
        assertTrue(activity.onBackPressedDispatcher.hasEnabledCallbacks())
        press()
        assertCollapsed()
        nextBackClosesLibrary()
    }

    @Test fun visibleTrim_keepsChildActionThenOffscreenFallbackRetiresExpansion() {
        val range = player()
        action("trim")
        press()
        assertSame(range, detail)
        assertFalse(range.trimming)
        detach(range)
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_restoresChildPriorityWithoutReregisteringFallback() {
        val range = player()
        detach(range)
        mount(range)
        action("trim")
        press()
        assertSame(range, detail)
        assertFalse(range.trimming)
        press()
        assertCollapsed()
        noStart()
    }

    @Test fun aToBToA_staleRowDisposalCannotRetireReopenedOwnerOrItsFallback() {
        val first = player()
        val firstClaim = checkNotNull(library.currentDetailBack())
        val second = player(b)
        val secondClaim = checkNotNull(library.currentDetailBack())
        val reopened = player()
        action("trim")
        assertNotSame(first, reopened)
        for ((range, claim) in listOf(first to firstClaim, second to secondClaim)) {
            library.commitDetailBack(claim)
            library.cancelDetailBack(claim)
            range.close()
        }
        assertSame(reopened, detail)
        assertTrue(reopened.trimming)
        press()
        assertFalse(reopened.trimming)
        assertSame(reopened, detail)
        detach(reopened)
        press()
        assertCollapsed()
    }

    @Test fun committedTrimAfterRowDisposal_blocksBackUntilLiveReservationFinishes() {
        val range = player()
        action("trim")
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            detach(range)
            press()
            assertTrue(range.trimming)
            assertSame(range, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { recordingMutations.finish(save) }
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_localSavingResetCannotBypassPendingTrimReservation() {
        val original = player()
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(2000)
        action("save")
        val write = checkNotNull(InlineTrimWriterShadow.held)
        val local = ReflectionHelpers.getField<NativeInlineTrimSave>(library, "trimSave")
        assertNotNull(local.active)
        refreshCatalog(b)
        assertNull(original.view.parent)
        assertNull(local.active)
        refreshCatalog(a)
        val reopened = player()
        assertNotSame(original, reopened)
        write.acquireReservation()
        try {
            reattach(reopened)
            assertFalse(reopened.trimming)
            assertNull(local.active)
            press()
            assertSame(reopened, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { write.releaseReservation() }
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_predictiveCommitRechecksPendingReservationAtSettlement() {
        val range = player()
        reattach(range)
        gesture(.4f)
        press()
        val settle = backAnimator()
        settle.pause()
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            settle.end()
            assertSame(range, detail)
            assertEquals("library", activity.nativeScreenRoute())
        } finally { recordingMutations.finish(save) }
        press()
        assertCollapsed()
    }

    @Test fun reattachedRow_oldPredictiveCommitCannotCollapseReopenedOwnerAfterSaveFinishes() {
        val old = player()
        reattach(old)
        gesture(.5f)
        press()
        val settle = backAnimator()
        settle.pause()
        val save = checkNotNull(recordingMutations.tryBegin(a.id))
        try {
            player(b)
        } finally { recordingMutations.finish(save) }
        val reopened = player()
        assertNotSame(old, reopened)
        settle.end()
        assertSame(reopened, detail)
        press()
        assertCollapsed()
    }

    @Test fun unrelatedReservation_preservesVisibleTrimThenPlayerBack() {
        val range = player()
        action("trim")
        val save = checkNotNull(recordingMutations.tryBegin(b.id))
        try {
            press()
            assertSame(range, detail)
            assertFalse(range.trimming)
            press()
            assertCollapsed()
        } finally { recordingMutations.finish(save) }
    }

    @Test fun staleEnabledFallback_rechecksHiddenSelectionAndExactOwnerBeforeCollapsing() {
        val first = player()
        val hidden = checkNotNull(library.currentDetailBack())
        controller.pause()
        try {
            library.commitDetailBack(hidden)
            assertSame(first, detail)
            assertNull(library.currentDetailBack())
        } finally { controller.resume() }
        val beforeSelection = checkNotNull(library.currentDetailBack())
        library.action(rowId(b), "select")
        assertNull(detail)
        assertTrue(library.page().items.any { it.id == "library.selection.clear" })
        assertNull(library.currentDetailBack())
        library.commitDetailBack(beforeSelection)
        assertTrue(library.page().items.any { it.id == "library.selection.clear" })
        library.action("library.selection.clear", "")
        val reopened = player()
        library.commitDetailBack(beforeSelection)
        library.commitDetailBack(hidden)
        assertSame(reopened, detail)
        assertEquals("library", activity.nativeScreenRoute())
    }
}

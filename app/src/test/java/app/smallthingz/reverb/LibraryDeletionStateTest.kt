package app.smallthingz.reverb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryDeletionStateTest {
    @Test fun promptAndCheckBlockNewRequestsNotAnAlreadyOwnedWindow() {
        val state = LibraryDeletionState()
        assertTrue(state.acceptsRequest(false, false))
        val window = state.extendUndoWindow()!!
        assertFalse(state.acceptsRequest(true, false))
        assertFalse(state.acceptsRequest(false, true))
        assertFalse(state.undo(window, checking = true, left = true))
        assertFalse(state.undo(window + (1L shl 32)))
        assertTrue(state.undo(window, checking = true))
        assertTrue(state.undo(state.extendUndoWindow()!!, left = true))
    }

    @Test fun settlementCannotExposeANewWindowBeforePublicationReturns() {
        val state = LibraryDeletionState()
        val revision = state.handoffToBackground(hasPending = true)!!
        assertFalse(state.completeBackgroundCommit(revision + (1L shl 32)) { error("stale") })
        val failure = IllegalStateException("publication failed")
        try {
            state.completeBackgroundCommit(revision) { throw failure }
            error("missing failure")
        } catch (error: IllegalStateException) {
            assertTrue(error === failure)
        }
        assertTrue(state.completeBackgroundCommit(revision) {
            state.reconcileNoPendingTargets()
            state.completeForegroundCommit()
            assertFalse(state.acceptsRequest(false, false))
            assertNull(state.extendUndoWindow())
            assertNull(state.handoffToBackground(true))
            assertTrue(state.backgroundCommitRevision == revision)
        })
        assertTrue(state.acceptsRequest(false, false))
        assertFalse(state.completeBackgroundCommit(revision) { error("duplicate") })
    }

    @Test
    fun rapidDeletesExtendUndoWithoutBlockingTheNextDelete() {
        val state = LibraryDeletionState()
        val first = state.extendUndoWindow()!!
        assertTrue(state.acceptsDeletions)
        val second = state.extendUndoWindow()!!
        assertTrue(state.acceptsDeletions)
        val third = state.extendUndoWindow()!!

        // Expired callbacks from either replaced timer must not commit the cumulative batch.
        assertFalse(state.beginForegroundCommit(first))
        assertFalse(state.beginForegroundCommit(second))
        assertTrue(state.acceptsDeletions)
        assertTrue(state.beginForegroundCommit(third))
        assertFalse(state.acceptsDeletions)
    }

    @Test
    fun undoAfterRapidDeletesClosesOnlyTheDisplayedWindow() {
        val state = LibraryDeletionState()
        val first = state.extendUndoWindow()!!
        val displayed = state.extendUndoWindow()!!
        assertFalse(state.undo(first))
        assertTrue(state.undo(displayed))
        assertFalse(state.beginForegroundCommit(displayed))
        assertFalse(state.undo(displayed))
        assertTrue(state.acceptsDeletions)
    }

    @Test
    fun delayedUndoCannotRestoreANewerDeletionBatch() {
        val state = LibraryDeletionState()
        val previous = state.extendUndoWindow()!!
        assertTrue(state.beginForegroundCommit(previous))
        state.completeForegroundCommit()
        val current = state.extendUndoWindow()!!

        assertFalse(state.undo(previous))
        assertFalse(state.beginForegroundCommit(previous))
        assertTrue(state.undo(current))
    }

    @Test
    fun physicalCommitKeepsOwnershipThroughRefreshAndPanelTeardown() {
        val state = LibraryDeletionState()
        val window = state.extendUndoWindow()!!
        assertTrue(state.beginForegroundCommit(window))
        state.reconcileNoPendingTargets()

        assertFalse(state.acceptsDeletions)
        assertNull(state.extendUndoWindow())
        assertFalse(state.undo(window))
        assertNull(state.handoffToBackground(hasPending = true))
        assertFalse(state.beginForegroundCommit(window))

        state.completeForegroundCommit()
        assertNotNull(state.extendUndoWindow())
    }

    @Test
    fun pendingUndoTransfersOnceToBackgroundAndRevokesStaleCallbacks() {
        val state = LibraryDeletionState()
        val window = state.extendUndoWindow()!!
        assertNotNull(state.handoffToBackground(hasPending = true))
        assertTrue(state.committedInBackground)
        assertNull(state.handoffToBackground(hasPending = true))
        assertFalse(state.undo(window))
        assertFalse(state.beginForegroundCommit(window))
        assertNull(state.extendUndoWindow())
        // Generic reconciliation and foreground callbacks cannot release a background owner.
        state.completeForegroundCommit()
        assertTrue(state.committedInBackground)
        state.reconcileNoPendingTargets()
        assertTrue(state.committedInBackground)
        assertTrue(state.completeBackgroundCommit(window) {})
        assertFalse(state.committedInBackground)
        assertNotNull(state.extendUndoWindow())
    }

    @Test
    fun externallyRemovedPendingTargetsCancelTheirOldUndoWindow() {
        val state = LibraryDeletionState()
        assertNull(state.handoffToBackground(hasPending = false))
        val window = state.extendUndoWindow()!!
        state.reconcileNoPendingTargets()
        assertFalse(state.beginForegroundCommit(window))
        assertFalse(state.undo(window))
        assertNotNull(state.extendUndoWindow())
    }
}

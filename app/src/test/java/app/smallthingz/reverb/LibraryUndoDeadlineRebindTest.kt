package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.FeedbackDeadlines.runLibraryUndoDeadline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryUndoDeadlineRebindTest {
    @Test fun cancelledWaitCannotClaimStillCurrentRevisionFromReboundTimer() = runBlocking {
        val state = LibraryDeletionState()
        val revision = requireNotNull(state.extendUndoWindow())
        val oldWake = CompletableDeferred<Unit>()
        val newWake = CompletableDeferred<Unit>()
        val commits = mutableListOf<String>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            runLibraryUndoDeadline(state, revision, null, {
                withContext(NonCancellable) { oldWake.await() }
            }) { commits += "retired" }
        }
        old.cancel()
        val rebound = launch(start = CoroutineStart.UNDISPATCHED) {
            runLibraryUndoDeadline(state, revision, null, { newWake.await() }) { commits += "current" }
        }
        // No revision bump or background handoff to mask a missing cancellation check.
        oldWake.complete(Unit)
        old.join()
        newWake.complete(Unit)
        rebound.join()
        assertEquals(listOf("current"), commits)
    }
}

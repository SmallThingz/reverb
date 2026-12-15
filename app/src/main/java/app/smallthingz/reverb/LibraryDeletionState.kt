package app.smallthingz.reverb

/** Main-thread adapter: keep exact 64-bit tokens local, not in the UI word.
 * The controller explicitly invalidates after mutation; no second state observer. */
internal class LibraryDeletionState {
    private var phase = 0
    private var undoRevision = 0L

    val acceptsDeletions get() = phase and 2 == 0
    val committedInBackground get() = phase == 3
    val backgroundCommitRevision get() = undoRevision.takeIf { committedInBackground }

    fun trashFacts(checking: Boolean, prompt: Boolean) =
        (if (acceptsDeletions) 16 else 0) or (if (checking) 32 else 0) or (if (prompt) 64 else 0)

    // Read current facts again on tap: a rendered frame may predate the prompt.
    fun acceptsRequest(checking: Boolean, prompt: Boolean) =
        LibraryRouter.route(0x4c530006, trashFacts(checking, prompt)) and 4 != 0

    private inline fun step(event: Int, flags: Int = 0, beforeRelease: () -> Unit = {}): Boolean {
        val next = LibraryRouter.route(0x4c530007, (event shl 5) or phase or flags)
        if (next < 0) return false
        // Keep ownership through synchronous publication. A failed settlement
        // must remain recoverable by an authoritative refresh.
        beforeRelease()
        phase = next
        return true
    }

    private fun exact(revision: Long) = if (revision == undoRevision) 4 else 0

    fun extendUndoWindow(): Long? = if (step(0)) ++undoRevision else null
    fun beginForegroundCommit(revision: Long) = step(1, exact(revision))
    fun undo(revision: Long, checking: Boolean = false, left: Boolean = false) =
        step(2, exact(revision) or (if (checking) 8 else 0) or (if (left) 16 else 0))

    fun handoffToBackground(hasPending: Boolean): Long? =
        if (step(3, if (hasPending) 4 else 0)) undoRevision else null

    fun completeBackgroundCommit(revision: Long, settle: () -> Unit) = step(4, exact(revision), settle)
    fun reconcileNoPendingTargets() { step(5) }
    fun completeForegroundCommit() { step(6) }
}

/** A terminal receipt releases only its exact optimistic batch, never a newer row or window. */
internal fun settleCompletedBackgroundDeletion(
    state: LibraryDeletionState,
    revision: Long,
    attempted: List<RecordingEntity>,
    result: RecordingDeletionBatchResult,
    pending: MutableMap<String, RecordingEntity>,
    recordings: List<RecordingEntity>,
    publishRecordings: (List<RecordingEntity>) -> Unit,
): Boolean {
    // A missing outcome is unknown, not a failed or successful physical deletion.
    if (result.outcomes.size != attempted.size) return false
    return state.completeBackgroundCommit(revision) {
        settleLibraryBatch(recordings, pending, attempted, result, publishRecordings)
    }
}

/** One identity index for either receipt owner, no intermediate success list. */
internal fun settleLibraryBatch(
    recordings: List<RecordingEntity>,
    pending: MutableMap<String, RecordingEntity>,
    attempted: List<RecordingEntity>,
    result: RecordingDeletionBatchResult,
    publish: (List<RecordingEntity>) -> Unit,
): Boolean {
    val deleted = LinkedHashMap<String, RecordingEntity>()
    val targets = attempted.iterator()
    val outcomes = result.outcomes.iterator()
    while (targets.hasNext() && outcomes.hasNext()) {
        val recording = targets.next()
        if (outcomes.next()) deleted[recording.id] = recording
    }
    publish(recordingsAfterForegroundDeletion(recordings, deleted))
    releaseCompletedForegroundDeletionTargets(pending, attempted)
    val missing = deleted.size + result.consentIndices.size < attempted.size
    return LibraryRouter.route(0x4c420021, (if (missing) 1 else 0) or
        (if (result.cleanupFailed) 2 else 0) or (if (result.outcomes.size != attempted.size) 4 else 0)) == 0
}

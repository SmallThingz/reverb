package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.RecordingEntity

/** Only this frozen copy may be shared directly between controller publications and row bindings. */
internal class RecordingIdSnapshot(ids: Set<String>) : AbstractSet<String>() {
    private val members = buildSet(ids.size) { addAll(ids) }
    override val size get() = members.size
    override fun contains(element: String) = element in members
    override fun iterator() = members.iterator()
}

/** Presentation-only state. The owner token is compared by identity, including same-recording renewals. */
internal data class NativeLibraryRowState<Owner : Any>(
    val selectedIds: Set<String>,
    val selectionActive: Boolean,
    val blockedIds: Set<String>,
    val expandedRecordingId: String?,
    val expandedOwner: Owner?,
    val trimRequestRecordingId: String?,
    val screenActive: Boolean,
    val infoRecordingId: String? = null,
    val renameRecordingId: String? = null,
    val playingRecording: RecordingEntity? = null,
    val waveformReadAllowed: Boolean = true,
) {
    fun waveformReadAllowedFor(recordingId: String) = waveformReadAllowed || expandedRecordingId != recordingId
}

internal data class NativeLibraryListUpdate(
    val catalogChanged: Boolean,
    val allVisibleRows: Boolean,
    val recordingIds: Set<String>,
) {
    fun affects(recordingId: String): Boolean = allVisibleRows || recordingId in recordingIds
}

/**
 * The controller publishes an immutable catalog and replaces its list on metadata/membership changes.
 * Compare that reference, never list equality: a local row-state publication must not traverse it.
 * Detached caches compare [bindingRevision] and their row’s Playing and waveform proof flags on attach.
 */
internal class NativeLibraryListUpdates<Owner : Any> {
    private var catalog: Any? = null
    var current: NativeLibraryRowState<Owner>? = null
        private set
    var revision = 0L
        private set
    var bindingRevision = 0L
        private set

    fun submit(catalog: Any, state: NativeLibraryRowState<Owner>): NativeLibraryListUpdate? {
        val previous = current
        val catalogChanged = this.catalog !== catalog
        val selectedChanged = previous == null || previous.selectedIds != state.selectedIds
        val blockedChanged = previous == null || previous.blockedIds != state.blockedIds
        val waveformProofChanged = previous?.waveformReadAllowed != state.waveformReadAllowed
        val allVisible = previous == null || previous.selectionActive != state.selectionActive ||
            previous.screenActive != state.screenActive || previous.infoRecordingId != state.infoRecordingId ||
            previous.renameRecordingId != state.renameRecordingId
        val sameBinding = !catalogChanged && !allVisible && !selectedChanged && !blockedChanged &&
            previous.expandedRecordingId == state.expandedRecordingId &&
            previous.expandedOwner === state.expandedOwner && previous.trimRequestRecordingId == state.trimRequestRecordingId
        if (sameBinding && !waveformProofChanged && previous.playingRecording == state.playingRecording) return null

        val next = state.copy(
            selectedIds = when {
                previous != null && !selectedChanged -> previous.selectedIds
                state.selectedIds is RecordingIdSnapshot -> state.selectedIds
                else -> state.selectedIds.toSet()
            },
            blockedIds = if (previous != null && !blockedChanged) previous.blockedIds else state.blockedIds.toSet(),
        )
        val affected = mutableSetOf<String>()
        fun mark(before: String?, after: String?, force: Boolean = false) {
            if (force || before != after) {
                before?.let(affected::add)
                after?.let(affected::add)
            }
        }
        if (previous != null) {
            if (selectedChanged) changedMembers(previous.selectedIds, next.selectedIds, affected)
            if (blockedChanged) changedMembers(previous.blockedIds, next.blockedIds, affected)
            mark(previous.expandedRecordingId, next.expandedRecordingId,
                previous.expandedOwner !== next.expandedOwner || waveformProofChanged)
            mark(previous.trimRequestRecordingId, next.trimRequestRecordingId)
        }
        mark(previous?.infoRecordingId, next.infoRecordingId)
        mark(previous?.renameRecordingId, next.renameRecordingId)
        mark(previous?.playingRecording?.id, next.playingRecording?.id, previous?.playingRecording != next.playingRecording)
        this.catalog = catalog
        current = next
        revision++
        if (!sameBinding) bindingRevision++
        return NativeLibraryListUpdate(catalogChanged, allVisible, affected)
    }

    fun clear() {
        catalog = null
        current = null
        revision++
        bindingRevision++
    }

    private fun changedMembers(previous: Set<String>, next: Set<String>, result: MutableSet<String>) {
        previous.forEach { if (it !in next) result.add(it) }
        next.forEach { if (it !in previous) result.add(it) }
    }
}

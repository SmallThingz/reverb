package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.LibraryRouter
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
    /** Only visible or prefetched holders need a projection. Never send a recording ID. */
    fun bindingFor(id: String) = LibraryRowPlan(LibraryRouter.route(0x4c530004,
        (if (infoRecordingId != null) 1 else 0) or (if (infoRecordingId == id) 2 else 0) or
        (if (renameRecordingId != null) 4 else 0) or (if (renameRecordingId == id) 8 else 0) or
        (if (expandedRecordingId == id) 16 else 0) or (if (id in blockedIds) 32 else 0) or
        (if (waveformReadAllowed) 64 else 0) or (if (screenActive) 128 else 0) or
        (if (trimRequestRecordingId == id) 256 else 0)))
}

@JvmInline internal value class LibraryRowPlan(private val bits: Int) {
    val info get() = bits and 1 != 0
    val rename get() = bits and 2 != 0
    val modalHidden get() = bits and 4 != 0
    val expanded get() = bits and 8 != 0
    val enabled get() = bits and 16 != 0
    val waveform get() = bits and 32 != 0
    val preview get() = bits and 64 != 0
    val trim get() = bits and 128 != 0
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
        val changes = (if (previous == null) 1 else 0) or (if (this.catalog !== catalog) 2 else 0) or
            (if (previous?.selectedIds != state.selectedIds) 4 else 0) or
            (if (previous?.blockedIds != state.blockedIds) 8 else 0) or
            (if (previous?.selectionActive != state.selectionActive) 16 else 0) or
            (if (previous?.screenActive != state.screenActive) 32 else 0) or
            (if (previous?.infoRecordingId != state.infoRecordingId) 64 else 0) or
            (if (previous?.renameRecordingId != state.renameRecordingId) 128 else 0) or
            (if (previous?.expandedRecordingId != state.expandedRecordingId) 256 else 0) or
            (if (previous?.expandedOwner !== state.expandedOwner) 512 else 0) or
            (if (previous?.trimRequestRecordingId != state.trimRequestRecordingId) 1024 else 0) or
            (if (previous?.waveformReadAllowed != state.waveformReadAllowed) 2048 else 0) or
            (if (previous?.playingRecording != state.playingRecording) 4096 else 0)
        if (changes == 0) return null
        val work = LibraryRouter.route(0x4c530001, changes)
        val selected = when {
            previous != null && changes and 4 == 0 -> previous.selectedIds
            state.selectedIds is RecordingIdSnapshot -> state.selectedIds
            else -> state.selectedIds.toSet()
        }
        val blocked = if (previous != null && changes and 8 == 0) previous.blockedIds else state.blockedIds.toSet()
        val affected = if (work < 8) emptySet() else buildSet {
            if (work and 8 != 0) changedMembers(checkNotNull(previous).selectedIds, selected, this)
            if (work and 16 != 0) changedMembers(checkNotNull(previous).blockedIds, blocked, this)
            fun mark(before: String?, after: String?) { if (before != null) add(before); if (after != null) add(after) }
            if (work and 32 != 0) mark(previous?.expandedRecordingId, state.expandedRecordingId)
            if (work and 64 != 0) mark(previous?.trimRequestRecordingId, state.trimRequestRecordingId)
            if (work and 128 != 0) mark(previous?.infoRecordingId, state.infoRecordingId)
            if (work and 256 != 0) mark(previous?.renameRecordingId, state.renameRecordingId)
            if (work and 512 != 0) mark(previous?.playingRecording?.id, state.playingRecording?.id)
        }
        this.catalog = catalog
        current = if (selected === state.selectedIds && blocked === state.blockedIds) state
            else state.copy(selectedIds = selected, blockedIds = blocked)
        revision++
        if (work and 4 != 0) bindingRevision++
        return NativeLibraryListUpdate(work and 1 != 0, work and 2 != 0, affected)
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

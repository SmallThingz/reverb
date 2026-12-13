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
    fun bindingFor(id: String, holder: Int = 0) = LibraryRowPlan(LibraryRouter.route(0x4c530004,
        holder or (if (infoRecordingId != null) 1 else 0) or (if (infoRecordingId == id) 2 else 0) or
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

    // Only the previous presentation byte survives. Work flags are one-shot.
    fun holder(sameFormat: Boolean, sameRevision: Boolean, samePlaying: Boolean,
               sameRecording: Boolean, sameKey: Boolean, expandedLease: Boolean): Int =
        ((bits and 255) shl 16) or 512 or (if (sameFormat) 1024 else 0) or
            (if (sameRevision) 2048 else 0) or (if (samePlaying) 4096 else 0) or
            (if (sameRecording) 8192 else 0) or (if (sameKey) 16384 else 0) or
            (if (expandedLease) 32768 else 0)

    val skip get() = bits and 256 != 0
    val reuseText get() = bits and 512 != 0
    val retire get() = bits and 1024 != 0
    val verifyAsset get() = bits and 2048 != 0
    val replaceExpansion get() = bits and 4096 != 0
}

/** One synchronous adapter pass. Decode Rust's work mask only for mounted
 * holders; never enumerate a selection just to discard off-screen changes. */
internal class NativeLibraryListUpdate(
    private val work: Int,
    val before: NativeLibraryRowState<*>?,
    val after: NativeLibraryRowState<*>,
) {
    val catalogChanged get() = work and 1 != 0
    val allVisibleRows get() = work and 2 != 0
    fun affects(id: String): Boolean = allVisibleRows || targets(id)

    // Membership is a symmetric difference; owner renewal or a changed
    // playback payload must also refresh when both IDs are identical.
    fun targets(id: String): Boolean =
        work and 8 != 0 && (id in checkNotNull(before).selectedIds) != (id in after.selectedIds) ||
        work and 16 != 0 && (id in checkNotNull(before).blockedIds) != (id in after.blockedIds) ||
        work and 32 != 0 && (id == before?.expandedRecordingId || id == after.expandedRecordingId) ||
        work and 64 != 0 && (id == before?.trimRequestRecordingId || id == after.trimRequestRecordingId) ||
        work and 128 != 0 && (id == before?.infoRecordingId || id == after.infoRecordingId) ||
        work and 256 != 0 && (id == before?.renameRecordingId || id == after.renameRecordingId) ||
        work and 512 != 0 && (id == before?.playingRecording?.id || id == after.playingRecording?.id)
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
            previous != null && work and 8 == 0 -> previous.selectedIds
            state.selectedIds is RecordingIdSnapshot -> state.selectedIds
            else -> state.selectedIds.toSet()
        }
        val blocked = if (previous != null && work and 16 == 0) previous.blockedIds else state.blockedIds.toSet()
        val next = if (selected === state.selectedIds && blocked === state.blockedIds) state
            else state.copy(selectedIds = selected, blockedIds = blocked)
        this.catalog = catalog
        current = next
        revision++
        if (work and 4 != 0) bindingRevision++
        return NativeLibraryListUpdate(work, previous, next)
    }

    fun clear() {
        catalog = null
        current = null
        revision++
        bindingRevision++
    }
}

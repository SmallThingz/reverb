package app.smallthingz.reverb

/**
 * Pending save/status rows precede the immutable date-header and recording section.
 * [structure] includes prefix membership and order. [finishedIdentity] tracks only [finished].
 */
internal class LibraryListSnapshot private constructor(
    val pending: List<LibraryListItem>,
    val finished: List<LibraryListItem>,
    val structure: Any,
    val finishedIdentity: Any,
) : AbstractList<LibraryListItem>(), java.util.RandomAccess {
    override val size: Int get() = pending.size + finished.size
    override fun get(index: Int): LibraryListItem {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("index=$index, size=$size")
        return if (index < pending.size) pending[index] else finished[index - pending.size]
    }

    companion object {
        fun publish(previous: List<LibraryListItem>, pending: List<LibraryListItem>,
            finished: List<LibraryListItem>): LibraryListSnapshot {
            val old = (previous as? LibraryListSnapshot)?.takeIf { it.finished === finished }
            if (old != null && old.pending == pending) return old
            val sameStructure = old != null &&
                old.pending.size == pending.size && pending.indices.all { index ->
                    val before = old.pending[index]
                    val after = pending[index]
                    if (before is LibraryListItem.Pending && after is LibraryListItem.Pending)
                        before.save.id == after.save.id
                    else before == after
                }
            return LibraryListSnapshot(pending, finished,
                if (sameStructure) checkNotNull(old).structure else Any(), old?.finishedIdentity ?: Any())
        }
    }
}

internal fun librarySnapshotWithoutWaveformTrust(
    recordings: List<RecordingEntity>,
): List<RecordingEntity> {
    var sanitized: MutableList<RecordingEntity>? = null
    recordings.forEachIndexed { index, recording ->
        if (recording.waveformData.isNotEmpty() || recording.waveformRevision.isNotEmpty()) {
            val result = sanitized ?: recordings.toMutableList().also { sanitized = it }
            result[index] = recording.copy(waveformData = "", waveformRevision = "")
        }
    }
    return sanitized ?: recordings
}

internal fun libraryEmptyStateVisible(
    hasLoaded: Boolean,
    listEmpty: Boolean,
    isRefreshing: Boolean,
): Boolean = hasLoaded && listEmpty && !isRefreshing

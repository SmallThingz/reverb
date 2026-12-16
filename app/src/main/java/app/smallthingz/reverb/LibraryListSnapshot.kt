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
            val beforeRows = old?.pending
            var samePayload = beforeRows != null && beforeRows.size == pending.size
            var samePrefix = samePayload
            if (beforeRows != null && samePayload && beforeRows !== pending) {
                for (index in pending.indices) {
                    val before = beforeRows[index]
                    val after = pending[index]
                    if (before === after) continue
                    if (before is LibraryListItem.Pending && after is LibraryListItem.Pending) {
                        if (before.save.id != after.save.id) {
                            samePayload = false
                            samePrefix = false
                            break
                        }
                        if (samePayload && before != after) samePayload = false
                    } else if (before != after) {
                        samePayload = false
                        samePrefix = false
                        break
                    }
                }
            }
            val action = LibraryCatalogPlan.identities(old != null, samePayload, samePrefix)
            if (action and 1 != 0) return checkNotNull(old)
            return LibraryListSnapshot(pending, finished,
                if (action and 4 != 0) checkNotNull(old).structure else Any(),
                if (action and 2 != 0) checkNotNull(old).finishedIdentity else Any())
        }
    }
}

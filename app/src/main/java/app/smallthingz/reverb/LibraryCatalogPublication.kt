package app.smallthingz.reverb

import android.content.Context
import app.smallthingz.reverb.nativeui.RecordingIdSnapshot

/** Rust generates all transitions once. A catalog or row never crosses JNI. */
internal object LibraryCatalogPlan {
    private val table = LibraryRouter.catalogPlans().also { check(it.size == 184) }

    fun repair(before: RecordingEntity, after: RecordingEntity?): Int =
        repair(if (after == null) 0 else 32 or recordingActionFacts(before, after))

    internal fun repair(facts: Int): Int = table[facts].toInt()

    fun frame(state: Int, event: Int, fact: Boolean): Int =
        table[64 + (event shl 4) + (if (fact) 8 else 0) + state].toInt()

    fun identities(sameFinished: Boolean, samePayload: Boolean, samePrefix: Boolean): Int =
        table[176 + (if (sameFinished) 1 else 0) + (if (samePayload) 2 else 0) + (if (samePrefix) 4 else 0)].toInt()
}

/** The UI keeps immutable recording objects and a stable insertion-order selection. */
internal class LibrarySelection(private val changed: () -> Unit) {
    private val rows = LinkedHashMap<String, RecordingEntity>()
    private var frozen: RecordingIdSnapshot? = null
    val keys: Set<String> get() = rows.keys
    val values: Collection<RecordingEntity> get() = rows.values

    fun isEmpty() = rows.isEmpty()
    fun isNotEmpty() = rows.isNotEmpty()
    operator fun contains(id: String) = rows.containsKey(id)
    operator fun set(id: String, row: RecordingEntity) {
        if (rows.put(id, row) != row) invalidate()
    }
    fun remove(id: String) { if (rows.remove(id) != null) invalidate() }
    fun clear() { if (rows.isNotEmpty()) { rows.clear(); invalidate() } }

    fun snapshot() = frozen ?: RecordingIdSnapshot(rows.keys).also { frozen = it }

    fun reconcile(current: LibraryTargets) {
        if (rows.isEmpty()) return
        var dirty = false
        try {
            val cursor = rows.entries.iterator()
            while (cursor.hasNext()) {
                val entry = cursor.next()
                val next = current[entry.key]
                if (LibraryCatalogPlan.repair(entry.value, next) != 2) {
                    cursor.remove()
                    dirty = true
                } else if (entry.value != next) {
                    entry.setValue(checkNotNull(next))
                    dirty = true
                }
            }
        } finally {
            if (dirty) invalidate()
        }
    }

    private fun invalidate() { frozen = null; changed() }
}

/** Recording and localized list payloads stay in Android; Rust owns their publication phases. */
internal class LibraryCatalogPublication {
    private var phase = 7
    var visible: List<RecordingEntity>? = null
        private set
    var identities: Map<String, String> = emptyMap()
        private set
    private var dates: List<LibraryListItem> = emptyList()
    var list: List<LibraryListItem> = emptyList()
        private set

    private fun step(event: Int, fact: Boolean = false): Boolean {
        val result = LibraryCatalogPlan.frame(phase, event, fact)
        phase = result and 7
        return result and 8 != 0
    }

    fun markVisible() { step(0) }
    fun markDates() { step(1) }
    fun markPrefix() { step(2) }

    fun display(
        recordings: List<RecordingEntity>, pendingDeletions: Set<String>, outputs: Map<String, Set<String>>,
    ): List<RecordingEntity> {
        if (!step(3, visible != null)) return checkNotNull(visible)
        // Native platform identity checks are still performed only for rows
        // with a relevant pending-output owner. Use one pass and one map.
        lateinit var nextIdentities: Map<String, String>
        val next = buildList(recordings.size) {
            nextIdentities = buildMap(recordings.size) {
                for (row in recordings) {
                    if (row.id in pendingDeletions) continue
                    // Durability acknowledgement also sees rows hidden on screen.
                    put(row.id, row.fileIdentity)
                    if (outputs.isEmpty() || !recordingOwnedByPendingSave(row, outputs)) this@buildList.add(row)
                }
            }
        }
        identities = nextIdentities
        return next
    }

    /** Install before any parent callback can synchronously request another view. */
    fun installVisible(rows: List<RecordingEntity>): Boolean {
        if (!step(4, rows != visible)) return false
        visible = rows
        return true
    }

    fun updateDates(context: Context, rows: List<RecordingEntity>) {
        if (!step(5)) return
        dates = buildLibraryListItems(context, rows)
        markPrefix()
    }

    fun takePrefix(): Boolean = step(6)

    fun publishPrefix(pending: List<LibraryListItem>) {
        list = LibraryListSnapshot.publish(list, pending, dates)
    }
}

package app.smallthingz.reverb

import android.os.Bundle

/** A single request shared by the publishing screen and the asynchronous window placement. */
internal class NativeLibraryRevealPlacement(val rowId: String, val recordingIdToSave: String?) {
    var active = true
        private set

    fun finish() { active = false }
}

/** Saved visual positions never authorize opening a recording or dispatching a row action. */
internal class NativeLibraryViewport(private val host: NativeScreenHost) {
    private val emptyRows = listOf("library.status")
    private var position = Bundle()
    private var listPending = false
    private var emptyPending = false
    private var ids = emptyList<String>()
    private var sections = emptyList<LibraryListItem>()
    private var ready = false

    private var placement: NativeLibraryRevealPlacement? = null

    fun restore(state: Bundle) {
        placement?.finish()
        placement = null
        position = state.getBundle("library_position")?.let(::Bundle) ?: Bundle().apply {
            if (state.containsKey("page")) {
                val index = (state.getInt("page").coerceAtLeast(0).toLong() * 40).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                putIntArray("list", intArrayOf(index, 0))
            }
        }
        listPending = position.getIntArray("list")?.size == 2
        emptyPending = position.containsKey("empty")
        ready = false
    }

    fun reveal(rowId: String, allIds: List<String>, recordingId: String) {
        val index = allIds.indexOf(rowId)
        if (index >= 0) requestReveal(allIds, index, recordingId)
    }

    private fun requestReveal(rows: List<String>, index: Int, recordingIdToSave: String?) {
        placement?.finish()
        val request = NativeLibraryRevealPlacement(rows[index], recordingIdToSave)
        placement = request
        listPending = false
        position.remove("pending_reveal")
        host.restoreLibraryReveal(rows, index, request)
    }

    // The list, its revision anchor, and the independent empty branch survive in the same Bundle.
    fun bind(allIds: List<String>, entries: List<LibraryListItem>, authoritative: Boolean,
             recordingPresent: (String) -> Boolean, openingRowId: String?) {
        // A refresh may leave the last verified catalog mounted and scrollable. Its measured
        // position remains capturable, while a new restore still waits for verification.
        if (!authoritative) return
        ready = true
        ids = allIds
        sections = entries
        val reveal = position.getString("pending_reveal")
        if (reveal != null && !recordingPresent(reveal)) position.remove("pending_reveal")
        if (ids.isEmpty()) {
            if (emptyPending) {
                host.restoreViewport(emptyRows, 0, position.getInt("empty").coerceAtLeast(0))
                emptyPending = false
            }
            return
        }
        if (reveal != null && position.containsKey("pending_reveal")) {
            val index = sections.indexOfFirst { it is LibraryListItem.Recording && it.recording.id == reveal }
            if (index >= 0) {
                requestReveal(ids, index, reveal)
                return
            }
        }
        if (openingRowId != null) {
            val index = ids.indexOf(openingRowId)
            if (index >= 0) {
                requestReveal(ids, index, null)
                return
            }
        }
        if (!listPending) return
        val list = checkNotNull(position.getIntArray("list"))
        val key = position.getString("anchor")
        val index = if (key == null) -1 else sections.indexOfFirst {
            libraryListItemKey(it) == key && revision(it) == position.getString("anchor_revision")
        }
        val resolved = if (index >= 0) index else list[0].coerceIn(ids.indices)
        val offset = list[1].coerceAtLeast(0)
        saveList(resolved, offset)
        listPending = false
        host.restoreViewport(ids, resolved, offset)
    }

    private fun revision(entry: LibraryListItem) = (entry as? LibraryListItem.Recording)?.recording?.let {
        NativeLibraryEditors.verifiedRevision(it.id, it.storageType.storageCode, it.fileIdentity, it.sizeBytes, it.durationMillis)
    }

    private fun saveList(index: Int, offset: Int) {
        val entry = sections[index]
        val proof = revision(entry)
        position.putIntArray("list", intArrayOf(index, offset))
        if (entry is LibraryListItem.Recording && proof == null) position.remove("anchor")
        else position.putString("anchor", libraryListItemKey(entry))
        position.putString("anchor_revision", proof)
    }

    private fun capture() {
        if (!ready) return
        if (ids.isEmpty()) {
            if (!emptyPending) host.viewportPosition(emptyRows)?.getOrNull(1)?.let { position.putInt("empty", it.coerceAtLeast(0)) }
        } else if (!listPending) {
            val value = host.viewportPosition(ids) ?: return
            if (value.size == 2 && value[0] in sections.indices) saveList(value[0], value[1].coerceAtLeast(0))
        }
    }

    private fun savePending(into: Bundle) {
        val request = placement?.takeIf { it.active } ?: return
        // A queued row never supplies the measured numeric position. An unplaced list starts at zero.
        if (!into.containsKey("list")) into.putIntArray("list", intArrayOf(0, 0))
        request.recordingIdToSave?.let { into.putString("pending_reveal", it) }
    }

    fun stop() {
        try { capture() } finally {
            savePending(position)
            placement?.finish()
            placement = null
        }
    }

    fun save(into: Bundle) {
        capture()
        val saved = Bundle(position).also(::savePending)
        if (!saved.isEmpty) into.putBundle("library_position", saved)
    }
}

package app.smallthingz.reverb

import android.os.Bundle

/** The renderer resolves complete catalog slot IDs to logical rows even outside its hydrated interval. */
internal class NativeLibraryViewport(private val host: NativeScreenHost) {
    private var pending: Bundle? = null
    private var placed: Bundle? = null
    private var ids = emptyList<String>()
    private var ready = false
    private val emptyRows = listOf("library.status")

    fun restore(state: Bundle) {
        pending = state.getBundle("library_position")?.let(::Bundle) ?: if (state.containsKey("page")) Bundle().apply {
            // Early native builds persisted a 40-section page and no row coordinate.
            val index = (state.getInt("page").coerceAtLeast(0).toLong() * 40).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            putIntArray("list", intArrayOf(index, 0))
        } else null
        ready = false
    }

    fun reveal(rowId: String, allIds: List<String>) {
        val index = allIds.indexOf(rowId)
        if (index >= 0) host.restoreViewport(allIds, index, 0)
    }

    fun bind(allIds: List<String>, authoritative: Boolean) {
        if (!authoritative) return
        ready = true
        ids = allIds
        val saved = pending ?: return
        val list = saved.getIntArray("list")
        if (ids.isNotEmpty() && list?.size == 2) {
            host.restoreViewport(ids, list[0].coerceIn(ids.indices), list[1].coerceAtLeast(0))
        } else if (ids.isEmpty() && saved.containsKey("empty")) {
            host.restoreViewport(emptyRows, 0, saved.getInt("empty").coerceAtLeast(0))
        } else return
        placed = pending
        pending = null
    }

    private fun capture() {
        if (pending != null || !ready) return
        val value = host.viewportPosition(ids.ifEmpty { emptyRows })?.takeIf { it.size == 2 } ?: return
        val snapshot = Bundle(placed ?: Bundle())
        if (ids.isEmpty()) snapshot.putInt("empty", value[1]) else snapshot.putIntArray("list", value.copyOf())
        placed = snapshot
    }

    fun stop() { capture() }
    fun save(into: Bundle) {
        capture()
        (pending ?: placed)?.let { into.putBundle("library_position", Bundle(it)) }
    }
}

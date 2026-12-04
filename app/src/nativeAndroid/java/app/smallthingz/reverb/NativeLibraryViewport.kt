package app.smallthingz.reverb

import android.os.Bundle

/** Resolve the legacy full-list index against authoritative sections, then use the window's measured row bounds. */
internal class NativeLibraryViewport(private val host: NativeScreenHost) {
    private var pending: Bundle? = null
    private var placed: Bundle? = null
    private var verified = false
    private var ids = emptyList<String>()
    private var indices = emptyList<Int>()

    fun restore(state: Bundle) {
        pending = state.getBundle("library_position")?.let(::Bundle)
        verified = false
    }

    fun authoritativePage(count: Int, size: Int, isHeader: (Int) -> Boolean): Int? {
        verified = true
        val list = pending?.getIntArray("list")?.takeIf { it.size == 2 } ?: return null
        if (count <= 0) return null
        val index = list[0].coerceIn(0, count - 1)
        // A date heading at a page break travels with its first recording on the next page.
        return if ((index + 1) % size == 0 && index + 1 < count && isHeader(index)) (index + 1) / size else index / size
    }

    fun bind(renderedIds: List<String>, fullIndices: List<Int>, count: Int) {
        if (!verified) return
        ids = renderedIds
        indices = fullIndices
        val saved = pending ?: return
        val list = saved.getIntArray("list")
        if (count > 0 && list?.size == 2) {
            val withinPage = indices.indexOf(list[0].coerceIn(0, count - 1))
            if (withinPage < 0) return
            host.restoreViewport(ids, withinPage, list[1].coerceAtLeast(0))
        } else if (count == 0 && saved.containsKey("empty") && ids.isNotEmpty()) {
            host.restoreViewport(ids, 0, saved.getInt("empty").coerceAtLeast(0))
        } else return
        placed = pending
        pending = null
    }

    private fun capture() {
        if (pending != null || !verified || ids.isEmpty()) return
        val value = host.viewportPosition(ids)?.takeIf { it.size == 2 } ?: return
        val position = Bundle(placed ?: Bundle())
        val index = indices.getOrNull(value[0])
        if (index != null) position.putIntArray("list", intArrayOf(index, value[1]))
        else position.putInt("empty", value[1])
        placed = position
    }

    fun stop() { capture() }
    fun save(into: Bundle) {
        capture()
        (pending ?: placed)?.let { into.putBundle("library_position", Bundle(it)) }
    }
}

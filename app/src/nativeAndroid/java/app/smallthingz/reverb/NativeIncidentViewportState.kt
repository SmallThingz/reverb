package app.smallthingz.reverb

import android.os.Bundle

/** Owns the Incidents list anchor across hydration, physical placement and Activity saves. */
internal class NativeIncidentViewportState {
    private var position: IntArray? = null
    private var anchor: String? = null
    private var rows = emptyList<String>()

    fun restore(saved: Bundle) {
        rows = emptyList()
        position = saved.getIntArray("incidents_position")
            ?.takeIf { it.size == 2 && it[0] >= 0 && it[1] >= 0 }?.copyOf()
        anchor = saved.getString("incident_anchor").takeIf { position != null }
    }

    fun save(out: Bundle) {
        position?.let { out.putIntArray("incidents_position", it.copyOf()) }
        anchor?.let { out.putString("incident_anchor", it) }
    }

    /** Call for an authoritative catalog, including a transition to an empty catalog. */
    fun bind(rows: List<String>, host: NativeScreenHost) {
        if (rows == this.rows) return
        capture(host)
        this.rows = rows.toList()
        if (rows.isEmpty()) {
            // Leaving an entered list retires its anchor. Initial empty binds returned above.
            clear()
            return
        }
        // A fresh list starts at the top even if a retired callback still targets the same IDs.
        val previous = position ?: intArrayOf(0, 0).also { position = it }
        val anchored = rows.indexOf(anchor)
        val index = if (anchored >= 0) anchored else previous[0].coerceAtMost(rows.lastIndex)
        val offset = if (anchored < 0 && previous[0] > rows.lastIndex) 0 else previous[1]
        host.restoreViewport(rows, index, offset)
        // Preserve the source anchor and offset until the window can report actual placement.
    }

    fun capture(host: NativeScreenHost) {
        if (rows.isEmpty()) return
        val measured = host.viewportPosition(rows) ?: return
        if (measured.size != 2 || measured[0] !in rows.indices || measured[1] < 0) return
        position = measured.copyOf()
        anchor = rows[measured[0]]
    }

    fun stop(host: NativeScreenHost) {
        if (host.isCurrentRoute) {
            capture(host)
            rows = emptyList()
        } else clear()
    }

    private fun clear() {
        rows = emptyList()
        position = null
        anchor = null
    }
}

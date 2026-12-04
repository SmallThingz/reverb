package app.smallthingz.reverb

import android.widget.ScrollView
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** The catalog owner supplies row identities. Rust supplies physical positions, including
 * the measured size of an expanded row. Scrolling itself does not cross JNI. */
internal class NativeLibraryWindowHost {
    var model: NativeLibraryWindow? = null
        private set
    private var submitted: NativeLibraryWindow? = null
    private var measuredSlots: List<NativeLibrarySlot>? = null
    private var measuredIds = emptyList<String>()
    private var indexById = emptyMap<String, Int>()
    private var starts = IntArray(0)
    private class Anchor(val before: Int, val after: Int)
    private var pendingAnchor: Anchor? = null
    private data class Request(val revision: Long, val first: Int, val end: Int)
    private var requested: Request? = null
    private var scheduled: Runnable? = null
    private var scheduledViewport: ScrollView? = null

    fun publish(next: NativeLibraryWindow?): Boolean {
        val prior = model
        model = next
        if (next == null) {
            reset()
            measuredSlots = null
            measuredIds = emptyList()
            indexById = emptyMap()
            starts = IntArray(0)
            return prior != null
        }
        return prior == null || prior.revision != next.revision || prior.slots !== next.slots ||
            prior.first != next.first || prior.endExclusive != next.endExclusive || prior.itemRows != next.itemRows
    }

    fun reset() {
        cancelAnchor()
        submitted = null
        requested = null
        scheduled?.let { scheduledViewport?.removeCallbacks(it) }
        scheduled = null
        scheduledViewport = null
    }

    fun packet(base: ByteArray, items: List<NativeItem>): ByteArray {
        val window = model ?: return base
        val replace = submitted?.slots !== window.slots || submitted?.revision != window.revision
        val output = ByteArrayOutputStream()
        output.write(base)
        DataOutputStream(output).use { stream ->
            stream.writeByte(if (replace) 2 else 1)
            if (replace) {
                stream.writeInt(window.slots.size)
                for (slot in window.slots) stream.writeByte(when (slot.kind) {
                    "heading" -> 1
                    "edit", "text" -> 2
                    "library-range" -> 3
                    else -> 0
                })
            }
            for (item in items) stream.writeInt(window.itemRows[item.id]?.plus(1) ?: 0)
        }
        return output.toByteArray()
    }

    fun presented() { submitted = model }

    /** Null until the current catalog is measured, -1 when that measurement excludes the row. */
    fun measuredIndex(rowId: String): Int? {
        val slots = model?.slots ?: return null
        if (measuredSlots !== slots) return null
        return indexById[rowId] ?: -1
    }

    fun revealY(rowId: String): Int? = measuredIndex(rowId)?.takeIf { it >= 0 }?.let { starts[it] }

    private fun matches(rows: List<String>): Boolean {
        val slots = model?.slots ?: return false
        // Arbitrary callers can pass stale, reordered or mutable ID lists. Compare their order
        // without visiting the finished catalog's slot descriptors on every position sample.
        return measuredSlots === slots && measuredIds == rows
    }

    // The populated saver uses the first visible logical slot and its partial pixel offset.
    // The empty screen has a separate ScrollView offset. Its status label can sit below a toolbar.
    fun position(rows: List<String>, scrollY: Int, hasEmptyStatus: Boolean): IntArray? {
        if (emptyStatus(rows, hasEmptyStatus)) return intArrayOf(0, scrollY.coerceAtLeast(0))
        if (rows.isEmpty() || !matches(rows)) return null
        val y = anchoredY(scrollY)
        val index = slotAt(y)
        return intArrayOf(index, (y - starts[index]).coerceAtLeast(0))
    }

    fun restoreY(rows: List<String>, index: Int, offset: Int, hasEmptyStatus: Boolean): Int? {
        if (emptyStatus(rows, hasEmptyStatus)) return offset
        if (index !in rows.indices || !matches(rows)) return null
        if (index == 0 && offset == 0) return 0
        return (starts[index].toLong() + offset).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun emptyStatus(rows: List<String>, visible: Boolean) =
        visible && model?.slots?.isEmpty() == true && rows.singleOrNull() == "library.status"

    private fun slotAt(y: Int): Int {
        val index = starts.binarySearch(y)
        return (if (index >= 0) index else -index - 2).coerceIn(0, starts.size - 2)
    }

    fun cancelAnchor() { pendingAnchor = null }

    private fun anchoredY(y: Int): Int = pendingAnchor?.takeIf { it.before == y }?.after ?: y

    fun placeAnchor(viewport: ScrollView, target: Int, canPlace: () -> Boolean) {
        val anchor = Anchor(viewport.scrollY, target)
        pendingAnchor = anchor
        viewport.post {
            if (pendingAnchor === anchor) {
                pendingAnchor = null
                if (canPlace() && viewport.scrollY == anchor.before) viewport.scrollTo(0, anchor.after)
            }
        }
    }

    /** Return the scroll offset that keeps the previous logical anchor under the same pixel. */
    fun measured(geometry: IntArray, from: Int, scrollY: Int): Int? {
        val window = checkNotNull(model)
        check(geometry.size - from == window.slots.size + 1)
        // A second measure can arrive before the framework delivers the first posted scroll.
        // Its old starts already describe the first correction, not the still-visible scrollY.
        val oldY = anchoredY(scrollY)
        cancelAnchor()
        val oldIndex = if (oldY > 0 && starts.size > 1 && oldY >= starts[0]) slotAt(oldY) else null
        val oldId = oldIndex?.let { measuredIds.getOrNull(it) }
        val offset = oldIndex?.let { oldY - starts[it] } ?: 0
        if (measuredSlots !== window.slots) {
            measuredSlots = window.slots
            measuredIds = window.slots.map { it.id }
            indexById = measuredIds.withIndex().associate { it.value to it.index }
        }
        starts = geometry.copyOfRange(from, geometry.size)
        if (oldIndex == null || starts.size <= 1) return null
        val newIndex = indexById[oldId] ?: oldIndex.coerceAtMost(starts.size - 2)
        return (starts[newIndex] + offset.coerceAtMost(starts[newIndex + 1] - starts[newIndex] - 1))
            .coerceAtLeast(0).takeIf { it != scrollY }
    }

    fun update(viewport: ScrollView, active: () -> Boolean) {
        if (model == null || scheduled != null) return
        val run = Runnable {
            scheduled = null
            scheduledViewport = null
            val current = model ?: return@Runnable
            if (!active() || measuredSlots !== current.slots || starts.size < 2 || viewport.height < 1) return@Runnable
            if (viewport.isLayoutRequested) {
                update(viewport, active)
                return@Runnable
            }
            val y = viewport.scrollY
            val h = viewport.height
            val near = slotAt((y - h / 3).coerceAtLeast(0))
            val far = slotAt(y + h + h / 3) + 1
            if (current.first <= near && current.endExclusive >= far) {
                requested = null
                return@Runnable
            }
            val next = Request(current.revision, slotAt((y - h).coerceAtLeast(0)), slotAt(y + 2 * h) + 1)
            if (requested != next) {
                requested = next
                current.request(next.revision, next.first, next.end)
            }
        }
        scheduled = run
        scheduledViewport = viewport
        viewport.postOnAnimation(run)
    }
}

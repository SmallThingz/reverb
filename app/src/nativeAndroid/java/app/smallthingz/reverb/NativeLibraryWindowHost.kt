package app.smallthingz.reverb

import android.widget.ScrollView
import app.smallthingz.nativecomponents.reverb.LibraryWindowBridge
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Platform endpoint. Native leases belong to a physical presenter, not to every transient NativePage. */
internal class NativeLibraryWindowHost {
    var model: NativeLibraryWindow? = null
        private set
    private class Lease(val model: NativeLibraryWindow, val source: NativeLibraryWindowState,
                        val token: Long, val temporary: Boolean) {
        fun matches(m: NativeLibraryWindow) = !source.closed && model.source === m.source && model.slots === m.slots &&
            model.revision == m.revision && model.first == m.first && model.endExclusive == m.endExclusive
        fun close() { try { source.release(token) } finally { if (temporary) source.close() } }
    }
    private var lease: Lease? = null
    // Detached saver: one validated row/offset at the released scroll Y, never a copy of starts.
    private var savedIndex = -1
    private var savedOffset = 0
    private var savedY = 0
    private var admitted = 0L
    private var nativeWindow = 0L
    private val band = IntArray(4)
    private val probe = IntArray(5)
    private var bandHeight = -1
    private var warm = false
    private var clearOnMiss = true
    private var pendingPlacement = 0L
    private var scheduled: Runnable? = null
    private var scheduledViewport: ScrollView? = null

    fun publish(next: NativeLibraryWindow?): Boolean {
        val old = model
        if (old?.slots !== next?.slots || old?.source !== next?.source || old?.revision != next?.revision) savedIndex = -1
        model = next
        if (next == null) { reset(); return old != null }
        return old == null || old.source !== next.source || old.revision != next.revision || old.slots !== next.slots ||
            old.first != next.first || old.endExclusive != next.endExclusive || old.itemRows != next.itemRows
    }
    fun suspendAt(y: Int) {
        val m = model
        if (m != null && m.slots.isNotEmpty() && read(null,y,-1,0,null,false) && probe[0] >= 0) {
            savedIndex = probe[0]; savedOffset = probe[1]; savedY = y
        }
        reset()
    }
    fun reset() {
        scheduled?.let { scheduledViewport?.removeCallbacks(it) }
        scheduled = null; scheduledViewport = null
        cancelAnchor()
        lease?.close(); lease = null
        admitted = 0; nativeWindow = 0; bandHeight = -1; warm = false; clearOnMiss = true
    }

    private fun page(m: NativeLibraryWindow): Lease {
        lease?.let { if (it.matches(m)) return it }
        val source = m.source
        val live = source?.retain(m)
        val next = if (source != null && live != null) Lease(m, source, live, false) else {
            // Cold historical preview or independent caller. Reconstruct ONLY this immutable input,
            // never republish it into the live screen owner's range or index.
            val isolated = NativeLibraryWindowState()
            try {
                val parts = m.slots as? NativeLibrarySegments<NativeLibrarySlot>
                if (parts == null) isolated.replace(m.slots) else isolated.replace(parts.prefix, parts.finished)
                if (m.first != isolated.first || m.endExclusive != isolated.endExclusive)
                    check(isolated.request(isolated.revision, m.first, m.endExclusive))
                val frozen = m.copy(revision = isolated.revision, slots = isolated.slots)
                Lease(m, isolated, checkNotNull(isolated.retain(frozen)), true)
            } catch (e: Throwable) { isolated.close(); throw e }
        }
        // A range-only replacement can retain a posted physical anchor across the next present.
        lease?.close(); lease = next; admitted = 0; bandHeight = -1
        return next
    }
    fun packet(base: ByteArray, items: List<NativeItem>): ByteArray {
        val m = model ?: return base
        val bytes = ByteArrayOutputStream(base.size + 9 + 4 * items.size)
        DataOutputStream(bytes).use { out ->
            out.write(base); out.writeByte(4); out.writeLong(page(m).token)
            for (item in items) out.writeInt(m.itemRows[item.id]?.plus(1) ?: 0)
        }
        return bytes.toByteArray()
    }

    fun failed() { savedIndex = -1; admitted = 0; bandHeight = -1; warm = false }
    fun receipt(window: Long, geometry: IntArray, at: Int, h: Int): Int? {
        val l = checkNotNull(lease)
        val target = geometry[at + 1]
        check(geometry.size - at == if (target < 0) 4 else 6)
        savedIndex = -1; nativeWindow = window; admitted = l.token
        band[0] = geometry[at + 2]; band[1] = geometry[at + 3]; bandHeight = h; warm = true
        if (target < 0) return null
        pendingPlacement = (geometry[at + 4].toLong() shl 32) or (geometry[at + 5].toLong() and 0xffffffffL)
        return target
    }
    private fun current(m: NativeLibraryWindow) = m.source?.let { !it.closed && it.revision == m.revision && it.slots === m.slots } != false
    private fun read(rows: List<String>?, y: Int, index: Int, offset: Int, id: String?, empty: Boolean): Boolean {
        val m = model ?: return false
        val l = lease ?: return false
        if (!current(m) || l.model.source !== m.source || l.model.revision != m.revision || l.model.slots !== m.slots || nativeWindow == 0L || admitted != l.token) return false
        val foreign = if (rows == null || rows === m.orderedIds) null else LibraryWindowWire.keys(rows)
        return LibraryWindowBridge.inspect(nativeWindow, l.token, y, index, offset, id?.toCharArray(), foreign, empty, probe)
    }
    fun measuredIndex(rowId: String): Int? = if (read(null,0,-1,0,rowId,false)) probe[3] else null
    fun measuredTop(rowId: String): Int? = if (read(null,0,-1,0,rowId,false)) probe[4] else null
    fun revealY(rowId: String): Int? = if (read(null,0,-1,0,rowId,false)) probe[4].takeIf { it >= 0 } else null
    private fun status(rows: List<String>, visible: Boolean) =
        visible && model?.let { current(it) && it.slots.isEmpty() } == true && rows.singleOrNull() == "library.status"
    fun position(rows: List<String>, scrollY: Int, hasEmptyStatus: Boolean): IntArray? {
        if (status(rows,hasEmptyStatus)) return intArrayOf(0,scrollY.coerceAtLeast(0))
        if (rows.isEmpty()) return null
        if (read(rows,scrollY,-1,0,null,false) && probe[0] >= 0) return intArrayOf(probe[0],probe[1])
        if (savedIndex < 0 || scrollY != savedY) return null
        val m = model ?: return null
        if (!current(m)) return null
        val matches = m.orderedIds?.let { it === rows || it == rows }
            ?: (m.slots.size == rows.size && rows.indices.all { m.slots[it].id == rows[it] })
        return if (matches) intArrayOf(savedIndex,savedOffset) else null
    }
    fun restoreY(rows: List<String>, index: Int, offset: Int, hasEmptyStatus: Boolean): Int? =
        if (status(rows,hasEmptyStatus)) offset
        else if (read(rows,0,index,offset,null,false)) probe[2].takeIf { it >= 0 } else null

    fun cancelAnchor() {
        val token = pendingPlacement
        pendingPlacement = 0
        if (token != 0L) LibraryWindowBridge.completePlacement(nativeWindow,token,0,false)
    }
    fun placeAnchor(viewport: ScrollView, canPlace: () -> Boolean) {
        val token = pendingPlacement
        val window = nativeWindow
        if (token == 0L) return
        viewport.post {
            if (pendingPlacement == token && nativeWindow == window) {
                pendingPlacement = 0
                val y = LibraryWindowBridge.completePlacement(window,token,viewport.scrollY,canPlace())
                if (y >= 0) viewport.scrollTo(0,y)
            }
        }
    }
    fun update(viewport: ScrollView, active: () -> Boolean) {
        if (model == null || scheduled != null) return
        val run = Runnable {
            scheduled = null; scheduledViewport = null
            val m = model ?: return@Runnable
            val l = lease ?: return@Runnable
            if (!active() || !current(m) || admitted != l.token || !l.matches(m) || viewport.height < 1 || m.slots.isEmpty()) return@Runnable
            if (viewport.isLayoutRequested) { update(viewport,active); return@Runnable }
            val y = viewport.scrollY
            val h = viewport.height
            if (h == bandHeight && y >= band[0] && y <= band[1]) {
                if (warm) clearOnMiss = true
                return@Runnable
            }
            if (!LibraryWindowBridge.poll(nativeWindow,l.token,y,h,clearOnMiss,band)) { bandHeight = -1; return@Runnable }
            clearOnMiss = false; warm = false; bandHeight = h
            if (band[2] >= 0) m.request(m.revision,band[2],band[3])
        }
        scheduled = run; scheduledViewport = viewport; viewport.postOnAnimation(run)
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryWindowBridge
import app.smallthingz.nativecomponents.reverb.CatalogWire

internal data class NativeLibrarySlot(val id: String, val kind: String) : CatalogWire.Row

/** Both lists are immutable snapshots. A prefix replacement retains the exact finished list. */
internal class NativeLibrarySegments<T>(val prefix: List<T>, val finished: List<T>) :
    AbstractList<T>(), java.util.RandomAccess {
    override val size get() = prefix.size + finished.size
    override fun get(index: Int): T =
        if (index < prefix.size) prefix[index] else finished[index - prefix.size]
}

/** Full ordered geometry descriptors, with controls hydrated only for the requested interval and pins. */
internal data class NativeLibraryWindow(
    val revision: Long,
    val slots: List<NativeLibrarySlot>,
    val first: Int,
    val endExclusive: Int,
    val itemRows: Map<String, Int>,
    val request: (Long, Int, Int) -> Unit,
    val onUserScroll: () -> Unit,
    val source: NativeLibraryWindowState? = null,
    val orderedIds: List<String>? = null,
) {
    constructor(revision: Long, slots: List<NativeLibrarySlot>, first: Int, endExclusive: Int,
                itemRows: Map<String, Int>, request: (Long, Int, Int) -> Unit) :
        this(revision, slots, first, endExclusive, itemRows, request, {})
}

// Only the immutable input descriptors and the last native projection cross the app boundary.
// There is no managed ID index, pin union, range clamp, or measured-coordinate policy.
internal object LibraryWindowWire {
    val noKeys = ByteArray(4)
    fun keys(keys: List<String>): ByteArray = if (keys.isEmpty()) noKeys else CatalogWire.keys(keys)
    fun slots(rows: List<NativeLibrarySlot>): ByteArray = CatalogWire.slots(rows)
}

internal class NativeLibraryWindowState : AutoCloseable {
    var closed = false
        private set
    private var handle = 0L
    private fun owner(): Long {
        check(!closed)
        if (handle == 0L) handle = LibraryWindowBridge.open()
        return handle
    }
    private var receipt = IntArray(5)
    val revision get() = (receipt[0].toLong() shl 32) or (receipt[1].toLong() and 0xffffffffL)
    val first get() = receipt[2]
    val endExclusive get() = receipt[3]
    var prefix = emptyList<NativeLibrarySlot>()
        private set
    var finishedSlots = emptyList<NativeLibrarySlot>()
        private set
    var slots = emptyList<NativeLibrarySlot>()
        private set
    var ids = emptyList<String>()
        private set
    private class Ids(val input: List<NativeLibrarySlot>) : AbstractList<String>(), java.util.RandomAccess {
        override val size get() = input.size
        override fun get(index: Int) = input[index].id
    }
    private var tailIds: List<String> = emptyList()
    fun replace(next: List<NativeLibrarySlot>) = replace(emptyList(), next)
    fun replace(head: List<NativeLibrarySlot>, finished: List<NativeLibrarySlot>) {
        // Reference or structural equality admits reuse of immutable caller buffers, not a range decision.
        val sameTail = finishedSlots === finished || finishedSlots == finished
        if (sameTail && (prefix === head || (head.isEmpty() && prefix.isEmpty()))) return
        val h = if (prefix === head) null else LibraryWindowWire.slots(head)
        val t = if (sameTail) null else LibraryWindowWire.slots(finished)
        val result = LibraryWindowBridge.publish(owner(), h, t, LibraryWindowWire.noKeys, 0)
        // Native publication compares a serialized prefix exactly. An equal replacement
        // must retain the prior Kotlin snapshot, IDs, range, and projection.
        if (result[0] == receipt[0] && result[1] == receipt[1]) return
        if (!sameTail) { finishedSlots = finished; tailIds = Ids(finished) }
        prefix = head
        slots = NativeLibrarySegments(prefix, finishedSlots)
        ids = NativeLibrarySegments(Ids(prefix), tailIds)
        receipt = result
    }
    fun request(expected: Long, start: Int, end: Int): Boolean {
        receipt = LibraryWindowBridge.request(owner(), expected, start, end, LibraryWindowWire.noKeys, 0) ?: return false
        return true
    }
    fun project(keys: List<String>, pins: Int): IntArray =
        if (keys.isEmpty()) receipt else LibraryWindowBridge.publish(owner(), null, null, LibraryWindowWire.keys(keys), pins)
    fun indexOf(key: String): Int? = project(listOf(key), 0)[5].takeIf { it >= 0 }

    fun retain(model: NativeLibraryWindow): Long? =
        if (!closed && model.slots === slots && model.revision == revision && model.first == first && model.endExclusive == endExclusive)
            LibraryWindowBridge.retainPage(owner(), revision, first, endExclusive) else null
    fun release(token: Long) { if (!closed) LibraryWindowBridge.releasePage(token) }
    override fun close() {
        if (closed) return
        closed = true
        if (handle != 0L) LibraryWindowBridge.close(handle)
        handle = 0
    }
}

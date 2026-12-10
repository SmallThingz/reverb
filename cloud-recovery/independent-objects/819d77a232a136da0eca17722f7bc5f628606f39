package app.smallthingz.reverb

internal data class NativeLibrarySlot(val id: String, val kind: String)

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
) {
    constructor(revision: Long, slots: List<NativeLibrarySlot>, first: Int, endExclusive: Int,
                itemRows: Map<String, Int>, request: (Long, Int, Int) -> Unit) :
        this(revision, slots, first, endExclusive, itemRows, request, {})
}

internal class NativeLibraryWindowState {
    var slots = emptyList<NativeLibrarySlot>()
        private set
    var revision = 0L
        private set
    var first = 0
        private set
    var endExclusive = 0
        private set
    private var finished = emptyList<NativeLibrarySlot>()
    val finishedSlots: List<NativeLibrarySlot> get() = finished
    private var finishedIds = emptyList<String>()
    private var finishedIndex = emptyMap<String, Int>()
    private var prefix = emptyList<NativeLibrarySlot>()
    private var prefixIndex = emptyMap<String, Int>()
    val ids: List<String> get() = orderedIds
    private var orderedIds = emptyList<String>()

    fun replace(next: List<NativeLibrarySlot>) {
        replace(emptyList(), next)
    }

    fun replace(nextPrefix: List<NativeLibrarySlot>, nextFinished: List<NativeLibrarySlot>) {
        val sameFinished = finished === nextFinished || finished == nextFinished
        if (sameFinished && prefix == nextPrefix) return
        val anchor = slots.getOrNull(first)?.id
        val count = (endExclusive - first).takeIf { it > 0 } ?: 32
        if (!sameFinished) {
            finished = nextFinished
            finishedIds = finished.map { it.id }
            finishedIndex = finishedIds.withIndex().associate { it.value to it.index }
        }
        prefix = nextPrefix
        val prefixIds = prefix.map { it.id }
        prefixIndex = prefixIds.withIndex().associate { it.value to it.index }
        slots = NativeLibrarySegments(prefix, finished)
        orderedIds = NativeLibrarySegments(prefixIds, finishedIds)
        revision++
        first = (anchor?.let(::indexOf) ?: first).coerceIn(0, (slots.size - count).coerceAtLeast(0))
        endExclusive = (first.toLong() + count).coerceAtMost(slots.size.toLong()).toInt()
    }

    fun indexOf(id: String) = prefixIndex[id] ?: finishedIndex[id]?.let { prefix.size + it }
    fun request(expected: Long, start: Int, end: Int): Boolean {
        if (expected != revision || start < 0 || start >= end || end > slots.size ||
            (first == start && endExclusive == end)) return false
        first = start
        endExclusive = end
        return true
    }

    fun indices(vararg pins: Int?): List<Int> {
        val outside = pins.filterNotNull().distinct().filter { it in slots.indices && it !in first until endExclusive }
        return if (outside.isEmpty()) (first until endExclusive).toList()
        else (outside + (first until endExclusive)).sorted()
    }
}

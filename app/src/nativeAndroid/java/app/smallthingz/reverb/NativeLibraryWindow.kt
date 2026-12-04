package app.smallthingz.reverb

internal data class NativeLibrarySlot(val id: String, val kind: String)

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
    private var indexById = emptyMap<String, Int>()
    val ids: List<String> get() = orderedIds
    private var orderedIds = emptyList<String>()

    fun replace(next: List<NativeLibrarySlot>) {
        if (slots == next) return
        val anchor = slots.getOrNull(first)?.id
        val count = (endExclusive - first).takeIf { it > 0 } ?: 32
        slots = next
        orderedIds = next.map { it.id }
        indexById = orderedIds.withIndex().associate { it.value to it.index }
        revision++
        first = (anchor?.let(indexById::get) ?: first).coerceIn(0, (next.size - count).coerceAtLeast(0))
        endExclusive = (first.toLong() + count).coerceAtMost(next.size.toLong()).toInt()
    }

    fun indexOf(id: String) = indexById[id]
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

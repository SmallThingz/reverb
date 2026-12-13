package app.smallthingz.reverb

/**
 * One Activity Result launcher has one outstanding request. Retiring an activation keeps that
 * request occupied until its callback returns, so an old result cannot become a newer selection.
 * Only already-validated, permission-retained canonical tree URIs enter pendingTreeUri.
 */
internal class SettingsDirectoryPickerState private constructor(
    restored: Int,
    private var pendingTreeUri: String?,
) {
    constructor(panelActive: Boolean) : this(if (panelActive) 1 else 0, null)

    private var state = LibraryRouter.route(0x53540003, restored)
    val acceptsResult: Boolean get() = state and 16 != 0
    val hasPendingSelection: Boolean get() = state and 32 != 0

    // Only state bits and presence cross JNI. Ignore duplicate callbacks rather
    // than overwriting an accepted value still waiting on its durable baseline.
    private fun send(event: Int, value: String? = null): Int {
        state = LibraryRouter.route(0x53540003, (state and 15) or (event shl 4))
        if (state and 8 == 0) pendingTreeUri = null
        else if (state and 128 != 0) pendingTreeUri = value
        return state
    }

    fun setPanelActive(active: Boolean) { send(if (active) 1 else 2) }
    fun beginRequest(): Boolean = send(3) and 64 != 0
    fun retire() { send(4) }
    fun receiveResult(canonicalTreeUri: String?) {
        send(if (canonicalTreeUri == null) 5 else 6, canonicalTreeUri)
    }

    fun takePendingResult(hydrated: Boolean): String? {
        val result = pendingTreeUri ?: return null
        return if (send(if (hydrated) 8 else 7) and 256 != 0) result else null
    }

    fun save(): List<Any> = listOf(state and 1 != 0, state and 2 != 0, state and 4 != 0, pendingTreeUri.orEmpty())

    companion object {
        fun restore(saved: List<Any>): SettingsDirectoryPickerState {
            val value = (saved[3] as String).takeIf { it.isNotEmpty() }
            val flags = (if (saved[0] as Boolean) 1 else 0) or (if (saved[1] as Boolean) 2 else 0) or
                (if (saved[2] as Boolean) 4 else 0) or (if (value != null) 8 else 0)
            return SettingsDirectoryPickerState(flags, value)
        }
    }
}

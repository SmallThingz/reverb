package app.smallthingz.reverb

internal data class TileCapacity(val maximumSeconds: Int, val retainedSeconds: Double?)

/** Both choices share one format limit and one coherent retention snapshot. */
internal data class TileCapacities(
    val maximumSeconds: Int,
    val loopingSeconds: Double?,
    val oneShotSeconds: Double?,
) {
    fun forBuffer(buffer: ReverbService.BufferSlot) = TileCapacity(maximumSeconds,
        if (buffer == ReverbService.BufferSlot.LOOPING) loopingSeconds else oneShotSeconds)
}

/** Keep the wheel mounted during refresh without treating its old limits as save authority. */
internal class TileCapacityLoad {
    internal class Request(val revision: Long)
    private var request: Request? = null
    private var readyRevision: Long? = null
    var visible: TileCapacities? = null
        private set

    // One quantization per accepted capacity, never during wheel binding or input.
    var wheelMaximum = 1
        private set

    fun begin(revision: Long?): Request? {
        readyRevision = null
        return revision?.let(::Request).also { request = it }
    }

    fun isCurrent(candidate: Request, liveRevision: Long?): Boolean =
        admit(candidate, liveRevision, 1) != 0

    private fun admit(candidate: Request, liveRevision: Long?, maximum: Int): Int =
        LibraryRouter.quickTileCapacity(request === candidate && liveRevision != null,
            candidate.revision, liveRevision ?: 0L, maximum)

    fun finish(candidate: Request, liveRevision: Long?, capacities: TileCapacities): Boolean {
        val admittedMaximum = admit(candidate, liveRevision, capacities.maximumSeconds)
        if (admittedMaximum == 0) return false
        wheelMaximum = admittedMaximum
        if (visible != capacities) visible = capacities
        readyRevision = candidate.revision
        return true
    }

    fun ready(liveRevision: Long?): TileCapacities? =
        visible.takeIf { liveRevision != null && readyRevision == liveRevision }
}

/** Drafts and accepted mutations belong to the Settings screen, not a recycled lazy item. */
internal class QuickSettingsTileEditorTarget {
    // Native creation-frame wire. Only scalar projection and test setup use
    // these accessors; edit admission and gesture generations live in Rust.
    private val draft = longArrayOf(LOOPING or DEFAULT_QUICK_SAVE_SECONDS.toLong(), 0L, 0L, 0L, 0L)
    internal val buffer get() = if (draft[0] and LOOPING == 0L)
        ReverbService.BufferSlot.ONE_SHOT else ReverbService.BufferSlot.LOOPING
    internal var seconds: Int
        get() = draft[0].toInt()
        set(value) { draft[0] = (draft[0] and SECONDS.inv()) or (value.toLong() and SECONDS) }
    internal var busy: Boolean
        get() = draft[0] and BUSY != 0L
        set(value) { draft[0] = if (value) draft[0] or BUSY else draft[0] and BUSY.inv() }
    internal var editRevision: Long
        get() = draft[1]
        set(value) { draft[1] = value }

    internal fun selectBuffer(selected: ReverbService.BufferSlot): Boolean =
        edit(0, value = selected.storageCode.toInt())

    internal fun changeSeconds(seconds: Int, maximum: Int, parentRevision: Long): NotificationDurationCommit? =
        if (edit(1, seconds, maximum, parentRevision)) NotificationDurationCommit(seconds, draft[4]) else null

    internal fun wheelOwner(parentRevision: Long): Long {
        // An unchanged native receipt needs no JNI on a view rebind.
        if (draft[0] and WHEEL_RECEIPT == 0L || draft[2] != parentRevision || draft[3] != draft[1]) {
            check(edit(2, parent = parentRevision))
        }
        return draft[4]
    }

    internal fun beginSave(ready: Boolean): Boolean = edit(3, facts = if (ready) 1 else 0)

    private fun edit(op: Int, value: Int = 0, maximum: Int = 0, parent: Long = 0L, facts: Int = 0): Boolean {
        val result = LibraryRouter.quickTileDraft(draft, op, value, maximum, parent, facts)
        check(result >= 0)
        return result != 0
    }

    /** Only values cross Activity recreation; each replacement gets new edit/gesture ownership. */
    internal fun saveDraft(): List<Any> = listOf(
        1, buffer.storageCode.toInt(), seconds,
        "", // Keep the creation-draft format compatible with previously saved state.
    )

    companion object {
        private const val SECONDS = 0xffff_ffffL
        private const val LOOPING = 1L shl 32
        private const val BUSY = 1L shl 33
        private const val WHEEL_RECEIPT = 1L shl 34

        internal fun restoreDraft(saved: List<Any>): QuickSettingsTileEditorTarget? = runCatching {
            require(saved.size == 4 && saved[0] == 1)
            val buffer = saved[1] as Int
            val seconds = saved[2] as Int
            val target = QuickSettingsTileEditorTarget()
            require(target.edit(4, seconds, buffer))
            // Older versions stored an existing tile id here. Never restore
            // an edit as a new tile.
            require(saved[3] == "")
            target
        }.getOrNull()
    }
}

/** Reject callbacks belonging to a parent draft that changed before recomposition. */
internal fun quickSettingsTileActionRevision(renderedRevision: Long, currentRevision: Long?): Long? =
    currentRevision?.takeIf { it == renderedRevision }

internal class QuickSettingsTileDeleteTarget(val option: QuickSaveTileOption, val editRevision: Long) {
    fun canConfirm(
        currentTarget: QuickSettingsTileDeleteTarget?,
        currentRevision: Long?,
        currentOption: QuickSaveTileOption?,
        sheetReady: Boolean,
        mutationAvailable: Boolean,
    ): Boolean = currentTarget === this && currentRevision == editRevision &&
        currentOption == option && sheetReady && mutationAvailable
}

internal class QuickSettingsTilesEditorState private constructor(restored: QuickSettingsTileEditorTarget?) {
    constructor() : this(null)

    private var pendingDraft = restored
    internal var target: QuickSettingsTileEditorTarget? = null
    internal var deleting: QuickSettingsTileDeleteTarget? = null
    internal var deletingBusy = false
    internal var pinning: Any? = null
    val mutationInProgress: Boolean get() = target?.busy == true || deletingBusy
    val editorOpen: Boolean get() = pendingDraft != null || target != null || deleting != null || mutationInProgress

    fun closeEditor(): Boolean {
        if (mutationInProgress) return false
        pendingDraft = null
        target = null
        deleting = null
        return true
    }

    /** A pending restore survives another rotation, but never restores an accepted mutation. */
    fun save(panelActive: Boolean): List<Any> {
        if (!panelActive || mutationInProgress || deleting != null || pinning != null) return emptyList()
        return (target ?: pendingDraft)?.saveDraft().orEmpty()
    }

    /** Called only after the replacement Settings owner finishes its fresh parent hydration. */
    fun restorePendingDraft(parentReady: Boolean): Boolean {
        if (!parentReady) return false
        val restored = pendingDraft ?: return false
        pendingDraft = null
        if (target != null || deleting != null || pinning != null || mutationInProgress) return false
        target = restored
        return true
    }

    companion object {
        fun restore(saved: List<Any>) = QuickSettingsTilesEditorState(
            QuickSettingsTileEditorTarget.restoreDraft(saved),
        )
    }
}


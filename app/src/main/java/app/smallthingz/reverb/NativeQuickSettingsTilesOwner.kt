package app.smallthingz.reverb

import android.content.Context
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class NativeQuickTilesInputs(
    val active: Boolean,
    val interactionReady: Boolean,
    val durationSubmissionAllowed: Boolean,
    val editRevision: Long,
)

private const val TILES = 0x51540000
private fun NativeQuickTilesInputs.facts(lifecycle: Lifecycle, idle: Boolean): Int =
    (if (interactionReady) 1 else 0) or
        (if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) 2 else 0) or
        (if (idle) 4 else 0) or (if (durationSubmissionAllowed) 8 else 0)

@JvmInline internal value class TileSectionChrome(val bits: Int) {
    val interactive get() = bits and 1 != 0
    val rowsEnabled get() = bits and 2 != 0
    val showCreate get() = bits and 4 != 0
    val createEnabled get() = bits and 8 != 0
    val loading get() = bits and 16 != 0
    val applyFirst get() = bits and 32 != 0
    fun showPin(slot: Int) = bits and (256 shl slot) != 0
    fun showAdd(slot: Int) = bits and (65536 shl slot) != 0
}

// Match observations to the rendered revision, not the latest option for a reused slot.
// Two bits per slot: 0 absent, otherwise the durable observation ordinal plus one.
// The top byte records which revisions match; stale observations cannot hide Setup.
internal fun tileObservationFacts(options: List<QuickSaveTileOption>,
    observations: Map<Int, QuickSaveTileAddedObservation>): Int {
    var facts = 0
    for (index in options.indices) {
        val option = options[index]
        val observed = observations[option.slot]
        val state = observed?.state ?: QuickSaveTileAddedState.UNKNOWN
        facts = facts or ((state.ordinal + 1) shl (8 + 2 * option.slot))
        if (observed?.revision == option.revision) facts = facts or (1 shl (24 + option.slot))
    }
    return facts
}

@JvmInline internal value class TileEditorChrome(val bits: Int) {
    val enabled get() = bits and 1 != 0
    val showWheel get() = bits and 2 != 0
    val wheelEnabled get() = bits and 4 != 0
    val saveEnabled get() = bits and 8 != 0
    val cancelEnabled get() = bits and 16 != 0
    val loading get() = bits and 32 != 0
    val unavailable get() = bits and 64 != 0
    val reduceDuration get() = bits and 128 != 0
    val saveAnyway get() = bits and 256 != 0
}

/**
 * Direct owner of released QuickSettingsTilesControls effects/actions. Existing editor state remains
 * the sole draft/accepted-mutation state. No tile editing or optimistic durable state is introduced.
 * The caller owns this at the keyed Settings section lifetime, not at an individual row lifetime.
 */
internal class NativeQuickSettingsTilesOwner(
    private val context: Context,
    val lifecycle: Lifecycle,
    parentScope: CoroutineScope,
    val editorState: QuickSettingsTilesEditorState,
    initial: NativeQuickTilesInputs,
    private val readActionRevision: () -> Long?,
    private val readSheetActionRevision: () -> Long?,
    private val readEditRevision: () -> Long?,
    private val readSheetEditRevision: () -> Long?,
) : AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private var attached = true
    private var started = false
    private var refreshKey: Pair<Boolean, Boolean>? = null
    private var changed: () -> Unit = {}
    var inputs = initial
        private set
    var inline: NativeQuickTileInlineOwner? = null
        private set
    val options get() = QuickSaveTileOptions.options.value
    val failure get() = QuickSaveTileOptions.error.value
    val observationFailure get() = QuickSaveTileOptions.addedStateError.value
    val observations get() = QuickSaveTileOptions.addedStates.value
    // Project once per bind, not once per tile. Re-read before an action:
    // a stale render is never permission to edit a replacement draft.
    fun chrome(count: Int = options?.size ?: -1, rows: Int = 0): TileSectionChrome {
        val current = quickSettingsTileActionRevision(inputs.editRevision, readSheetActionRevision()) != null
        val flags = inputs.facts(lifecycle, editorState.pinning == null && !editorState.mutationInProgress) or
            (if (inputs.active) 16 else 0) or (if (current) 32 else 0) or
            (if (editorState.editorOpen) 64 else 0) or (if (failure != null) 128 else 0)
        return TileSectionChrome(LibraryRouter.duration(TILES, count, QUICK_SAVE_TILE_COUNT, flags or rows))
    }

    /** Install only after the renderer exists; callbacks read this owner, never copy its state. */
    fun start(onChanged: () -> Unit) {
        check(attached)
        changed = onChanged
        if (!started) {
            started = true
            scope.launch { QuickSaveTileOptions.options.collect { notifyChanged() } }
            scope.launch { QuickSaveTileOptions.error.collect { notifyChanged() } }
            scope.launch { QuickSaveTileOptions.addedStates.collect { notifyChanged() } }
            scope.launch { QuickSaveTileOptions.addedStateError.collect { notifyChanged() } }
            scope.launch {
                lifecycle.currentStateFlow.collect {
                    inline?.bind(inputs)
                    notifyChanged()
                }
            }
        }
        bind(inputs)
    }

    fun bind(next: NativeQuickTilesInputs) {
        check(attached)
        inputs = next
        reconcileInline()
        val previous = refreshKey
        if (previous == null || previous.first != next.active || previous.second != next.interactionReady) {
            refreshKey = next.active to next.interactionReady
            if (next.active && next.interactionReady) QuickSaveTileOptions.refresh(context)
        }
        inline?.bind(next)
    }

    private fun actionRevision(): Long? =
        quickSettingsTileActionRevision(inputs.editRevision, readActionRevision())?.takeIf {
            inputs.active && inputs.interactionReady &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                editorState.pinning == null && !editorState.mutationInProgress
        }

    fun openCreation() {
        if (!chrome().rowsEnabled || actionRevision() == null || readEditRevision() != inputs.editRevision) return
        editorState.target = QuickSettingsTileEditorTarget()
        notifyChanged()
    }

    fun add(option: QuickSaveTileOption) {
        if (!chrome().rowsEnabled || actionRevision() == null) return
        if (options?.find { it.slot == option.slot } != option ||
            quickSaveTileAddedState(option, observations) == QuickSaveTileAddedState.ADDED) return
        val request = Any()
        editorState.pinning = request
        notifyChanged()
        requestQuickTile(context, option) { result ->
            if (editorState.pinning === request) {
                editorState.pinning = null
                AppFeedbackCenter.post(result)
                notifyChanged()
            }
        }
    }

    fun requestDelete(option: QuickSaveTileOption) {
        val revision = actionRevision() ?: return
        if (chrome().rowsEnabled && options?.find { it.slot == option.slot } == option) {
            editorState.deleting = QuickSettingsTileDeleteTarget(option, revision)
            notifyChanged()
        }
    }

    fun dismissDelete(target: QuickSettingsTileDeleteTarget) {
        // A queued Cancel/Back from an old sheet must not retire its replacement.
        if (attached && editorState.deleting === target && !editorState.deletingBusy) {
            editorState.deleting = null
            notifyChanged()
        }
    }

    /** sheetReady comes from the actual sheet lifecycle/window, including attachment on dispatch. */
    fun canConfirmDelete(target: QuickSettingsTileDeleteTarget, sheetReady: Boolean): Boolean =
        target.canConfirm(editorState.deleting, readSheetActionRevision(),
            options?.find { it.slot == target.option.slot }, sheetReady,
            inputs.active && inputs.interactionReady && editorState.pinning == null &&
                !editorState.mutationInProgress && failure == null)

    fun confirmDelete(target: QuickSettingsTileDeleteTarget, sheetReady: Boolean) {
        if (!canConfirmDelete(target, sheetReady)) return
        editorState.deletingBusy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    withContext(Dispatchers.IO) {
                        QuickSaveTileOptions.remove(context.applicationContext, target.option)
                    }
                    AppFeedbackCenter.post(context.getString(R.string.tiles_ui_deleted))
                } catch (error: Exception) {
                    AppFeedbackCenter.post(actionableErrorMessage(context, context.getString(R.string.tile_save_failed), error),
                        FeedbackTone.ERROR)
                } finally {
                    editorState.deletingBusy = false
                    if (editorState.deleting === target) editorState.deleting = null
                    notifyChanged()
                }
            }
        }
        notifyChanged()
    }

    fun retry() {
        if (chrome().interactive && actionRevision() != null) QuickSaveTileOptions.refresh(context)
    }

    private fun reconcileInline() {
        val target = editorState.target?.takeIf { inputs.active }
        if (inline?.target === target) return
        inline?.close()
        inline = target?.let {
            NativeQuickTileInlineOwner(context, lifecycle, scope, editorState, it, inputs,
                readEditRevision, readSheetEditRevision, ::notifyChanged).also { owner -> owner.bind(inputs) }
        }
    }

    private fun notifyChanged() {
        if (!attached) return
        reconcileInline()
        changed()
    }

    override fun close() {
        if (!attached) return
        attached = false
        changed = {}
        inline?.close()
        inline = null
        // The accepted UNDISPATCHED/NonCancellable mutation completes exactly as in the source.
        scope.cancel()
    }
}

/** Released QuickTileInlineEditor effects and callbacks, with explicit native render notifications. */
internal class NativeQuickTileInlineOwner(
    private val context: Context,
    private val lifecycle: Lifecycle,
    parentScope: CoroutineScope,
    private val owner: QuickSettingsTilesEditorState,
    val target: QuickSettingsTileEditorTarget,
    initial: NativeQuickTilesInputs,
    private val readEditRevision: () -> Long?,
    private val readDraftRevision: () -> Long?,
    private val changed: () -> Unit,
) : AutoCloseable {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private var attached = true
    private var inputs = initial
    private var loadJob: Job? = null
    private var loadLifecycle: Lifecycle.State? = null
    private var loadRetry = 0L
    private var retry = 0L
    val capacityLoad = TileCapacityLoad()
    val durationInteraction = NotificationDurationInteractionState()
    var message: String? = null
        private set
    var shortened: TileCapacity? = null
        private set
    val renderedRevision get() = inputs.editRevision
    val capacityReady get() = capacityLoad.ready(inputs.editRevision) != null

    fun chrome(interactive: Boolean = true): TileEditorChrome {
        val flags = inputs.facts(lifecycle, !target.busy) or
            (if (interactive) 16 else 0) or (if (capacityReady) 32 else 0) or
            (if (durationInteraction.pending) 64 else 0) or (if (message != null) 128 else 0) or
            (if (shortened != null) 256 else 0) or (capacityLoad.wheelMaximum shl 9)
        return TileEditorChrome(LibraryRouter.duration(TILES + 1, target.seconds,
            capacityLoad.visible?.maximumSeconds ?: -1, flags))
    }

    private fun admission(): Long? = readEditRevision()?.takeIf {
        owner.target === target && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    }
    private fun draftAdmission(): Long? = readDraftRevision()?.takeIf {
        attached && owner.target === target && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    }

    fun bind(next: NativeQuickTilesInputs) {
        if (!attached) return
        val previous = inputs
        inputs = next
        val state = lifecycle.currentState
        if (loadLifecycle == state && loadRetry == retry &&
            previous.interactionReady == next.interactionReady &&
            previous.durationSubmissionAllowed == next.durationSubmissionAllowed &&
            previous.editRevision == next.editRevision) return
        loadLifecycle = state
        loadRetry = retry
        loadJob?.cancel()
        val request = capacityLoad.begin(draftAdmission())
        shortened = null
        if (request == null) return
        loadJob = scope.launch {
            try {
                val read = withContext(Dispatchers.IO) { readTileCapacities(context.applicationContext) }
                if (currentCoroutineContext().isActive &&
                    capacityLoad.finish(request, draftAdmission(), read)) {
                    message = null
                    changed()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (currentCoroutineContext().isActive && capacityLoad.isCurrent(request, draftAdmission())) {
                    message = actionableErrorMessage(context, context.getString(R.string.tile_save_failed), error)
                    changed()
                }
            }
        }
    }

    fun dismiss() {
        if (!target.busy && owner.target === target) {
            owner.closeEditor()
            changed()
        }
    }

    fun selectBuffer(buffer: ReverbService.BufferSlot): Boolean {
        val revision = admission() ?: return false
        if (!chrome().enabled || !target.selectBuffer(buffer)) return false
        shortened = null
        message = null
        if (capacityLoad.ready(revision) == null) {
            retry++
            bind(inputs)
        }
        changed()
        return true
    }

    fun wheelOwner(maximum: Int): Long? = admission()?.takeIf {
        attached && !target.busy &&
            capacityLoad.ready(it) != null && capacityLoad.wheelMaximum == maximum
    }?.let(target::wheelOwner)

    fun changeSeconds(seconds: Int): NotificationDurationCommit? {
        val revision = admission()
        if (!chrome().enabled || revision == null || capacityLoad.ready(revision) == null) return null
        // The binding already applied wire quantization and the admitted wheel maximum.
        if (seconds !in 1..capacityLoad.wheelMaximum) return null
        target.editRevision++
        target.seconds = seconds
        shortened = null
        message = null
        val result = NotificationDurationCommit(target.seconds, target.wheelOwner(revision))
        // The wheel publishes after committing its binding, never rebind it mid-commit.
        return result
    }

    fun interactionChanged() { if (attached) changed() }

    fun save() {
        if (durationInteraction.pending) return
        val revision = admission() ?: return
        if (target.busy || capacityLoad.ready(revision) == null) return
        val buffer = target.buffer
        val seconds = target.seconds
        val confirmed = shortened
        target.busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    val freshCapacities = withContext(Dispatchers.IO) {
                        readTileCapacities(context.applicationContext)
                    }
                    if (admission() != revision) {
                        AppFeedbackCenter.post(context.getString(R.string.tiles_ui_save_interrupted),
                            FeedbackTone.ERROR)
                        return@withContext
                    }
                    val refresh = capacityLoad.begin(revision)!!
                    capacityLoad.finish(refresh, admission(), freshCapacities)
                    val fresh = freshCapacities.forBuffer(buffer)
                    // Positive retained time truncates to whole seconds for both
                    // comparison and display. Confirmation compares the exact snapshot.
                    val retained = fresh.retainedSeconds?.toInt() ?: -1
                    val review = if (confirmed == fresh) TILES + 3 else TILES + 2
                    when (LibraryRouter.duration(review, seconds, fresh.maximumSeconds, retained)) {
                        1 -> message = context.getString(
                            R.string.tiles_ui_maximum, formatDurationInput(fresh.maximumSeconds))
                        2 -> message = context.getString(R.string.tiles_ui_disabled_buffer)
                        3 -> {
                            shortened = fresh
                            message = context.getString(R.string.tiles_ui_shorter,
                                if (retained < 1) context.getString(R.string.tiles_ui_less_than_second)
                                else formatDurationInput(retained))
                        }
                        4 -> {
                            val (amount, unit) = quickTileAmountAndUnit(seconds)
                            withContext(Dispatchers.IO) {
                                QuickSaveTileOptions.create(context.applicationContext, buffer, amount, unit)
                            }
                            if (owner.target === target) owner.target = null
                            AppFeedbackCenter.post(context.getString(R.string.tiles_ui_saved))
                        }
                        else -> error("Unknown tile review decision")
                    }
                } catch (error: Exception) {
                    val text = actionableErrorMessage(context, context.getString(R.string.tile_save_failed), error)
                    if (attached) message = text else AppFeedbackCenter.post(text, FeedbackTone.ERROR)
                } finally {
                    target.busy = false
                    changed()
                }
            }
        }
        changed()
    }

    override fun close() {
        if (!attached) return
        attached = false
        scope.cancel()
    }
}

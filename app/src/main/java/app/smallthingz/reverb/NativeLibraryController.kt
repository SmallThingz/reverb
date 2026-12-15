package app.smallthingz.reverb

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.platform.AccessibilityManager
import smallthingz.ui.util.closePreservingPrimaryFailure
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.nativeui.LibraryNativeListState
import app.smallthingz.reverb.nativeui.RecordingIdSnapshot
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal data class NativeLibraryCallbacks(
    val onSelectionActiveChange: (Boolean) -> Unit = {},
    val onExpandedRecordingActiveChange: (Boolean) -> Unit = {},
    val onVisibleRecordingsChanged: (List<RecordingEntity>) -> Unit = {},
    val onParentRefreshRequested: () -> Unit = {},
    val onUndoVisibleChange: (Boolean) -> Unit = {},
)
internal data class NativeLibraryInput(
    val active: Boolean,
    val initialRecordings: List<RecordingEntity>,
    val callbacks: NativeLibraryCallbacks,
)
internal data class NativeLibraryUndoNotice(val message: String, val window: Long)
internal data class NativeLibraryPresentation(
    val list: LibraryNativeListState,
    val recordings: List<RecordingEntity>,
    val hasLoaded: Boolean,
    val loadFailed: Boolean,
    val isRefreshing: Boolean,
    val selectedCount: Int,
    val selectionHasBusyMutation: Boolean,
    val acceptsDeletions: Boolean,
    val undo: NativeLibraryUndoNotice?,
    val menuRecording: RecordingEntity?,
    val renameRecording: RecordingEntity?,
    val infoRecording: RecordingEntity?,
)

/**
 * FilesScreen's retained owner, separated from its rendering. Existing repository, refresh queue,
 * deletion phase/receipt and share-delivery implementations stay authoritative. One owner survives
 * hidden Library; close is actual source composition disposal, never temporary screen inactivity.
 */
internal class NativeLibraryController(
    private val context: Context,
    private val hostView: View,
    private val lifecycleOwner: LifecycleOwner,
    parentScope: CoroutineScope,
    private val frames: MonotonicFrameClock,
    private val accessibilityManager: AccessibilityManager?,
    initial: NativeLibraryInput,
    private val submitBackgroundDeletion: (Context, List<RecordingEntity>) -> Deferred<RecordingDeletionBatchResult> =
        RecordingRepository::deleteInBackground,
    private val playbackState: StateFlow<RecordingPlaybackState> = RecordingPlayback.state,
    private val refreshRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::refresh,
    private val planDeletion: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan =
        RecordingDeletionConsent::planDeletion,
    private val enqueueDeletionPrompt: (List<RecordingDeletionConsentTarget>) -> Deferred<Unit> =
        RecordingDeletionConsent::enqueueImmediate,
    private val publish: (NativeLibraryPresentation) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val main = Handler(Looper.getMainLooper())
    private val resources get() = context.resources
    private var input = initial
    private var closed = false
    private var deliveryPosted = false
    private val delivery = Runnable { deliveryPosted = false; if (!closed) deliver() }
    private var visibleDirty = true
    private var recordings by observed(librarySnapshotWithoutWaveformTrust(initial.initialRecordings), ::visibleChanged)
    // Rust owns catalog publication and first-entry deferral. The real queue,
    // refresh generation, spinner retirement and storage proof stay ordered here.
    private var catalog = 0
    private val hasLoaded get() = catalog and 1 != 0
    private val loadFailed get() = catalog and 4 != 0
    private val refreshGeneration = LibraryRefreshGeneration { stepCatalog(if (it) 8 else 9) }
    private var selectionSnapshot: RecordingIdSnapshot? = null
    private val selectedIds = ObservedRecordingMap { selectionSnapshot = null; invalidate() }
    private val pendingDeletions = ObservedRecordingMap(::visibleChanged)
    private val localTrimBusyOwners = mutableMapOf<Any, String>()
    private var localTrimBusyIds = emptySet<String>()
    private val deletionState = LibraryDeletionState()
    private var consent = 0
    private val checkingDeletionConsent get() = consent and 1 != 0
    private val leftDuringDeletionCheck get() = consent and 2 != 0
    private val awaitingDeletionPrompt get() = consent and 4 != 0
    private var deletionPlaybackTargets = emptyList<RecordingEntity>()
    private var renameRecording by observed<RecordingEntity?>(null)
    private var infoRecording by observed<RecordingEntity?>(null)
    private var expandedRecordingOwner by observed<InlinePlaybackRowOwner?>(null)
    private var openingPlayback = playbackState.value.takeIf { initial.active && it.playing }
    private var playbackRestoreCatalog: List<RecordingEntity>? = null
    private var playbackRestoreReveal: RecordingEntity? = null
    private var automaticPlaybackOwner: InlinePlaybackRowOwner? = null
    private var playingRecording = playbackState.value.let { state -> state.recording.takeIf { state.playing } }
    private var trimRequestRecordingId by observed<String?>(null)
    private var undoNotice by observed<NativeLibraryUndoNotice?>(null)
    private val deletionJob = arrayOfNulls<Job>(1)
    private val backgroundDeletionReceipt = arrayOfNulls<Deferred<RecordingDeletionBatchResult>>(1)
    private val shareJob = arrayOfNulls<Job>(1)
    private val shareGeneration = intArrayOf(0)
    private val shareDelivery = arrayOfNulls<RecordingOpenResultDelivery<Intent>>(1)
    private val refreshQueue = LibraryRefreshQueue(scope) { input.active }
    private var contextMenuRecordingId by observed<String?>(null)
    private var activeMutationRecordingIds = emptySet<String>()
    private var activeEffect: Job? = null
    private var initialEffect: Job? = null
    private var installedLifecycle: LifecycleEventObserver? = null
    private val playbackRoute = RecordingPlaybackRoute()
    private var beforeRequestedPlayback: (() -> Unit)? = null
    private var playbackRequestFinished: ((RecordingEntity?) -> Unit)? = null
    private val focusObserver = hostView.viewTreeObserver
    private val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) {
            shareDelivery[0]?.foregroundChanged()
            if (playbackRoute.request != null) invalidate()
        }
    }
    private var lastVisible: List<RecordingEntity>? = null
    private var lastListItems: List<LibraryListItem> = emptyList()
    private var finishedListItems: List<LibraryListItem> = emptyList()
    private var dateHeadersDirty = true
    private var visibleRecordingIdentities = emptyMap<String, String>()
    private var pendingSaves = DurableSaveJobs.state.value
    private var pendingOutputIdentities = pendingSaveOutputIdentities(pendingSaves)
    private var pendingItemsDirty = true
    private var saveJobsReadiness = DurableSaveJobs.readiness.value
    private var visibleEffect: Job? = null
    private var lastSelectionActive: Boolean? = null
    private var selectionEffect: Job? = null
    private var lastExpandedId: String? = null
    private var expandedEffectStarted = false
    private var expandedEffect: Job? = null

    init {
        focusObserver.addOnWindowFocusChangeListener(focusListener)
        installLifecycle(initial.active)
        scope.launch {
            RecordingDeletionConsent.completions.collect { revision ->
                if (revision > 0 && input.active) refresh(showSpinner = false)
            }
        }
        // collectAsState is whole-owner collection in the released implementation, not STARTED-only.
        scope.launch {
            recordingMutations.activeIds.collect { activeMutationRecordingIds = it; invalidate() }
        }
        scope.launch {
            DurableSaveJobs.state.collect { jobs ->
                val completed = durableSaveCompletionNeedsCatalogRefresh(pendingSaves, jobs, visibleRecordingIdentities)
                pendingSaves = jobs
                val outputs = pendingSaveOutputIdentities(jobs)
                if (outputs != pendingOutputIdentities) {
                    pendingOutputIdentities = outputs
                    visibleDirty = true
                }
                pendingItemsDirty = true
                invalidate()
                if (completed && input.active) refresh()
            }
        }
        scope.launch {
            DurableSaveJobs.readiness.collect {
                saveJobsReadiness = it
                pendingItemsDirty = true
                invalidate()
            }
        }
        scope.launch {
            playbackState.collect { state ->
                val next = state.recording.takeIf { state.playing }
                val previous = playingRecording
                // Position/anchor ticks never publish row state or rebuild the catalog.
                if (previous !== next && (previous == null || next == null ||
                        !samePlaybackRecording(previous, next))) {
                    playingRecording = next
                    if (input.active) invalidate()
                }
            }
        }
        launchInitialEffect(initial.initialRecordings)
        launchActiveEffect(initial.active)
        input.callbacks.onUndoVisibleChange(initial.active && undoNotice != null)
        invalidate()
    }

    private fun <T> observed(initial: T, changed: () -> Unit = ::invalidate): ReadWriteProperty<Any?, T> = object : ReadWriteProperty<Any?, T> {
        private var current = initial
        override fun getValue(thisRef: Any?, property: KProperty<*>) = current
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            if (current == value) return
            current = value
            changed()
        }
    }
    private fun visibleChanged() { visibleDirty = true; invalidate() }
    fun dateFormattingChanged() {
        if (closed) return
        dateHeadersDirty = true
        invalidate()
    }
    private fun invalidate() {
        if (closed || deliveryPosted) return
        deliveryPosted = true
        main.post(delivery)
    }

    /** Publish retained rows or the actual loading state before the first attached draw. */
    fun publishInitialPresentation() {
        if (closed || lastVisible != null || !deliveryPosted) return
        main.removeCallbacks(delivery)
        delivery.run()
    }

    fun bind(next: NativeLibraryInput) {
        check(!closed)
        val previous = input
        // rememberUpdatedState already exposes the new active/callback values during effect cleanup.
        input = next
        if (!previous.active && next.active) {
            val playback = playbackState.value
            openingPlayback = playback.takeIf { it.playing }
            playingRecording = playback.recording.takeIf { playback.playing }
            playbackRestoreCatalog = null
        }
        if (previous.active != next.active) {
            stepCatalog(if (next.active) 1 else 0)
            var failure = if (!next.active) closePreservingPrimaryFailure(null) { finishPlaybackRequest(null) } else null
            // Source active-keyed DisposableEffect is disposed before its successor effects.
            // Finish old accepted handoffs even if a callback closes the new UI lifetime.
            failure = closePreservingPrimaryFailure(failure) { removeLifecycle(previous.active, previous.callbacks) }
            failure?.let { throw it }
            if (closed) return
            input.callbacks.onUndoVisibleChange(false)
            if (closed) return
        }
        if (previous.initialRecordings != next.initialRecordings) launchInitialEffect(next.initialRecordings)
        if (closed) return
        if (previous.active != next.active) {
            installLifecycle(next.active)
            if (closed) return
            launchActiveEffect(next.active)
            if (closed) return
            next.callbacks.onUndoVisibleChange(next.active && undoNotice != null)
        }
        invalidate()
    }

    private fun launchInitialEffect(initialRecordings: List<RecordingEntity>) {
        initialEffect?.cancel()
        initialEffect = scope.launch {
            if (pendingDeletions.isNotEmpty()) return@launch
            val rows = librarySnapshotWithoutWaveformTrust(initialRecordings)
            val previous = recordings
            val plan = metadataPlan(rows, rows == librarySnapshotWithoutWaveformTrust(previous))
            if (plan == 0) return@launch
            if (plan and 1 != 0) recordings = rows
            stepCatalog(2)
            reconcileCatalog(previous, recordings)
            if (input.active) refresh(showSpinner = false)
        }
    }

    private fun metadataPlan(rows: List<RecordingEntity>, unchanged: Boolean = false) =
        LibraryRouter.route(0x4c420023, (if (rows.isEmpty()) 1 else 0) or
            (if (recordings.isEmpty()) 2 else 0) or (if (unchanged) 4 else 0))

    private fun launchActiveEffect(active: Boolean) {
        activeEffect?.cancel()
        activeEffect = scope.launch {
            val work = LibraryRouter.route(0x4c420024, (if (active) 1 else 0) or (if (hasLoaded) 2 else 0))
            if (work and 1 != 0) {
                // A retained hidden screen loses storage proof, not catalog rows.
                recordings = librarySnapshotWithoutWaveformTrust(recordings)
                stepCatalog(3)
                refreshQueue.dropPending()
                refreshGeneration.invalidate()
                retireShareRequest()
                dismissMenu()
                clearSelection()
                dismissRename()
                dismissInfo()
                setExpandedRecording(null)
                clearUndoNotice()
                return@launch
            }
            if (work and 2 != 0) {
                try {
                    val known = RecordingRepository.listKnownMetadata(context)
                    if (metadataPlan(known) and 1 != 0) recordings = known
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A catalog read failure is not an authoritative empty Library.
                }
            }
            stepCatalog(4)
            frames.withFrameNanos { }
            delay((work ushr 2).toLong())
            refresh(showSpinner = admitFirstRefresh())
        }
    }

    private fun installLifecycle(active: Boolean) {
        if (closed) return
        var observerInstalled = false
        val observer = LifecycleEventObserver { _, event ->
            if (closed) return@LifecycleEventObserver
            if (event == Lifecycle.Event.ON_PAUSE) {
                retireShareRequest()
                playbackRoute.invalidateProof()
            }
            if (event == Lifecycle.Event.ON_RESUME) shareDelivery[0]?.foregroundChanged()
            if (active && observerInstalled && event == Lifecycle.Event.ON_RESUME) refresh(showSpinner = false)
            if (event == Lifecycle.Event.ON_STOP && consentStep(16, pendingDeletions.isNotEmpty()) and 512 != 0) {
                val failure = closePreservingPrimaryFailure(null) { clearUndoNotice() }
                closePreservingPrimaryFailure(failure, ::commitPendingDeletionsInBackground)?.let { throw it }
            }
        }
        installedLifecycle = observer
        lifecycleOwner.lifecycle.addObserver(observer)
        observerInstalled = true
    }
    private fun removeLifecycle(wasActive: Boolean, callbacks: NativeLibraryCallbacks) {
        val observer = installedLifecycle
        installedLifecycle = null
        var failure = closePreservingPrimaryFailure(null) { observer?.let(lifecycleOwner.lifecycle::removeObserver) }
        if (wasActive) {
            // A renderer failure cannot strand an already accepted deletion at UI teardown.
            failure = closePreservingPrimaryFailure(failure, ::clearUndoNotice)
            failure = closePreservingPrimaryFailure(failure) { deletionJob[0]?.cancel() }
            failure = closePreservingPrimaryFailure(failure, ::commitPendingDeletionsInBackground)
            failure = closePreservingPrimaryFailure(failure, callbacks.onParentRefreshRequested)
        }
        failure?.let { throw it }
    }

    private fun deliver() {
        val visible = if (visibleDirty || lastVisible == null) {
            visibleDirty = false
            // One snapshot pass. Acknowledgement still sees rows hidden by active jobs.
            val rows = ArrayList<RecordingEntity>(recordings.size)
            visibleRecordingIdentities = buildMap(recordings.size) {
                for (row in recordings) {
                    if (row.id in pendingDeletions) continue
                    put(row.id, row.fileIdentity)
                    if (pendingOutputIdentities.isEmpty() || !recordingOwnedByPendingSave(row, pendingOutputIdentities))
                        rows.add(row)
                }
            }
            rows
        } else checkNotNull(lastVisible)
        if (visible != lastVisible) {
            val previous = lastVisible
            lastVisible = visible
            dateHeadersDirty = true
            reconcileCatalog(previous, visible)
            pendingItemsDirty = true
            visibleEffect?.cancel()
            val callback = input.callbacks.onVisibleRecordingsChanged
            visibleEffect = scope.launch { callback(visible) }
        }
        // Reconcile the previous visible owners before installing a newly discovered requested row.
        deliverPlaybackRequest()
        if (closed) return
        if (catalog and 32 != 0) restorePlayingRecordingOnOpen(visible)
        if (dateHeadersDirty) {
            dateHeadersDirty = false
            finishedListItems = buildLibraryListItems(context, visible)
            pendingItemsDirty = true
        }
        if (pendingItemsDirty) {
            pendingItemsDirty = false
            val pendingItems = libraryPrefix(pendingSaves, visibleRecordingIdentities, saveJobsReadiness,
                if (loadFailed) resources.getString(R.string.recordings_refresh_failed) else null, resources)
            lastListItems = LibraryListSnapshot.publish(lastListItems, pendingItems, finishedListItems)
            DurableSaveJobs.acknowledgePublished(visibleRecordingIdentities)
        }
        val selection = selectionSnapshot ?: RecordingIdSnapshot(selectedIds.keys).also { selectionSnapshot = it }
        val selected = selection.isNotEmpty()
        if (lastSelectionActive != selected) {
            lastSelectionActive = selected
            selectionEffect?.cancel()
            val callback = input.callbacks.onSelectionActiveChange
            selectionEffect = scope.launch { callback(selected) }
        }
        val expandedId = renameRecording?.id ?: infoRecording?.id ?: expandedRecordingOwner?.recordingId
        if (!expandedEffectStarted || expandedId != lastExpandedId) {
            expandedEffectStarted = true
            lastExpandedId = expandedId
            expandedEffect?.cancel()
            val callback = input.callbacks.onExpandedRecordingActiveChange
            expandedEffect = scope.launch { callback(expandedId != null) }
        }
        val plan = LibraryRouter.route(0x4c530006,
            (catalog and 261) or (if (saveJobsReadiness.loaded) 2 else 0) or
            (if (saveJobsReadiness.recoveryFailure != null) 8 else 0) or
            deletionState.trashFacts(checkingDeletionConsent, awaitingDeletionPrompt) or
            (if (automaticPlaybackOwner != null && expandedRecordingOwner === automaticPlaybackOwner) 128 else 0))
        publish(NativeLibraryPresentation(
            list = LibraryNativeListState(lastListItems, selection, selected,
                activeMutationRecordingIds, localTrimBusyIds, expandedRecordingOwner,
                trimRequestRecordingId, input.active, infoRecording?.id, renameRecording?.id, playingRecording,
                waveformReadAllowed = plan and 8 != 0),
            recordings = visible,
            hasLoaded = plan and 1 != 0,
            loadFailed = plan and 2 != 0,
            isRefreshing = catalog and 2 != 0,
            selectedCount = selection.size,
            selectionHasBusyMutation = if (selection.size < activeMutationRecordingIds.size)
                selection.any { it in activeMutationRecordingIds } else activeMutationRecordingIds.any { it in selection },
            acceptsDeletions = plan and 4 != 0,
            undo = undoNotice,
            menuRecording = contextMenuRecordingId?.let { id -> visible.firstOrNull { it.id == id } },
            renameRecording = renameRecording,
            infoRecording = infoRecording,
        ))
    }

    /** A retired row lease can only clear its own lock. The process reservation is independent. */
    fun localBusy(recordingId: String, busy: Boolean, lease: Any = recordingId) {
        val changed = if (busy) localTrimBusyOwners.put(lease, recordingId) != recordingId
            else localTrimBusyOwners.remove(lease) != null
        if (changed) {
            localTrimBusyIds = localTrimBusyOwners.values.toSet()
            invalidate()
        }
    }
    private fun isLocallyBusy(recordingId: String): Boolean = recordingId in localTrimBusyIds
    private fun expandedTrimSaveInFlight(): Boolean =
        expandedRecordingOwner?.recordingId?.let(::isLocallyBusy) == true

    fun isCurrentPlaybackOwner(owner: InlinePlaybackRowOwner) = !closed && input.active && expandedRecordingOwner === owner
    // Reuse the published index only for that exact StateFlow value. A batch
    // reads a live index even if the main-thread collector is still queued.
    private fun liveOutputs(jobs: List<PendingSave> = DurableSaveJobs.state.value) =
        if (jobs === pendingSaves) pendingOutputIdentities else pendingSaveOutputIdentities(jobs)

    private fun pendingSaveOwns(recording: RecordingEntity) = recordingOwnedByPendingSave(recording, liveOutputs())

    private fun actionableCatalogRows(rows: List<RecordingEntity>): List<RecordingEntity> {
        val outputs = liveOutputs()
        return rows.filterNot { it.id in pendingDeletions || recordingOwnedByPendingSave(it, outputs) }
    }
    fun fallbackExpandedBack() = finishLibraryExpandedBack(expandedRecordingOwner,
        { input.active && selectedIds.isEmpty() && expandedRecordingOwner === it },
        { isLocallyBusy(it) || recordingMutations.isActive(it) }, { setExpandedRecording(null) })

    // Synchronous Android effect adapter. Row identity never crosses JNI. A
    // collapse may call back into selection, so TOGGLE obtains fresh facts.
    private fun routeGesture(recording: RecordingEntity, gesture: Int) {
        val id = recording.id
        var flags = 0
        if (expandedTrimSaveInFlight()) flags = flags or 1
        if (renameRecording != null) flags = flags or 2
        if (infoRecording != null) flags = flags or 4
        if (pendingSaveOwns(recording)) flags = flags or 8
        if (isLocallyBusy(id)) flags = flags or 16
        if (selectedIds.isNotEmpty()) flags = flags or 32
        if (expandedRecordingOwner?.recordingId == id) flags = flags or 64
        if (gesture == 5 && recordingMutations.isActive(id)) flags = flags or 128
        if (gesture == 6 && recordingHasStableTrimIdentity(recording)) flags = flags or 256
        if (id in selectedIds) flags = flags or 512
        val work = LibraryRouter.route(0x4c420000 or gesture, flags)
        if (work and 8 != 0) retireShareRequest(reportUndeliveredFailure = false)
        if (work and 1 != 0) dismissMenu()
        if (work and 2 != 0) contextMenuRecordingId = id
        if (work and 4 != 0) dismissInfo()
        if (work and 8 != 0) renameRecording = recording
        if (work and 16 != 0) infoRecording = recording
        if (work and 32 != 0) setExpandedRecording(null)
        if (work and 64 != 0) setExpandedRecording(id)
        if (work and 128 != 0) return toggleSelection(recording)
        if (work and 768 != 0) {
            if (work and 4096 != 0) cancelPlaybackRestore()
            if (work and 512 != 0) selectedIds.remove(id) else selectedIds[id] = recording
            syncSelectionActive()
        }
        if (work and 1024 != 0) trimRequestRecordingId = id
        if (work and 2048 != 0) showPassiveNotice(resources.getString(R.string.recording_unavailable), FeedbackTone.ERROR)
    }

    fun activate(recording: RecordingEntity) = routeGesture(recording, LibraryRouter.TAP)
    fun leadingLongClick(recording: RecordingEntity) = routeGesture(recording, LibraryRouter.LEADING_HOLD)
    fun longClick(recording: RecordingEntity) = routeGesture(recording, LibraryRouter.HOLD)
    fun dismissMenu() { contextMenuRecordingId = null }
    fun rename(recording: RecordingEntity) = routeGesture(recording, 4)
    fun info(recording: RecordingEntity) = routeGesture(recording, 5)
    fun trim(recording: RecordingEntity) = routeGesture(recording, 6)
    fun toggleSelection(recording: RecordingEntity): Unit = routeGesture(recording, 7)
    fun share(recording: RecordingEntity) { dismissMenu(); shareRecordings(listOf(recording)) }
    fun shareSelection() = shareRecordings(selectedIds.values)
    fun multiSelect(recording: RecordingEntity) = routeGesture(recording, LibraryRouter.SELECT_FROM_MENU)
    fun collapse() {
        if (!expandedTrimSaveInFlight()) setExpandedRecording(null)
    }
    fun trimRequestConsumed(recordingId: String) {
        if (trimRequestRecordingId == recordingId) trimRequestRecordingId = null
    }
    fun waveformCached(cached: RecordingEntity) {
        recordings = recordings.map { current ->
            if (current.id == cached.id && isValidRecordingWaveformCache(current, cached.waveformData, cached.waveformRevision))
                current.copy(waveformData = cached.waveformData, waveformRevision = cached.waveformRevision)
            else current
        }
    }
    fun playbackFailed(recording: RecordingEntity, failure: Throwable? = null) {
        if (isLocallyBusy(recording.id)) return
        finishInlinePlaybackFailure(
            retireFailedPlayer = {
                val current = expandedRecordingOwner?.recordingId == recording.id
                if (current) setExpandedRecording(null)
                current
            },
            navigationAllowed = ::navigationAllowed,
            openRecording = { context.startActivity(RecordingOpenActivity.intentFor(context, recording)) },
            reportUnavailable = {
                showPassiveNotice(actionableErrorMessage(context, resources.getString(R.string.recording_unavailable), failure), FeedbackTone.ERROR)
                if (navigationAllowed()) refresh(showSpinner = false)
            })
    }
    fun dismissRename() { renameRecording = null }
    fun renamed(original: RecordingEntity, renamed: RecordingEntity) {
        // Completion belongs to the accepted target, never whichever editor is currently open.
        playbackRoute.invalidateProof()
        val updated = libraryRecordingsAfterRename(recordings, original, renamed)
        recordings = updated
        input.callbacks.onVisibleRecordingsChanged(actionableCatalogRows(updated))
        if (renameRecording?.let { sameRecordingActionTarget(it, original) } == true) dismissRename()
        clearSelection(); refresh(showSpinner = false)
    }
    fun renameUncertain(error: Throwable) {
        playbackRoute.invalidateProof()
        dismissRename(); clearSelection()
        showPassiveNotice(actionableErrorMessage(context, resources.getString(R.string.rename_recording_uncertain), error), FeedbackTone.ERROR)
        refresh(showSpinner = false)
    }
    fun dismissInfo() { infoRecording = null }

    fun showPassiveNotice(message: String, tone: FeedbackTone) {
        AppFeedbackCenter.post(message, tone)
    }

    fun navigationAllowed(): Boolean = input.active &&
        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        hostView.isAttachedToWindow && hostView.isShown && hostView.hasWindowFocus()

    fun retireShareRequest(reportUndeliveredFailure: Boolean = true) {
        shareGeneration[0]++
        shareJob[0]?.cancel()
        shareJob[0] = null
        val retired = shareDelivery[0]
        shareDelivery[0] = null
        retired?.retire(reportUndeliveredFailure)
    }

    fun clearUndoNotice(window: Long? = null) {
        if (window != null && undoNotice?.window != window) return
        undoNotice = null
        input.callbacks.onUndoVisibleChange(false)
    }

    private fun restorePlayingRecordingOnOpen(visible: List<RecordingEntity>) {
        val opening = openingPlayback ?: return
        val playback = playbackState.value
        val source = opening.recording
        val plan = LibraryRouter.route(0x4c530002, (if (input.active) 1 else 0) or
            (if (playback.playing) 2 else 0) or (if (source != null && playback.matches(source)) 4 else 0) or
            (if (playback.generation == opening.generation) 8 else 0) or
            (if (playback.transportIntentRevision == opening.transportIntentRevision) 16 else 0) or
            (if (expandedRecordingOwner != null) 32 else 0) or (if (renameRecording != null) 64 else 0) or
            (if (infoRecording != null) 128 else 0) or (if (contextMenuRecordingId != null) 256 else 0) or
            (if (selectedIds.isNotEmpty()) 512 else 0) or (if (trimRequestRecordingId != null) 1024 else 0) or
            (if (playbackRestoreCatalog === visible) 2048 else 0) or (if (catalog and 64 != 0) 4096 else 0))
        when (plan) {
            0 -> return
            1 -> return cancelPlaybackRestore()
        }
        playbackRestoreCatalog = visible
        val recording = visible.firstOrNull(playback::matches)
        if (recording == null) {
            if (plan == 3) cancelPlaybackRestore()
            return
        }
        cancelPlaybackRestore()
        if (recording.id in pendingDeletions || pendingSaveOwns(recording) ||
            recordingMutations.isActive(recording.id) || isLocallyBusy(recording.id)) return
        // Restoring presentation cannot grant an initial seek or restart service playback.
        val owner = InlinePlaybackRowOwner(recording.id, automaticRestore = true).apply { consumeInitialAutoStart() }
        playbackRestoreReveal = recording
        automaticPlaybackOwner = owner
        expandedRecordingOwner = owner
    }

    /** Existing list input cancellation also retires the deferred reopen intent. */
    fun cancelPlaybackRestore() {
        openingPlayback = null
        playbackRestoreCatalog = null
        playbackRestoreReveal = null
    }

    /** One keyed viewport request after the restored row has entered the adapter. */
    fun takePlaybackRestoreReveal(): String? {
        val recording = playbackRestoreReveal ?: return null
        playbackRestoreReveal = null
        val playback = playbackState.value
        return recording.id.takeIf { input.active && expandedRecordingOwner?.recordingId == it &&
            playback.playing && playback.matches(recording) }
    }

    private fun setExpandedRecording(id: String?, cancelRestore: Boolean = true) {
        if (cancelRestore) {
            cancelPlaybackRestore()
            automaticPlaybackOwner = null
        }
        if (expandedRecordingOwner?.recordingId != id) {
            expandedRecordingOwner = id?.let(::InlinePlaybackRowOwner)
        }
        if (id == null) trimRequestRecordingId = null
        input.callbacks.onExpandedRecordingActiveChange(id != null || renameRecording != null || infoRecording != null)
    }

    fun syncSelectionActive() {
        input.callbacks.onSelectionActiveChange(selectedIds.isNotEmpty())
    }

    private fun reconcileCatalog(
        previousRows: List<RecordingEntity>?,
        rows: List<RecordingEntity>,
        current: LibraryTargets = LibraryTargets(rows, selectedIds.keys),
    ) {
        selectedIds.reconcile(current)
        syncSelectionActive()
        if (previousRows != null) reconcileTransientRecordings(previousRows, current)
    }

    fun reconcileTransientRecordings(previousRows: List<RecordingEntity>, current: LibraryTargets) {
        if (contextMenuRecordingId == null && renameRecording == null && infoRecording == null && expandedRecordingOwner == null) {
            setExpandedRecording(null, cancelRestore = false)
            return
        }
        fun retained(id: String?): String? {
            id ?: return null
            val old = previousRows.lastOrNull { it.id == id } ?: return null
            val next = current[id] ?: return null
            return id.takeIf { sameRecordingActionTarget(old, next) }
        }
        fun updated(old: RecordingEntity?): RecordingEntity? =
            old?.let { current[it.id]?.takeIf { next -> sameRecordingActionTarget(old, next) } }

        contextMenuRecordingId = retained(contextMenuRecordingId)
        renameRecording = updated(renameRecording)
        infoRecording = updated(infoRecording)
        val expanded = retained(expandedRecordingOwner?.recordingId)
        setExpandedRecording(expanded, cancelRestore = false)
        trimRequestRecordingId = retained(trimRequestRecordingId)?.takeIf { it == expanded }
    }

    private fun stepCatalog(event: Int): Boolean {
        val plan = LibraryRouter.route(0x4c530009, (event shl 9) or catalog)
        catalog = plan and 511
        if (plan and 1024 != 0) pendingItemsDirty = true
        if (plan and 512 != 0) invalidate()
        return plan and 2048 != 0
    }

    private fun admitFirstRefresh() = stepCatalog(5)

    private fun finishScan(success: Boolean) {
        stepCatalog((if (success) 11 else 12) or (if (openingPlayback != null) 16 else 0) or
            (if (automaticPlaybackOwner != null) 32 else 0))
    }

    private fun catalogResult(success: Boolean) { stepCatalog(if (success) 13 else 14) }

    fun retryFailedSaves() {
        performLibraryFailedSaveRetry(!closed && navigationAllowed(), DurableSaveJobs.state.value,
            DurableSaveJobs.readiness.value, catalogFailed = loadFailed) {
            refresh(showSpinner = true, userInitiated = true)
        }
    }

    fun requestPlayback(request: RecordingPlaybackRequest, beforePlayback: () -> Unit,
                        finished: (RecordingEntity?) -> Unit) {
        if (closed || !playbackRoute.submit(request)) return
        RecordingDeletionConsent.watchPlayback(playbackRoute)
        cancelPlaybackRestore()
        beforeRequestedPlayback = beforePlayback
        playbackRequestFinished = finished
        refresh(showSpinner = false)
    }

    private fun deliverPlaybackRequest() {
        val pendingRequest = playbackRoute.request ?: return
        if (deletionPlaybackTargets.any(pendingRequest::matches)) return
        // Rename owns its draft and terminal presentation until its own dismissal.
        val request = RecordingDeletionConsent.takePlaybackIfReady(playbackRoute,
            renameRecording == null && !expandedTrimSaveInFlight() && navigationAllowed(),
        ) ?: return
        val recording = recordings.firstOrNull(request::matches)?.takeUnless {
            it.id in pendingDeletions || pendingSaveOwns(it) || recordingMutations.isActive(it.id)
        }
        if (recording == null) {
            showPassiveNotice(resources.getString(R.string.recording_unavailable), FeedbackTone.ERROR)
            finishPlaybackRequest(null)
            return
        }
        // Consume row auto-start before installing it: this explicit request owns the only start.
        clearSelection()
        contextMenuRecordingId = null
        dismissInfo()
        trimRequestRecordingId = null
        setExpandedRecording(recording.id)
        expandedRecordingOwner?.consumeInitialAutoStart()
        beforeRequestedPlayback?.invoke()
        RecordingPlayback.play(context, recording)
        finishPlaybackRequest(recording)
    }

    private fun finishPlaybackRequest(recording: RecordingEntity?) {
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        playbackRoute.clear()
        beforeRequestedPlayback = null
        val finished = playbackRequestFinished
        playbackRequestFinished = null
        finished?.invoke(recording)
    }

    fun refresh(showSpinner: Boolean = true, userInitiated: Boolean = false) {
        if (!input.active) return
        if (retryDurableSavesForLibraryRefresh(DurableSaveJobs.readiness.value, DurableSaveJobs.state.value, userInitiated)) {
            DurableSaveJobs.retryRecovery()
        }
        if (!stepCatalog(if (showSpinner) 7 else 6)) return
        val generation = refreshGeneration.request(showSpinner)
        // A recreated host may scan during a process-owned prompt. Only a scan admitted
        // after settlement can verify that notification. The completion collector requests it.
        val playbackProofGeneration = playbackRoute.proofGeneration
        val playbackRequestToken = playbackRoute.request?.takeUnless(RecordingDeletionConsent::holdsPlayback)?.token
        if (loadFailed) stepCatalog(10)
        refreshQueue.request {
            if (!refreshGeneration.isCurrent(generation)) return@request
            try {
                // A refresh admitted before handoff may otherwise miss the new repository job.
                // Only this exact settled batch may use this scan to recover an unknown result.
                val backgroundRevision = deletionState.backgroundCommitRevision
                val backgroundReceipt = backgroundDeletionReceipt[0]
                backgroundReceipt?.join()
                val stored = refreshRecordings(context)
                if (!refreshGeneration.isCurrent(generation)) return@request
                val previous = recordings
                recordings = stored
                finishScan(true)
                val storedById = LibraryTargets(stored, selectedIds.keys, pendingDeletions.keys)
                reconcileCatalog(previous, stored, storedById)
                // A settled receipt or authoritative scan can retire only
                // its own batch. A stop during planning freezes the snapshot.
                val reconcile = LibraryRouter.route(0x4c420022, consent or
                    (if (deletionState.committedInBackground) 8 else 0) or
                    (if (backgroundRevision != null && backgroundReceipt != null &&
                        backgroundDeletionReceipt[0] === backgroundReceipt) 16 else 0))
                when (reconcile) {
                    1 -> deletionState.completeBackgroundCommit(checkNotNull(backgroundRevision)) {
                        pendingDeletions.clear()
                        backgroundDeletionReceipt[0] = null
                    }
                    2 -> {
                        val changed = pendingDeletions.reconcile(storedById, frozen = true)
                        if (pendingDeletions.isEmpty()) {
                            cancelDeadline()
                            deletionState.reconcileNoPendingTargets()
                            clearUndoNotice()
                            if (changed) showPassiveNotice(resources.getString(R.string.delete_error_changed), FeedbackTone.ERROR)
                        }
                    }
                }
                playbackRoute.verified(playbackRequestToken, playbackProofGeneration)
                if (playbackRequestToken != null) invalidate()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (refreshGeneration.isCurrent(generation)) {
                    finishScan(false)
                    showPassiveNotice(
                        actionableErrorMessage(context, resources.getString(R.string.recordings_refresh_failed), error),
                        FeedbackTone.ERROR,
                    )
                    finishPlaybackRequest(null)
                }
            } finally {
                refreshGeneration.complete(generation)
            }
        }
    }

    suspend fun finalizeDeletions() {
        val pending = pendingDeletions.values.toList()
        if (pending.isEmpty()) return
        val generation = refreshGeneration.invalidate()
        // Release the exact optimistic snapshot only after publishing successful
        // removals. An interrupted owner cannot strand either half of settlement.
        var failureMessage = withContext(NonCancellable) {
            val result = try {
                RecordingRepository.deleteBatch(context, pending)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                RecordingDeletionBatchResult(List(pending.size) { false }, false,
                    failures = pending.indices.associateWith {
                        RecordingDeletionFailure(RecordingDeletionFailureReason.CATALOG_UNAVAILABLE, error)
                    })
            }
            val settled = settleLibraryBatch(recordings, pendingDeletions, pending, result) { recordings = it }
            if (settled) null else recordingDeletionBatchFailureMessage(context, pending, result)
        }
        try {
            val refreshed = if (failureMessage == null) RecordingRepository.listKnownMetadata(context)
                else RecordingRepository.refresh(context)
            if (refreshGeneration.isCurrent(generation)) {
                recordings = if (failureMessage == null && input.active) {
                    // Metadata alone cannot establish trust in a derived waveform.
                    val currentById = recordings.associateBy { it.id }
                    refreshed.map { row ->
                        val current = currentById[row.id]
                        if (current != null && current.waveformRevision.isNotEmpty() && row.missingSinceMillis == null &&
                            current.waveformRevision == recordingWaveformRevision(row) &&
                            isValidRecordingWaveformCache(current, current.waveformData, current.waveformRevision)
                        ) {
                            row.copy(waveformData = current.waveformData, waveformRevision = current.waveformRevision)
                        } else {
                            row
                        }
                    }
                } else {
                    refreshed
                }
                if (failureMessage != null) catalogResult(true)
                else if (!hasLoaded) refresh(showSpinner = false)
            }
        } catch (cancelled: CancellationException) {
            failureMessage?.let { AppFeedbackCenter.post(it, FeedbackTone.ERROR) }
            throw cancelled
        } catch (error: Exception) {
            if (refreshGeneration.isCurrent(generation)) {
                val reason = actionableErrorMessage(context, resources.getString(R.string.delete_error_catalog), error)
                failureMessage = failureMessage?.let { "$it\n$reason" } ?: reason
                catalogResult(false)
            }
        }
        failureMessage?.let { AppFeedbackCenter.post(it, FeedbackTone.ERROR) }
    }

    // Consent state is published before any effect (including enqueue) can
    // re-enter. Exact targets and the process receipt remain platform leases.
    private fun consentStep(event: Int, targets: Boolean = false): Int {
        val plan = LibraryRouter.route(0x4c420000 or event,
            consent or (if (closed) 8 else 0) or (if (targets) 16 else 0))
        consent = plan and 7
        if (plan and 1024 != 0) deletionPlaybackTargets = emptyList()
        if (plan and 8 != 0) invalidate()
        if (plan and 16 != 0) handOffPendingDeletions()
        if (plan and 2048 != 0) refresh(showSpinner = false)
        if (plan and 32 != 0) undoNotice?.let { startUndoDeadline(it.window) }
        return plan
    }

    fun commitPendingDeletionsInBackground() { consentStep(17) }

    private fun handOffPendingDeletions() {
        val revision = deletionState.handoffToBackground(pendingDeletions.isNotEmpty()) ?: return
        // A scan admitted before handoff cannot restore pre-delete rows after receipt settlement.
        refreshGeneration.invalidate()
        cancelDeadline()
        val pending = pendingDeletions.values.toList()
        val receipt = submitBackgroundDeletion(context, pending)
        backgroundDeletionReceipt[0] = receipt
        // The retained Library scope survives panel close. Actual disposal only cancels this
        // waiter: the process-owned receipt and its failure feedback continue independently.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                receipt.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // No per-record outcomes were delivered. Keep optimistic protection until an
                // authoritative refresh after this receipt settles; repository owns feedback.
                return@launch
            }
            if (backgroundDeletionReceipt[0] !== receipt) return@launch
            if (settleCompletedBackgroundDeletion(
                    state = deletionState,
                    revision = revision,
                    attempted = pending,
                    result = result,
                    pending = pendingDeletions,
                    recordings = recordings,
                    publishRecordings = { recordings = it },
                )
            ) {
                backgroundDeletionReceipt[0] = null
                invalidate()
            }
        }
        invalidate()
    }

    fun clearSelection() {
        selectedIds.clear()
        syncSelectionActive()
    }

    fun deleteRecordings(targets: Collection<RecordingEntity>) {
        if (closed) return
        val jobs = DurableSaveJobs.state.value
        val outputs = liveOutputs(jobs)
        val batch = ArrayList<RecordingEntity>(targets.size)
        var facts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) 4 else 0
        for (row in targets) {
            if (isLocallyBusy(row.id) || recordingMutations.isActive(row.id) || recordingOwnedByPendingSave(row, outputs)) return
            if (row.id in pendingDeletions) continue
            batch.add(row)
            if (row.storageType == RecordingStorageType.MEDIASTORE) facts = facts or 8
        }
        if (jobs !== DurableSaveJobs.state.value && hasPendingOutput(targets)) return
        val plan = LibraryRouter.route(0x4c420020, facts or (if (batch.isNotEmpty()) 1 else 0) or
            deletionState.trashFacts(checkingDeletionConsent, awaitingDeletionPrompt))
        if (plan == 0) return
        cancelPlaybackRestore()
        batch.forEach(RecordingPlayback::stop)
        if (plan == 1) offerDeletionUndo(batch) else checkDeletionConsent(batch)
        if (closed) return
        if (batch.any { it.id == expandedRecordingOwner?.recordingId }) setExpandedRecording(null)
        clearSelection()
        contextMenuRecordingId = null
    }

    private fun checkDeletionConsent(batch: List<RecordingEntity>) {
        deletionPlaybackTargets = batch
        consentStep(18)
        // Keep the prior Undo token usable while permission checks run. Its deadline must not race
        // an arriving direct subset or expire behind the platform dialog.
        cancelDeadline()
        val app = context.applicationContext
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(NonCancellable) {
                    val plan = try {
                        planDeletion(app, batch)
                    } catch (error: Exception) {
                        consentStep(22)
                        if (error is CancellationException) throw error
                        showPassiveNotice(actionableErrorMessage(app, app.getString(R.string.delete_error_catalog), error),
                            FeedbackTone.ERROR)
                        return@withContext
                    }
                    val completion = if (plan.prompt.isEmpty()) null else {
                        consentStep(19)
                        try { enqueueDeletionPrompt(plan.prompt) } catch (error: Throwable) {
                            consentStep(22)
                            throw error
                        }
                    }
                    try {
                        val work = consentStep(20, plan.undo.isNotEmpty())
                        if (work and 64 != 0) plan.undo.forEach { pendingDeletions[it.id] = it }
                        if (work and 128 != 0) offerDeletionUndo(plan.undo)
                    } finally {
                        // Publication may have synchronously closed the owner.
                        if (consentStep(21) and 256 != 0) {
                            deletionPlaybackTargets = plan.prompt.map { it.recording }
                            resumeUndoAfterPrompt(checkNotNull(completion))
                        }
                    }
                }
            } finally {
                consentStep(23)
            }
        }
    }

    private fun resumeUndoAfterPrompt(completion: Deferred<Unit>) {
        // Only the UI waiter is cancelled on disposal. The process queue still owns the exact consent batch.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            completion.await()
            lifecycleOwner.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            val request = playbackRoute.request
            val needsFreshScan = request != null && deletionPlaybackTargets.any(request::matches)
            if (needsFreshScan) playbackRoute.invalidateProof()
            consentStep(24, needsFreshScan)
        }
    }

    private fun offerDeletionUndo(batch: List<RecordingEntity>) {
        val undoWindow = deletionState.extendUndoWindow() ?: return
        batch.forEach { pendingDeletions[it.id] = it }
        val count = pendingDeletions.size
        val message = if (count == 1) resources.getString(R.string.recording_deleted)
        else resources.getQuantityString(R.plurals.recordings_deleted, count, count)
        undoNotice = NativeLibraryUndoNotice(message, undoWindow)
        if (!awaitingDeletionPrompt) startUndoDeadline(undoWindow)
        try {
            input.callbacks.onVisibleRecordingsChanged(actionableCatalogRows(recordings))
            if (!closed && undoNotice?.window == undoWindow) input.callbacks.onUndoVisibleChange(input.active)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Keep the accepted transaction and its receipt waiter alive if the renderer fails.
            if (!checkingDeletionConsent) throw error
            RecordingIncidentStore.recordUnexpectedErrorInBackground(context, "Library Undo publication", error)
            showPassiveNotice(actionableErrorMessage(context, resources.getString(R.string.delete_error_catalog), error),
                FeedbackTone.ERROR)
        }
    }

    private fun cancelDeadline() {
        deletionJob[0]?.cancel()
        deletionJob[0] = null
    }

    private fun startUndoDeadline(undoWindow: Long) {
        deletionJob[0]?.cancel()
        deletionJob[0] = scope.launch {
            try {
                runLibraryUndoDeadline(deletionState, undoWindow, accessibilityManager) {
                    clearUndoNotice(undoWindow)
                    // Deadline owns the foreground phase before the notice/job is cleared.
                    deletionJob[0] = null
                    invalidate()
                    finalizeDeletions()
                }
            } finally {
                // runLibraryUndoDeadline completes the phase in its own finally first.
                invalidate()
            }
        }
    }

    fun deleteSelected() {
        val selected = selectedIds.values.toList()
        if (selected.isEmpty()) { clearSelection(); return }
        deleteRecordings(selected)
    }

    fun undoDelete(undoWindow: Long) {
        if (!deletionState.undo(undoWindow, checkingDeletionConsent, leftDuringDeletionCheck)) return
        cancelDeadline()
        pendingDeletions.clear()
        input.callbacks.onVisibleRecordingsChanged(actionableCatalogRows(recordings))
        clearUndoNotice(undoWindow)
        refresh(showSpinner = false)
    }

    private fun hasPendingOutput(rows: Collection<RecordingEntity>): Boolean {
        val outputs = liveOutputs()
        return outputs.isNotEmpty() && rows.any { recordingOwnedByPendingSave(it, outputs) }
    }

    fun shareRecordings(recordingsToShare: Collection<RecordingEntity>) {
        if (recordingsToShare.isEmpty() || hasPendingOutput(recordingsToShare)) return
        val targets = recordingsToShare.toList()
        val chooserTitle = resources.getString(
            if (targets.size == 1) R.string.share_recording_title
            else R.string.share_recordings_title,
        )
        retireShareRequest()
        val generation = shareGeneration[0]
        fun reportShareFailure(error: Throwable? = null) {
            showPassiveNotice(actionableErrorMessage(context, resources.getString(R.string.share_recording_failed), error), FeedbackTone.ERROR)
            if (navigationAllowed()) refresh(showSpinner = false)
        }
        lateinit var delivery: RecordingOpenResultDelivery<Intent>
        delivery = RecordingOpenResultDelivery(
            navigationAllowed = { generation == shareGeneration[0] && navigationAllowed() },
            deliver = { shareIntent ->
                if (shareIntent == null) {
                    reportShareFailure()
                } else {
                    try {
                        context.startActivity(Intent.createChooser(shareIntent, chooserTitle))
                    } catch (error: RuntimeException) {
                        reportShareFailure(error)
                    }
                }
            },
            reportUndeliveredFailure = { reportShareFailure() },
            deliverFailure = { reportShareFailure(it) },
            reportUndeliveredFailureWithCause = { reportShareFailure(it) },
            finish = {
                if (shareDelivery[0] === delivery) shareDelivery[0] = null
            },
        )
        shareDelivery[0] = delivery
        shareJob[0] = scope.launch {
            try {
                var shareFailure: Throwable? = null
                val shareIntent = try {
                    withContext(Dispatchers.IO) {
                        buildShareRecordingsIntent(context, targets)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: RuntimeException) {
                    shareFailure = error
                    null
                }
                delivery.complete(shareIntent, shareFailure)
            } finally {
                if (generation == shareGeneration[0]) shareJob[0] = null
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        RecordingDeletionConsent.retirePlayback(playbackRoute)
        playbackRoute.clear()
        beforeRequestedPlayback = null
        playbackRequestFinished = null
        // Accepted background/foreground deletion owners survive actual UI disposal.
        var failure = closePreservingPrimaryFailure(null) { removeLifecycle(input.active, input.callbacks) }
        failure = closePreservingPrimaryFailure(failure) { input.callbacks.onUndoVisibleChange(false) }
        failure = closePreservingPrimaryFailure(failure) {
            val currentObserver = if (focusObserver.isAlive) focusObserver else hostView.viewTreeObserver
            if (currentObserver.isAlive) currentObserver.removeOnWindowFocusChangeListener(focusListener)
        }
        failure = closePreservingPrimaryFailure(failure) { retireShareRequest() }
        failure = closePreservingPrimaryFailure(failure) { input.callbacks.onSelectionActiveChange(false) }
        failure = closePreservingPrimaryFailure(failure) { input.callbacks.onExpandedRecordingActiveChange(false) }
        failure = closePreservingPrimaryFailure(failure) { scope.cancel() }
        failure = closePreservingPrimaryFailure(failure) { main.removeCallbacks(delivery) }
        deliveryPosted = false
        failure?.let { throw it }
    }

    private class ObservedRecordingMap(private val changed: () -> Unit) : LinkedHashMap<String, RecordingEntity>() {
        // Iterator edits bypass overridden put/remove. Invalidate the frozen
        // selection once, before its synchronous owner callback, even on failure.
        fun reconcile(current: LibraryTargets, frozen: Boolean = false): Boolean {
            if (isEmpty()) return false
            var replaced = false
            var dirty = false
            try {
                val cursor = entries.iterator()
                while (cursor.hasNext()) {
                    val entry = cursor.next()
                    val next = current[entry.key]
                    if (next == null || !sameRecordingActionTarget(entry.value, next)) {
                        if (next != null) replaced = true
                        cursor.remove()
                        dirty = true
                    } else if (!frozen && entry.value != next) {
                        entry.setValue(next)
                        dirty = true
                    }
                }
            } finally {
                if (dirty) changed()
            }
            return replaced
        }

        override fun put(key: String, value: RecordingEntity): RecordingEntity? {
            val previous = super.put(key, value)
            if (previous != value) changed()
            return previous
        }
        override fun remove(key: String): RecordingEntity? = super.remove(key).also { if (it != null) changed() }
        override fun clear() { if (isNotEmpty()) { super.clear(); changed() } }
        override fun putAll(from: Map<out String, RecordingEntity>) { from.forEach { (key, value) -> put(key, value) } }
    }
}

/** A late accepted result can only replace its original target, including same-ID reuse checks. */
internal fun libraryRecordingsAfterRename(
    recordings: List<RecordingEntity>,
    original: RecordingEntity,
    renamed: RecordingEntity,
): List<RecordingEntity> = recordings.map { if (sameRecordingActionTarget(it, original)) renamed else it }


/** Immutable, refresh-local lookup. A missing selected row is remembered as
 * null; menu/player IDs and any owners added reentrantly can still scan the
 * full source. Duplicate IDs always use the last row, like associateBy. */
internal class LibraryTargets(
    private val rows: List<RecordingEntity>,
    selection: Set<String>,
    pending: Set<String> = emptySet(),
) {
    private val index: Map<String, RecordingEntity?>?
    private val sparse: Boolean

    init {
        val count = (selection.size.toLong() + pending.size).coerceAtMost(65535).toInt()
        val counts = (rows.size.coerceAtMost(65535) shl 16) or count
        val mode = LibraryRouter.route(0x4c530005, counts)
        sparse = mode == 1
        index = when (mode) {
            1 -> buildMap(count) {
                for (id in selection) put(id, null)
                for (id in pending) put(id, null)
                for (row in rows) if (containsKey(row.id)) put(row.id, row)
            }
            2 -> buildMap(rows.size) { for (row in rows) put(row.id, row) }
            else -> null
        }
    }

    operator fun get(id: String): RecordingEntity? {
        if (index != null && (!sparse || index.containsKey(id))) return index[id]
        return rows.lastOrNull { it.id == id }
    }
}

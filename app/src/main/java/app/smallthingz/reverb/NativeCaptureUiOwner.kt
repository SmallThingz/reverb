package app.smallthingz.reverb

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewTreeObserver
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.runtime.withFrameNanos
import smallthingz.ui.platform.AccessibilityManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import app.smallthingz.reverb.ReverbService.BufferSlot
import app.smallthingz.reverb.nativeui.ReverbHomeActions
import app.smallthingz.reverb.nativeui.ReverbHomeBodyState
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Immutable presentation snapshot. TimelineSnapshot ownership stays in NativeCaptureUiOwner:
 * consumers may render it, but cannot independently close or transfer it.
 */
internal data class NativeCaptureUiState(
    val body: ReverbHomeBodyState,
    val selectedBuffer: BufferSlot,
    val pendingClearBuffer: BufferSlot?,
    val clearStatus: BufferClearStatus?,
    val showExportClamp: Boolean,
    val clampWarningSeconds: Float,
    val rangeSnapshot: ReverbService.TimelineSnapshot?,
    val rangeSnapshotBuffer: BufferSlot?,
    val saveStatus: CaptureSaveStatus?,
    val errorMessage: String?,
    val rangeSavePending: Boolean = false,
)

/**
 * Presentation owner only. Existing Service/process owners retain accepted recording, clear and
 * export work. No new backend queue, recorder engine, permission policy or persistence path.
 *
 * The host supplies its actual coroutine context, view and lifecycle. Construction is inert;
 * attach() acquires the same released STARTED binding and RESUMED foreground/visualizer leases.
 * Only selectedBuffer is saveable. Temporary snapshots and export/clear drafts are not serialized.
 */
internal class NativeCaptureUiOwner(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val view: View,
    hostScope: CoroutineScope,
    restoredSelection: BufferSlot? = null,
    visualizerVisible: Boolean = true,
    private val accessibilityManager: AccessibilityManager?,
    isSaveFeedbackVisible: () -> Boolean,
    onRecordingSaved: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenBufferSettings: (BufferSlot) -> Unit,
) : AutoCloseable {
    private data class Callbacks(
        val isSaveFeedbackVisible: () -> Boolean,
        val onRecordingSaved: () -> Unit,
        val onOpenLibrary: () -> Unit,
        val onOpenBufferSettings: (BufferSlot) -> Unit,
    )
    private val callbacks = Callbacks(isSaveFeedbackVisible, onRecordingSaved,
        onOpenLibrary, onOpenBufferSettings)

    private val resources get() = context.resources
    private val scope = CoroutineScope(hostScope.coroutineContext +
        SupervisorJob(hostScope.coroutineContext[Job]))
    private val screenAlive = AtomicBoolean(true)
    private var attached = false
    private val serviceUiOwner = CaptureServiceUiOwner()
    private val uiForegroundOwner = Any()
    private var binding: Closeable? = null
    private var foreground: CaptureUiReceipt? = null
    private var visualization: CaptureUiReceipt? = null
    private var captureCommandOwner = CaptureCommandUiOwner<ReverbService.UiCaptureCommandResult>()
    private var service: ReverbService? = null
    private var serviceStateHydrated = false
    private var pendingStatePoll: ReverbService.StateCallback? = null
    private var pendingStatePollConnectionGeneration = Long.MIN_VALUE
    private var serviceBindingRejected = false
    private var isListening = false
    private var activeBuffer: BufferSlot? = null
    private var isSaving = false
    private var oneShotMetrics = BufferMetrics(0f, 0L)
    private var loopingMetrics = BufferMetrics(0f, 0L)
    private var oneShotEnabled = true
    private var oneShotFull = false
    private var loopingEnabled = true
    private var resolvedRetentionMode: RetentionMode? = null
    private var bufferSelection = restoredSelection
    private val selectedBuffer get() = bufferSelection ?: BufferSlot.ONE_SHOT
    private var visualizerVisible = visualizerVisible
    private var homeBlobMounted = false
    private var skipSilenceEnabled = false
    private val oneShotBlobController = NativeAudioBlobController()
    private val loopingBlobController = NativeAudioBlobController()
    private val latestBlobActivity = FloatArray(2)
    // Persistent Rust state; Android retains only references, operation IDs and
    // clock/coroutine leases. Low bits are also used for scratch-free rendering.
    private var control = 0
    private val pendingClearBuffer get() = BufferSlot.fromStorageCode((control and 3) - 1)
    private val isPreparingRange get() = control and 4 != 0
    private val rangeSavePending get() = control and 8 != 0
    private val showExportClampDialog get() = control and 16 != 0

    private fun step(event: Int, facts: Int = 0): Int {
        val plan = LibraryRouter.route(0x484f0100 or event, control or (facts shl 7))
        control = plan and 127
        return plan
    }

    private fun BufferSlot.code() = storageCode.toInt() + 1
    private fun captureFacts() = (if (service != null) 1 else 0) or
        (if (serviceStateHydrated) 2 else 0) or (if (isSaving) 4 else 0)
    private var activeClearOperationId: Long? = null
    private var bufferClearStatus: BufferClearStatus? = null
    private var clampWarningSeconds = 0f
    private var pendingExportRange: ExportRange? = null
    private var rangeSnapshot: ReverbService.TimelineSnapshot? = null
    private var rangeSnapshotBuffer: BufferSlot? = null
    private var pendingExportSnapshot: ReverbService.TimelineSnapshot? = null
    private var errorMessage: String? = null
    private var saveStatus: CaptureSaveStatus? = null
    private class Bookkeeping {
        var hasRecorderSelectionBaseline = false
        var latestListeningCommandGeneration = Long.MIN_VALUE
        var timelineSnapshotRequestGeneration = 0L
        var activeSaveReceiver: SaveResultReceiver? = null
    }
    private val bookkeeping = Bookkeeping()
    private val mutableState = MutableStateFlow(snapshot())
    val state: StateFlow<NativeCaptureUiState> = mutableState.asStateFlow()
    private val clock = DisplayClock()
    private var clearPoll: Job? = null
    private var clearPollService: ReverbService? = null
    private var clearPollOperationId: Long? = null
    private var feedbackJob: Job? = null
    private var feedbackStatus: CaptureSaveStatus? = null
    private val feedbackVisible = MutableStateFlow(false)
    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { refreshPresentationVisibility() }

    val actions = ReverbHomeActions(
        selectBuffer = { bufferSelection = it; publish() },
        activateBuffer = ::activateBuffer,
        openBufferSettings = { slot ->
            if (service?.isCaptureConfigurationUnavailable() == true) activateBuffer(slot)
            else callbacks.onOpenBufferSettings(slot)
        },
        exportFull = ::exportFull,
        exportCustom = ::exportCustom,
        clearBuffer = ::requestClearBuffer,
        openLibrary = { callbacks.onOpenLibrary() },
    )

    init {
        requireNotNull(scope.coroutineContext[MonotonicFrameClock]) {
            "Capture UI jobs must inherit their owning window's frame clock"
        }
    }

    fun attach() {
        check(screenAlive.get() && !attached)
        attached = true
        view.addOnAttachStateChangeListener(clock)
        lifecycleOwner.lifecycle.addObserver(clock)
        view.viewTreeObserver.addOnWindowFocusChangeListener(focus)
        binding = serviceUiOwner.bind(context, lifecycleOwner, view, screenAlive::get,
            object : CaptureServiceUiOwner.BindingCallbacks {
                override fun bindingAccepted() {
                    if (serviceBindingRejected) {
                        serviceBindingRejected = false
                        publish()
                    }
                }
                override fun bindingRejected() {
                    serviceBindingRejected = true
                    unavailable(markSavingAsCancelRequested = false)
                }
                override fun connected(connectedService: ReverbService) {
                    serviceBindingRejected = false
                    if (service != null && service !== connectedService) clearConnectedServiceState(false)
                    bookkeeping.latestListeningCommandGeneration = Long.MIN_VALUE
                    serviceStateHydrated = false
                    replaceService(connectedService)
                    connectedService.currentBufferClearStatus()?.takeIf { clearStatusPlan(it) == 0 }?.let {
                        activeClearOperationId = it.operationId
                        bufferClearStatus = it
                    }
                    requestRecorderState(connectedService)
                    publish()
                }
                override fun unavailable(markSavingAsCancelRequested: Boolean) {
                    clearConnectedServiceState(markSavingAsCancelRequested)
                    publish()
                }
                override fun stopped() {
                    detachActiveSaveUi()
                    clearConnectedServiceState(false)
                    publish()
                }
            })
        refreshPresentationVisibility()
        scope.launch {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                SilenceGatePreferences.revision.collectLatest {
                    val enabled = withContext(Dispatchers.IO) {
                        // Unavailable settings omit this cosmetic treatment; they grant no capture authority.
                        runCatching { SilenceGatePreferences.read(context).config.enabled }.getOrDefault(false)
                    }
                    if (skipSilenceEnabled != enabled) { skipSilenceEnabled = enabled; publish() }
                }
            }
        }
        publish()
    }

    /** Only the UI owns these ticks. No idle wakeups waiting for a service.
     * Keep a single callback rather than allocating a continuation every tick. */
    private inner class DisplayClock : Runnable, View.OnAttachStateChangeListener, LifecycleEventObserver {
        var plan = 0
            private set

        fun update(connected: Boolean = false) {
            if (plan != 0) view.removeCallbacks(this)
            plan = LibraryRouter.route(0x484f0002, (if (attached && screenAlive.get()) 1 else 0) or
                (if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) 2 else 0) or
                (if (view.isAttachedToWindow) 4 else 0) or (if (service != null) 8 else 0) or
                (if (connected) 16 else 0))
            if (plan != 0) view.postDelayed(this, if (plan and (1 shl 20) != 0) 0L else (plan and 1023).toLong())
            restartClearPoll()
        }

        fun park() {
            view.removeCallbacks(this)
            plan = 0
            restartClearPoll()
        }

        override fun onViewAttachedToWindow(v: View) = update()
        override fun onViewDetachedFromWindow(v: View) = park()
        override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
            when (event) {
                Lifecycle.Event.ON_RESUME -> update()
                Lifecycle.Event.ON_PAUSE -> park()
                else -> Unit
            }
        }

        override fun run() {
            val recorder = service ?: return
            if (plan == 0 || !scope.isActive) return
            view.postDelayed(this, (plan and 1023).toLong())
            requestRecorderState(recorder, periodic = true)
            recorder.consumePendingError()?.let { errorMessage = it; publish() }
        }
    }

    /** The navigation host calls this after visibility changes; it never starts/stops capture. */
    fun setVisualizerVisible(value: Boolean) {
        if (visualizerVisible == value) return
        visualizerVisible = value
        reconcileVisualizationLease()
        refreshPresentationVisibility()
        publish()
    }

    /** Only the mounted Home blob consumes live frames. Range retains its route visibility. */
    fun setHomeBlobMounted(mounted: Boolean) {
        if (!screenAlive.get() || homeBlobMounted == mounted) return
        homeBlobMounted = mounted
        reconcileVisualizationLease()
    }

    fun refreshPresentationVisibility() {
        feedbackVisible.value = callbacks.isSaveFeedbackVisible() && view.hasWindowFocus()
    }
    fun savedSelection(): BufferSlot? = bufferSelection
    fun sampledBlobActivity(slot: BufferSlot): Float = latestBlobActivity[if (slot == BufferSlot.ONE_SHOT) 0 else 1]

    private fun snapshot() = NativeCaptureUiState(
        ReverbHomeBodyState(activeBuffer, oneShotMetrics, loopingMetrics, oneShotEnabled, oneShotFull,
            loopingEnabled, resolvedRetentionMode, isListening, isSaving, service != null,
            serviceStateHydrated, isPreparingRange, oneShotBlobController, loopingBlobController,
            visualizerVisible, skipSilenceEnabled, serviceBindingRejected),
        selectedBuffer, pendingClearBuffer,
        bufferClearStatus?.takeIf { activeClearOperationId == it.operationId },
        showExportClampDialog, clampWarningSeconds, rangeSnapshot, rangeSnapshotBuffer, saveStatus, errorMessage,
        rangeSavePending,
    )

    // StateFlow suppresses equivalent emissions, but would still allocate both
    // snapshots on every idle poll. Controllers are immutable for this owner.
    private fun matchesOwner(last: NativeCaptureUiState): Boolean =
        last.body.activeBuffer == activeBuffer && last.body.listening == isListening &&
        last.body.oneShotMetrics === oneShotMetrics &&
        last.body.loopingMetrics === loopingMetrics &&
        last.body.oneShotEnabled == oneShotEnabled && last.body.oneShotFull == oneShotFull &&
        last.body.loopingEnabled == loopingEnabled && last.body.retentionMode == resolvedRetentionMode &&
        last.body.saving == isSaving && last.body.serviceConnected == (service != null) &&
        last.body.serviceStateHydrated == serviceStateHydrated && last.body.preparingRange == isPreparingRange &&
        last.body.visualizerVisible == visualizerVisible && last.body.skipSilenceEnabled == skipSilenceEnabled &&
        last.body.serviceBindingRejected == serviceBindingRejected &&
        last.selectedBuffer == selectedBuffer &&
        last.pendingClearBuffer == pendingClearBuffer &&
        last.clearStatus == bufferClearStatus?.takeIf { activeClearOperationId == it.operationId } &&
        last.showExportClamp == showExportClampDialog &&
        last.clampWarningSeconds.toBits() == clampWarningSeconds.toBits() &&
        last.rangeSnapshot === rangeSnapshot &&
        last.rangeSnapshotBuffer == rangeSnapshotBuffer &&
        last.saveStatus == saveStatus && last.errorMessage == errorMessage &&
        last.rangeSavePending == rangeSavePending

    private fun publish() {
        val previous = mutableState.value
        if (control and 96 != 0 && previous.selectedBuffer != selectedBuffer &&
            step(16, selectedBuffer.code() shl 4) and RETIRE != 0) invalidateTimelineSnapshotPreparation()
        if (previous.body.activeBuffer != activeBuffer) {
            when (activeBuffer) {
                BufferSlot.ONE_SHOT -> { latestBlobActivity[1] = 0f; loopingBlobController.clear() }
                BufferSlot.LOOPING -> { latestBlobActivity[0] = 0f; oneShotBlobController.clear() }
                null -> { latestBlobActivity.fill(0f); oneShotBlobController.clear(); loopingBlobController.clear() }
            }
        }
        if (!matchesOwner(previous)) mutableState.value = snapshot()
        restartClearPoll()
        restartFeedbackDeadline()
    }

    private fun replaceService(next: ReverbService?) {
        val previous = service
        if (previous === next || !closeLeases() || service !== previous) return
        captureCommandOwner.retire()
        captureCommandOwner = CaptureCommandUiOwner()
        pendingStatePoll = null
        service = next
        if (attached && screenAlive.get()) {
            if (next != null) {
                val fresh = CaptureUiReceipt(next, lifecycleOwner.lifecycle, view, owner = uiForegroundOwner)
                foreground = fresh
                fresh.install()
                if (foreground !== fresh) return
                reconcileVisualizationLease()
            }
            if (service === next) clock.update(connected = next != null)
        }
    }

    private fun reconcileVisualizationLease() {
        val recorder = service ?: return
        if (foreground == null) return
        val plan = LibraryRouter.route(0x484f0001, (if (visualizerVisible) 4 else 0) or
            (if (screenAlive.get()) 128 else 0) or (if (attached) 256 else 0) or
            (if (homeBlobMounted) 512 else 0) or 1024)
        if (plan and 16 == 0) closeVisualizationLease()
        else if (visualization == null) {
            val fresh = CaptureUiReceipt(recorder, lifecycleOwner.lifecycle, view,
                callback = visualizationCallback, clearFrames = { oneShotBlobController.clear(); loopingBlobController.clear() })
            visualization = fresh
            fresh.install()
        }
    }

    private fun closeLeases(): Boolean {
        val retired = foreground
        retired?.close()
        if (foreground !== retired) return false
        foreground = null
        closeVisualizationLease()
        return foreground == null
    }

    private fun closeVisualizationLease() {
        val retired = visualization
        visualization = null
        retired?.close()
    }

    private val visualizationCallback = ReverbService.VisualizationCallback { frame ->
        when (frame.bufferSlot) {
            BufferSlot.ONE_SHOT -> {
                latestBlobActivity[0] = frame.activity.coerceIn(0f, 1f)
                oneShotBlobController.submit(frame)
            }
            BufferSlot.LOOPING -> {
                latestBlobActivity[1] = frame.activity.coerceIn(0f, 1f)
                loopingBlobController.submit(frame)
            }
            null -> Unit
        }
    }

    private fun invalidateTimelineSnapshotPreparation() {
        bookkeeping.timelineSnapshotRequestGeneration++
        step(3)
        rangeSnapshotBuffer = null
    }
    private fun canDisplaySaveFeedback(): Boolean = screenAlive.get() && callbacks.isSaveFeedbackVisible() &&
        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        view.isAttachedToWindow && view.isShown && view.hasWindowFocus()
    private fun detachActiveSaveUi() {
        bookkeeping.activeSaveReceiver?.detachUi()
        bookkeeping.activeSaveReceiver = null
        if (isSaving) { isSaving = false; saveStatus = null }
    }
    private fun clearConnectedServiceState(markSavingAsCancelRequested: Boolean) {
        closeCaptureSnapshotsBestEffort(rangeSnapshot, pendingExportSnapshot)
        rangeSnapshot = null; rangeSnapshotBuffer = null
        step(2)
        pendingExportSnapshot = null; pendingExportRange = null
        activeClearOperationId = null; bufferClearStatus = null
        invalidateTimelineSnapshotPreparation()
        if (markSavingAsCancelRequested && isSaving) saveStatus = markExportCancelRequested(saveStatus)
        serviceStateHydrated = false
        replaceService(null)
    }

    private fun requestRecorderState(recorder: ReverbService) = requestRecorderState(recorder, periodic = false)

    private fun requestRecorderState(recorder: ReverbService, periodic: Boolean) {
        val requestConnectionGeneration = serviceUiOwner.connectionGeneration
        // A slow audio-thread read must not accumulate another callback every 500 ms.
        // Explicit action/connection refreshes still pass through immediately.
        if (periodic && pendingStatePoll != null &&
            pendingStatePollConnectionGeneration == requestConnectionGeneration) return
        val callback = object : ReverbService.StateCallback {
            override fun awaitingStorage() {
                if (pendingStatePoll === this) pendingStatePoll = null
            }
            override fun state(commandGeneration: Long, listeningEnabled: Boolean, activeBufferSlot: BufferSlot?,
                oneShotSeconds: Float, oneShotBytes: Long, loopingSeconds: Float, loopingBytes: Long,
                oneShotIsEnabled: Boolean, oneShotIsFull: Boolean, loopingIsEnabled: Boolean,
                retentionMode: RetentionMode?, exporting: Boolean) {
                if (pendingStatePoll === this) pendingStatePoll = null
                val plan = LibraryRouter.homeSnapshot(requestConnectionGeneration, serviceUiOwner.connectionGeneration,
                    commandGeneration, bookkeeping.latestListeningCommandGeneration,
                    homeBufferFlags(retentionMode, oneShotIsEnabled, oneShotIsFull, loopingIsEnabled) or
                        homeSelectionFlags(bookkeeping.hasRecorderSelectionBaseline, bufferSelection != null,
                            isListening, listeningEnabled, activeBufferSlot, activeBuffer) or
                        homeFeedbackFlags(exporting, bookkeeping.activeSaveReceiver != null, saveStatus))
                if (plan < 0) return
                bookkeeping.latestListeningCommandGeneration = commandGeneration
                isListening = listeningEnabled
                activeBuffer = activeBufferSlot
                oneShotMetrics = oneShotMetrics.updated(oneShotSeconds, oneShotBytes)
                loopingMetrics = loopingMetrics.updated(loopingSeconds, loopingBytes)
                oneShotEnabled = plan and 2 != 0
                oneShotFull = plan and 4 != 0
                loopingEnabled = plan and 8 != 0
                resolvedRetentionMode = retentionMode
                saveStatus = homeFeedback(plan, saveStatus) { recorder.currentExportCancellable() }
                isSaving = plan and 256 != 0
                serviceStateHydrated = true
                bufferSelection = when (plan and 48) {
                    16 -> checkNotNull(activeBufferSlot)
                    32 -> defaultStartupBufferSlot(oneShotEnabled, oneShotFull, loopingEnabled)
                    else -> selectedBuffer
                }
                bookkeeping.hasRecorderSelectionBaseline = true
                publish()
            }
        }
        if (periodic) {
            pendingStatePollConnectionGeneration = requestConnectionGeneration
            pendingStatePoll = callback
        }
        recorder.getState(callback)
    }

    private fun BufferMetrics.updated(seconds: Float, bytes: Long) =
        if (this.bytes == bytes && this.seconds.toBits() == seconds.toBits()) this else BufferMetrics(seconds, bytes)

    private fun restartClearPoll() {
        val recorder = if (clock.plan == 0) null else service
        val operationId = activeClearOperationId
        if (recorder == clearPollService && operationId == clearPollOperationId) return
        clearPollService = recorder
        clearPollOperationId = operationId
        clearPoll?.cancel(); clearPoll = null
        if (recorder == null || operationId == null) return
        val interval = (clock.plan ushr 10 and 1023).toLong()
        clearPoll = scope.launch {
            while (service === recorder && activeClearOperationId == operationId) {
                val status = recorder.currentBufferClearStatus()?.takeIf { it.operationId == operationId }
                val plan = clearStatusPlan(status)
                bufferClearStatus = status
                if (plan and 2 != 0) {
                    // A gone operation disowns before synchronous refresh; a
                    // terminal receipt remains visible through that refresh.
                    if (status == null) activeClearOperationId = null
                    requestRecorderState(recorder)
                    if (plan and 4 != 0)
                        AppFeedbackCenter.post(resources.getString(R.string.clear_buffer_cancelled), FeedbackTone.INFO)
                    if (plan and 8 != 0)
                        errorMessage = recorder.consumePendingError() ?: errorMessage ?: resources.getString(R.string.clear_buffer_failed)
                    if (status != null) {
                        activeClearOperationId = null; bufferClearStatus = null
                    }
                }
                publish()
                if (plan and 2 != 0) return@launch
                delay(interval)
            }
        }
    }

    private fun restartFeedbackDeadline() {
        if (feedbackStatus == saveStatus) return
        feedbackStatus = saveStatus
        feedbackJob?.cancel(); feedbackJob = null
        val current = saveStatus as? CaptureSaveStatus.Saved ?: return
        feedbackJob = scope.launch {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                feedbackVisible.collectLatest { visible ->
                    if (!visible) return@collectLatest
                    dismissSavedFeedbackAfterTimeout(current, accessibilityManager, { saveStatus },
                        { saveStatus = null; publish() }, canDisplay = ::canDisplaySaveFeedback,
                        awaitVisibleFrame = { withFrameNanos { }; withFrameNanos { } })
                }
            }
        }
    }

    private fun activateBuffer(bufferSlot: BufferSlot) {
        val recorder = service
        if (recorder != null && step(15, captureFacts()) and WORK != 0) {
            val action = captureBlobTapAction(bufferSlot, isListening, activeBuffer,
                oneShotEnabled, oneShotFull, loopingEnabled)
            if (captureBlobCommandMaySubmit(action, recorder.canRetryCaptureConfiguration())) {
                val connectionGeneration = serviceUiOwner.connectionGeneration
                val accepted = captureCommandOwner.submit(
                    transfer = { recorder.requestCaptureBlobTap(bufferSlot, it) },
                    onResult = { completion ->
                        val current = screenAlive.get() && service === recorder &&
                            connectionGeneration == serviceUiOwner.connectionGeneration
                        if (current) {
                            val result = completion.command
                            if (result.accepted && result.generation >= bookkeeping.latestListeningCommandGeneration) {
                                bookkeeping.latestListeningCommandGeneration = result.generation
                                isListening = completion.action != CaptureBlobTapAction.STOP
                                activeBuffer = completion.bufferSlot
                                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            }
                            completion.errorMessage?.let { errorMessage = it }
                            requestRecorderState(recorder)
                            publish()
                        }
                        current
                    })
                if (!accepted) recorder.consumePendingError()?.let { errorMessage = it; publish() }
            }
        }
    }

    private fun requestClearBuffer(slot: BufferSlot) {
        if (step(0, captureFacts() or (if (activeClearOperationId != null) 8 else 0) or
                (slot.code() shl 4)) and WORK != 0) publish()
    }
    fun dismissClearBuffer() { step(1); publish() }
    fun confirmClearBuffer() {
        val slot = pendingClearBuffer ?: return
        val recorder = service
        val id = recorder?.startClearBuffer(slot)
        step(1)
        if (recorder == null || id == null) errorMessage = resources.getString(R.string.clear_buffer_failed)
        else {
            activeClearOperationId = id
            bufferClearStatus = recorder.currentBufferClearStatus()
                ?: BufferClearStatus(operationId = id, bufferSlot = slot, phase = BufferClearPhase.STARTING)
        }
        publish()
    }
    fun cancelClearBuffer() {
        val status = bufferClearStatus ?: return
        val id = activeClearOperationId ?: return
        if (status.operationId != id) return
        if (service?.cancelBufferClear(id) == true) {
            bufferClearStatus = status.copy(phase = BufferClearPhase.CANCELLING); publish()
        }
    }
    fun dismissError() { errorMessage = null; publish() }
    fun cancelExport() {
        if (service?.cancelCurrentExport() == true) { saveStatus = markExportCancelRequested(saveStatus); publish() }
    }

    private fun startOwnedExport(recorder: ReverbService?, range: ExportRange, snapshot: ReverbService.TimelineSnapshot?) {
        val exportBookkeeping = bookkeeping
        startExport(context, recorder, range, snapshot,
            setSaving = { isSaving = it; publish() },
            onStatus = {
                saveStatus = it
                if (it !is CaptureSaveStatus.Saving) finishRangeSave()
                publish()
            },
            onError = { errorMessage = it; publish() },
            onSaved = { callbacks.onRecordingSaved() }, canDisplay = ::canDisplaySaveFeedback,
            onReceiverCreated = { exportBookkeeping.activeSaveReceiver = it },
            onReceiverTerminal = {
                if (exportBookkeeping.activeSaveReceiver === it) exportBookkeeping.activeSaveReceiver = null
            })
    }
    private fun finishRangeSave() {
        if (rangeSavePending && step(12) and RETIRE != 0) rangeSnapshotBuffer = null
    }

    private fun queueOrStartExport(recorder: ReverbService?, range: ExportRange, snapshot: ReverbService.TimelineSnapshot) {
        if (range.warningDurationSeconds != null) {
            clampWarningSeconds = range.warningDurationSeconds
            pendingExportRange = range
            closeCaptureSnapshotsBestEffort(pendingExportSnapshot)
            pendingExportSnapshot = snapshot; step(10)
        } else startOwnedExport(recorder, range, snapshot)
        publish()
    }
    fun proceedExportClamp() {
        step(11)
        val range = pendingExportRange
        if (range != null) {
            val snapshot = pendingExportSnapshot
            pendingExportRange = null; pendingExportSnapshot = null
            startOwnedExport(service, range, snapshot)
        }
        publish()
    }
    fun dismissExportClamp() {
        step(11); pendingExportRange = null
        closeCaptureSnapshotsBestEffort(pendingExportSnapshot); pendingExportSnapshot = null
        finishRangeSave()
        publish()
    }
    fun dismissRangeExport() {
        if (step(13) and WORK == 0) return
        closeCaptureSnapshotsBestEffort(rangeSnapshot)
        rangeSnapshot = null; rangeSnapshotBuffer = null
        invalidateTimelineSnapshotPreparation()
        publish()
    }
    /** Capture once when binding the range view; submit uses that same rendered configuration. */
    fun rangeExportConfig(): ExportUiConfig = currentExportConfig(context, service)
    fun rangeExportLimitSeconds(config: ExportUiConfig): Double {
        return exportDurationLimitExactSeconds(config.format, config.codec, config.sampleRate,
            config.channelCount, config.sampleFormat)
    }
    fun submitRangeExport(startSeconds: Float, endSeconds: Float, renderedConfig: ExportUiConfig) {
        val snapshot = rangeSnapshot ?: return
        val slot = rangeSnapshotBuffer ?: return
        if (step(8, captureFacts()) and WORK == 0) return
        val range = buildCustomExportRange(snapshot.durationSeconds, startSeconds, endSeconds,
            renderedConfig).copy(rememberOnSave = ExportRangeMemory(slot, snapshot.durationSeconds))
        // Transfer the lease immediately, retaining only presentation until durable admission.
        rangeSnapshot = null
        invalidateTimelineSnapshotPreparation()
        rangeSnapshotBuffer = slot
        step(9)
        queueOrStartExport(service, range, snapshot)
    }

    private fun reportEmptyExport() =
        AppFeedbackCenter.post(resources.getString(R.string.nothing_to_export), FeedbackTone.INFO)
    private fun exportFull(slot: BufferSlot) = requestSnapshot(slot, custom = false)
    private fun exportCustom(slot: BufferSlot) = requestSnapshot(slot, custom = true)

    private fun requestSnapshot(slot: BufferSlot, custom: Boolean) {
        val recorder = service ?: return
        val metrics = if (slot == BufferSlot.ONE_SHOT) oneShotMetrics else loopingMetrics
        val plan = step(if (custom) 5 else 4,
            captureFacts() or (if (metrics.seconds.coerceAtLeast(0f) <= 0f) 8 else 0) or (slot.code() shl 4))
        if (plan and WORK == 0) {
            if (plan and UNAVAILABLE != 0) reportEmptyExport()
            return
        }
        val generation = ++bookkeeping.timelineSnapshotRequestGeneration
        if (custom) rangeSnapshotBuffer = slot
        publish()
        recorder.acquireTimelineSnapshot(slot) { snapshot ->
            val acceptance = step(6, (if (generation == bookkeeping.timelineSnapshotRequestGeneration) 1 else 0) or
                (if (custom) 2 else 0) or (if (selectedBuffer == slot) 4 else 0) or (slot.code() shl 4))
            if (acceptance and WORK == 0) {
                closeCaptureSnapshotsBestEffort(snapshot)
                if (acceptance and RETIRE != 0 && generation == bookkeeping.timelineSnapshotRequestGeneration) {
                    step(3); publish()
                }
                return@acquireTimelineSnapshot
            }
            val current = screenAlive.get() && service === recorder
            val seconds = if (current && snapshot != null) snapshot.durationSeconds else 0.0
            val result = step(7, (if (current) 1 else 0) or (if (snapshot != null) 2 else 0) or
                (if (custom) 4 else 0) or (if (seconds > 0.0) 8 else 0) or (if (seconds <= 0.0) 16 else 0)) and COMMANDS
            when (result) {
                WORK -> {
                    checkNotNull(snapshot)
                    if (custom) {
                        closeCaptureSnapshotsBestEffort(rangeSnapshot)
                        rangeSnapshot = snapshot; rangeSnapshotBuffer = slot
                    } else {
                        val range = buildCustomExportRange(seconds, 0f, seconds.toFloat(),
                            currentExportConfig(context, recorder)).copy(rememberOnSave = ExportRangeMemory(slot, seconds))
                        queueOrStartExport(recorder, range, snapshot)
                        return@acquireTimelineSnapshot
                    }
                }
                else -> {
                    closeCaptureSnapshotsBestEffort(snapshot)
                    if (result == UNAVAILABLE) {
                        if (custom) rangeSnapshotBuffer = null
                        reportEmptyExport()
                    }
                }
            }
            publish()
        }
    }

    override fun close() {
        if (!screenAlive.compareAndSet(true, false)) return
        clock.park()
        lifecycleOwner.lifecycle.removeObserver(clock)
        view.removeOnAttachStateChangeListener(clock)
        pendingStatePoll = null
        captureCommandOwner.retire()
        scope.cancel()
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
        // binding.close delivers stopped, which detaches receiver UI and releases draft snapshots.
        try { binding?.close() } finally {
            binding = null
            closeLeases()
            if (!attached) {
                detachActiveSaveUi()
                closeCaptureSnapshotsBestEffort(rangeSnapshot, pendingExportSnapshot)
                rangeSnapshot = null; pendingExportSnapshot = null
            }
            attached = false
        }
    }

    companion object {
        private const val WORK = 128
        private const val UNAVAILABLE = 256
        private const val RETIRE = 512
        private const val COMMANDS = WORK or UNAVAILABLE or RETIRE
        private val clearStatusPlans by lazy { LibraryRouter.route(0x484f010e, 0) }
        private fun clearStatusPlan(status: BufferClearStatus?) =
            (clearStatusPlans ushr ((status?.phase?.ordinal ?: 6) * 4)) and 15
    }
}

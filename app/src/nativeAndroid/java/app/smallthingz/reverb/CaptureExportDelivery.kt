package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotStartSeconds
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.rangeSnapshotEndSeconds

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ExportRangeMemory(
    val bufferSlot: ReverbService.BufferSlot,
    val availableSeconds: Double,
)

internal data class ExportRange(
    val startSeconds: Float,
    val endSeconds: Float,
    val warningDurationSeconds: Float?,
    val rememberOnSave: ExportRangeMemory? = null,
)

internal data class ExportUiConfig(
    val format: ExportFormat,
    val codec: ExportCodec,
    val sampleFormat: PcmSampleFormat,
    val sampleRate: Int,
    val channelCount: Int,
)

internal data class BufferMetrics(
    val seconds: Float,
    val bytes: Long,
)

internal sealed interface CaptureSaveStatus {
    data class Saving(val cancellable: Boolean) : CaptureSaveStatus
    data class Saved(val recording: RecordingEntity) : CaptureSaveStatus
}

internal fun markExportCancelRequested(status: CaptureSaveStatus?): CaptureSaveStatus? =
    if (status is CaptureSaveStatus.Saving) status.copy(cancellable = false) else status

internal fun reconcileCaptureExportStatus(
    exporting: Boolean,
    receiverAttached: Boolean,
    status: CaptureSaveStatus?,
    cancellable: Boolean = true,
): CaptureSaveStatus? = when {
    exporting && status == null -> CaptureSaveStatus.Saving(cancellable = cancellable)
    exporting && status is CaptureSaveStatus.Saving && status.cancellable && !cancellable -> status.copy(cancellable = false)
    !exporting && !receiverAttached && status is CaptureSaveStatus.Saving -> null
    else -> status
}

internal fun captureExportUiBusy(
    exporting: Boolean,
    receiverAttached: Boolean,
    status: CaptureSaveStatus?,
): Boolean = exporting || (receiverAttached && status is CaptureSaveStatus.Saving)

internal fun captureServiceInteractionReady(
    serviceConnected: Boolean,
    stateHydrated: Boolean,
): Boolean = serviceConnected && stateHydrated

internal data class CaptureBufferReadout(
    val primary: String,
    val secondary: String?,
)

internal data class CaptureResolvedBufferState(
    val oneShotEnabled: Boolean,
    val oneShotFull: Boolean,
    val loopingEnabled: Boolean,
)

internal fun captureResolvedBufferState(
    retentionMode: RetentionMode?,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): CaptureResolvedBufferState {
    val resolved = retentionMode != null
    val resolvedOneShotEnabled = resolved && oneShotEnabled
    return CaptureResolvedBufferState(
        oneShotEnabled = resolvedOneShotEnabled,
        oneShotFull = resolvedOneShotEnabled && oneShotFull,
        loopingEnabled = resolved && loopingEnabled,
    )
}

internal fun captureBufferReadout(
    retentionMode: RetentionMode?,
    disabled: Boolean,
    seconds: Float,
    bytes: Long,
    disabledLabel: String,
): CaptureBufferReadout {
    if (disabled) return CaptureBufferReadout(disabledLabel, null)
    if (retentionMode == null) return CaptureBufferReadout("—", null)
    val time = formatShortTimer(seconds.coerceAtLeast(0f))
    val size = formatShortFileSize(bytes.coerceAtLeast(0L))
    return if (retentionMode == RetentionMode.TIME) {
        CaptureBufferReadout(time, size)
    } else {
        CaptureBufferReadout(size, time)
    }
}


internal fun startExport(
    context: Context,
    service: ReverbService?,
    range: ExportRange,
    snapshot: ReverbService.TimelineSnapshot? = null,
    setSaving: (Boolean) -> Unit,
    onStatus: (CaptureSaveStatus?) -> Unit,
    onError: (String) -> Unit = {},
    onSaved: () -> Unit = {},
    canDisplay: () -> Boolean = { true },
    onReceiverCreated: (SaveResultReceiver) -> Unit = {},
    onReceiverTerminal: (SaveResultReceiver) -> Unit = {},
) {
    val recorder = service ?: run {
        closeCaptureSnapshotsBestEffort(snapshot)
        setSaving(false)
        onStatus(null)
        onError(context.getString(R.string.save_failed))
        return
    }
    setSaving(true)
    onStatus(CaptureSaveStatus.Saving(cancellable = false))
    val appContext = context.applicationContext
    val receiver = SaveResultReceiver(
        context = appContext,
        setSaving = setSaving,
        onStatus = onStatus,
        onError = onError,
        onSaved = onSaved,
        canDisplay = canDisplay,
        onCommitted = { recording ->
            range.rememberOnSave?.let { memory ->
                rememberSuccessfulRangeExport(
                    context = appContext,
                    bufferSlot = memory.bufferSlot,
                    availableSeconds = memory.availableSeconds,
                    startSeconds = range.startSeconds,
                    endSeconds = range.endSeconds,
                    actualSelectionMillis = recording.durationMillis,
                )
            }
        },
        onTerminal = onReceiverTerminal,
    )
    onReceiverCreated(receiver)
    try {
        if (snapshot != null) {
            recorder.dumpRecordingRange(snapshot, range.startSeconds, range.endSeconds, receiver, "")
        } else {
            recorder.dumpRecordingRange(range.startSeconds, range.endSeconds, receiver, "")
        }
    } catch (error: Exception) {
        closeCaptureSnapshotsBestEffort(snapshot)
        receiver.fileFailed(context.getString(R.string.save_failed), error)
    }
}

internal fun buildCustomExportRange(
    availableSeconds: Double,
    requestedStartSeconds: Float,
    requestedEndSeconds: Float,
    exportConfig: ExportUiConfig,
): ExportRange {
    val available = availableSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
    val exactStart = rangeSnapshotStartSeconds(available, requestedStartSeconds, requestedEndSeconds)
    val exactEnd = rangeSnapshotEndSeconds(available, requestedStartSeconds, requestedEndSeconds)
    val start = exactStart.toFloat()
    val end = exactEnd.toFloat()
    val maxDuration = exportDurationLimitExactSeconds(
        exportConfig.format,
        exportConfig.codec,
        exportConfig.sampleRate,
        exportConfig.channelCount,
        exportConfig.sampleFormat,
    )
    val selectedDuration = exactEnd - exactStart
    // Empty input is rejection, not overflow: never expand it into a different export.
    return if (selectedDuration <= 0.0 || rangeExportSelectionWithinLimit(selectedDuration, maxDuration)) {
        ExportRange(start, end, null)
    } else {
        ExportRange(
            startSeconds = (exactEnd - maxDuration).coerceAtLeast(0.0).toFloat(),
            endSeconds = end,
            warningDurationSeconds = maxDuration.toFloat(),
        )
    }
}

internal inline fun <T> deliverTerminalResult(
    deliver: () -> T,
    finish: () -> Unit,
): T {
    var deliveryFailure: Throwable? = null
    try {
        return deliver()
    } catch (error: Throwable) {
        deliveryFailure = error
        throw error
    } finally {
        try {
            finish()
        } catch (cleanupError: Throwable) {
            val primary = deliveryFailure
            if (primary == null) {
                throw cleanupError
            }
            if (cleanupError !== primary) primary.addSuppressed(cleanupError)
        }
    }
}

internal inline fun deliverVisibleTerminalOrFallback(
    deliverVisible: () -> Boolean,
    fallback: () -> Unit,
) {
    var deliveryFailure: Throwable? = null
    val delivered = try {
        deliverVisible()
    } catch (error: Throwable) {
        deliveryFailure = error
        false
    }
    if (!delivered) {
        try {
            fallback()
        } catch (fallbackError: Throwable) {
            val primary = deliveryFailure
            if (primary == null) throw fallbackError
            if (fallbackError !== primary) primary.addSuppressed(fallbackError)
        }
    }
    deliveryFailure?.let { throw it }
}

internal class SaveUiCallbackGate(
    setSaving: (Boolean) -> Unit,
    onStatus: (CaptureSaveStatus?) -> Unit,
    onError: (String) -> Unit,
    onSaved: () -> Unit,
    canDisplay: () -> Boolean = { true },
    onHiddenSaved: ((RecordingEntity) -> Unit)? = null,
) {
    private var canDisplayCallback: (() -> Boolean)? = canDisplay
    private var hiddenSavedCallback: ((RecordingEntity) -> Unit)? = onHiddenSaved
    private var setSavingCallback: ((Boolean) -> Unit)? = setSaving
    private var statusCallback: ((CaptureSaveStatus?) -> Unit)? = onStatus
    private var errorCallback: ((String) -> Unit)? = onError
    private var savedCallback: (() -> Unit)? = onSaved
    var attached: Boolean = true
        private set

    fun detach() {
        attached = false
        canDisplayCallback = null
        hiddenSavedCallback = null
        setSavingCallback = null
        statusCallback = null
        errorCallback = null
        savedCallback = null
    }

    fun queued() {
        if (!attached) return
        try {
            setSavingCallback?.invoke(false)
            statusCallback?.invoke(null)
            savedCallback?.invoke()
        } finally {
            detach()
        }
    }

    fun saved(recording: RecordingEntity): Boolean {
        if (!attached) return false
        val visible = canDisplayCallback?.invoke() == true
        statusCallback?.invoke(if (visible) CaptureSaveStatus.Saved(recording) else null)
        setSavingCallback?.invoke(false)
        savedCallback?.invoke()
        if (visible) return true
        val deliverHidden = hiddenSavedCallback ?: return false
        deliverHidden(recording)
        return true
    }

    fun failed(message: String): Boolean {
        if (!attached) return false
        val visible = canDisplayCallback?.invoke() == true
        setSavingCallback?.invoke(false)
        statusCallback?.invoke(null)
        if (visible) errorCallback?.invoke(message)
        return visible
    }

    fun cancelled(): Boolean {
        if (!attached) return false
        setSavingCallback?.invoke(false)
        statusCallback?.invoke(null)
        return true
    }
}

internal class SaveResultReceiver(
    private val uiCallbacks: SaveUiCallbackGate,
    private val fallback: ReverbService.AudioFileReceiver,
    private val defaultFailureMessage: () -> String,
    private val onCommitted: (RecordingEntity) -> Unit = {},
    private val onTerminal: (SaveResultReceiver) -> Unit = {},
    private val onCommittedFailure: (Throwable) -> Unit = {},
    onUiTerminal: ((SaveResultReceiver) -> Unit)? = null,
) : ReverbService.AudioFileReceiver {
    constructor(
        context: Context,
        setSaving: (Boolean) -> Unit,
        onStatus: (CaptureSaveStatus?) -> Unit,
        onError: (String) -> Unit = {},
        onSaved: () -> Unit = {},
        canDisplay: () -> Boolean = { true },
        onCommitted: (RecordingEntity) -> Unit = {},
        onTerminal: (SaveResultReceiver) -> Unit = {},
    ) : this(
        uiCallbacks = SaveUiCallbackGate(
            setSaving, onStatus, onError, onSaved, canDisplay,
            onHiddenSaved = context.applicationContext.let { appContext ->
                { _ ->
                    AppFeedbackCenter.post(
                        appContext.getString(R.string.recording_saved),
                        FeedbackTone.SUCCESS,
                    )
                }
            },
        ),
        fallback = NotifyFileReceiver(context.applicationContext),
        defaultFailureMessage = context.applicationContext.let { appContext ->
            { appContext.getString(R.string.save_failed) }
        },
        onCommitted = onCommitted,
        onUiTerminal = onTerminal,
        onCommittedFailure = context.applicationContext.let { appContext ->
            { error -> reportUnexpectedRecordingOperationFailure(appContext, "Save range bookkeeping", error) }
        },
    )

    private val terminalDelivered = AtomicBoolean(false)
    private val queuedDelivered = AtomicBoolean(false)
    private val uiRetired = AtomicBoolean(false)
    private val uiTerminal = AtomicReference(onUiTerminal)

    fun detachUi() {
        uiTerminal.set(null)
        uiCallbacks.detach()
    }

    override fun saveQueued(jobId: String) {
        if (terminalDelivered.get() || !queuedDelivered.compareAndSet(false, true)) return
        // Admission ends this UI lease. Encoding keeps only process-owned terminal delivery.
        deliverTerminalResult(deliver = { uiCallbacks.queued() }, finish = ::finish)
    }

    override fun fileReady(recording: RecordingEntity) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = {
                // Range-memory bookkeeping is convenience state; it must never suppress terminal
                // delivery for a recording that is already durably committed.
                runCleanupReportingThrowable(
                    cleanup = { onCommitted(recording) },
                    onFailure = onCommittedFailure,
                )
                deliverVisibleTerminalOrFallback(
                    deliverVisible = { uiCallbacks.saved(recording) },
                    fallback = { fallback.fileReady(recording) },
                )
            },
            finish = ::finish,
        )
    }

    override fun fileFailed(message: String, error: Throwable?) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = {
                val text = if (message.isBlank()) defaultFailureMessage() else message
                deliverVisibleTerminalOrFallback(
                    deliverVisible = { uiCallbacks.failed(text) },
                    fallback = { fallback.fileFailed(message, error) },
                )
            },
            finish = ::finish,
        )
    }

    override fun fileCancelled() {
        if (!terminalDelivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = { uiCallbacks.cancelled() },
            finish = ::finish,
        )
    }

    private fun finish() {
        uiCallbacks.detach()
        if (uiRetired.compareAndSet(false, true)) {
            val notifyUi = uiTerminal.getAndSet(null)
            deliverTerminalResult(deliver = { notifyUi?.invoke(this) }, finish = { onTerminal(this) })
        }
    }
}

internal fun currentExportConfig(context: Context, recorder: ReverbService?): ExportUiConfig {
    val activeConfig = recorder?.getConfigurationSnapshot()
    val format = activeConfig?.format ?: getConfiguredOutputFormat(context)
    val codec = activeConfig?.codec ?: getConfiguredOutputCodec(context)
    val sampleFormat = activeConfig?.sampleFormat ?: getConfiguredPcmSampleFormat(context)
    val channelMode = activeConfig?.channelMode ?: getConfiguredChannelMode(context)
    val sampleRate = activeConfig?.sampleRate ?: getConfiguredSampleRate(context)
    return ExportUiConfig(
        format = format,
        codec = codec,
        sampleFormat = sampleFormat,
        sampleRate = sampleRate,
        channelCount = channelMode.channelCount,
    )
}

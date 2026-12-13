package app.smallthingz.reverb

internal enum class BufferClearPhase {
    STARTING,
    RUNNING,
    CANCELLING,
    COMPLETED,
    CANCELLED,
    FAILED,
    ;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == CANCELLED || this == FAILED

    val isActive: Boolean
        get() = !isTerminal
}

internal data class BufferClearStatus(
    val operationId: Long,
    val bufferSlot: ReverbService.BufferSlot,
    val phase: BufferClearPhase,
    val totalBytes: Long = 0L,
    val remainingBytes: Long = totalBytes,
    val totalChunks: Int = 0,
    val remainingChunks: Int = totalChunks,
)

internal fun bufferClearProgressFraction(status: BufferClearStatus): Float? =
    CapturePolicy.clearProgress(status.phase == BufferClearPhase.COMPLETED, status.totalBytes,
        status.remainingBytes, status.totalChunks, status.remainingChunks).takeIf { it >= 0f }

internal fun bufferClearCancellationTerminal(
    reportFailure: Boolean,
    cancelRequested: Boolean = false,
    serviceDestroying: Boolean = false,
): BufferClearPhase =
    ClearPlan.phase(ClearPlan.read(ClearPlan.SAMPLE,
        (if (cancelRequested) 1 else 0) or (if (reportFailure) 2 else 0), destroying = serviceDestroying))

internal fun bufferClearTerminalAfterStepFailure(): BufferClearPhase = BufferClearPhase.FAILED

internal fun bufferClearTeardownBeginsFailure(
    cancelRequested: Boolean,
    failureAlreadyRequested: Boolean,
): Boolean = ClearPlan.read(ClearPlan.TEARDOWN,
    (if (cancelRequested) 1 else 0) or (if (failureAlreadyRequested) 2 else 0)) and ClearPlan.ACK != 0

internal fun bufferClearCanContinue(
    cancelRequested: Boolean,
    serviceDestroying: Boolean,
    requestedBuffer: ReverbService.BufferSlot,
    activeBuffer: ReverbService.BufferSlot,
    listeningIntentEnabled: Boolean,
    acceptedGeneration: Long,
    currentGeneration: Long,
): Boolean = CapturePolicy.clearEligible(cancelRequested, serviceDestroying, requestedBuffer == activeBuffer,
    listeningIntentEnabled, acceptedGeneration, currentGeneration)

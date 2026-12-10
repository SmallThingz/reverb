package app.smallthingz.reverb

internal fun shouldApplyRecorderStateSnapshot(
    snapshotConnectionGeneration: Long,
    currentConnectionGeneration: Long,
    snapshotGeneration: Long,
    latestCommandGeneration: Long,
): Boolean = snapshotConnectionGeneration == currentConnectionGeneration &&
    snapshotGeneration >= latestCommandGeneration

internal fun captureSelectedBufferAfterRecorderState(
    currentSelection: ReverbService.BufferSlot,
    wasListening: Boolean,
    previousActiveBuffer: ReverbService.BufferSlot?,
    listening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
): ReverbService.BufferSlot {
    if (!listening || activeBuffer == null) return currentSelection
    return if (!wasListening || previousActiveBuffer != activeBuffer) activeBuffer else currentSelection
}

internal fun timelineSnapshotRequestIsCurrent(
    requestGeneration: Long,
    latestRequestGeneration: Long,
): Boolean = requestGeneration == latestRequestGeneration

internal fun shouldApplyCustomRangeSnapshot(
    requestGeneration: Long,
    latestRequestGeneration: Long,
    requestedBuffer: ReverbService.BufferSlot,
    pendingBuffer: ReverbService.BufferSlot?,
    selectedBuffer: ReverbService.BufferSlot,
): Boolean = requestGeneration == latestRequestGeneration &&
    pendingBuffer == requestedBuffer &&
    selectedBuffer == requestedBuffer

internal enum class CaptureBufferUiState { READY, RECORDING, FILLED, DISABLED }

internal fun isBufferActivelyRecording(
    bufferSlot: ReverbService.BufferSlot,
    isListening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
): Boolean = isListening && activeBuffer == bufferSlot

internal fun captureBufferUiState(
    bufferSlot: ReverbService.BufferSlot,
    enabled: Boolean,
    oneShotFull: Boolean,
    isListening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
): CaptureBufferUiState {
    return when {
        !enabled -> CaptureBufferUiState.DISABLED
        isBufferActivelyRecording(bufferSlot, isListening, activeBuffer) -> CaptureBufferUiState.RECORDING
        bufferSlot == ReverbService.BufferSlot.ONE_SHOT && oneShotFull -> CaptureBufferUiState.FILLED
        else -> CaptureBufferUiState.READY
    }
}

internal fun isCaptureBlockedByOtherBuffer(
    bufferSlot: ReverbService.BufferSlot,
    isListening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
): Boolean = isListening && activeBuffer != null && activeBuffer != bufferSlot

internal enum class CaptureBlobTapAction {
    START,
    STOP,
    SWITCH,
    NONE,
}

internal fun captureBlobTapAction(
    requested: ReverbService.BufferSlot,
    isListening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
    oneShotEnabled: Boolean,
    oneShotFull: Boolean,
    loopingEnabled: Boolean,
): CaptureBlobTapAction = when {
    isListening && activeBuffer == requested -> CaptureBlobTapAction.STOP
    !canActivateCaptureBuffer(requested, oneShotEnabled, oneShotFull, loopingEnabled) -> CaptureBlobTapAction.NONE
    isListening -> CaptureBlobTapAction.SWITCH
    else -> CaptureBlobTapAction.START
}

internal fun oppositeBufferSlot(bufferSlot: ReverbService.BufferSlot): ReverbService.BufferSlot =
    when (bufferSlot) {
        ReverbService.BufferSlot.ONE_SHOT -> ReverbService.BufferSlot.LOOPING
        ReverbService.BufferSlot.LOOPING -> ReverbService.BufferSlot.ONE_SHOT
    }

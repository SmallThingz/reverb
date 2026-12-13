package app.smallthingz.reverb

internal fun homeBufferFlags(mode: RetentionMode?, oneShot: Boolean, full: Boolean, looping: Boolean) =
    (if (mode != null) 1 else 0) or (if (oneShot) 2 else 0) or (if (full) 4 else 0) or (if (looping) 8 else 0)

internal fun homeSelectionFlags(baseline: Boolean, selected: Boolean, wasListening: Boolean,
    listening: Boolean, active: ReverbService.BufferSlot?, previous: ReverbService.BufferSlot?) =
    (if (baseline) 16 else 0) or (if (selected) 32 else 0) or
        (if (wasListening) 64 else 0) or (if (listening) 128 else 0) or
        (if (active != null) 256 else 0) or (if (active != previous) 512 else 0)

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

internal typealias CaptureBufferUiState = smallthingz.ui.reverb.home.ReverbHomeCaptureState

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
    val index = (if (enabled) 1 else 0) or (if (isBufferActivelyRecording(bufferSlot, isListening, activeBuffer)) 2 else 0) or
        (if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT) 4 else 0) or (if (oneShotFull) 8 else 0)
    return CaptureBufferUiState.entries[(HomePoses.table ushr (2 * index)) and 3]
}

// The native renderer calls captureBufferUiState while flipping. Resolve all poses once.
private object HomePoses {
    val table = LibraryRouter.route(0x484f0000, 0)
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
): CaptureBlobTapAction = CaptureBlobTapAction.entries[
    CapturePolicy.tap(requested.storageCode.toInt(), isListening, activeBuffer?.storageCode?.toInt() ?: -1,
        oneShotEnabled, oneShotFull, loopingEnabled)
]

internal fun oppositeBufferSlot(bufferSlot: ReverbService.BufferSlot): ReverbService.BufferSlot =
    when (bufferSlot) {
        ReverbService.BufferSlot.ONE_SHOT -> ReverbService.BufferSlot.LOOPING
        ReverbService.BufferSlot.LOOPING -> ReverbService.BufferSlot.ONE_SHOT
    }

internal fun bufferSwipeProgress(
    source: ReverbService.BufferSlot,
    horizontalDragPx: Float,
    viewportWidthPx: Float,
): Float = smallthingz.ui.reverb.home.bufferSwipeProgress(
    source == ReverbService.BufferSlot.ONE_SHOT, horizontalDragPx, viewportWidthPx,
)

internal fun shouldCommitBufferSwipe(progress: Float): Boolean =
    smallthingz.ui.reverb.home.shouldCommitBufferSwipe(progress)

internal fun bufferTransitionDisplayedSlot(
    source: ReverbService.BufferSlot,
    target: ReverbService.BufferSlot,
    progress: Float,
): ReverbService.BufferSlot = smallthingz.ui.reverb.home.bufferTransitionDisplayedSlot(source, target, progress)

internal fun bufferTransitionFlipDegrees(
    source: ReverbService.BufferSlot,
    target: ReverbService.BufferSlot,
    progress: Float,
): Float = smallthingz.ui.reverb.home.bufferTransitionFlipDegrees(
    source == target, target == ReverbService.BufferSlot.ONE_SHOT, progress,
)

internal fun bufferTransitionPivotFractionX(): Float = smallthingz.ui.reverb.home.bufferTransitionPivotFractionX()

internal fun bufferTransitionDepthScale(progress: Float): Float =
    smallthingz.ui.reverb.home.bufferTransitionDepthScale(progress)

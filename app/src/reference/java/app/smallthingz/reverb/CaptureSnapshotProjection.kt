package app.smallthingz.reverb

// Inspect individual parts of the production Home snapshot in focused regression tests.
internal fun shouldApplyRecorderStateSnapshot(
    snapshotConnectionGeneration: Long,
    currentConnectionGeneration: Long,
    snapshotGeneration: Long,
    latestCommandGeneration: Long,
): Boolean = LibraryRouter.homeSnapshot(snapshotConnectionGeneration, currentConnectionGeneration,
    snapshotGeneration, latestCommandGeneration, 0) >= 0

internal fun captureSelectedBufferAfterRecorderState(
    currentSelection: ReverbService.BufferSlot,
    wasListening: Boolean,
    previousActiveBuffer: ReverbService.BufferSlot?,
    listening: Boolean,
    activeBuffer: ReverbService.BufferSlot?,
): ReverbService.BufferSlot {
    val flags = homeSelectionFlags(true, true, wasListening, listening, activeBuffer, previousActiveBuffer)
    return if (LibraryRouter.homeSnapshot(0, 0, 0, 0, flags) and 16 != 0) checkNotNull(activeBuffer)
        else currentSelection
}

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
    val plan = LibraryRouter.homeSnapshot(0, 0, 0, 0,
        homeBufferFlags(retentionMode, oneShotEnabled, oneShotFull, loopingEnabled))
    return CaptureResolvedBufferState(plan and 2 != 0, plan and 4 != 0, plan and 8 != 0)
}

internal fun reconcileCaptureExportStatus(
    exporting: Boolean,
    receiverAttached: Boolean,
    status: CaptureSaveStatus?,
    cancellable: Boolean = true,
): CaptureSaveStatus? {
    val plan = LibraryRouter.homeSnapshot(0, 0, 0, 0, homeFeedbackFlags(exporting, receiverAttached, status))
    return homeFeedback(plan, status) { cancellable }
}

internal fun captureExportUiBusy(exporting: Boolean, receiverAttached: Boolean, status: CaptureSaveStatus?): Boolean =
    LibraryRouter.homeSnapshot(0, 0, 0, 0, homeFeedbackFlags(exporting, receiverAttached, status)) and 256 != 0

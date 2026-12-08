package app.smallthingz.reverb

import android.content.Context
import app.smallthingz.nativecomponents.reverb.NativeClearProgress
import kotlin.math.roundToInt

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

internal fun bufferClearProgressFraction(status: BufferClearStatus): Float? {
    if (status.phase == BufferClearPhase.COMPLETED) return 1f
    if (status.totalBytes > 0L) {
        val remaining = status.remainingBytes.coerceIn(0L, status.totalBytes)
        return ((status.totalBytes - remaining).toDouble() / status.totalBytes.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
    }
    if (status.totalChunks > 0) {
        val remaining = status.remainingChunks.coerceIn(0, status.totalChunks)
        return ((status.totalChunks - remaining).toFloat() / status.totalChunks.toFloat())
            .coerceIn(0f, 1f)
    }
    return null
}

/** Presentation only. The caller lends the current connection/operation identity. */
internal fun BufferClearStatus.toHomeClearProgress(context: Context, owner: Any): NativeConfirmationSheet? {
    if (!phase.isActive) return null
    val fraction = bufferClearProgressFraction(this)
    val detail = if (totalBytes > 0L) context.getString(R.string.clear_buffer_progress_detail,
        ((checkNotNull(fraction) * 100f).toInt()).coerceIn(0, 100), formatShortFileSize(remainingBytes))
    else context.getString(R.string.clear_buffer_progress_starting)
    val state = if (fraction == null) context.getString(R.string.in_progress) else {
        val percent = when (fraction) {
            0f -> 0
            1f -> 100
            else -> (fraction * 100f).roundToInt().coerceIn(1, 99)
        }
        context.getString(R.string.template_percent, percent)
    }
    val cancelling = phase == BufferClearPhase.CANCELLING
    val cancel = NativeItem("clear.cancel.$operationId",
        context.getString(if (cancelling) R.string.clear_buffer_cancelling else R.string.cancel), enabled = !cancelling)
    return NativeConfirmationSheet(
        context.getString(if (bufferSlot == ReverbService.BufferSlot.ONE_SHOT) R.string.clear_one_shot_progress_title
            else R.string.clear_loop_progress_title),
        detail, listOf(cancel), dismissId = "clear.progress.blocked",
        clearProgress = NativeClearProgress(owner, operationId, fraction, state, context.getString(R.string.clear_buffer_cancel_note)),
    )
}

internal fun bufferClearCancellationTerminal(
    reportFailure: Boolean,
    cancelRequested: Boolean = false,
    serviceDestroying: Boolean = false,
): BufferClearPhase =
    if (reportFailure || (serviceDestroying && !cancelRequested)) {
        BufferClearPhase.FAILED
    } else {
        BufferClearPhase.CANCELLED
    }

internal fun bufferClearTerminalAfterStepFailure(): BufferClearPhase = BufferClearPhase.FAILED

internal fun bufferClearTeardownBeginsFailure(
    cancelRequested: Boolean,
    failureAlreadyRequested: Boolean,
): Boolean = !cancelRequested && !failureAlreadyRequested

internal fun bufferClearCanContinue(
    cancelRequested: Boolean,
    serviceDestroying: Boolean,
    requestedBuffer: ReverbService.BufferSlot,
    activeBuffer: ReverbService.BufferSlot,
    listeningIntentEnabled: Boolean,
    acceptedGeneration: Long,
    currentGeneration: Long,
): Boolean = !cancelRequested &&
    !serviceDestroying &&
    clearBufferCommandMayExecute(
        requestedBuffer = requestedBuffer,
        activeBuffer = activeBuffer,
        listeningIntentEnabled = listeningIntentEnabled,
        acceptedGeneration = acceptedGeneration,
        currentGeneration = currentGeneration,
    )

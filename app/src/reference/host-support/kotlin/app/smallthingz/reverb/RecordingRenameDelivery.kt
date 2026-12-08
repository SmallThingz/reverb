package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.deliverTerminalResult
import app.smallthingz.nativecomponents.reverb.deliverVisibleTerminalOrFallback
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal suspend fun runCommittedRecordingRename(
    rename: suspend () -> RecordingEntity?,
    onTerminal: (Result<RecordingEntity?>) -> Unit,
) = withContext(NonCancellable) {
    val result = try {
        Result.success(rename())
    } catch (error: Exception) {
        Result.failure(error)
    }
    onTerminal(result)
}

internal class RenameUiCallbackGate(
    private var onRenamed: ((RecordingEntity) -> Unit)?,
    private var onRejected: (() -> Unit)?,
    private var onUncertain: ((Throwable) -> Unit)?,
    private var onHiddenTerminal: (() -> Unit)?,
    isVisible: () -> Boolean,
) {
    private var isVisibleCallback: (() -> Boolean)? = isVisible
    var attached: Boolean = true
        private set

    fun detach() {
        attached = false
        isVisibleCallback = null
        onRenamed = null
        onRejected = null
        onUncertain = null
        onHiddenTerminal = null
    }

    fun renamed(recording: RecordingEntity): Boolean = deliverVisible { onRenamed?.invoke(recording) }

    fun rejected(): Boolean = deliverVisible { onRejected?.invoke() }

    fun uncertain(failure: Throwable): Boolean = deliverVisible { onUncertain?.invoke(failure) }

    private inline fun deliverVisible(deliver: () -> Unit): Boolean {
        if (!attached) return false
        if (isVisibleCallback?.invoke() != true) {
            onHiddenTerminal?.invoke()
            return false
        }
        deliver()
        return true
    }
}

internal class RenameResultReceiver(
    onRenamed: (RecordingEntity) -> Unit,
    onRejected: () -> Unit,
    onUncertain: (Throwable) -> Unit,
    onHiddenTerminal: () -> Unit,
    isUiVisible: () -> Boolean,
    private val onDetachedSuccess: (RecordingEntity) -> Unit,
    private val onDetachedFailure: (Throwable?) -> Unit,
    private val onTerminal: (RenameResultReceiver) -> Unit,
) {
    private val uiCallbacks = RenameUiCallbackGate(
        onRenamed = onRenamed,
        onRejected = onRejected,
        onUncertain = onUncertain,
        onHiddenTerminal = onHiddenTerminal,
        isVisible = isUiVisible,
    )
    private val terminalDelivered = AtomicBoolean(false)

    fun detachUi() = uiCallbacks.detach()

    fun terminal(result: Result<RecordingEntity?>) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = {
                result.fold(
                    onSuccess = { renamed ->
                        if (renamed != null) {
                            deliverVisibleTerminalOrFallback(
                                deliverVisible = { uiCallbacks.renamed(renamed) },
                                fallback = { onDetachedSuccess(renamed) },
                            )
                        } else {
                            deliverVisibleTerminalOrFallback(
                                deliverVisible = uiCallbacks::rejected,
                                fallback = { onDetachedFailure(null) },
                            )
                        }
                    },
                    onFailure = { failure ->
                        deliverVisibleTerminalOrFallback(
                            deliverVisible = { uiCallbacks.uncertain(failure) },
                            fallback = { onDetachedFailure(failure) },
                        )
                    },
                )
            },
            finish = {
                uiCallbacks.detach()
                onTerminal(this)
            },
        )
    }
}

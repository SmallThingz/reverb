package app.smallthingz.reverb

import android.content.Context
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** The screen owns the local lock. The accepted writer owns its receiver through terminal delivery. */
internal class NativeInlineTrimSave {
    var active: InlineTrimResultReceiver? = null
        private set
    private var finished: (() -> Unit)? = null

    fun begin(
        visible: Boolean,
        onSaved: (RecordingEntity) -> Unit,
        onFailed: (Throwable) -> Unit,
        onDetachedSuccess: (RecordingEntity) -> Unit,
        onDetachedFailure: (Throwable) -> Unit,
        onFinished: () -> Unit,
    ): InlineTrimResultReceiver? {
        if (active != null) return null
        finished = onFinished
        // A retired writer must not keep a replacement row alive via its old screen slot.
        val slot = WeakReference(this)
        return InlineTrimResultReceiver(onSaved, onFailed, visible, onDetachedSuccess, onDetachedFailure) { receiver ->
            slot.get()?.finish(receiver)
        }.also { active = it }
    }

    private fun finish(receiver: InlineTrimResultReceiver) {
        if (active !== receiver) return
        active = null
        val callback = finished
        finished = null
        callback?.invoke()
    }

    fun setVisible(visible: Boolean) { active?.setUiVisible(visible) }

    fun detach() {
        active?.detachUi()
        active = null
        finished = null
    }
}

internal class InlineTrimUiCallbackGate(
    onSaved: (RecordingEntity) -> Unit,
    onFailed: (Throwable) -> Unit,
    visible: Boolean,
) {
    private var savedCallback: ((RecordingEntity) -> Unit)? = onSaved
    private var failedCallback: ((Throwable) -> Unit)? = onFailed
    private var visible = visible

    fun setVisible(visible: Boolean) { this.visible = visible }

    fun detach() {
        savedCallback = null
        failedCallback = null
        visible = false
    }

    fun saved(recording: RecordingEntity): Boolean {
        val callback = savedCallback ?: return false
        callback(recording)
        return visible && savedCallback != null
    }

    fun failed(error: Throwable): Boolean {
        val callback = failedCallback ?: return false
        callback(error)
        return visible && failedCallback != null
    }
}

internal class InlineTrimResultReceiver(
    onSaved: (RecordingEntity) -> Unit,
    onFailed: (Throwable) -> Unit,
    uiVisible: Boolean,
    private val onDetachedSuccess: (RecordingEntity) -> Unit,
    private val onDetachedFailure: (Throwable) -> Unit,
    private val onTerminal: (InlineTrimResultReceiver) -> Unit,
) {
    private val uiCallbacks = InlineTrimUiCallbackGate(onSaved, onFailed, uiVisible)
    private val delivered = AtomicBoolean(false)

    fun setUiVisible(visible: Boolean) = uiCallbacks.setVisible(visible)
    fun detachUi() = uiCallbacks.detach()

    fun terminal(result: Result<RecordingEntity>) {
        if (!delivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = {
                result.fold(
                    onSuccess = { recording ->
                        deliverVisibleTerminalOrFallback({ uiCallbacks.saved(recording) }, { onDetachedSuccess(recording) })
                    },
                    onFailure = { failure ->
                        deliverVisibleTerminalOrFallback({ uiCallbacks.failed(failure) }, { onDetachedFailure(failure) })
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

/** Keep the provider continuation independent of both the Activity and the expanded view. */
internal fun launchAcceptedNativeTrim(
    scope: CoroutineScope,
    context: Context,
    row: RecordingEntity,
    from: Int,
    until: Int,
    receiver: InlineTrimResultReceiver,
) {
    val app = context.applicationContext
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        runCommittedInlineTrim(
            save = { saveTrimmedRecordingCopy(app, row, from, until) },
            onTerminal = receiver::terminal,
        )
    }
}

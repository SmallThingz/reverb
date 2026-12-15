package app.smallthingz.reverb

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

private const val RENAME = 0x4c520100
internal fun renamePlan(event: Int, facts: Int) = LibraryRouter.route(RENAME or event, facts)

internal data class NativeRecordingRenameState(val name:String,val error:String?,val isRenaming:Boolean)
internal data class NativeRecordingRenameCallbacks(
    val onDismiss:()->Unit,
    val onRenamed:(RecordingEntity)->Unit,
    val onStateUncertain:(Throwable)->Unit,
)

/**
 * One captured recording lifetime owns the draft; metadata rebinds never replace user input.
 * New edits/Done need current UI admission. Accepted work still uses the committed rename receiver
 * and survives presentation retirement independently of that admission.
 */
internal class NativeRecordingRenameOwner(
    context:Context,
    initialRecording:RecordingEntity,
    initialActive:Boolean,
    private val lifecycleOwner:LifecycleOwner,
    parentScope:CoroutineScope,
    initialCallbacks:NativeRecordingRenameCallbacks,
    private val acceptsInput: () -> Boolean = { true },
    private val publish:(NativeRecordingRenameState)->Unit,
):AutoCloseable {
    private val appContext=context.applicationContext
    private val resources=context.resources
    private val scope=CoroutineScope(parentScope.coroutineContext+Job(parentScope.coroutineContext[Job]))
    private val main=Handler(Looper.getMainLooper())
    private var recording=initialRecording
    private var active=initialActive
    private var callbacks=initialCallbacks
    private val activeReceiver=AtomicReference<RenameResultReceiver?>(null)
    private var phase = 0
    private val closed get() = phase and 2 != 0
    private var posted=false
    private val delivery=Runnable{posted=false;if(!closed)publish(state)}
    var state = NativeRecordingRenameState(initialRecording.displayName.let {
        it.substring(0, LibraryRouter.renameName(it, seed = true).toInt())
    }, null, false)
        private set

    fun bind(recording:RecordingEntity,active:Boolean,callbacks:NativeRecordingRenameCallbacks) {
        if(closed)return
        require(sameRecordingActionTarget(this.recording, recording)){"A new recording target requires a new rename lifetime"}
        // Seed only at construction. Even a same-asset name enrichment is not an edit/undo command.
        this.recording=recording;this.active=active;this.callbacks=callbacks
        changed()
    }
    private fun inputAllowed(): Boolean {
        val ready = !closed && active &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && acceptsInput()
        return renamePlan(0, phase or (if (ready) 4 else 0)) and 8 != 0
    }

    fun editName(value:String) {
        if (!inputAllowed()) return
        state=state.copy(name=value,error=null)
        changed()
    }
    fun requestDismiss() {
        if (renamePlan(4, phase) and 8 != 0) callbacks.onDismiss()
    }

    fun submit() {
        if (!inputAllowed()) return
        val name = state.name
        val span = LibraryRouter.renameName(name, seed = false)
        if (span < 0L) {
            state = state.copy(error = resources.getString(if (span == -2L)
                R.string.rename_recording_illegal_chars else R.string.rename_recording_invalid))
            changed()
            return
        }
        val trimmed = name.substring((span ushr 32).toInt(), span.toInt())
        val acceptedPlan = renamePlan(1, phase)
        if (acceptedPlan and 8 == 0) return
        phase = acceptedPlan and 3
        state = state.copy(isRenaming = true)
        changed()
        // Source callbacks/recording are captured by this invocation. Only active visibility is live.
        val target=recording
        val acceptedCallbacks=callbacks
        // Accepted work may outlive this sheet; its fallback and bookkeeping must not retain it.
        val renameContext=appContext
        val receiverSlot=activeReceiver
        val accepted=RenameResultReceiver(
            onRenamed={renamed-> finishUi(); changed(); acceptedCallbacks.onRenamed(renamed)},
            onRejected={finishUi(resources.getString(R.string.rename_recording_rejected)); changed()},
            onUncertain={failure->
                finishUi()
                routeRecordingRenameFailure(failure,
                    onDefinite={state=state.copy(error=actionableErrorMessage(renameContext,
                        resources.getString(R.string.rename_recording_failed),it))},
                    onReconcile=acceptedCallbacks.onStateUncertain)
                changed()
            },
            onHiddenTerminal={finishUi(); changed(); acceptedCallbacks.onDismiss()},
            isUiVisible={active&&lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)},
            onDetachedSuccess={renamed->AppFeedbackCenter.post(
                "${renameContext.getString(R.string.rename_recording)}: ${renamed.displayName}",FeedbackTone.SUCCESS)},
            onDetachedFailure={failure->AppFeedbackCenter.post(
                if(failure==null)renameContext.getString(R.string.rename_recording_rejected)
                else actionableErrorMessage(renameContext,renameContext.getString(
                    if(failure is RecordingRenameDefiniteFailure)R.string.rename_recording_failed
                    else R.string.rename_recording_uncertain),failure),
                FeedbackTone.ERROR)},
            onTerminal={completed->receiverSlot.compareAndSet(completed,null)},
        )
        receiverSlot.set(accepted)
        scope.launch(start=CoroutineStart.UNDISPATCHED) {
            runCommittedRecordingRename(
                rename={RecordingRepository.rename(renameContext,target,trimmed)},
                onTerminal={result->
                    result.exceptionOrNull()?.let { Log.w("RecordingRename", "Rename could not be confirmed", it) }
                    result.getOrNull()?.let { renamed ->
                        runCleanupReportingThrowable(
                            cleanup = { RecordingPlayback.renamed(target, renamed) },
                            onFailure = { reportPlaybackFailure(renameContext, it) },
                        )
                    }
                    accepted.terminal(result)
                },
            )
        }
    }
    private fun finishUi(error: String? = state.error) {
        phase = renamePlan(2, phase)
        state = state.copy(isRenaming = false, error = error)
    }

    private fun changed(){if(!closed&&!posted){posted=true;main.post(delivery)}}
    override fun close() {
        if(closed)return
        phase = renamePlan(3, phase)
        activeReceiver.getAndSet(null)?.detachUi()
        // Already entered NonCancellable work retains its captured target and terminal feedback.
        scope.cancel()
        main.removeCallbacks(delivery);posted=false
    }
}

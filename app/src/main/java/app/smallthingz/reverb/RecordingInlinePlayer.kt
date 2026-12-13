package app.smallthingz.reverb

import android.content.Context
import android.os.CancellationSignal
import androidx.core.net.toUri
import java.io.Closeable
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicBoolean

internal fun canEnterInlineTrim(durationMillis: Int): Boolean = durationMillis > 0

internal typealias InlineFineSeekTarget = smallthingz.ui.reverb.InlineFineSeekTarget

internal data class InlineFineSeekValues(
    val cursorMillis: Int,
    val startMillis: Int,
    val endMillis: Int,
)

/** Low bits match the stable playhead/start/end targets in reverb_ui::seek. */
internal object InlineSeek {
    const val ABSOLUTE = 0
    const val STEP = 4
    const val CURSOR = 8
    const val HIT = 12
    const val PREVIEW = 16
    const val LIMITS = 20
    const val PROGRESS = 24
    const val MOVE = 28
    const val FINE = 32

    fun project(op: Int, target: InlineFineSeekTarget, duration: Int = 0, start: Int = 0, end: Int = 0,
        value: Int = 0, aux: Int = 0): Long =
        LibraryRouter.seek(op or target.ordinal, duration, start, end, value, aux)

    fun adjusted(values: InlineFineSeekValues, duration: Int, target: InlineFineSeekTarget,
        value: Int, op: Int): InlineFineSeekValues {
        val bounds = project(op, target, duration, values.startMillis, values.endMillis, value)
        val cursor = project(CURSOR, target, duration, value = values.cursorMillis,
            aux = if (target == InlineFineSeekTarget.PLAYHEAD) value else 0)
        return InlineFineSeekValues(cursor.toInt(), (bounds shr 32).toInt(), bounds.toInt())
    }
}

internal fun adjustInlineTrimTarget(
    values: InlineFineSeekValues, durationMillis: Int, target: InlineFineSeekTarget, requestedMillis: Int,
): InlineFineSeekValues {
    require(target != InlineFineSeekTarget.PLAYHEAD)
    return InlineSeek.adjusted(values, durationMillis, target, requestedMillis, InlineSeek.ABSOLUTE)
}

internal fun adjustInlineFineSeekTarget(
    values: InlineFineSeekValues, durationMillis: Int, target: InlineFineSeekTarget, deltaMillis: Int,
): InlineFineSeekValues = InlineSeek.adjusted(values, durationMillis, target, deltaMillis, InlineSeek.STEP)

internal fun inlineTrimGestureTarget(
    pointerMillis: Int, startMillis: Int, endMillis: Int, handleThresholdMillis: Int,
    activeBoundary: InlineFineSeekTarget,
): InlineFineSeekTarget {
    require(activeBoundary != InlineFineSeekTarget.PLAYHEAD)
    val index = InlineSeek.project(InlineSeek.HIT, activeBoundary, 0, startMillis, endMillis,
        pointerMillis, handleThresholdMillis)
    return InlineFineSeekTarget.entries[index.toInt()]
}

internal data class InlinePlayerMediaSource(
    val descriptor: FileDescriptor,
    val owner: Closeable,
) : Closeable {
    override fun close() = owner.close()
}

internal fun openInlinePlayerMediaSource(
    context: Context,
    recording: RecordingEntity,
    cleanup: RecordingReadCleanup,
    cancellationSignal: CancellationSignal? = null,
): InlinePlayerMediaSource = when (recording.storageType) {
    RecordingStorageType.FILE -> {
        val stream = openVerifiedFileInputStream(recording, cleanup)
            ?: throw IllegalStateException("Recording changed on disk")
        InlinePlayerMediaSource(stream.fd, stream)
    }
    RecordingStorageType.DOCUMENT,
    RecordingStorageType.MEDIASTORE,
    -> {
        if (!recordingReadIdentityIsStable(recording) ||
            !recordingContentIdentityMatches(context, recording, cancellationSignal)
        ) {
            throw IllegalStateException("Recording changed in provider")
        }
        val descriptor = context.contentResolver.openFileDescriptor(recording.id.toUri(), "r", cancellationSignal)
            ?: throw IllegalStateException("Recording unavailable in provider")
        cleanup.open(descriptor) { opened ->
            cancellationSignal?.throwIfCanceled()
            if (!recordingContentIdentityMatches(context, recording, cancellationSignal) ||
                !providerDescriptorMatchesIdentity(recording.fileIdentity, opened.fileDescriptor)
            ) {
                throw IllegalStateException("Recording changed in provider while opening")
            }
            cancellationSignal?.throwIfCanceled()
            InlinePlayerMediaSource(opened.fileDescriptor, opened)
        }
    }
}

internal fun inlineShuttleFailureShouldResume(
    shuttleActive: Boolean,
    resumeAfterScrub: Boolean,
    lifecycleResumed: Boolean,
): Boolean = shuttleActive && resumeAfterScrub && lifecycleResumed

internal inline fun handleInlinePlaybackError(
    ownsPlaybackResources: Boolean,
    shouldReportFailure: Boolean,
    releaseResources: () -> Unit,
    reportFailure: () -> Unit,
) {
    if (!ownsPlaybackResources) return
    releaseResources()
    if (shouldReportFailure) reportFailure()
}

// MediaPlayer seeks are asynchronous. Serialize them so an older completion cannot
// start playback or expose its stale position to the trim-end monitor.
internal class InlinePlaybackSeekQueue {
    internal val transport = LongArray(7)
    val pending get() = transport[0] and 4L != 0L
    var resume: Boolean
        get() = transport[0] and 8L != 0L
        set(value) { PlaybackWire.step(transport, PlaybackWire.SET_RESUME, resume = value) }

    private fun Long.target(): Int? = if (this == Long.MAX_VALUE) null else toInt()
    fun request(position: Int, resumePlayback: Boolean): Int? =
        PlaybackWire.step(transport, PlaybackWire.SEEK, position.toLong(), resumePlayback).target()
    fun completed(): Int? = PlaybackWire.step(transport, PlaybackWire.COMPLETE).target()
    fun cancel() { PlaybackWire.step(transport, PlaybackWire.CANCEL) }
}

internal fun inlineTrimPlaybackStartMillis(
    startMillis: Int,
    endMillis: Int,
    target: InlineFineSeekTarget,
): Int = InlineSeek.project(InlineSeek.PREVIEW, target, start = startMillis, end = endMillis).toInt()

internal class InlinePlayerBookkeeping {
    val seeks = InlinePlaybackSeekQueue()
    val fineSeekPosition = InlineFineSeekPosition()
    var seekResumeOwner: InlinePlaybackRowOwner? = null
        private set
    var resumeAfterScrub = false
    var released = false
    var fineSeekShuttleActive = false
    var initialAutoStartPending = true

    fun requestSeek(position: Int, resumeOwner: InlinePlaybackRowOwner?): Int? {
        seekResumeOwner = resumeOwner
        return seeks.request(position, resumePlayback = resumeOwner != null)
    }

    fun revokeSeekResume() {
        seeks.resume = false
        seekResumeOwner = null
    }

    fun revokeResume() {
        fineSeekPosition.reset()
        revokeSeekResume()
        resumeAfterScrub = false
    }

    fun retireExpansion(pause: () -> Unit) {
        initialAutoStartPending = false
        revokeResume()
        pause()
    }
}

// The expansion itself owns playback; an animated outgoing row may still be composed.
internal class InlinePlaybackRowOwner(val recordingId: String, val automaticRestore: Boolean = false) {
    // The expansion survives lazy-row disposal; its initial playback grant must too.
    private var initialAutoStartAvailable = true

    fun consumeInitialAutoStart(): Boolean {
        if (!initialAutoStartAvailable) return false
        initialAutoStartAvailable = false
        return true
    }
}

internal inline fun startInlinePlaybackForCurrentRow(
    owner: InlinePlaybackRowOwner?,
    isCurrentOwner: (InlinePlaybackRowOwner) -> Boolean,
    start: () -> Unit,
): Boolean {
    if (owner == null || !isCurrentOwner(owner)) return false
    start()
    return true
}

internal inline fun finishInlineBackForCurrentRow(
    owner: InlinePlaybackRowOwner?,
    isCurrentOwner: (InlinePlaybackRowOwner) -> Boolean,
    trimSaving: Boolean,
    trimMode: Boolean,
    leaveTrim: () -> Unit,
    collapse: () -> Unit,
): Boolean {
    if (owner == null || !isCurrentOwner(owner) || trimSaving) return false
    // A lazy row can be recreated while its accepted trim still owns this recording.
    // Its new local saving flag is false; the process reservation remains authoritative.
    if (recordingMutations.isActive(owner.recordingId)) return false
    if (trimMode) leaveTrim() else collapse()
    return true
}

internal class InlineTrimUiCallbackGate(
    onSaved: (RecordingEntity) -> Unit,
    onFailed: (Throwable) -> Unit,
    visible: Boolean,
) {
    private var savedCallback: ((RecordingEntity) -> Unit)? = onSaved
    private var failedCallback: ((Throwable) -> Unit)? = onFailed
    var attached: Boolean = true
        private set
    var visible: Boolean = visible
        private set

    fun setVisible(visible: Boolean) {
        if (attached) this.visible = visible
    }

    fun detach() {
        attached = false
        visible = false
        savedCallback = null
        failedCallback = null
    }

    fun saved(recording: RecordingEntity): Boolean {
        if (!attached) return false
        savedCallback?.invoke(recording)
        return visible
    }

    fun failed(error: Throwable): Boolean {
        if (!attached) return false
        failedCallback?.invoke(error)
        return visible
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
    private val terminalDelivered = AtomicBoolean(false)

    fun setUiVisible(visible: Boolean) = uiCallbacks.setVisible(visible)

    fun detachUi() = uiCallbacks.detach()

    fun terminal(result: Result<RecordingEntity>) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        deliverTerminalResult(
            deliver = {
                result.fold(
                    onSuccess = { recording ->
                        deliverVisibleTerminalOrFallback(
                            deliverVisible = { uiCallbacks.saved(recording) },
                            fallback = { onDetachedSuccess(recording) },
                        )
                    },
                    onFailure = { error ->
                        deliverVisibleTerminalOrFallback(
                            deliverVisible = { uiCallbacks.failed(error) },
                            fallback = { onDetachedFailure(error) },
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

internal fun inlinePlaybackCallbackIsCurrent(
    released: Boolean,
    disposed: Boolean,
    samePlayer: Boolean,
): Boolean = !released && !disposed && samePlayer

/** Discrete action checks only. Keep row identity and lifecycle references on Android. */
internal object PlayerControl {
    const val ORDINARY = 1
    const val TRIM = 2
    const val SHUTTLE = 4
    const val ARM = 8
    const val RETIRE = 16
    const val AUTO_START = 32

    fun allowed(facts: Int) = LibraryRouter.route(0x504c0001, facts)
}

internal fun inlinePlaybackShouldAutoStart(
    prepared: Boolean,
    initialAutoStartPending: Boolean,
    lifecycleResumed: Boolean,
    blocked: Boolean = false,
): Boolean = PlayerControl.allowed(
    inlinePlayerFacts(prepared, false, false, false, !blocked, lifecycleResumed) or
        (if (initialAutoStartPending) 16384 else 0)
) and PlayerControl.AUTO_START != 0

internal inline fun submitInlinePlaybackAutoStart(
    playback: InlinePlayerBookkeeping,
    owner: InlinePlaybackRowOwner?,
    prepared: Boolean,
    lifecycleResumed: Boolean,
    blocked: Boolean,
    seekAndResume: () -> Unit,
): Boolean {
    if (!inlinePlaybackShouldAutoStart(prepared, playback.initialAutoStartPending, lifecycleResumed, blocked)) {
        return false
    }
    if (owner?.consumeInitialAutoStart() != true) return false
    // A pending native seek is drained by the queue; it must not strand this new intent.
    playback.initialAutoStartPending = false
    seekAndResume()
    return true
}


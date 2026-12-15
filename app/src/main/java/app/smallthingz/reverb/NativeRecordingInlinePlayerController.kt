package app.smallthingz.reverb

import smallthingz.ui.util.closePreservingPrimaryFailure
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.nativeui.LibraryPlayerActions
import app.smallthingz.reverb.nativeui.LibraryPlayerUiState
import smallthingz.ui.components.waveform.ProgressiveWaveformData
import app.smallthingz.reverb.nativeui.SpringFineSeekBinding
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// No producer ever mutates these placeholders. ProgressiveWaveformData
// owns its samples and each real update replaces the source array.
private object EmptyInlineWaveform {
    val coarse = FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS)
    val detail = FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS)
    val frame = ProgressiveWaveformData(coarse, 0, detail, 0, false)
}

internal class NativeInlinePlayerCallbacks(
    val onTrimRequestConsumed: () -> Unit,
    val onTrimSaved: (RecordingEntity) -> Unit,
    val onTrimStateUncertain: () -> Unit,
    val onWaveformCached: (RecordingEntity) -> Unit,
    val onCollapse: () -> Unit,
    val onPlaybackFailed: (Throwable?) -> Unit,
    val onBusyChange: (Boolean) -> Unit,
)
internal data class NativeInlinePlayerInput(
    val recording: RecordingEntity,
    val trimRequested: Boolean,
    val screenActive: Boolean,
    val playbackOwner: InlinePlaybackRowOwner?,
    val isCurrentPlaybackOwner: (InlinePlaybackRowOwner) -> Boolean,
    val callbacks: NativeInlinePlayerCallbacks,
    val waveformReadAllowed: Boolean = true,
)
internal class NativeInlinePlayerPresentation(
    val state: LibraryPlayerUiState,
    val actions: LibraryPlayerActions,
    val fineSeek: SpringFineSeekBinding,
    val waveform: ProgressiveWaveformData,
    val waveformLoading: Boolean,
    val waveformMorphStarted: Boolean,
    val nodeKey: Byte,
)

private enum class WaveformReadAdmission { PENDING, CLAIMED, REVOKED }

/** Called only after the row's fixed recording ID has been checked. */
internal fun sameNativeInlinePlayerRevision(previous: RecordingEntity, next: RecordingEntity): Boolean =
    previous.fileIdentity == next.fileIdentity && previous.sizeBytes == next.sizeBytes &&
        previous.durationMillis == next.durationMillis && previous.lastSeenAtMillis == next.lastSeenAtMillis

/**
 * One released recording.id lifetime. Revision owns playback/read jobs; this outer owner retains
 * accepted trim writes and their receiver across revision changes. No screen route is switched.
 * Publication is coalesced on Main, never STARTED-gated and never a Composition/rendering tree.
 */
internal class NativeRecordingInlinePlayerController(
    context: Context,
    private val hostView: View,
    private val lifecycleOwner: LifecycleOwner,
    parentScope: CoroutineScope,
    initial: NativeInlinePlayerInput,
    private val publish: (NativeInlinePlayerPresentation) -> Unit,
    private val waveformIoDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val saveTrimCopy: suspend (Context, RecordingEntity, Int, Int) -> RecordingEntity = ::saveTrimmedRecordingCopy,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val rowScope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val main = Handler(Looper.getMainLooper())
    private val positionObservation = Any()
    private var observingPosition = false
    private var input = initial
    private val recordingId = initial.recording.id
    private var closed = false
    private var deliveryPosted = false
    private var trimSaving = false
        set(value) { if (field != value) { field = value; invalidate() } }
    private val activeTrimReceiver = AtomicReference<InlineTrimResultReceiver?>(null)
    private var backActive = false
    private var backProgress = 0f
    private var backDirection = 1f
    private var session = Revision(initial.recording)
    private val delivery = Runnable {
        deliveryPosted = false
        if (!closed) deliver()
    }

    init {
        session.start()
        invalidate()
    }

    private fun invalidate() {
        if (closed || deliveryPosted) return
        deliveryPosted = true
        main.post(delivery)
    }

    /** The lease installs its controller and Back owner before exposing the initial pixels. */
    fun publishInitialPresentation() {
        if (!closed) publish(session.presentation())
        // The already-posted delivery retains ownership of playback, trim and lifecycle effects.
    }

    fun bind(next: NativeInlinePlayerInput) {
        check(!closed) { "An inline player row has been disposed" }
        require(next.recording.id == recordingId) { "A player row cannot adopt another recording" }
        val previous = input
        val revisionChanged = !sameNativeInlinePlayerRevision(session.recording, next.recording)
        if (revisionChanged) session.close() else session.checkPendingWaveformBinding(next)
        input = next
        if (!next.screenActive) observePosition(false)
        // A queued trim terminal may run before the coalesced presentation is delivered.
        activeTrimReceiver.get()?.setUiVisible(input.screenActive && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        if (revisionChanged) {
            session = Revision(next.recording)
            session.start()
        } else {
            if (previous.playbackOwner !== next.playbackOwner) {
                session.retireExpansion()
                session.bindExpansion()
            }
            if (previous.screenActive != next.screenActive) {
                session.revokeResume()
                if (!next.screenActive) session.pauseForLifecycle()
            }
        }
        session.startWaveformIfAllowed()
        if (previous.playbackOwner !== next.playbackOwner) { backActive = false; backProgress = 0f }
        invalidate()
    }

    /** Same expansion-keyed predictive-back owner as the source, with motion supplied by its host. */
    fun backFrame(gestureActive: Boolean, progress: Float, direction: Float) {
        backActive = gestureActive; backProgress = progress; backDirection = direction
        invalidate()
    }
    fun finishBack(ownerAtRegistration: InlinePlaybackRowOwner?) {
        finishInlineBackForCurrentRow(owner = ownerAtRegistration,
            isCurrentOwner = input.isCurrentPlaybackOwner, trimSaving = trimSaving,
            trimMode = session.trimMode,
            leaveTrim = session::leaveTrimMode,
            collapse = input.callbacks.onCollapse)
    }

    fun exitTrimForOrdinaryPlayback() {
        if (!closed) session.preemptPreview()
    }

    private fun observePosition(visible: Boolean) {
        if (observingPosition == visible) return
        observingPosition = visible
        RecordingPlayback.observePosition(positionObservation, visible)
    }

    private fun deliver() {
        val current = session
        activeTrimReceiver.get()?.setUiVisible(input.screenActive && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        current.reconcileEffects()
        if (!closed && session === current) publish(current.presentation(updateObservation = true))
    }

    override fun close() {
        if (closed) return
        closed = true
        session.revokePendingWaveformRead()
        val receiver = activeTrimReceiver.getAndSet(null)
        deliveryPosted = false
        var failure = closePreservingPrimaryFailure(null) { observePosition(false) }
        failure = closePreservingPrimaryFailure(failure) { receiver?.detachUi() }
        failure = closePreservingPrimaryFailure(failure) { input.callbacks.onBusyChange(false) }
        failure = closePreservingPrimaryFailure(failure, session::close)
        failure = closePreservingPrimaryFailure(failure) { rowScope.cancel() }
        closePreservingPrimaryFailure(failure) { main.removeCallbacks(delivery) }?.let { throw it }
    }

    private inner class Revision(val recording: RecordingEntity) : AutoCloseable {
        private val deferredWaveform = !input.waveformReadAllowed || input.playbackOwner?.automaticRestore == true
        private var waveformStarted = false
        private var deferredRead: AtomicReference<WaveformReadAdmission>? = null
        val key = revisionKey(recording)
        // Distinct from RecordingPlaybackService's MediaPlayer queue. The
        // entire revision has one fixed seven-word Rust transport and no
        // per-move model allocation. Android retains the exact row and clock.
        private val transport = recording.durationMillis.coerceIn(1L, Int.MAX_VALUE.toLong()).let {
            longArrayOf(0, 0, 0, it, 0, it, Double.NaN.toRawBits())
        }
        private val flags get() = transport[0].toInt()
        private val prepared get() = flags and 1 != 0
        val trimMode get() = flags and 2 != 0
        private val released get() = flags and 8 != 0
        private val isScrubbing get() = flags and 64 != 0
        private val fineSeekShuttleActive get() = flags and 128 != 0
        private val trimPlaybackStarting get() = flags and 512 != 0
        private val isPlaying get() = flags and 1024 != 0
        private val fineSeekTarget get() = InlineFineSeekTarget.entries[flags ushr 14 and 3]
        private val trimStartGeneration get() = transport[1]
        private val currentPosition get() = transport[2].toInt()
        private val duration get() = transport[3].toInt()
        private val trimStartMillis get() = transport[4].toInt()
        private val trimEndMillis get() = transport[5].toInt()
        private var initialAutoStartPending = true
        private val revisionScope = CoroutineScope(rowScope.coroutineContext + Job(rowScope.coroutineContext[Job]))
        private var disposed = false
        private val trimClockIdentity = Any()
        private var trimClock: PlaybackPositionAnchor? = null
            set(value) { if (field != value) { field = value; invalidate() } }
        private var ordinaryScrubAuthority: RecordingScrubAuthority? = null
        var trimError: String? = null
            set(value) { if (field != value) { field = value; invalidate() } }
        private var coarseWaveform = EmptyInlineWaveform.coarse
            set(value) { if (field !== value) { field = value; invalidate() } }
        private var coarseBuiltCount = 0
            set(value) { if (field != value) { field = value; invalidate() } }
        private var detailWaveform = EmptyInlineWaveform.detail
            set(value) { if (field !== value) { field = value; invalidate() } }
        private var detailBuiltCount = 0
            set(value) { if (field != value) { field = value; invalidate() } }
        private var waveformPass = RangeWaveformPass.COARSE
            set(value) { if (field != value) { field = value; invalidate() } }
        private var waveformLoading = !deferredWaveform
            set(value) { if (field != value) { field = value; invalidate() } }
        private var waveformMorphStarted = false
            set(value) { if (field != value) { field = value; invalidate() } }
        private var lastWaveform = EmptyInlineWaveform.frame
        private var lastCoarse = EmptyInlineWaveform.coarse
        private var lastDetail = EmptyInlineWaveform.detail
        // The revision key is fixed for this lifetime; position publications compare only live dependencies.
        private var trimEffectKey = -1L
        private var trimEffect: Job? = null
        private var autoEffectKey = -1
        private var autoEffectOwner: InlinePlaybackRowOwner? = null
        private var autoEffect: Job? = null
        private val fineSeekPreviewController = TimelineAudioPreviewController(
            onTrackReleaseFailure = { error ->
                Log.e("ReverbInlinePlayer", "Saved recording preview AudioTrack.release failed", error)
                RecordingIncidentStore.recordUnexpectedErrorInBackground(appContext, "Saved recording preview AudioTrack cleanup", error)
                AppFeedbackCenter.post(actionableErrorMessage(appContext, appContext.getString(R.string.audio_preview_release_failed), error), FeedbackTone.ERROR)
            },
        )
        private val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> startWaveformIfAllowed()
                Lifecycle.Event.ON_STOP -> revokePendingWaveformRead()
                Lifecycle.Event.ON_RESUME -> {
                    activeTrimReceiver.get()?.setUiVisible(input.screenActive)
                    tryAutoStart(input.playbackOwner, prepared, true,
                        trimSaving || input.trimRequested || trimMode || !input.screenActive || !ownsPlaybackRow())
                }
                Lifecycle.Event.ON_PAUSE -> {
                    observePosition(false)
                    activeTrimReceiver.get()?.setUiVisible(false)
                    pauseForLifecycle()
                }
                else -> Unit
            }
            // This observer follows every revision, including replacement while resumed.
            // Coalesce its render with the playback collector, not another lifecycle coroutine.
            if (!disposed) invalidate()
        }
        fun reportPlaybackCleanupFailure(error: Throwable) {
            Log.e("ReverbInlinePlayer", "Saved recording playback cleanup failed", error)
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                appContext,
                "Saved recording playback cleanup",
                error,
            )
            AppFeedbackCenter.post(
                actionableErrorMessage(appContext, appContext.getString(R.string.recording_read_cleanup_failed), error),
                FeedbackTone.ERROR,
            )
        }

        private fun pair(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)

        // The generation changes before stop() can synchronously call back.
        private fun step(event: Int, value: Long = 0, option: Boolean = false, arg: Int = 0): Int {
            val work = PlaybackWire.step(transport, 0x4900 or event, value, option, arg).toInt()
            if (work and 1 != 0) invalidate()
            if (work and 8 != 0) trimError = null
            if (work and 4 != 0) trimClock = stoppedTrimClock()
            if (work and 2 != 0) fineSeekPreviewController.stop()
            return work
        }

        fun releasePlayer(exitingTrim: Boolean = false) {
            finishOrdinaryScrub()
            val work = step(4, option = exitingTrim && !disposed)
            if (work and 256 == 0) return
            fineSeekPreviewController.stopShuttle()
            fineSeekPreviewController.stop(discardTrimScratch = work and 512 != 0)
        }

        private fun pauseStartedMediaPlayer(forGesture: Boolean = false) {
            if (!trimMode) {
                val authority = ordinaryScrubAuthority
                if (forGesture && authority != null && ordinaryScrubStillCurrent()) {
                    RecordingPlayback.suspendForGesture(recording, authority)
                } else if (!forGesture && (authority == null || ordinaryScrubStillCurrent())) RecordingPlayback.pause(recording)
            } else if (prepared) fineSeekPreviewController.stop()
        }

        fun pauseForLifecycle() {
            // Normal playback belongs to the service; only the gesture/editor belongs to this row.
            if (trimMode || isScrubbing || fineSeekShuttleActive) pauseInlinePlayback()
            finishOrdinaryScrub()
        }

        fun retireExpansion() {
            initialAutoStartPending = false
            revokeResume()
            pauseForLifecycle()
        }

        fun revokeResume() { step(7) }

        private fun tryAutoStart(owner: InlinePlaybackRowOwner?, ready: Boolean, resumed: Boolean, blocked: Boolean) {
            if (!inlinePlaybackShouldAutoStart(ready, initialAutoStartPending, resumed, blocked)) return
            if (owner?.consumeInitialAutoStart() != true) return
            initialAutoStartPending = false
            if (!trimMode && !RecordingPlayback.state.value.matches(recording)) {
                RecordingPlayback.play(appContext, recording)
            }
        }

        fun pauseInlinePlayback() {
            val sample = if (trimMode && !isScrubbing) trimClock?.positionAt(SystemClock.elapsedRealtime()) else null
            step(6, arg = sample ?: currentPosition)
            fineSeekPreviewController.stopShuttle()
            if (!trimMode) runCatching { pauseStartedMediaPlayer() }
            finishOrdinaryScrub()
        }

        fun ownsPlaybackRow(): Boolean = input.playbackOwner?.let(input.isCurrentPlaybackOwner) == true

        private fun controls(owner: InlinePlaybackRowOwner? = input.playbackOwner): Int {
            val visible = input.screenActive && owner != null && input.isCurrentPlaybackOwner(owner)
            val resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            return PlayerControl.allowed(inlinePlayerFacts(prepared, trimMode, trimSaving,
                released, visible, resumed) or
                (if (fineSeekShuttleActive) 128 else 0) or
                (if (input.trimRequested) 8192 else 0))
        }

        private fun stoppedTrimClock() = PlaybackPositionAnchor(currentPosition, SystemClock.elapsedRealtime(), false,
            trimEndMillis, trimStartGeneration, trimClockIdentity, trimStartMillis)

        private fun playPreview(work: Int) {
            if (work and 64 == 0 || disposed) return
            val generation = trimStartGeneration
            val start = currentPosition
            val end = trimEndMillis
            RecordingPlayback.pauseCurrent()
            if (disposed || generation != trimStartGeneration) return
            val accepted = fineSeekPreviewController.playRecording(
                appContext, recording, start, end,
                onProgress = { sample ->
                    if (!disposed && step(11, generation, arg = (sample.positionSeconds * 1_000.0).toInt()) and 256 != 0) {
                        trimClock = PlaybackPositionAnchor(currentPosition, sample.sampledAtElapsedRealtimeMillis, true,
                            (sample.queuedUntilSeconds * 1_000.0).toInt().coerceIn(currentPosition, end),
                            generation, trimClockIdentity, start)
                    }
                },
                onStarted = { if (!disposed) step(12, generation) },
                onFinished = { if (!disposed) step(13, generation) },
                onError = { error -> previewFailure(14, generation, error) },
            )
            if (!accepted) step(15, generation)
        }

        private fun previewFailure(event: Int, generation: Long, error: Throwable) {
            if (!disposed && step(event, generation) and 128 != 0) {
                releasePlayer()
                input.callbacks.onPlaybackFailed(error)
            }
        }

        fun seekTo(positionMillis: Int, resume: Boolean = false) {
            val allowed = resume && !disposed && controls() and
                (if (trimMode) PlayerControl.TRIM else PlayerControl.ORDINARY) != 0
            val plan = step(9, option = allowed, arg = positionMillis)
            if (trimMode) playPreview(plan)
            else if (RecordingPlayback.state.value.matches(recording)) RecordingPlayback.seek(recording, currentPosition, allowed)
            else if (allowed) RecordingPlayback.play(appContext, recording, currentPosition)
        }

        fun trimPlaybackStartMillis(): Int = inlineTrimPlaybackStartMillis(
            trimStartMillis, trimEndMillis, fineSeekTarget,
        )

        fun toggleFineSeekPlayback() {
            if (!trimMode) {
                if (controls() and PlayerControl.ORDINARY == 0) return
                val playback = RecordingPlayback.state.value
                if (playback.matches(recording) && (playback.playing || playback.wantsPlayback)) RecordingPlayback.pause(recording)
                else RecordingPlayback.play(appContext, recording,
                    if (currentPosition >= duration) 0 else null)
                return
            }
            if ((trimPlaybackStarting || isPlaying) && fineSeekPreviewController.playbackActive) {
                pauseInlinePlayback(); return
            }
            if (controls() and PlayerControl.TRIM == 0) return
            seekTo(trimPlaybackStartMillis(), resume = true)
        }

        fun fineSeekTargetMillis(cursor: Int = currentPosition): Int =
            when (if (trimMode) fineSeekTarget else InlineFineSeekTarget.PLAYHEAD) {
                InlineFineSeekTarget.PLAYHEAD -> cursor
                InlineFineSeekTarget.TRIM_START -> trimStartMillis
                InlineFineSeekTarget.TRIM_END -> trimEndMillis
            }

        fun trimBoundaryInputReady(): Boolean = inlineTrimBoundaryActionAllowed(
            prepared = prepared,
            trimMode = trimMode,
            saving = trimSaving,
            released = released,
            visible = input.screenActive && ownsPlaybackRow() && hostView.isAttachedToWindow &&
                hostView.isShown && hostView.hasWindowFocus(),
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
            gestureActive = isScrubbing || fineSeekShuttleActive || backActive,
        )

        fun editTrimBoundary(target: InlineFineSeekTarget, requestedMillis: Double): Boolean {
            if (!trimBoundaryInputReady() || target == InlineFineSeekTarget.PLAYHEAD || !requestedMillis.isFinite()) return false
            pauseInlinePlayback()
            return step(23, requestedMillis.toRawBits(), arg = target.ordinal) and 256 != 0
        }

        fun beginInlineFineSeek(shuttleRate: Float) {
            if (controls() and PlayerControl.SHUTTLE == 0) return
            if (!trimMode && !beginOrdinaryScrub()) return
            val source = RecordingPlayback.state.value
            val position = if (trimMode) currentPosition else source.playbackAnchor
                ?.positionAt(SystemClock.elapsedRealtime()) ?: if (ordinaryScrubAuthority?.key?.retainedIdle == true)
                source.positionMillis else currentPosition
            step(16, option = ordinaryScrubAuthority?.resumePlayback == true, arg = position)
            val scrubOwner = input.playbackOwner
            val epoch = trimStartGeneration
            // MediaPlayer cannot reverse and repeated seekTo() calls produce silence/stutter.
            // Keep it sounding until the first AudioTrack grain is ready, then hand off. This avoids
            // a silent source-open gap while keeping logical playback state unchanged for release.
            fineSeekPreviewController.startRecordingShuttle(
                context = appContext,
                recording = recording,
                atSeconds = fineSeekTargetMillis().toDouble() / 1_000.0,
                rate = shuttleRate,
                fromSeconds = if (trimMode) trimStartMillis / 1_000.0 else 0.0,
                untilSeconds = if (trimMode) trimEndMillis / 1_000.0 else Double.POSITIVE_INFINITY,
                ordinaryAuthority = if (trimMode) null else checkNotNull(ordinaryScrubAuthority),
                onStarted = {
                    when (step(24, epoch, ordinaryScrubStillCurrent())) {
                        1024 -> fineSeekPreviewController.stopShuttle()
                        32 -> runCatching { pauseStartedMediaPlayer(forGesture = true) }
                    }
                },
                onFailureAfterStart = {
                    when (step(25, epoch, ordinaryScrubStillCurrent(), controls(scrubOwner))) {
                        16 -> RecordingPlayback.seek(recording, currentPosition, true)
                        64 -> runCatching { playPreview(step(10, option = true)) }
                            .onFailure { error -> releasePlayer(); input.callbacks.onPlaybackFailed(error) }
                    }
                },
            )
        }

        fun applyInlineFineSeek(deltaSeconds: Float) {
            if (isScrubbing && fineSeekShuttleActive && ordinaryScrubStillCurrent())
                step(19, arg = deltaSeconds.toRawBits())
        }

        fun updateInlineFineSeekShuttle(shuttleRate: Float, pendingDeltaSeconds: Float) {
            if (!isScrubbing || !fineSeekShuttleActive || !ordinaryScrubStillCurrent()) return
            val sample = PlaybackWire.step(transport, 0x4914, requested = pendingDeltaSeconds.toRawBits())
            fineSeekPreviewController.updateShuttle(
                atSeconds = Double.fromBits(sample) / 1_000.0,
                rate = shuttleRate,
                fromSeconds = if (trimMode) trimStartMillis / 1_000.0 else 0.0,
                untilSeconds = if (trimMode) trimEndMillis / 1_000.0 else Double.POSITIVE_INFINITY,
            )
        }

        private fun finishInlineSeek(normal: Boolean) {
            val work = step(21, option = normal)
            if (work and 256 == 0) return
            val current = ordinaryScrubStillCurrent()
            finishOrdinaryScrub()
            if (!current) adoptOrdinaryState()
            else seekTo(currentPosition, resume = work and 16 != 0)
        }

        fun endInlineFineSeek() {
            if (!isScrubbing && !fineSeekShuttleActive) return
            fineSeekPreviewController.stopShuttle()
            finishInlineSeek(true)
        }

        fun enterTrimMode(): Boolean {
            if (trimSaving) return false
            // Trim prepares its own reader, including after ordinary playback has retired idle.
            if (trimMode) return true
            if (!canEnterInlineTrim(duration)) return false
            input.playbackOwner?.consumeInitialAutoStart()
            initialAutoStartPending = false
            RecordingPlayback.pauseCurrent()
            if (isPlaying) runCatching { pauseStartedMediaPlayer() }
            finishOrdinaryScrub()
            step(1)
            startTrimPlayer()
            return true
        }

        fun leaveTrimMode() {
            if (!trimMode) return
            pauseInlinePlayback()
            releasePlayer(exitingTrim = true)
            step(5)
            adoptOrdinaryState()
        }

        fun preemptPreview() {
            // Retire gesture authority before a new transport command can publish playing state.
            // Accepted trim work and its terminal receiver remain owned by the outer controller.
            step(8)
            fineSeekPreviewController.stopShuttle()
            finishOrdinaryScrub()
            if (trimMode) leaveTrimMode() else adoptOrdinaryState()
        }

        private var sourcePlan = -1

        // The recording identity never crosses JNI. Positions and clock anchors may change
        // every tick, but the projection only depends on the discrete transport state.
        private fun projectSource(playback: RecordingPlaybackState?, resumed: Boolean): Int {
            val facts = (if (playback != null) 1 else 0) or (if (playback?.prepared == true) 2 else 0) or
                (if (playback?.playing == true) 4 else 0) or (if (playback?.wantsPlayback == true) 8 else 0) or
                (if (trimMode) 16 else 0) or (if (isScrubbing || fineSeekShuttleActive) 32 else 0) or
                (if (input.screenActive) 64 else 0) or (if (resumed) 128 else 0)
            if (sourcePlan ushr 8 != facts) sourcePlan = (facts shl 8) or LibraryRouter.route(0x504c0002, facts)
            return sourcePlan
        }

        private fun adoptOrdinaryState() {
            if (trimMode || disposed) return
            val playback = RecordingPlayback.state.value
            val previous = sourcePlan
            val plan = projectSource(playback.takeIf { it.matches(recording) },
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            if (plan != previous || prepared != (plan and 1 != 0) || isPlaying != (plan and 2 != 0) ||
                plan and 8 != 0 && (currentPosition != playback.positionMillis || duration != playback.durationMillis)) {
                step(0, pair(playback.positionMillis, playback.durationMillis), arg = plan)
            }
            // A new match or preparing -> playing can retain every numeric position.
            if (previous != plan) invalidate()
        }

        fun start() {
            initialAutoStartPending = true
            adoptOrdinaryState()
            lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
            bindExpansion()
            revisionScope.launch {
                RecordingPlayback.state.collect { playback ->
                    if (trimMode && (playback.playing || playback.wantsPlayback)) {
                        if (trimSaving) pauseInlinePlayback() else leaveTrimMode()
                    }
                    if (!trimMode && ordinaryScrubAuthority != null && !ordinaryScrubStillCurrent()) {
                        step(8)
                        fineSeekPreviewController.stopShuttle()
                        finishOrdinaryScrub()
                    }
                    adoptOrdinaryState()
                }
            }
            startWaveformIfAllowed()
        }

        private fun startTrimPlayer() {
            val generation = trimStartGeneration
            fineSeekPreviewController.prepareRecording(
                appContext, recording,
                onPrepared = { sourceDuration -> if (!disposed) step(2, generation, arg = sourceDuration) },
                onError = { error -> previewFailure(3, generation, error) },
                onSourceCloseFailure = ::reportPlaybackCleanupFailure,
            )
        }

        fun bindExpansion() {
            val actions = controls()
            if (actions and PlayerControl.RETIRE != 0) {
                retireExpansion()
            } else {
                initialAutoStartPending = actions and PlayerControl.ARM != 0
                if (!initialAutoStartPending) input.playbackOwner?.consumeInitialAutoStart()
            }
        }

        fun checkPendingWaveformBinding(next: NativeInlinePlayerInput) {
            if (deferredRead?.get() != WaveformReadAdmission.PENDING) return
            if (input.playbackOwner !== next.playbackOwner || !next.waveformReadAllowed ||
                !next.screenActive || next.playbackOwner?.let(next.isCurrentPlaybackOwner) != true
            ) revokePendingWaveformRead()
        }

        fun revokePendingWaveformRead() {
            deferredRead?.compareAndSet(WaveformReadAdmission.PENDING, WaveformReadAdmission.REVOKED)
        }

        private fun mayReadWaveform(): Boolean {
            if (closed || disposed || !input.waveformReadAllowed) return false
            var facts = 256
            if (deferredWaveform) {
                facts = facts or 512
                if (input.screenActive) {
                    facts = facts or 64
                    if (ownsPlaybackRow()) facts = facts or 1024
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) facts = facts or 2048
                }
            }
            return LibraryRouter.route(0x504c0002, facts) and 32 != 0
        }

        fun startWaveformIfAllowed() {
            if (waveformStarted || !mayReadWaveform()) return
            waveformStarted = true
            val admission = if (deferredWaveform) AtomicReference(WaveformReadAdmission.PENDING) else null
            deferredRead = admission
            // Same-revision reconciliation can add a verified cache; use that current binding.
            val recording = input.recording
            revisionScope.launch {
                try {
                    if (!mayReadWaveform()) {
                        waveformStarted = false
                    } else if (admission?.get() != WaveformReadAdmission.REVOKED) {
                        buildWaveform(recording, admission)
                    }
                } finally {
                    deferredRead = null
                    if (admission?.get() == WaveformReadAdmission.REVOKED) {
                        waveformLoading = false
                        waveformMorphStarted = false
                        waveformStarted = false
                        // START or reattach may already have arrived while this attempt was queued.
                        startWaveformIfAllowed()
                    }
                }
            }
        }

        private suspend fun buildWaveform(
            recording: RecordingEntity,
            admission: AtomicReference<WaveformReadAdmission>?,
        ) {
            waveformMorphStarted = true
            val expectedRevision = recordingWaveformRevision(recording)
            if (expectedRevision.isNotBlank() && recording.waveformRevision == expectedRevision) {
                val overview = FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS)
                LibraryRouter.waveformDecode(recording.waveformData, overview)?.let { cached ->
                    detailWaveform = cached
                    detailBuiltCount = cached.size
                    coarseWaveform = overview
                    coarseBuiltCount = overview.size
                    waveformPass = RangeWaveformPass.DETAIL
                    waveformLoading = false
                    return
                }
            }

            coarseWaveform = EmptyInlineWaveform.coarse
            detailWaveform = EmptyInlineWaveform.detail
            coarseBuiltCount = 0
            detailBuiltCount = 0
            waveformPass = RangeWaveformPass.COARSE
            waveformLoading = true

            try {
                buildProgressiveWaveform(
                    ioDispatcher = waveformIoDispatcher,
                    readPass = read@{ pass, onBucket ->
                        if (admission != null &&
                            !admission.compareAndSet(WaveformReadAdmission.PENDING, WaveformReadAdmission.CLAIMED)
                        ) return@read
                        readRecordingWaveformEnvelopeProgressive(
                            appContext, recording, pass,
                            RecordingReadCleanup(::reportPlaybackCleanupFailure), onBucket,
                        )
                    },
                    onPassStarted = { waveformPass = it },
                    firstPass = if (deferredWaveform) RangeWaveformPass.DETAIL else RangeWaveformPass.COARSE,
                ) { pass, update ->
                    when (pass) {
                        RangeWaveformPass.COARSE -> if (update.values.size == coarseWaveform.size) {
                            coarseWaveform = update.values
                            coarseBuiltCount = update.builtCount.coerceIn(0, coarseWaveform.size)
                        }
                        RangeWaveformPass.DETAIL -> if (update.values.size == detailWaveform.size) {
                            detailWaveform = update.values
                            detailBuiltCount = update.builtCount.coerceIn(0, detailWaveform.size)
                        }
                    }
                }
                if (admission?.get() == WaveformReadAdmission.REVOKED) return
                if (deferredWaveform && detailBuiltCount == detailWaveform.size) {
                    // The renderer gates detail by coarse extent; derive it without another read.
                    coarseWaveform = coarseWaveformFromDetail(detailWaveform)
                    coarseBuiltCount = coarseWaveform.size
                }
                val encoded = encodeRecordingWaveform(detailWaveform)
                if (encoded.isNotBlank() && RecordingRepository.cacheWaveform(
                        context = appContext,
                        recording = recording,
                        waveformData = encoded,
                        waveformRevision = expectedRevision,
                    )
                ) {
                    input.callbacks.onWaveformCached(
                        recording.copy(
                            waveformData = encoded,
                            waveformRevision = expectedRevision,
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Playback remains useful if a provider does not expose a seekable WAV descriptor.
            } finally {
                waveformLoading = false
            }
        }

        fun reconcileEffects() {
            val trimKey = (duration.toLong() shl 2) or (if (prepared) 2L else 0L) or
                (if (input.trimRequested) 1L else 0L)
            if (trimEffectKey != trimKey) {
                trimEffectKey = trimKey
                trimEffect?.cancel()
                trimEffect = if (input.trimRequested) {
                    val consumed = input.callbacks.onTrimRequestConsumed
                    revisionScope.launch { if (enterTrimMode()) consumed() }
                } else null
            }
            // Immediate trim entry can synchronously change readiness and even rebind the row.
            val source = input
            val ready = prepared
            val autoKey = (if (source.screenActive) 2 else 0) or (if (ready) 1 else 0)
            if (autoEffectKey == autoKey && autoEffectOwner === source.playbackOwner) return
            autoEffectKey = autoKey
            autoEffectOwner = source.playbackOwner
            autoEffect?.cancel()
            // Lifetime keys are recorded even for blocked effects. Don't queue empty jobs,
            // but still check live lifecycle and ownership when a real one runs.
            autoEffect = if (ready && source.screenActive && !source.trimRequested && source.playbackOwner != null) {
                revisionScope.launch {
                    tryAutoStart(source.playbackOwner, ready,
                        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
                        !ownsPlaybackRow() || trimMode || trimSaving)
                }
            } else null
        }

        private fun beginOrdinaryScrub(): Boolean {
            val authority = RecordingPlayback.acquireScrub(recording) ?: return false
            ordinaryScrubAuthority = authority
            return true
        }
        private fun finishOrdinaryScrub() {
            ordinaryScrubAuthority?.let(RecordingPlayback::finishScrub)
            ordinaryScrubAuthority = null
        }
        private fun ordinaryScrubStillCurrent(): Boolean = trimMode || run {
            val authority = ordinaryScrubAuthority
            val playback = RecordingPlayback.state.value
            authority != null && authority.active &&
                inlineOrdinaryGestureIsCurrent(authority.key.generation, playback.generation, playback.matches(recording)) &&
                RecordingPlayback.isScrubCurrent(recording, authority)
        }

        private fun beginWaveform(x: Float, width: Float) {
            if (!trimMode && !beginOrdinaryScrub()) return
            val plan = step(17, pair(x.toRawBits(), width.toRawBits()),
                ordinaryScrubAuthority?.resumePlayback == true, hostView.resources.displayMetrics.density.toRawBits())
            if (!trimMode && plan and 32 != 0) runCatching { pauseStartedMediaPlayer(forGesture = true) }
        }

        private fun moveWaveform(x: Float, width: Float) {
            if (isScrubbing && ordinaryScrubStillCurrent()) step(18, pair(x.toRawBits(), width.toRawBits()))
        }

        private fun finishWaveform(normal: Boolean) {
            if (isScrubbing) finishInlineSeek(normal)
        }

        private fun saveTrim() {
            val acceptedInput = input
            if (!closed && !disposed && trimMode && !trimSaving && trimEndMillis > trimStartMillis &&
                trimResultCanReachRow()) {
                pauseInlinePlayback()
                trimSaving = true
                trimError = null
                // Keep only accepted operation values outside the detachable UI callback gate.
                val trimContext = appContext
                val saveCopy = saveTrimCopy
                val targetRecording = recording
                val startMillis = trimStartMillis
                val endMillis = trimEndMillis
                val receiverSlot = activeTrimReceiver
                val receiver = InlineTrimResultReceiver(
                    onSaved = { trimmed ->
                        finishTrimSave(acceptedInput.callbacks) {
                            leaveTrimMode()
                            if (trimResultCanReachRow()) acceptedInput.callbacks.onTrimSaved(trimmed)
                            else receiverSlot.get()?.setUiVisible(false)
                        }
                    },
                    onFailed = { error ->
                        finishTrimSave(acceptedInput.callbacks) {
                            trimError = recordingTrimFailureMessage(appContext, error)
                            if (!trimResultCanReachRow()) receiverSlot.get()?.setUiVisible(false)
                            else if (error is RecordingCatalogIdentityChangedException) {
                                acceptedInput.callbacks.onTrimStateUncertain()
                            }
                        }
                    },
                    uiVisible = input.screenActive &&
                        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
                    onDetachedSuccess = { trimmed ->
                        NotifyFileReceiver(trimContext).fileReady(trimmed)
                    },
                    onDetachedFailure = { error ->
                        NotifyFileReceiver(trimContext).fileFailed(
                            recordingTrimFailureMessage(trimContext, error),
                            error,
                        )
                    },
                    onTerminal = { completed ->
                        receiverSlot.compareAndSet(completed, null)
                    },
                )
                // Install the accepted receiver before a busy callback can
                // synchronously close the row. A failed lock is not a save.
                receiverSlot.set(receiver)
                try {
                    acceptedInput.callbacks.onBusyChange(true)
                } catch (failure: Throwable) {
                    receiverSlot.compareAndSet(receiver, null)
                    receiver.detachUi()
                    trimSaving = false
                    closePreservingPrimaryFailure(failure) { acceptedInput.callbacks.onBusyChange(false) }
                    throw failure
                }
                rowScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    runCommittedInlineTrim(
                        save = { saveCopy(trimContext, targetRecording, startMillis, endMillis) },
                        onTerminal = receiver::terminal,
                    )
                }
            }
        }

        private fun trimResultCanReachRow(): Boolean = input.screenActive && ownsPlaybackRow() &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

        private fun finishTrimSave(callbacks: NativeInlinePlayerCallbacks, deliverResult: () -> Unit) {
            val failure = closePreservingPrimaryFailure(null, deliverResult)
            trimSaving = false
            closePreservingPrimaryFailure(failure) { callbacks.onBusyChange(false) }?.let { throw it }
        }

        // These callbacks belong to this exact revision and read its live fields when invoked.
        // Progress/back publications change visual values, not the action owner or closures.
        private val presentationActions = LibraryPlayerActions(
            ::beginWaveform, ::moveWaveform, ::finishWaveform,
            { target -> if (trimBoundaryInputReady()) step(22, arg = target.ordinal) }, ::editTrimBoundary,
            { if (!trimSaving) leaveTrimMode() }, ::saveTrim,
        )
        private val fineSeekTogglePlayback: () -> Unit = ::toggleFineSeekPlayback
        private val fineSeekInteractionStart: () -> Unit = {
            if (!trimMode && fineSeekTarget != InlineFineSeekTarget.PLAYHEAD) step(22)
        }
        private val fineSeekBeginAdjust: (Float) -> Unit = ::beginInlineFineSeek
        private val fineSeekAdjust: (Float, Float) -> Unit = { delta, _ -> applyInlineFineSeek(delta) }
        private val fineSeekUpdateShuttle: (Float, Float) -> Unit = ::updateInlineFineSeekShuttle
        private val fineSeekEndAdjust: () -> Unit = ::endInlineFineSeek
        private val fineSeekCancelAdjust: () -> Unit = ::pauseForLifecycle
        private var presentationFineSeekKey = "$key:${InlineFineSeekTarget.PLAYHEAD}"
        private var lastPlayerFacts = -1
        private var playerChrome = 0
        private var lastFineSeek: SpringFineSeekBinding? = null

        private fun fineSeekBinding(): SpringFineSeekBinding {
            val enabled = playerChrome and 64 != 0
            val playing = playerChrome and 128 != 0
            val seconds = duration.toFloat() / 1000f
            val key = presentationFineSeekKey
            val previous = lastFineSeek
            if (previous != null && previous.enabled == enabled && previous.isPlaying == playing &&
                previous.durationSeconds == seconds && previous.interactionKey == key) return previous
            return SpringFineSeekBinding(enabled, playing, seconds, key, fineSeekTogglePlayback, fineSeekInteractionStart,
                fineSeekBeginAdjust, fineSeekAdjust, fineSeekUpdateShuttle, fineSeekEndAdjust, fineSeekCancelAdjust)
                .also { lastFineSeek = it }
        }

        fun presentation(updateObservation: Boolean = false): NativeInlinePlayerPresentation {
            val playback = if (trimMode) null else RecordingPlayback.state.value.takeIf { it.matches(recording) }
            val resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            val source = projectSource(playback, resumed)
            if (updateObservation) observePosition(source and 16 != 0)
            val facts = inlinePlayerFacts(prepared, trimMode, trimSaving, released,
                input.screenActive, resumed) or
                (if (isScrubbing) 64 else 0) or (if (fineSeekShuttleActive) 128 else 0) or
                (if (backActive) 256 else 0) or (if (trimPlaybackStarting) 512 else 0) or
                (if (isPlaying) 1024 else 0) or (if (source and 4 != 0) 2048 else 0) or
                (if (!trimMode && RecordingPlayback.canScrub(recording)) 4096 else 0) or
                (if (trimError != null) 8192 else 0) or (fineSeekTarget.ordinal shl 14)
            // Keep continuous progress and the live clock out of the discrete cache.
            if (facts != lastPlayerFacts) {
                playerChrome = inlinePlayerBinding(facts, playerChrome)
                when (playerChrome and 0x1800) {
                    0x0800 -> presentationFineSeekKey = "$key:$fineSeekTarget"
                    0x1000 -> presentationFineSeekKey = "$key:${InlineFineSeekTarget.PLAYHEAD}:$prepared"
                }
                lastPlayerFacts = facts
            }
            val state = LibraryPlayerUiState(key, prepared, isPlaying, duration, currentPosition, trimMode, trimSaving,
                trimStartMillis, trimEndMillis, fineSeekTarget, trimError, playerChrome and 1 != 0, backActive,
                backProgress, backDirection, preparing = playerChrome and 4 != 0,
                playbackAnchor = when (playerChrome and 24) {
                    8 -> trimClock
                    16 -> playback?.playbackAnchor
                    else -> null
                },
                playbackDisplayActive = playerChrome and 2 != 0,
                seekReady = playerChrome and 32 != 0)
            val fineSeek = fineSeekBinding()
            val previousWaveform = lastWaveform
            val detailAvailable = waveformPass == RangeWaveformPass.DETAIL
            if (lastCoarse !== coarseWaveform || lastDetail !== detailWaveform ||
                previousWaveform.coarse.builtCount != coarseBuiltCount ||
                previousWaveform.detail.builtCount != detailBuiltCount || previousWaveform.detailAvailable != detailAvailable) {
                lastWaveform = ProgressiveWaveformData(
                    coarseWaveform, coarseBuiltCount, detailWaveform, detailBuiltCount, detailAvailable,
                )
                lastCoarse = coarseWaveform
                lastDetail = detailWaveform
            }
            return NativeInlinePlayerPresentation(state, presentationActions, fineSeek, lastWaveform,
                waveformLoading, waveformMorphStarted, nodeKey = ((playerChrome ushr 8) and 7).toByte())
        }

        override fun close() {
            if (disposed) return
            // Reentrant callbacks must see the terminal revision before any cleanup calls out.
            disposed = true
            revokePendingWaveformRead()
            var failure = closePreservingPrimaryFailure(null, ::pauseForLifecycle)
            failure = closePreservingPrimaryFailure(failure, fineSeekPreviewController::close)
            failure = closePreservingPrimaryFailure(failure) { releasePlayer() }
            failure = closePreservingPrimaryFailure(failure) { lifecycleOwner.lifecycle.removeObserver(lifecycleObserver) }
            failure = closePreservingPrimaryFailure(failure) { retireExpansion() }
            failure = closePreservingPrimaryFailure(failure, ::revokeResume)
            closePreservingPrimaryFailure(failure) { revisionScope.cancel() }?.let { throw it }
        }
    }

    private fun revisionKey(recording: RecordingEntity) =
        "${recording.id}|${recording.fileIdentity}|${recording.sizeBytes}|${recording.durationMillis}|${recording.lastSeenAtMillis}"
}

internal fun inlineOrdinaryGestureIsCurrent(
    gestureGeneration: Long?,
    playbackGeneration: Long,
    matchingRecording: Boolean,
): Boolean = gestureGeneration != null && gestureGeneration == playbackGeneration && matchingRecording

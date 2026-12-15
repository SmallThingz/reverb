/*
 * Native event adapter for Reverb PredictiveBackMotion.kt and Activity Compose 1.13.0's
 * ComposePredictiveBackHandler. Apache-2.0 AndroidX channel/lifecycle behavior is retained.
 */
package app.smallthingz.reverb.nativeui

import smallthingz.ui.animation.predictiveBackCommitDurationMillis

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import smallthingz.ui.animation.core.animate
import smallthingz.ui.animation.core.FastOutSlowInEasing
import smallthingz.ui.animation.core.tween
import smallthingz.ui.runtime.MonotonicFrameClock
import androidx.lifecycle.LifecycleOwner
import app.smallthingz.reverb.LibraryRouter
import app.smallthingz.reverb.predictiveBackHorizontalDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One stable Library selection/one keyed inline-expansion predictive registration. The screen
 * fallback is registered first; row creation adds its later owner. Key replacement closes only the
 * old registration, and its commit closure retains the original InlinePlaybackRowOwner identity.
 */
internal class NativeLibraryPredictiveBack(
    dispatcher: OnBackPressedDispatcher,
    lifecycleOwner: LifecycleOwner,
    parentScope: CoroutineScope,
    frames: MonotonicFrameClock,
    private val frame: (active: Boolean, progress: Float, direction: Float) -> Unit,
) : AutoCloseable {
    private val scope = CoroutineScope(parentScope.coroutineContext + frames + Job(parentScope.coroutineContext[Job]))
    private var progress = 0f
    private var edge = BackEventCompat.EDGE_NONE
    private var session = 0L
    private var onBack: () -> Unit = {}
    private var enabledEffect: Job? = null
    private var activeChannel: Channel<BackEventCompat>? = null
    private var activeJob: Job? = null
    private var closed = false
    /** Panels and child Library owners opt in; other callers retain immediate cancellation. */
    var animateCancellation: Boolean = false
    /** Panel-only handoff: revoke its ordinary frame publisher and return the currently displayed Back fraction. */
    var takeCurrentBackProgress: (() -> Float)? = null
    /** Main's retained panels use the same released completion marker as inline Library owners. */
    val commitCompleted: Boolean get() = session and 2L != 0L
    val ownsProgress: Boolean get() = activeJob != null

    /** A new forward drag must not inherit a previous completed predictive dismissal. */
    fun beginForwardMotion() {
        if (closed) return
        advance(1)
        publish()
    }

    // Socket/channel/job identity is platform-owned. JNI only handles edges,
    // not callbacks delivering native progress frames.
    private fun advance(event: Int, facts: Int = 0): Long =
        LibraryRouter.drag(8, session, event or (facts shl 8), 0f, 0f).also { session = it and 63L }

    private fun plan(enabled: Boolean): Int = LibraryRouter.drag(8, session,
        ((if (enabled) 1 else 0) or (if (takeCurrentBackProgress != null) 2 else 0) or
            (if (animateCancellation) 4 else 0) or (if (progress > 0f) 8 else 0) or
            (if (activeChannel != null) 16 else 0)) shl 8, 0f, 0f).toInt()

    private fun origin(mode: Int) = when (mode) {
        1 -> progress
        2 -> checkNotNull(takeCurrentBackProgress).invoke().coerceIn(0f, 1f)
        else -> 0f
    }

    private val callback = object : OnBackPressedCallback(false) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) {
            val mode = plan(isEnabled) and 3
            val heldProgress = origin(mode)
            val anchored = mode != 0
            val rawAnchor = if (anchored) backEvent.progress.coerceIn(0f, 1f) else null
            retireGesture()
            if (isEnabled) {
                advance(5)
                if (anchored) edge = backEvent.swipeEdge
                launchGesture(heldProgress, rawAnchor)
            }
        }
        override fun handleOnBackProgressed(backEvent: BackEventCompat) { activeChannel?.trySend(backEvent) }
        override fun handleOnBackCancelled() {
            when (plan(isEnabled) and 12) {
                4 -> return
                8 -> settleCancelledGesture()
                else -> cancelGesture()
            }
        }
        override fun handleOnBackPressed() {
            val resumedProgress = origin((plan(isEnabled) ushr 4) and 3)
            if (advance(6, if (activeChannel != null) 1 else 0) and DO != 0L) retireGesture()
            // Initial publication can synchronously replace this gesture. Close only its channel.
            val channel = activeChannel ?: run { retireGesture(); launchGesture(resumedProgress) }
            channel.close()
        }
    }
    init { dispatcher.addCallback(lifecycleOwner, callback) }

    fun bind(enabled: Boolean, onBack: () -> Unit) {
        if (closed) return
        this.onBack = onBack
        val retireDisabledGesture = !enabled && callback.isEnabled && plan(true) and 64 != 0
        if (!enabled && callback.isEnabled && activeJob?.isActive == false) cancelGesture()
        callback.isEnabled = enabled
        if (retireDisabledGesture) cancelGesture()
        val target = if (enabled) 1 else 0
        if (session and 32L != (target.toLong() shl 5) && advance(2, target) and DO != 0L) {
            enabledEffect?.cancel()
            enabledEffect = scope.launch {
                applyReset(advance(3, target))
                publish()
            }
        }
    }
    private fun publish() {
        if (!closed) frame(session and 1L != 0L, progress, predictiveBackHorizontalDirection(edge))
    }

    private fun launchGesture(initialProgress: Float = 0f, rawAnchor: Float? = null): Channel<BackEventCompat> {
        val channel = Channel<BackEventCompat>(Channel.BUFFERED, BufferOverflow.SUSPEND)
        activeChannel = channel
        // Main.immediate may run the body before launch returns. Install ownership first.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            val begin = advance(7, (if (activeJob === owner) 1 else 0) or (if (callback.isEnabled) 2 else 0))
            var completed = false
            try {
                if (begin and DO == 0L) return@launch
                progress = initialProgress
                publish()
                currentCoroutineContext().ensureActive()
                channel.consumeAsFlow().collect { event ->
                    edge = event.swipeEdge
                    val rawProgress = event.progress.coerceIn(0f, 1f)
                    progress = if (rawAnchor == null) rawProgress
                        else restartedGestureProgress(initialProgress, rawAnchor, rawProgress)
                    publish()
                    currentCoroutineContext().ensureActive()
                }
                val duration = predictiveBackCommitDurationMillis(progress)
                if (duration == 0) { progress = 1f; publish() }
                else settle(owner, 1f, duration)
                currentCoroutineContext().ensureActive()
                completed = true
                advance(8)
                onBack()
            } catch (cancelled: CancellationException) {
                if (!currentCoroutineContext().isActive) throw cancelled
                settle(owner, 0f, 160)
            } finally {
                finishGesture(owner, completed)
            }
        }
        if (session and 16L != 0L) advance(11)
        activeJob = job
        job.start()
        return channel
    }
    private suspend fun settle(owner: Job?, target: Float, duration: Int) {
        animate(progress, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { value, _ ->
            if (activeJob === owner) {
                progress = value
                publish()
            }
        }
    }
    private fun settleCancelledGesture() {
        retireGesture(settling = true)
        val settle = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext()[Job]
            if (activeJob === owner) advance(12)
            try {
                settle(owner, 0f, 160)
            } finally {
                finishGesture(owner, completed = false)
            }
        }
        activeJob = settle
        settle.start()
    }
    private fun restartedGestureProgress(held: Float, anchor: Float, raw: Float): Float =
        Float.fromBits(LibraryRouter.drag(3, 0L, raw.toRawBits(), held, anchor).toInt())

    private fun cancelGesture() {
        val job = activeJob
        val channel = activeChannel
        val cleanupUnstarted = advance(9) and DO != 0L
        activeChannel = null
        // The released handler cancels the gesture job as well as its event stream. Keep its
        // ownership until terminal cleanup publishes, and capture both before that can reenter.
        job?.cancel()
        channel?.cancel(CancellationException("onBack cancelled"))
        // A dispatched job cancelled before body entry never reaches its finally block.
        if (job != null && cleanupUnstarted) finishGesture(job, completed = false)
    }
    private fun finishGesture(owner: Job?, completed: Boolean) {
        // Replacement/close revokes ownership before an old gesture can publish cleanup.
        if (activeJob === owner) {
            activeJob = null
            activeChannel = null
            applyReset(advance(10, if (completed) 1 else 0))
            publish()
        }
    }
    // Revoke before cancellation so the old finally block cannot clear a replacement.
    private fun retireGesture(settling: Boolean = false) {
        advance(4, if (settling) 1 else 0)
        val job = activeJob
        val channel = activeChannel
        activeJob = null
        activeChannel = null
        job?.cancel()
        channel?.cancel(if (settling) CancellationException("onBack cancelled") else null)
    }
    private fun applyReset(plan: Long) {
        if (plan and RESET_EDGE != 0L) edge = BackEventCompat.EDGE_NONE
        if (plan and RESET_PROGRESS != 0L) progress = 0f
    }

    override fun close() {
        if (closed) return
        closed = true
        callback.remove()
        retireGesture()
        scope.cancel()
    }

    private companion object {
        const val DO = 64L
        const val RESET_PROGRESS = 128L
        const val RESET_EDGE = 256L
    }
}

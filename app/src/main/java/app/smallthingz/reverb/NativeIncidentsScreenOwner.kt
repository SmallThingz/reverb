package app.smallthingz.reverb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.core.content.ContextCompat
import smallthingz.ui.animation.core.animate
import smallthingz.ui.animation.core.FastOutSlowInEasing
import smallthingz.ui.animation.core.tween
import smallthingz.ui.runtime.MonotonicFrameClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal interface NativeIncidentsRenderer {
    fun historyChanged(state: IncidentHistoryUiState)
    fun panelChanged(visible: Boolean, openProgress: Float)
}

/**
 * Main-screen lifetime, including while the incident overlay is absent. There is exactly one
 * durable revision observer. Accepted toggle/delete calls still transfer synchronously to the
 * existing IncidentHistoryController/store; closing this UI cancels only its observation/motion.
 */
internal class NativeIncidentsScreenOwner(
    context: Context,
    parentScope: CoroutineScope,
    initiallyOpen: Boolean,
    private var onBackRequested: () -> Unit,
    private var onAlertChanged: (Boolean) -> Unit,
    val history: IncidentHistoryController = IncidentHistoryController(context),
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    init { requireNotNull(scope.coroutineContext[MonotonicFrameClock]) { "Incidents requires its window frame clock" } }
    // Rust owns the interrupted pose, navigation and input gates. Tokens and
    // frame subscriptions stay with this Android window.
    private var motion = if (initiallyOpen) 3L else 0L
    private val open get() = motion and 1L != 0L
    private val allowBack get() = motion and 2L != 0L
    private val gestureActive get() = motion and 4L != 0L
    private var gestureProgress = 0f
    private var gestureGeneration = 0L
    private var cancellationJob: Job? = null
    private var closed = false
    private var renderer: NativeIncidentsRenderer? = null
    private var rendererToken: Any? = null
    private var backRegistration: OnBackPressedCallback? = null
    private var events: Channel<BackEventCompat>? = null
    private var gestureJob: Job? = null
    private val panel = NativeIncidentPanelMotion(initiallyOpen, scope, ::publishMotion)
    private var lastAlert: Boolean? = null
    val state get() = history.state
    private fun project(event: Int) = LibraryRouter.drag(7, motion, event, panel.progress, gestureProgress)
    private var presentation = project(8)
    val nonBackInputAllowed get() = !closed && presentation and 2L != 0L
    val overlayVisible get() = presentation and 1L != 0L
    val openProgress get() = Float.fromBits((presentation ushr 32).toInt())

    init {
        scope.launch {
            history.observeHistory { state ->
                renderer?.historyChanged(state)
                val alert = state.history.hasAlert
                if (lastAlert != alert) { lastAlert = alert; onAlertChanged(alert) }
            }
        }
    }

    fun connect(value: NativeIncidentsRenderer, lifecycleOwner: LifecycleOwner? = null): AutoCloseable {
        check(!closed && renderer == null) { "Incidents already has a renderer" }
        val token = Any()
        rendererToken = token
        renderer = value
        try {
            value.historyChanged(state)
            value.panelChanged(overlayVisible, openProgress)
        } catch (failure: Throwable) {
            if (rendererToken === token) { renderer = null; rendererToken = null }
            throw failure
        }
        val timeZoneObservation = lifecycleOwner?.let { owner ->
            scope.launch {
                owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val receiver = object : BroadcastReceiver() {
                        override fun onReceive(context: Context, intent: Intent) {
                            history.refreshDisplayTimeZone()
                        }
                    }
                    ContextCompat.registerReceiver(appContext, receiver,
                        IntentFilter(Intent.ACTION_TIMEZONE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
                    try {
                        // Also catch changes while the receiver was off.
                        history.refreshDisplayTimeZone()
                        awaitCancellation()
                    } finally {
                        appContext.unregisterReceiver(receiver)
                    }
                }
            }
        }
        return AutoCloseable {
            timeZoneObservation?.cancel()
            if (rendererToken === token) { renderer = null; rendererToken = null }
        }
    }

    /** Parent supplies the existing saved showIncidents and showAboutDialog admission. */
    fun bindNavigation(open: Boolean, allowBack: Boolean,
                       onBackRequested: () -> Unit = this.onBackRequested,
                       onAlertChanged: (Boolean) -> Unit = this.onAlertChanged) {
        if (closed) return
        this.onBackRequested = onBackRequested
        this.onAlertChanged = onAlertChanged
        val interrupted = if (gestureActive) openProgress else null
        val plan = project((if (open) 1 else 0) or (if (allowBack) 2 else 0))
        motion = plan
        if (plan and 32L != 0L) {
            revokeGesture()
            if (interrupted != null) panel.snapTo(interrupted)
        }
        if (plan and 16L != 0L) gestureProgress = 0f
        if (plan and 64L != 0L) panel.settleTo(this.open)
        backRegistration?.isEnabled = this.allowBack
        publishMotion()
    }

    /** Header Back changes the same parent navigation flag; it does not skip the close animation. */
    fun requestBack() { if (!closed) onBackRequested() }

    fun registerBack(
        dispatcher: OnBackPressedDispatcher,
        lifecycleOwner: LifecycleOwner,
        selectionActive: () -> Boolean = { false },
        consumeSelectionBack: () -> Boolean = { false },
    ): AutoCloseable {
        check(!closed && backRegistration == null)
        val callback = object : OnBackPressedCallback(allowBack) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) {
                if (!selectionActive()) startGesture()
            }
            override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                if (selectionActive()) return
                if (events == null) startGesture()
                events?.trySend(backEvent)
            }
            override fun handleOnBackCancelled() = retireGesture()
            override fun handleOnBackPressed() {
                if (consumeSelectionBack()) {
                    retireGesture()
                    return
                }
                if (events == null) startGesture()
                events?.close()
                events = null
            }
        }
        backRegistration = callback
        dispatcher.addCallback(lifecycleOwner, callback)
        return AutoCloseable {
            if (backRegistration === callback) {
                backRegistration = null
                retireGesture()
            }
            callback.remove()
        }
    }

    private fun startGesture() {
        if (!allowBack || closed) return
        val interrupted = if (gestureActive) openProgress else null
        revokeGesture()
        val generation = gestureGeneration
        panel.beginBack(interrupted)
        gestureProgress = 0f
        motion = project(4)
        val channel = Channel<BackEventCompat>(Channel.BUFFERED)
        events = channel
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Claim before a synchronous renderer can replace or cancel this gesture.
            val owner = coroutineContext[Job]
            gestureJob = owner
            var committed = false
            var returning = false
            try {
                publishMotion()
                for (event in channel) {
                    gestureProgress = event.progress.coerceIn(0f, 1f)
                    publishMotion()
                }
                continuePredictiveBackCommit(gestureProgress,
                    animateToEnd = { duration -> animateBack(generation, 1f, duration) },
                    onBack = {
                        if (generation == gestureGeneration && allowBack && !closed) {
                            committed = true
                            motion = project(5)
                            panel.snapTo(0f)
                            onBackRequested()
                        }
                    })
            } catch (cancelled: CancellationException) {
                if (generation == gestureGeneration && allowBack && scope.isActive && !closed) {
                    returning = true
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        cancellationJob = coroutineContext[Job]
                        try {
                            animateBack(generation, 0f, 160)
                        } finally {
                            if (generation == gestureGeneration) cancellationJob = null
                            finishGesture(generation, false)
                        }
                    }
                }
                throw cancelled
            } finally {
                if (gestureJob === owner) gestureJob = null
                if (events === channel) events = null
                if (!returning) finishGesture(generation, committed)
            }
        }
    }

    private suspend fun animateBack(generation: Long, target: Float, duration: Int) {
        if (duration == 0) {
            gestureProgress = target
            publishMotion()
        } else animate(gestureProgress, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { value, _ ->
            if (generation == gestureGeneration) {
                gestureProgress = value
                publishMotion()
            }
        }
    }

    private fun finishGesture(generation: Long, committed: Boolean) {
        if (generation != gestureGeneration) return
        motion = project(if (committed) 6 else 7)
        if (!committed && allowBack && scope.isActive && !closed) panel.settleTo(open)
        publishMotion()
    }

    private fun revokeGesture() {
        ++gestureGeneration
        cancellationJob?.cancel()
        cancellationJob = null
        retireGesture()
    }

    private fun retireGesture() {
        val channel = events
        val job = gestureJob
        events = null
        gestureJob = null
        channel?.cancel()
        job?.cancel()
    }
    private fun publishMotion() {
        if (closed) return
        val next = project(8)
        if (next == presentation) return
        presentation = next
        renderer?.panelChanged(overlayVisible, openProgress)
    }

    override fun close() {
        if (closed) return
        closed = true
        renderer = null
        rendererToken = null
        backRegistration?.remove()
        backRegistration = null
        revokeGesture()
        scope.cancel()
    }
}

/** Direct native counterpart of IncidentsPanelMotionState; unchanged220ms tween/interrupt rules. */
private class NativeIncidentPanelMotion(
    initiallyOpen: Boolean,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
) {
    var progress = if (initiallyOpen) 1f else 0f
        private set
    private var settling: Job? = null
    private var target: Float? = null
    private var generation = 0L
    private fun stop(): Float {
        generation++
        settling?.cancel()
        settling = null
        target = null
        return progress
    }
    fun snapTo(value: Float) {
        stop()
        progress = value.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: progress
        changed()
    }
    fun beginBack(interrupted: Float?) {
        stop()
        if (interrupted != null) progress = interrupted
    }
    fun settleTo(open: Boolean) {
        val end = if (open) 1f else 0f
        if (target == end && settling?.isActive == true) return
        val start = stop()
        if (start == end) return
        target = end
        val owner = generation
        settling = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            animate(start, end, animationSpec = tween(220)) { value, _ ->
                if (generation == owner) { progress = value; changed() }
            }
        }
    }
}

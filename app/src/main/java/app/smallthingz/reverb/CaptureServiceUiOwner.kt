package app.smallthingz.reverb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.View
import androidx.annotation.MainThread
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.io.Closeable

private const val CAPTURE_INITIAL_BIND_FALLBACK_MILLIS = 250L

internal fun captureServiceBindingCallbackIsCurrent(
    callbackBindingGeneration: Long,
    currentBindingGeneration: Long,
    screenAlive: Boolean,
): Boolean = screenAlive && callbackBindingGeneration == currentBindingGeneration

/**
 * Main-thread binding/registration ownership only. No recorder state, export state or UI tree.
 * The existing host owns state hydration and accepted-operation cleanup through [BindingCallbacks].
 */
@MainThread
internal class CaptureServiceUiOwner {
    var connectionGeneration: Long = 0L
        private set

    /** Last actual unbind attempt; retained for tests/diagnostics, never thrown by close. */
    var lastUnbindResult: Result<Unit>? = null
        private set

    private var bindingAttached = false

    interface BindingCallbacks {
        fun bindingAccepted() = Unit
        fun bindingRejected() = unavailable(markSavingAsCancelRequested = false)
        fun connected(connectedService: ReverbService)
        fun unavailable(markSavingAsCancelRequested: Boolean)
        fun stopped()
    }

    fun bind(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        view: View,
        isAlive: () -> Boolean,
        callbacks: BindingCallbacks,
        canBind: () -> Boolean = isAlive,
    ): Closeable {
        check(!bindingAttached) { "Close the previous Capture binding before replacing it" }
        bindingAttached = true
        var closed = false
        var boundConnection: ServiceConnection? = null
        lateinit var observer: LifecycleEventObserver
        lateinit var initialBind: Runnable

        fun unbindCurrentConnection(): Result<Unit> {
            val current = boundConnection ?: return Result.success(Unit)
            // Invalidate callbacks before unbinding. Android can already have a callback queued
            // on the main looper; that callback belongs to this retired bind lifetime.
            boundConnection = null
            connectionGeneration++
            return runCatching { context.unbindService(current) }.also {
                lastUnbindResult = it
            }
        }

        fun closeBinding() {
            if (closed) return
            closed = true
            try {
                view.removeCallbacks(initialBind)
                lifecycleOwner.lifecycle.removeObserver(observer)
                callbacks.stopped()
            } finally {
                try { unbindCurrentConnection() } finally { bindingAttached = false }
            }
        }

        fun bindIfNeeded() {
            if (closed || boundConnection != null ||
                !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                !isAlive() || !canBind()
            ) return

            val bindingGeneration = longArrayOf(++connectionGeneration)
            val candidate = object : ServiceConnection {
                private fun isCurrent(): Boolean = captureServiceBindingCallbackIsCurrent(
                    callbackBindingGeneration = bindingGeneration[0],
                    currentBindingGeneration = connectionGeneration,
                    screenAlive = !closed && isAlive(),
                )

                override fun onServiceConnected(className: ComponentName, binder: IBinder) {
                    if (!isCurrent()) return
                    val typedBinder = binder as? ReverbService.BackgroundRecorderBinder
                        ?: run {
                            callbacks.unavailable(markSavingAsCancelRequested = false)
                            bindingGeneration[0] = ++connectionGeneration
                            return
                        }
                    callbacks.connected(typedBinder.service)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    if (!isCurrent()) return
                    callbacks.unavailable(markSavingAsCancelRequested = true)
                    // This binding remains registered and Android may reconnect it. Advance both
                    // the global generation and this connection's token so old state callbacks
                    // die while a legitimate reconnect on the same binding remains acceptable.
                    bindingGeneration[0] = ++connectionGeneration
                }
            }
            boundConnection = candidate
            val bound = runCatching {
                context.bindService(
                    Intent(context, ReverbService::class.java),
                    candidate,
                    Context.BIND_AUTO_CREATE,
                )
            }.getOrDefault(false)
            if (bound && boundConnection === candidate) {
                try {
                    callbacks.bindingAccepted()
                } catch (error: Throwable) {
                    try { closeBinding() } catch (cleanupError: Throwable) {
                        if (cleanupError !== error) error.addSuppressed(cleanupError)
                    }
                    lastUnbindResult?.exceptionOrNull()?.takeUnless { it === error }?.let(error::addSuppressed)
                    throw error
                }
            } else if (!bound && boundConnection === candidate) {
                boundConnection = null
                if (connectionGeneration == bindingGeneration[0]) {
                    connectionGeneration++
                }
                callbacks.bindingRejected()
            }
        }

        // LifecycleRegistry catches newly added observers up to the current state
        // synchronously. Do not let that catch-up ON_START bypass the deliberate first-frame
        // bind below; real later starts occur after addObserver returns.
        var observerInstalled = false
        observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (observerInstalled) bindIfNeeded()

                Lifecycle.Event.ON_STOP -> {
                    callbacks.stopped()
                    unbindCurrentConnection()
                }

                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        observerInstalled = true
        initialBind = Runnable { bindIfNeeded() }
        // Keep normal startup frame-first, but keyguard/occlusion can suppress app frames
        // indefinitely. A delayed main-loop fallback restores durable capture intent even when
        // postOnAnimation never fires; bindIfNeeded() makes the duplicate callback harmless.
        view.postOnAnimation(initialBind)
        view.postDelayed(initialBind, CAPTURE_INITIAL_BIND_FALLBACK_MILLIS)
        return Closeable { closeBinding() }
    }

    /** Close any previous lease before reusing [uiForegroundOwner] with the same service. */
    fun foregroundLease(
        recorderService: ReverbService?,
        lifecycleOwner: LifecycleOwner,
        view: View,
        uiForegroundOwner: Any,
    ): Closeable {
        var closed = false
        var resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        var windowFocused = view.hasWindowFocus()

        fun updateUiForeground() {
            if (closed) return
            recorderService?.setAppUiForeground(uiForegroundOwner, resumed && windowFocused)
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumed = true
                    updateUiForeground()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    resumed = false
                    updateUiForeground()
                }
                else -> Unit
            }
        }
        val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            windowFocused = hasFocus
            updateUiForeground()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        updateUiForeground()

        return Closeable {
            if (closed) return@Closeable
            closed = true
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
            recorderService?.setAppUiForeground(uiForegroundOwner, false)
        }
    }

    /** Close any previous lease before reusing [visualizationCallback] with the same service. */
    fun visualizationLease(
        recorderService: ReverbService?,
        lifecycleOwner: LifecycleOwner,
        view: View,
        visualizationCallback: ReverbService.VisualizationCallback,
        visualizerVisible: Boolean,
        clearFrames: () -> Unit,
    ): Closeable = VisualizationLease(recorderService, lifecycleOwner.lifecycle, view,
        visualizationCallback, visualizerVisible, clearFrames)

    /** One observer per mount; no captured mutable reference boxes or frame callbacks. */
    private class VisualizationLease(
        private val recorder: ReverbService?,
        private val lifecycle: Lifecycle,
        private val view: View,
        private val callback: ReverbService.VisualizationCallback,
        private val visible: Boolean,
        private val clearFrames: () -> Unit,
    ) : Closeable, LifecycleEventObserver, android.view.ViewTreeObserver.OnWindowFocusChangeListener {
        private var closed = false
        private var registered = false
        private var resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        private var focused = view.hasWindowFocus()
        private val focusTree = view.viewTreeObserver

        init {
            lifecycle.addObserver(this)
            focusTree.addOnWindowFocusChangeListener(this)
            update()
        }

        override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
            val active = event == Lifecycle.Event.ON_RESUME
            if (!active && event != Lifecycle.Event.ON_PAUSE && event != Lifecycle.Event.ON_STOP) return
            if (active == resumed) return
            resumed = active
            update()
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (hasFocus == focused) return
            focused = hasFocus
            update()
        }

        private fun update() {
            if (closed) return
            val plan = LibraryRouter.route(0x484f0001, (if (visible) 4 else 0) or
                (if (recorder != null) 1024 else 0) or (if (resumed) 2048 else 0) or
                (if (focused) 4096 else 0) or (if (registered) 8192 else 0))
            if (plan and 32 != 0) {
                recorder?.setVisualizationCallback(callback)
                registered = true
            } else if (plan and 64 != 0) {
                recorder?.clearVisualizationCallback(callback)
                registered = false
                clearFrames()
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            lifecycle.removeObserver(this)
            // A detached View may already return a different tree. A floating
            // observer merged during attachment is instead retired on the live tree.
            val tree = if (focusTree.isAlive) focusTree else view.viewTreeObserver
            if (tree.isAlive) tree.removeOnWindowFocusChangeListener(this)
            if (registered) recorder?.clearVisualizationCallback(callback)
            clearFrames()
        }
    }
}

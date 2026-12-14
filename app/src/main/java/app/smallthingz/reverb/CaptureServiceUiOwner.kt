package app.smallthingz.reverb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.view.View
import android.view.ViewTreeObserver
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
}

internal fun CaptureServiceUiOwner.foregroundLease(
    recorderService: ReverbService?, lifecycleOwner: LifecycleOwner, view: View, uiForegroundOwner: Any,
): Closeable = CaptureUiReceipt(recorderService, lifecycleOwner.lifecycle, view, owner = uiForegroundOwner)
    .also { it.install() }

/** Android-only observer identity and effect execution; Rust owns the action table. */
@MainThread
internal class CaptureUiReceipt(
    private val service: ReverbService?, private val lifecycle: Lifecycle, private val view: View,
    private val owner: Any? = null, private val callback: ReverbService.VisualizationCallback? = null,
    private val clearFrames: (() -> Unit)? = null,
) : Closeable, LifecycleEventObserver, ViewTreeObserver.OnWindowFocusChangeListener {
    // The binding-only path does not load this word; observer effects and frames only read it.
    private companion object { val actions = LibraryRouter.route(0x484f0004, 0) }

    private var closed = false
    private var facts = (if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) 1 else 0) or
        (if (view.hasWindowFocus()) 2 else 0) or (if (callback != null) 4 else 0)
    private val tree = if (callback != null) view.viewTreeObserver else null

    fun install() {
        lifecycle.addObserver(this)
        if (closed) return
        (tree ?: view.viewTreeObserver).addOnWindowFocusChangeListener(this)
        apply(facts)
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_RESUME -> observe(1, true)
            Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> observe(1, false)
            else -> Unit
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) = observe(2, hasFocus)

    private fun observe(mask: Int, active: Boolean) {
        if (closed) return
        val old = facts
        facts = if (active) old or mask else old and mask.inv()
        // Visual catch-up is silent until installation completes. Foreground false still
        // publishes on duplicate observations because a new recovered-header cache may exist.
        if (callback == null || old != facts) apply(facts)
    }

    private fun apply(index: Int) {
        when (val effect = actions ushr (index * 2) and 3) {
            0, 1 -> if (callback == null) service?.setAppUiForeground(checkNotNull(owner), effect == 1)
                else if (effect == 1 && service != null) {
                    service.setVisualizationCallback(callback)
                    facts = facts or 8 // A refused registration still owes its exact clear.
                }
            2 -> {
                service?.clearVisualizationCallback(checkNotNull(callback))
                facts = facts and 7
                clearFrames?.invoke()
            }
            3 -> clearFrames?.invoke()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        lifecycle.removeObserver(this)
        val registeredTree = tree?.takeIf { it.isAlive } ?: view.viewTreeObserver
        if (registeredTree.isAlive) registeredTree.removeOnWindowFocusChangeListener(this)
        apply(8 or (facts ushr 2))
    }
}

package app.smallthingz.reverb

import java.util.concurrent.atomic.AtomicReference

/** A settled storage failure can be retried only by a new, explicitly owned command. */
internal fun captureConfigurationRetryMayRun(
    configurationUnavailable: Boolean,
    persistenceFailureBlocked: Boolean,
    storesAdmitted: Boolean,
    initializationPending: Boolean,
    recorderListening: Boolean,
    serviceDestroying: Boolean,
    otherWorkPending: Boolean,
): Boolean = CapturePolicy.configurationRetry(configurationUnavailable, persistenceFailureBlocked, storesAdmitted,
    initializationPending, recorderListening, serviceDestroying, otherWorkPending)

internal fun captureBlobCommandMaySubmit(
    action: CaptureBlobTapAction,
    configurationRetryAllowed: Boolean,
): Boolean = action != CaptureBlobTapAction.NONE || configurationRetryAllowed

/** Revoke readiness before I/O; a failed attempt never publishes a partially configured store. */
internal inline fun retryCaptureConfiguration(
    resetReadiness: () -> Unit,
    configure: () -> Unit,
    publishReadiness: () -> Unit,
    onFailure: (Exception) -> Unit,
): Boolean {
    resetReadiness()
    return try {
        configure()
        publishReadiness()
        true
    } catch (error: Exception) {
        onFailure(error)
        false
    }
}

/**
 * Rust owns the shared live count, close gate and both claims of each ticket.
 * Only the queue holds the two runnable references. The settlement tail never
 * retains the command, its UI receiver or the admission-time callback.
 */
internal class CaptureCommandAdmission {
    private companion object {
        const val RESERVE = 1
        const val CLAIM = 2
        const val SETTLE = 3
        const val CANCEL = 4
        const val CLOSE = 5
        const val ACTION = 4L
        const val PHASE = 3L
        const val LEDGER = -8L
        init { System.loadLibrary("reverb_file_move") }
    }

    private external fun nativeLifetime(state: Long, event: Int): Long
    private val lock = Any()
    private var ledger = 0L

    fun submit(
        retainLifetime: () -> Boolean,
        enqueue: (Runnable) -> Boolean,
        onIdle: () -> Unit,
        onRejected: () -> Unit = {},
        enqueueCommand: (Runnable) -> Boolean = enqueue,
        command: () -> Unit,
    ): Boolean = synchronized(lock) {
        val grant = nativeLifetime(ledger, RESERVE)
        if (grant and ACTION == 0L) return@synchronized false
        val tail = Tail(grant and PHASE, onIdle)
        ledger = grant and LEDGER
        var queued = false
        var retained = false
        try {
            retained = retainLifetime()
            if (!retained) return@synchronized false
            queued = enqueueCommand(Command(tail, enqueue, command, onRejected))
            queued
        } finally {
            if (!queued) tail.finish(retained)
        }
    }

    fun closeAdmission() = synchronized(lock) { ledger = nativeLifetime(ledger, CLOSE) }

    fun isActive(): Boolean = synchronized(lock) { ledger >= 16L }

    private inner class Tail(private var phase: Long, private val onIdle: () -> Unit) : CaptureCommandWork {
        // Do not block the worker's initial claim on submission. No callback
        // runs while this ticket monitor is held. Cancellation locks ledger first.
        @Synchronized fun claim(): Boolean {
            val grant = nativeLifetime(phase, CLAIM)
            phase = grant and PHASE
            return grant and ACTION != 0L
        }

        fun finish(retained: Boolean) {
            val idle = synchronized(lock) {
                synchronized(this) {
                    val grant = nativeLifetime(ledger or phase, if (retained) SETTLE else CANCEL)
                    ledger = grant and LEDGER
                    phase = grant and PHASE
                    grant and ACTION != 0L
                }
            }
            if (idle) onIdle()
        }

        override fun run() = finish(true)
        override fun reject() = finish(true)
    }

    private class Command(
        val tail: Tail, val enqueue: (Runnable) -> Boolean, val command: () -> Unit, val onRejected: () -> Unit,
    ) : CaptureCommandWork {
        override fun run() {
            if (!tail.claim()) return
            try {
                command()
            } finally {
                // A Stop can enqueue a seal/release tail. Hold the started
                // lifetime until the following FIFO item, even on failure.
                val posted = try { enqueue(tail) } catch (_: RuntimeException) { false }
                if (!posted) tail.run()
            }
        }

        override fun reject() {
            if (!tail.claim()) return
            try {
                onRejected()
            } catch (error: Throwable) {
                try { tail.run() } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
                throw error
            }
            tail.run()
        }
    }
}

internal fun rejectCaptureCommandWork(work: Runnable) {
    require(work is CaptureCommandWork)
    work.reject()
}

private interface CaptureCommandWork : Runnable {
    fun reject()
}

internal data class CaptureCommandOutcome<T>(val result: T, val errorMessage: String?)

/** Accepted commands own their errors through terminal delivery; ordinary reports keep their slot. */
internal class RecorderErrorState {
    private class CommandError(var message: String? = null)

    private val pending = AtomicReference<String?>(null)
    private val commandError = ThreadLocal<CommandError>()

    fun report(message: String) {
        val command = commandError.get()
        if (command != null) command.message = message else pending.set(message)
    }

    /** Actual terminal capture failures can outlive both the command scope and its Service. */
    fun reportTerminalCaptureFailure(message: String, processFallback: (String) -> Unit) {
        val command = commandError.get()
        if (command != null) command.message = message else processFallback(message)
    }

    fun consumePending(): String? = pending.getAndSet(null)

    fun <T> captureCommand(command: () -> T): CaptureCommandOutcome<T> {
        val previous = commandError.get()
        val current = CommandError()
        commandError.set(current)
        try {
            val result = command()
            return CaptureCommandOutcome(result, current.message)
        } finally {
            if (previous == null) commandError.remove() else commandError.set(previous)
        }
    }

    /** Commands without a UI receiver transfer only their actual failure before lifetime settles. */
    fun <T> captureProcessCommand(processFallback: (String) -> Unit, command: () -> T): T {
        val outcome = captureCommand(command)
        outcome.errorMessage?.let(processFallback)
        return outcome.result
    }
}

/** Only the UI feedback is retired on disposal; an accepted recorder command remains owned. */
internal class CaptureCommandFeedback<T>(
    private var owner: CaptureCommandUiOwner<T>?,
    callback: (T) -> Boolean,
) {
    constructor(callback: (T) -> Boolean) : this(null, callback)

    private var callback: ((T) -> Boolean)? = callback

    private companion object {
        const val RETIRE = 0
        const val CURRENT = 1
        const val STALE = 2
        const val IGNORE = 2
        const val SEND = 3
        init { System.loadLibrary("reverb_file_move") }
    }

    private var phase = 0
    private external fun nativeFeedback(phase: Int, event: Int): Int

    /** A dead UI or failed post transfers the bound result to its non-UI terminal owner. */
    fun postIfCurrent(
        value: T,
        enqueue: (Runnable) -> Boolean,
        isOwnerCurrent: () -> Boolean,
        onUndelivered: (T) -> Unit = {},
    ): Boolean {
        val queued = try {
            enqueue(Runnable { complete(value, isOwnerCurrent(), onUndelivered) })
        } catch (_: RuntimeException) {
            false
        }
        if (!queued) complete(value, false, onUndelivered)
        return queued
    }

    @Synchronized
    fun deliver(value: T, onUndelivered: (T) -> Unit = {}): Boolean =
        complete(value, true, onUndelivered)

    @Synchronized
    private fun complete(value: T, ownerCurrent: Boolean, onUndelivered: (T) -> Unit): Boolean {
        phase = nativeFeedback(phase, if (ownerCurrent) CURRENT else STALE)
        if (phase == IGNORE) return false
        val current = callback
        unlink()
        val delivered = try {
            phase == SEND && current?.invoke(value) == true
        } catch (error: Throwable) {
            try {
                onUndelivered(value)
            } catch (fallbackError: Throwable) {
                if (fallbackError !== error) error.addSuppressed(fallbackError)
            }
            throw error
        }
        if (!delivered) onUndelivered(value)
        return delivered
    }

    @Synchronized
    fun retire() {
        phase = nativeFeedback(phase, RETIRE)
        unlink()
    }

    // Stale service callbacks and rejected main posts never enter the UI
    // receiver. They must still unlink the same ticket before any fallback.
    private fun unlink() {
        owner?.forget(this)
        owner = null
        callback = null
    }
}

/** The production click adapter transfers work immediately and owns only terminal UI feedback. */
internal class CaptureCommandUiOwner<T> {
    private val lock = Any()
    private var pending: ArrayList<CaptureCommandFeedback<T>>? = ArrayList(1)

    fun submit(
        transfer: (CaptureCommandFeedback<T>) -> Boolean,
        onResult: (T) -> Boolean,
    ): Boolean {
        val feedback = synchronized(lock) {
            val current = pending ?: return false
            CaptureCommandFeedback(this, onResult).also { current.add(it) }
        }
        var accepted = false
        try {
            accepted = transfer(feedback)
            return accepted
        } finally {
            if (!accepted) feedback.retire()
        }
    }

    internal fun forget(feedback: CaptureCommandFeedback<T>) {
        synchronized(lock) { pending?.remove(feedback) }
    }

    fun retire() {
        val callbacks = synchronized(lock) { pending.also { pending = null } }
        callbacks?.forEach { it.retire() }
    }
}

/** A refused old start ID must not remove foreground protection from newer started work. */
internal fun releaseStartedServiceIfCurrent(
    startId: Int,
    stopSelfResult: (Int) -> Boolean,
    stopForeground: () -> Unit,
): Boolean {
    if (!stopSelfResult(startId)) return false
    stopForeground()
    return true
}

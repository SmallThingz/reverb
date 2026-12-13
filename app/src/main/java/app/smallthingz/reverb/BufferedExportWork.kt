package app.smallthingz.reverb

import java.io.Closeable
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** Expected refusal before optional capture work owns a prefix or receiver callback. */
internal class OptionalCaptureAdmissionRefusedException(val admission: CaptureControlMailbox.Admission) :
    RejectedExecutionException(when (admission) {
        CaptureControlMailbox.Admission.BUSY -> "Recorder is applying settings. Try saving again when it finishes."
        CaptureControlMailbox.Admission.FULL -> "Recorder is busy. Try saving again."
        CaptureControlMailbox.Admission.CLOSED -> "Recorder is stopping. Reopen Reverb and try saving again."
        else -> error("Admission $admission is not an expected optional refusal")
    })

internal fun capturePreparationAdmissionFailure(admission: CaptureControlMailbox.Admission): Exception = when (admission) {
    CaptureControlMailbox.Admission.BUSY, CaptureControlMailbox.Admission.FULL,
    CaptureControlMailbox.Admission.CLOSED -> OptionalCaptureAdmissionRefusedException(admission)
    CaptureControlMailbox.Admission.DISPATCH_FAILED -> RejectedExecutionException("Capture writer dispatch failed")
    CaptureControlMailbox.Admission.ACCEPTED -> error("Accepted preparation retains its asynchronous owner")
}

/** One worker admission owns an audio-queue preparation and its eventual lease, including cancellation. */
internal class BufferedExportWork internal constructor(
    val task: FutureTask<Unit>,
    private val preparation: Runnable,
    private val rejectPreparation: (Exception) -> Unit,
) {
    private val queued = AtomicBoolean()

    fun rejectQueuedPreparation(error: Exception) = rejectPreparation(error)

    /** Called immediately after worker admission, before Service teardown can queue store close. */
    fun queuePreparation(post: (Runnable) -> Boolean) {
        check(queued.compareAndSet(false, true))
        if (task.isCancelled) return
        try {
            if (!post(preparation)) rejectPreparation(RejectedExecutionException("Audio preparation was rejected"))
        } catch (error: Exception) {
            rejectPreparation(error)
        }
    }
}

// Effects in the buffered region of the Rust Save table.
private const val ACCEPT = 1
private const val TAKE = 2
private const val THROW_FIRST = 3
private const val INTERRUPTED = 4

/** One monitor for the Rust phase and its two JVM references. Never signal,
 * acquire, close, or invoke a receiver while this monitor is held. */
private class BufferedHandoff<C : Closeable>(
    private val onReleaseFailure: (Exception) -> Unit,
) : () -> Unit {
    private val policy = SavePolicy // Load the immutable table before accepting work.
    private var phase = 0
    private var prepared: C? = null
    private var failure: Exception? = null

    private fun step(event: Int): Int {
        val word = policy.buffered(phase, event)
        phase = word and 7
        return word ushr 3
    }

    @Synchronized fun begin(): Boolean = step(0) == ACCEPT
    @Synchronized fun offer(child: C?): Boolean {
        if (step(1) != ACCEPT) return false
        prepared = child
        return true
    }
    @Synchronized fun fail(error: Exception) {
        if (step(2) == ACCEPT) failure = error
    }
    @Synchronized fun claim(): C? = when (step(3)) {
        TAKE -> prepared
        THROW_FIRST -> throw checkNotNull(failure)
        INTERRUPTED -> throw InterruptedIOException("Buffered export preparation retired")
        else -> error("Invalid buffered claim")
    }
    @Synchronized fun retire(): C? {
        failure = null
        return if (step(4) == TAKE) detach() else null
    }

    // This is the close callback given to export. Cancellation may retire the
    // preparation at any time but only the worker receives this authority.
    override fun invoke() {
        val owned = synchronized(this) { if (step(5) == TAKE) detach() else null } ?: return
        runCleanupReportingException(owned::close, onReleaseFailure)
    }

    private fun detach(): C? = prepared.also { prepared = null }
}

internal fun <C : Closeable> createBufferedExportWork(
    started: AtomicBoolean,
    beforeAcquire: () -> Unit,
    acquire: () -> C?,
    releaseUnclaimed: (C) -> Unit,
    onReleaseFailure: (Exception) -> Unit,
    onEmpty: () -> Unit,
    onFailure: (Exception) -> Unit,
    export: (child: C, closeChildOnce: () -> Unit) -> Unit,
): BufferedExportWork {
    val handoff = BufferedHandoff<C>(onReleaseFailure)
    val ready = CountDownLatch(1)

    fun retire() {
        val unclaimed = handoff.retire()
        ready.countDown()
        // FutureTask.done can run on the UI/cancellation caller. Never close a lease monitor there.
        if (unclaimed != null) runCleanupReportingException({ releaseUnclaimed(unclaimed) }, onReleaseFailure)
    }

    fun failed(error: Exception) {
        handoff.fail(error)
        ready.countDown()
    }

    val task = object : FutureTask<Unit>(Callable {
        started.set(true)
        try {
            beforeAcquire()
            ready.await()
            val owned = handoff.claim()
            beforeAcquire()
            if (owned == null) onEmpty() else export(owned, handoff)
        } catch (error: Exception) {
            onFailure(error)
        } finally {
            retire()
            handoff()
            Thread.interrupted()
        }
        Unit
    }) {
        override fun done() = retire()
    }
    val preparation = Runnable {
        if (!handoff.begin()) return@Runnable
        try {
            beforeAcquire()
            val owned = acquire()
            val handedOff = handoff.offer(owned)
            // A cancelled waiter never abandons a lease acquired after its terminal callback.
            if (!handedOff && owned != null) runCleanupReportingException(owned::close, onReleaseFailure)
            ready.countDown()
        } catch (error: Exception) {
            failed(error)
        }
    }
    return BufferedExportWork(task, preparation, ::failed)
}

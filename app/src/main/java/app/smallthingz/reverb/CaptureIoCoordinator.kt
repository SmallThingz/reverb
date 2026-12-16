package app.smallthingz.reverb

import android.media.AudioRecord
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/** One service-lifetime command FIFO; input epochs may change while accepted commands retain ownership. */
internal class CaptureIoCoordinator(
    private val writer: Handler,
    private val onPacket: (Input, CapturePcmRing.Packet, ByteArray) -> Unit,
    private val onInputFailure: (Input, Throwable) -> Unit,
    private val onWriterFailure: (Throwable) -> Unit,
    private val onDispatchFailure: (Throwable) -> Unit,
    private val dispatchWriter: (Runnable) -> Boolean = writer::post,
) {
    class Storage(val budget: CapturePcmBudget) {
        val ring = CapturePcmRing(budget)
        val native = ByteBuffer.allocateDirect(budget.maxReadBytes).order(ByteOrder.nativeOrder())
    }
    /** Per-install admission/retirement monitor with no link back to PCM storage or threads. */
    class InputOwner internal constructor(val record: CaptureAudioInput)
    class Input internal constructor(
        val record: CaptureAudioInput,
        val releaseGeneration: Long,
        val continuityGeneration: Long,
        val storage: Storage,
        // The admission callback must reserve or stop this exact ring.
        internal val admit: (CapturePcmRing) -> CapturePcmRing.Lease?,
        internal val mayComplete: (CapturePcmRing.Lease) -> Boolean,
        internal val captureClockRequested: () -> Boolean,
    ) {
        internal val thread = HandlerThread("reverb-native-input", Process.THREAD_PRIORITY_AUDIO)
        internal lateinit var handler: Handler
        internal val owner = InputOwner(record)
        @Volatile internal var failure: Throwable? = null
        val processedFrames: Long get() = storage.ring.processedFrames()
        internal lateinit var read: Runnable
    }
    class StopFence(val input: Input, val onlyIfReading: Boolean) {
        var usesStopBoundary = false // Set during mailbox admission, read by its accepted callback.
            internal set
    }
    private class Boundary(var input: Input?, var fence: CapturePcmRing.Fence?, val allowTerminal: Boolean,
        val stopDrainOwner: Any? = null, val onFinished: (() -> Unit)? = null) {
        var healthy = true
    }
    private val commands = CaptureControlMailbox<Boundary>()
    @Volatile private var input: Input? = null
    private val writerExecutionLock = Any()
    private var executingBoundary: Boundary? = null

    fun install(
        record: CaptureAudioInput, releaseGeneration: Long, continuityGeneration: Long, storage: Storage,
        admit: (CapturePcmRing) -> CapturePcmRing.Lease?,
        mayComplete: (CapturePcmRing.Lease) -> Boolean,
        captureClockRequested: () -> Boolean,
    ): Input {
        check(Looper.myLooper() == writer.looper && input == null)
        val next = Input(record, releaseGeneration, continuityGeneration, storage, admit, mayComplete, captureClockRequested)
        next.read = Runnable { readOnce(next) }
        try {
            next.thread.start()
            next.handler = Handler(next.thread.looper)
            input = next
        } catch (error: Throwable) {
            next.thread.quitSafely()
            throw error // The caller still owns and releases the uninstalled native record.
        }
        return next
    }

    fun resumeInput() { input?.let(::kickReader) }
    /** Only the executing writer control may relax its own already-drained pause. */
    fun releaseExecutingControlPause() {
        check(Looper.myLooper() == writer.looper)
        val boundary = checkNotNull(executingBoundary)
        val current = boundary.input ?: return
        check(current === input)
        current.storage.ring.releaseFencePause(checkNotNull(boundary.fence))
        kickReader(current)
    }
    fun closeAdmission() { commands.closeAdmission() }

    fun afterDispatchFailure(work: () -> Unit) {
        check(commands.hasFailed())
        rejectionWorker.execute {
            settleDispatchFailure()
            synchronized(writerExecutionLock) { work() }
        }
    }

    fun postTerminalAfterDispatchFailure(work: () -> Unit): Boolean {
        if (!commands.claimTerminalAfterDispatchFailure()) return false
        afterDispatchFailure(work)
        return true
    }

    /** ACCEPTED transfers exactly one terminal callback; other outcomes transfer no ownership. */
    fun post(pauseInput: Boolean, allowTerminal: Boolean = false, emergency: Boolean = false,
        terminalClose: Boolean = false, stop: StopFence? = null,
        stopCommand: Boolean = false, stopDrainOwner: Any? = null,
        onFinished: (() -> Unit)? = null,
        deferPauseUntilPrefixDrained: Boolean = false,
        rejectIfDeferredPause: Boolean = false,
        rejected: () -> Unit, work: () -> Unit): CaptureControlMailbox.Admission {
        val admission = commands.offerControl(
            pauseInput, deferPauseUntilPrefixDrained, rejectIfDeferredPause, stop?.onlyIfReading,
            stopCommand, stopDrainOwner != null, emergency, terminalClose,
            boundary = { matching, stale ->
                val current = input
                val exact = stop != null && current === stop.input
                val mode = if (exact) matching else stale
                val owner = if (mode == 0) null else current
                val fence = owner?.storage?.ring?.let {
                    it.reserveCommandFence(mode) ?: return@offerControl null
                }
                if (exact) checkNotNull(stop).usesStopBoundary = !checkNotNull(fence).waitForNativeReturn
                Boundary(owner, fence, allowTerminal, stopDrainOwner, onFinished)
            }, work = work, rejected = rejected,
        )
        if (admission == CaptureControlMailbox.Admission.ACCEPTED) wakeWriter()
        return admission
    }

    /** Lifetime bookkeeping follows accepted controls, but owns no PCM prefix or pause. */
    fun postCompletion(rejected: () -> Unit, work: () -> Unit): CaptureControlMailbox.Admission {
        val admission = commands.offer(CaptureControlMailbox.Kind.NORMAL,
            boundary = { Boundary(null, null, allowTerminal = true) }, work = work, rejected = rejected)
        if (admission == CaptureControlMailbox.Admission.ACCEPTED) wakeWriter()
        return admission
    }

    /** Restart already sealed/released this input; retire its queued drain before arming another. */
    fun retireQueuedStopDrain(owner: Any): Boolean {
        check(Looper.myLooper() == writer.looper)
        val ticket = commands.claimWaiting(CaptureControlMailbox.Kind.STOP_DRAIN) { boundary ->
            boundary.stopDrainOwner === owner &&
                (boundary.fence?.let { boundary.input!!.storage.ring.prefixDrained(it) } != false)
        } ?: return false
        try { finishControl(ticket) } finally { wakeWriter() }
        return true
    }

    fun stopInput(preserveInFlight: Boolean, writerFailed: Boolean = false) {
        input?.let { current ->
            if (writerFailed) current.storage.ring.writerFailed() else current.storage.ring.stop(preserveInFlight)
            wakeWriter()
        }
    }

    fun inputIsReading(): Boolean = input?.storage?.ring?.isReading() == true
    fun currentInput(): Input? = input
    fun ownsInput(owner: InputOwner): Boolean = input?.owner === owner

    /** Only a drained/pause-fenced owner can release native input; main timeout keeps its explicit exception. */
    fun detach(record: CaptureAudioInput?): Boolean {
        val current = input ?: return true
        if (record != null && current.record !== record) return false
        synchronized(current.owner) {
            if (!current.storage.ring.retireInput(record != null)) return false
            input = null
            commands.retireWaitingBoundaries { boundary ->
                val token = boundary.fence
                if (boundary.input === current && token != null) {
                    boundary.healthy = current.storage.ring.retireFenceIfDrained(token)
                        ?: return@retireWaitingBoundaries
                    boundary.fence = null
                    boundary.input = null
                }
            }
        }
        current.storage.ring.stop(preserveInFlight = false)
        current.handler.removeCallbacks(current.read)
        current.thread.quitSafely()
        return true
    }

    /** Does not recycle native scratch; the admitted read still owns its acknowledgement. */
    fun revokeAfterForcedNativeRelease(record: CaptureAudioInput?) {
        input?.takeIf { it.record === record }?.storage?.ring?.revokeInput()
    }

    fun beginForcedStopRelease(current: Input): Boolean {
        if (input !== current || !current.storage.ring.beginForcedStopRelease()) return false
        revokeAfterForcedNativeRelease(current.record)
        return true
    }

    fun finishForcedStopRelease(current: Input) {
        current.storage.ring.finishForcedStopRelease()
        wakeWriter()
    }

    private fun kickReader(current: Input) {
        if (input !== current) return
        val ring = current.storage.ring
        // Evaluate mailbox state before acquiring the ring monitor.
        if (!ring.claimReadKick(commands.hasPending())) return
        if (!current.handler.post(current.read)) {
            ring.inputFailed()
            current.failure = IOException("Native input worker rejected capture read")
            wakeWriter()
        }
    }

    private tailrec fun readOnce(current: Input, remaining: Int = MAX_INLINE_READS) {
        val ring = current.storage.ring
        if (input !== current) return
        val lease = try { synchronized(current.owner) {
            if (input !== current) null else current.admit(ring)
        } } catch (error: Throwable) {
            ring.inputFailed(); current.failure = error; wakeWriter(); return
        }
        if (lease == null) {
            ring.exhaustionFailure()?.let { current.failure = it }
            wakeWriter()
            return // A fence completion, not a poll/spin, owns resumption.
        }
        val buffer = current.storage.native
        var grants = 0
        try {
            buffer.clear()
            val count = current.record.read(buffer, lease.requestedBytes, AudioRecord.READ_BLOCKING)
            val endedNanos = System.nanoTime()
            val endedMillis = System.currentTimeMillis()
            if (count < 0) throw NativeReadFailure(count, endedMillis)
            if (count > lease.requestedBytes || count % lease.identity.frameBytes != 0) {
                throw IOException("AudioRecord returned invalid frame geometry: $count")
            }
            val captureStart = if (count > 0 && current.captureClockRequested())
                current.record.lastReadStartedAtNanos(endedNanos) else null
            if (!current.mayComplete(lease)) ring.stop(preserveInFlight = false)
            grants = commands.withPump {
                ring.publish(it, lease, buffer, count, endedNanos, captureStart, endedMillis)
            }
        } catch (error: Throwable) {
            ring.inputFailed()
            current.failure = error
            // Every reserved lease reaches native-return acknowledgement, even malformed/error returns.
            if (ring.isReading()) {
                ring.complete(lease, buffer.apply { clear() }, 0, System.nanoTime(), null, System.currentTimeMillis())
            }
        }
        // A forced release may retire this input while native code is returning. Acknowledging
        // its lease is still required; waking the already-closed writer is not a new failure.
        val delay = if (grants != 0) {
            if (grants and CapturePcmRing.POST_WRITER != 0 && !dispatchClaimedWriter()) return
            if (grants and CapturePcmRing.POST_READER == 0 || input !== current) return
            ((grants and CapturePcmRing.INLINE_READER.inv()) ushr 13).toLong() // zero for PCM; native retry delay for empty reads
        } else {
            if (input !== current) return
            wakeWriter()
            ring.claimReadRetryMillis()
        }
        // The private reader has no other production messages. Only a
        // positive ACK with a full-read FIFO margin and no occupied control
        // ticket can reuse this callback. Keep the live admission checks,
        // and yield for delayed retries or after each bounded burst.
        if (grants and CapturePcmRing.INLINE_READER != 0 && remaining > 1) return readOnce(current, remaining - 1)
        if (delay >= 0 && !current.handler.postDelayed(current.read, delay)) {
            ring.inputFailed()
            current.failure = IOException("Native input reschedule rejected")
            wakeWriter()
        }
    }

    private val drain = Runnable { synchronized(writerExecutionLock) { drainOnce() } }

    private fun drainOnce() {
        check(Looper.myLooper() == writer.looper)
        val ready = input
        if (ready != null && ready.failure == null) {
            val packet = commands.withPump { ready.storage.ring.takeDispatched(it) }
            if (packet != null) return consumePacket(ready, packet, false)
        }
        if (!commands.enterWriter()) return
        input?.let { current ->
            val failure = current.failure
            if (failure != null && current.storage.ring.claimFailure()) {
                onInputFailure(current, failure)
            }
        }
        val control = commands.claim()
        val boundary = control?.boundary
        val prefix = boundary?.input?.storage?.ring
        if (control != null && boundary != null) {
            if (prefix == null || prefix.prepareFenceForExecution(checkNotNull(boundary.fence))) {
                if (commands.begin(control)) runControl(control)
                return
            }
            val blocked = checkNotNull(boundary.fence)
            val stop = commands.beginStopBeforeBlockedRead(control) { candidate ->
                val fence = candidate.fence
                candidate.input === boundary.input && fence != null && prefix.stopCanUnblockFence(fence, blocked)
            }
            if (stop != null) {
                runControl(stop)
                return
            }
        }
        val current = boundary?.input ?: input ?: return
        val ring = current.storage.ring
        val packet = ring.takeForWriter(boundary?.fence)
        if (packet != null) return consumePacket(current, packet, control != null)
        val failure = current.failure
        if (failure != null && ring.claimFailure()) onInputFailure(current, failure)
    }

    private fun consumePacket(current: Input, packet: CapturePcmRing.Packet, control: Boolean) {
        val ring = current.storage.ring
        val wake: Boolean
        var delivered = false
        try {
            onPacket(current, packet, ring.writerBytes(packet))
            delivered = true
        } catch (error: Throwable) {
            ring.writerFailed()
            onWriterFailure(error)
        } finally {
            wake = ring.completePacket(packet, delivered, control, current.failure != null)
        }
        if (wake) wakeWriter()
    }

    private fun runControl(control: CaptureControlMailbox.Ticket<Boundary>) {
        val boundary = control.boundary
        val ring = boundary.input?.storage?.ring
        executingBoundary = boundary
        var failure: Throwable? = null
        try {
            if (boundary.allowTerminal ||
                (ring?.fenceMayExecute(checkNotNull(boundary.fence)) ?: boundary.healthy)) {
                control.work()
            } else control.rejected()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            executingBoundary = null
            try { finishControl(control) } catch (error: Throwable) {
                val primary = failure
                if (primary == null) throw error
                if (primary !== error) primary.addSuppressed(error)
            } finally {
                if (control.kind == CaptureControlMailbox.Kind.TERMINAL) writer.looper.quitSafely()
                else { input?.let(::kickReader); wakeWriter() }
            }
        }
    }

    /** Settlement is outside mailbox/ring locks, after neither the ticket nor fence owns capacity. */
    private fun finishControl(control: CaptureControlMailbox.Ticket<Boundary>, dispatchSettled: Boolean = false) {
        val boundary = control.boundary
        boundary.fence?.let { checkNotNull(boundary.input).storage.ring.completeFence(it) }
        commands.finish(control)
        val finished = boundary.onFinished ?: return
        // A running callback survives failDispatch; its lifetime still belongs to the
        // failed-writer cleanup until that owner has actually finished releasing input.
        if (!dispatchSettled && commands.hasFailed()) afterDispatchFailure(finished) else finished()
    }

    private fun wakeWriter(): Boolean {
        when (commands.requestWriter()) {
            CaptureControlMailbox.Wake.FAILED -> return false
            CaptureControlMailbox.Wake.PENDING -> return true
            CaptureControlMailbox.Wake.POST -> return dispatchClaimedWriter()
        }
    }

    private fun dispatchClaimedWriter(): Boolean {
        if (dispatchWriter(drain)) return true
        input?.storage?.ring?.writerFailed()
        if (commands.failDispatch()) {
            writer.looper.quitSafely()
            // Never run service callbacks on the native reader or while holding mailbox/ring locks.
            rejectionWorker.execute { settleDispatchFailure() }
        }
        return false
    }

    private fun settleDispatchFailure() {
        var interrupted = false
        while (writer.looper.thread.isAlive) {
            try { writer.looper.thread.join() }
            catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
        // A rejected post can race the callback which is already appending. Its disk
        // ownership must end before off-thread terminal cleanup may touch the stores.
        synchronized(writerExecutionLock) {
            if (!commands.claimCleanup()) return
            var callbackError: Throwable? = null
            try { onDispatchFailure(IOException("Capture writer rejected admitted PCM/control")) }
            catch (error: Throwable) { callbackError = error }
            while (true) {
                val ticket = commands.claimRejection() ?: break
                try { ticket.rejected() }
                catch (error: Throwable) {
                    if (callbackError == null) callbackError = error else callbackError!!.addSuppressed(error)
                } finally {
                    try { finishControl(ticket, dispatchSettled = true) }
                    catch (error: Throwable) {
                        if (callbackError == null) callbackError = error else callbackError!!.addSuppressed(error)
                    }
                }
            }
            callbackError?.let { android.util.Log.e("CaptureIo", "Capture rejection callback failed", it) }
        }
    }

    companion object {
        private const val MAX_INLINE_READS = 4
        private val rejectionWorker = Executors.newSingleThreadExecutor { work ->
            Thread(work, "reverb-capture-rejection").apply { isDaemon = true }
        }
    }
}

internal class NativeReadFailure(val status: Int, val observedAtMillis: Long = System.currentTimeMillis()) : IOException("AudioRecord read failed: $status")

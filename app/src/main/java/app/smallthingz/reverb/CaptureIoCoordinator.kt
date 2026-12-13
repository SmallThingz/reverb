package app.smallthingz.reverb

import android.media.AudioRecord
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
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
    class Input internal constructor(
        val record: CaptureAudioInput,
        val releaseGeneration: Long,
        val continuityGeneration: Long,
        val storage: Storage,
        internal val admit: (CapturePcmRing) -> CapturePcmRing.Lease?,
        internal val mayComplete: (CapturePcmRing.Lease) -> Boolean,
        internal val captureClockRequested: () -> Boolean,
    ) {
        internal val thread = HandlerThread("reverb-native-input", Process.THREAD_PRIORITY_AUDIO)
        internal lateinit var handler: Handler
        internal val readPosted = AtomicBoolean()
        internal val retired = AtomicBoolean()
        internal val externallyReleased = AtomicBoolean()
        internal val lifecycleLock = Any()
        @Volatile internal var failure: Throwable? = null
        @Volatile var processedFrames: Long = 0L
            internal set
        internal var failureDelivered = false
        @Volatile internal var started = false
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
    private val writerPosted = AtomicBoolean()
    private val writerExecutionLock = Any()
    private val dispatchCleanupStarted = AtomicBoolean()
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
            next.retired.set(true)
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
        val specialOwners = (if (terminalClose) 1 else 0) + (if (emergency) 1 else 0) +
            (if (stopCommand) 1 else 0) + (if (stopDrainOwner != null) 1 else 0)
        require(specialOwners <= 1)
        require(!deferPauseUntilPrefixDrained || (pauseInput && stop == null && !terminalClose && !emergency))
        require(!rejectIfDeferredPause || (!pauseInput && stop == null && !terminalClose && !emergency))
        val kind = when {
            terminalClose -> CaptureControlMailbox.Kind.TERMINAL
            emergency -> CaptureControlMailbox.Kind.EMERGENCY
            stopCommand -> CaptureControlMailbox.Kind.STOP_COMMAND
            stopDrainOwner != null -> CaptureControlMailbox.Kind.STOP_DRAIN
            else -> CaptureControlMailbox.Kind.NORMAL
        }
        val admission = commands.offer(kind, boundary = {
            val current = input
            if (stop != null && !stop.onlyIfReading && current !== stop.input) {
                // The stale intent still settles in FIFO order, without owning replacement PCM.
                return@offer Boundary(null, null, allowTerminal, stopDrainOwner, onFinished)
            }
            val ring = current?.storage?.ring
            val fence = if (stop != null && current === stop.input && ring != null) {
                ring.reserveStopFence(stop.onlyIfReading).also { stop.usesStopBoundary = !it.waitForNativeReturn }
            } else if (rejectIfDeferredPause && ring != null) {
                ring.tryReserveOptionalFence() ?: return@offer null
            } else ring?.reserveFence(pauseInput, deferPauseUntilPrefixDrained = deferPauseUntilPrefixDrained)
            Boundary(current, fence, allowTerminal, stopDrainOwner, onFinished)
        }, work = work, rejected = rejected)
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

    fun inputIsReading(): Boolean = input?.storage?.ring?.status()?.reading == true
    fun currentInput(): Input? = input

    /** Only a drained/pause-fenced owner can release native input; main timeout keeps its explicit exception. */
    fun detach(record: CaptureAudioInput?): Boolean {
        val current = input ?: return true
        if (current.record !== record && !(record == null && current.externallyReleased.get())) return false
        synchronized(current.lifecycleLock) {
            check(current.externallyReleased.get() ||
                (!current.storage.ring.status().reading && current.storage.ring.status().occupiedPackets == 0)) {
                "Input release overtook accepted PCM/native return"
            }
            input = null
            current.retired.set(true)
            commands.retireWaitingBoundaries { boundary ->
                val token = boundary.fence
                if (boundary.input === current && token != null && current.storage.ring.prefixDrained(token)) {
                    boundary.healthy = current.storage.ring.fenceMayExecute(token)
                    current.storage.ring.completeFence(token)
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
        input?.takeIf { it.record === record }?.let {
            it.externallyReleased.set(true)
            it.storage.ring.stop(preserveInFlight = false)
        }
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
        if (current.retired.get() || input !== current) return
        // Commands accepted before a replacement input existed cannot name its ring. Run those
        // commands before admitting the first read in that new epoch.
        if (!current.started && commands.hasPending()) return
        current.started = true
        if (!current.storage.ring.canScheduleRead()) return
        if (!current.readPosted.compareAndSet(false, true)) return
        if (!current.handler.post(current.read)) {
            current.readPosted.set(false)
            current.storage.ring.inputFailed()
            current.failure = IOException("Native input worker rejected capture read")
            wakeWriter()
        }
    }

    private fun readOnce(current: Input) {
        current.readPosted.set(false)
        if (current.retired.get() || input !== current) return
        val ring = current.storage.ring
        val lease = try { synchronized(current.lifecycleLock) {
            if (current.retired.get() || input !== current) null else current.admit(ring)
        } } catch (error: Throwable) {
            ring.inputFailed(); current.failure = error; wakeWriter(); return
        }
        if (lease == null) {
            ring.exhaustionFailure()?.let { current.failure = it }
            wakeWriter()
            return // A fence completion, not a poll/spin, owns resumption.
        }
        val buffer = current.storage.native
        var delivered = 0
        try {
            buffer.clear()
            val count = current.record.read(buffer, lease.requestedBytes, AudioRecord.READ_BLOCKING)
            delivered = count
            val endedNanos = System.nanoTime()
            val endedMillis = System.currentTimeMillis()
            if (count < 0) throw NativeReadFailure(count, endedMillis)
            if (count > lease.requestedBytes || count % lease.identity.frameBytes != 0) {
                throw IOException("AudioRecord returned invalid frame geometry: $count")
            }
            val captureStart = if (count > 0 && current.captureClockRequested())
                current.record.lastReadStartedAtNanos(endedNanos) else null
            if (!current.mayComplete(lease)) ring.stop(preserveInFlight = false)
            ring.complete(lease, buffer, count, endedNanos, captureStart, endedMillis)
        } catch (error: Throwable) {
            ring.inputFailed()
            current.failure = error
            // Every reserved lease reaches native-return acknowledgement, even malformed/error returns.
            if (ring.status().reading) {
                ring.complete(lease, buffer.apply { clear() }, 0, System.nanoTime(), null, System.currentTimeMillis())
            }
        }
        // A forced release may retire this input while native code is returning. Acknowledging
        // its lease is still required; waking the already-closed writer is not a new failure.
        if (current.retired.get() || input !== current) return
        wakeWriter()
        if (ring.shouldRescheduleRead()) {
            // Zero reads use the same bounded retry delay as the existing recorder.
            if (current.readPosted.compareAndSet(false, true)) {
                if (!current.handler.postDelayed(current.read, if (delivered > 0) 0L else 20L)) {
                    current.readPosted.set(false)
                    ring.inputFailed(); current.failure = IOException("Native input reschedule rejected")
                    wakeWriter()
                }
            }
        }
    }

    private val drain = Runnable { synchronized(writerExecutionLock) { drainOnce() } }

    private fun drainOnce() {
        writerPosted.set(false)
        check(Looper.myLooper() == writer.looper)
        if (commands.hasFailed()) return
        input?.let { current ->
            val failure = current.failure
            if (failure != null && !current.failureDelivered && current.storage.ring.isDrained()) {
                current.failureDelivered = true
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
        val packet = ring.takeForWriter(boundary?.fence?.afterSequence ?: Long.MAX_VALUE)
        if (packet != null) {
            try {
                onPacket(current, packet, ring.writerBytes(packet))
                current.processedFrames += packet.byteCount / packet.lease.identity.frameBytes
            } catch (error: Throwable) {
                ring.writerFailed()
                onWriterFailure(error)
            } finally { ring.completePacket(packet) }
            // A packet frees capacity, not an admission pause. Full rings fail rather than park.
            // Native completion owns its next read (including the empty-read delay),
            // and controls resume paused input. Do not race readPosted before reserve.
            // Newly admitted commands and native completions post their own wakeups.
            // This packet can also unblock a claimed fence or the final failure delivery.
            if (control != null || ring.hasQueuedPackets() ||
                (current.failure != null && !current.failureDelivered)
            ) {
                wakeWriter()
            }
        } else {
            val failure = current.failure
            if (failure != null && !current.failureDelivered && ring.isDrained()) {
                current.failureDelivered = true
                onInputFailure(current, failure)
            }
        }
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
        if (commands.hasFailed()) return false
        if (!writerPosted.compareAndSet(false, true)) return true
        if (dispatchWriter(drain)) return true
        writerPosted.set(false)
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
            if (!dispatchCleanupStarted.compareAndSet(false, true)) return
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
        private val rejectionWorker = Executors.newSingleThreadExecutor { work ->
            Thread(work, "reverb-capture-rejection").apply { isDaemon = true }
        }
    }
}

internal class NativeReadFailure(val status: Int, val observedAtMillis: Long = System.currentTimeMillis()) : IOException("AudioRecord read failed: $status")

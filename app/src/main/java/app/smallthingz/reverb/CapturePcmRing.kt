package app.smallthingz.reverb

import java.io.IOException
import java.nio.ByteBuffer

/** Fixed allocations for the supported format range and unchanged 8/40/1000 ms read cadence. */
internal data class CapturePcmBudget(
    val frameBytes: Int,
    val maxReadBytes: Int,
    val ringBytes: Int,
    val packetCount: Int,
) {
    val totalPcmBytes: Long = ringBytes.toLong() + maxReadBytes.toLong() * 2
    init {
        require(frameBytes in 1..8 && maxReadBytes in 1..786_432 && maxReadBytes % frameBytes == 0)
        require(ringBytes > 0 && ringBytes.toLong() >= maxReadBytes.toLong() * 2 && ringBytes % frameBytes == 0)
        require(packetCount in 2..514 && totalPcmBytes <= 4_608_000L)
    }
    companion object {
        fun forFormat(rate: Int, channels: Int, bytesPerSample: Int): CapturePcmBudget {
            require(rate in 7_350..96_000 && channels in 1..2 && bytesPerSample in listOf(1, 2, 4))
            val frameBytes = channels * bytesPerSample
            val maxReadFrames = minOf(rate, (768 * 1024) / frameBytes)
            val shortestReadFrames = maxOf(1, rate * 8 / 1000)
            val ringFrames = Math.addExact(Math.multiplyExact(rate, 2), Math.multiplyExact(maxReadFrames, 2))
            val packetCount = (ringFrames + shortestReadFrames - 1) / shortestReadFrames + 2
            return CapturePcmBudget(frameBytes, maxReadFrames * frameBytes, ringFrames * frameBytes, packetCount)
        }
    }
}

/** Variable-sized FIFO reservations avoid charging an entire background batch for an 8 ms read. */
internal class CapturePcmRing(val budget: CapturePcmBudget) {
    companion object {
        // At the reader's normal 20 ms empty-read retry cadence this allows about five seconds.
        const val MAX_CONSECUTIVE_EMPTY_READS = 250
    }
    enum class Terminal { EXHAUSTED, STOP, TEARDOWN, WRITER_FAILURE, INPUT_FAILURE }
    class Lease internal constructor(
        internal val owner: CapturePcmRing, internal val start: Long,
        val sequence: Long, val identity: CaptureReadIdentity, val requestedBytes: Int,
    )
    class Packet internal constructor(
        val lease: Lease, val byteCount: Int, val endedAtNanos: Long,
        val captureStartedAtNanos: Long?, val endedAtMillis: Long,
    )
    class Fence internal constructor(
        internal val owner: CapturePcmRing, afterSequence: Long, val pauseAdmission: Boolean,
        internal val waitForNativeReturn: Boolean, deferPause: Boolean,
    ) {
        @Volatile var afterSequence = afterSequence
            internal set
        internal var completed = false
        internal var admissionPaused = pauseAdmission && !deferPause
    }
    data class Status(val terminal: Terminal?, val occupiedBytes: Int, val highWaterBytes: Int,
        val occupiedPackets: Int, val highWaterPackets: Int, val reading: Boolean, val fence: Boolean)

    private val bytes = ByteArray(budget.ringBytes)
    private val writerScratch = ByteArray(budget.maxReadBytes)
    val writerScratchBytes: Int get() = writerScratch.size
    private val events = arrayOfNulls<Packet>(budget.packetCount)
    private var eventHead = 0
    private var eventCount = 0
    private var tail = 0L
    private var sequence = 0L
    private var reading: Lease? = null
    private var consecutiveEmptyReads = 0
    private var writing: Packet? = null
    private var headInScratch = false
    private var writerTransferred = false
    private var fenceCount = 0
    private var pausedFences = 0
    private var deferredPause: Fence? = null
    private var terminal: Terminal? = null
    private var forcedStopReleasePending = false
    private var exhaustion: IOException? = null
    private var highWaterBytes = 0
    private var highWaterPackets = 0

    @Synchronized fun reserve(identity: CaptureReadIdentity, requestedBytes: Int): Lease? {
        if (terminal != null || pausedFences != 0) return null
        check(reading == null)
        require(identity.frameBytes == budget.frameBytes && requestedBytes in 1..budget.maxReadBytes &&
            requestedBytes % budget.frameBytes == 0)
        val occupied = ringBytesInUse()
        val packets = eventCount + if (writing != null && !writerTransferred) 1 else 0
        val readBytes = minOf(requestedBytes, bytes.size - occupied)
        if (packets == events.size || readBytes == 0) {
            exhaustion = IOException("Capture PCM backlog exhausted: $occupied/${bytes.size} ring bytes, " +
                "$packets/${events.size} packet slots, $requestedBytes bytes requested")
            terminal = Terminal.EXHAUSTED
            return null
        }
        if (packets == 0) tail = 0
        check(sequence < Long.MAX_VALUE && tail <= Long.MAX_VALUE - readBytes)
        val lease = Lease(this, tail, ++sequence, identity, readBytes)
        tail += readBytes
        reading = lease
        highWaterBytes = maxOf(highWaterBytes, outstandingBytes())
        highWaterPackets = maxOf(highWaterPackets, outstandingPackets())
        return lease
    }

    /** Caller acknowledges native return even on error; rejected bytes are never copied into live PCM. */
    @Synchronized fun complete(
        lease: Lease, source: ByteBuffer, count: Int, endedAtNanos: Long,
        captureStartedAtNanos: Long?, endedAtMillis: Long,
    ): Boolean {
        require(lease.owner === this && reading === lease)
        require(count in 0..lease.requestedBytes && count % budget.frameBytes == 0)
        require(source.limit() >= count)
        if (count > 0) consecutiveEmptyReads = 0
        else if (terminal == null && ++consecutiveEmptyReads == MAX_CONSECUTIVE_EMPTY_READS) {
            terminal = Terminal.INPUT_FAILURE
            // The native reader publishes the failure before acknowledging this final lease.
            throw IOException("AudioRecord returned zero bytes on $consecutiveEmptyReads consecutive blocking reads")
        }
        val keep = count > 0 && terminal != Terminal.STOP && terminal != Terminal.WRITER_FAILURE && terminal != Terminal.INPUT_FAILURE
        val used = if (keep) count else 0
        check(tail == lease.start + lease.requestedBytes)
        tail = lease.start + used
        reading = null
        if (keep) {
            // An empty FIFO and no active sink give this packet exclusive scratch access.
            // Still charge the full ring reservation until transfer: admission, sequence
            // fences and exhaustion must not depend on when the writer gets scheduled.
            source.position(0)
            if (writing == null && eventCount == 0) {
                source.get(writerScratch, 0, count)
                headInScratch = true
            } else {
                val offset = (lease.start % bytes.size).toInt()
                val first = minOf(count, bytes.size - offset)
                source.get(bytes, offset, first)
                if (first < count) source.get(bytes, 0, count - first)
            }
            enqueue(Packet(lease, count, endedAtNanos, captureStartedAtNanos, endedAtMillis))
        }
        return keep
    }

    /** Only the intent phase of an exact Stop can exclude an outstanding native reservation. */
    @Synchronized fun reserveFence(
        pauseAdmission: Boolean, waitForNativeReturn: Boolean = true,
        deferPauseUntilPrefixDrained: Boolean = false,
    ): Fence {
        check(fenceCount < CaptureControlMailbox.MAX_CAPACITY)
        check(waitForNativeReturn || pauseAdmission)
        require(!deferPauseUntilPrefixDrained || (pauseAdmission && waitForNativeReturn))
        // A later control freezes the preceding deferred cutover BEFORE taking its own
        // prefix. Otherwise that cutover could expand past this control's PCM boundary.
        activateDeferredPause()
        fenceCount++
        val token = Fence(this, sequence, pauseAdmission, waitForNativeReturn, deferPauseUntilPrefixDrained)
        if (deferPauseUntilPrefixDrained) deferredPause = token
        else if (pauseAdmission) pausedFences++
        return token
    }

    /** Optional observations cannot freeze a pending cutover. Check and reserve under the same ring lock. */
    @Synchronized fun tryReserveOptionalFence(): Fence? {
        if (deferredPause != null) return null
        return reserveFence(pauseAdmission = false)
    }

    /** The head keeps its ticket while any reads admitted during its older prefix drain settle. */
    @Synchronized fun prepareFenceForExecution(token: Fence): Boolean {
        if (!prefixDrained(token)) return false
        if (deferredPause === token) activateDeferredPause()
        return prefixDrained(token)
    }

    private fun activateDeferredPause() {
        val token = deferredPause ?: return
        deferredPause = null // Activation is once-only, even after the executing owner releases its pause.
        token.afterSequence = sequence
        token.admissionPaused = true
        pausedFences++
    }
    @Synchronized fun reserveStopFence(onlyIfReading: Boolean): Fence =
        reserveFence(pauseAdmission = true, waitForNativeReturn = onlyIfReading && reading == null)

    @Synchronized fun prefixDrained(token: Fence): Boolean {
        require(token.owner === this && !token.completed)
        if (token.waitForNativeReturn && forcedStopReleasePending) return false
        val oldest = writing?.lease ?: events[eventHead]?.lease
            ?: reading?.takeIf { token.waitForNativeReturn } ?: return true
        return oldest.sequence > token.afterSequence
    }
    @Synchronized fun stopCanUnblockFence(stop: Fence, blocked: Fence): Boolean {
        val nativeRead = reading ?: return false
        return !stop.waitForNativeReturn && blocked.waitForNativeReturn &&
            nativeRead.sequence <= blocked.afterSequence && prefixDrained(stop)
    }

    /** Win native cleanup while the read still holds the full fence. */
    @Synchronized fun beginForcedStopRelease(): Boolean {
        if (reading == null || forcedStopReleasePending) return false
        forcedStopReleasePending = true
        return true
    }

    @Synchronized fun finishForcedStopRelease() {
        check(forcedStopReleasePending)
        forcedStopReleasePending = false
    }
    @Synchronized fun poll(throughSequence: Long = Long.MAX_VALUE): Packet? {
        check(writing == null)
        if (eventCount == 0) return null
        val packet = checkNotNull(events[eventHead])
        if (packet.lease.sequence > throughSequence) return null
        events[eventHead] = null; eventHead = (eventHead + 1) % events.size; eventCount--
        writing = packet
        return packet
    }
    /** Borrow the first byteCount bytes until completePacket, even if the sink throws. */
    @Synchronized fun transferToWriter(packet: Packet): ByteArray {
        require(writing === packet)
        check(!writerTransferred)
        if (!headInScratch) {
            val offset = (packet.lease.start % bytes.size).toInt()
            val first = minOf(packet.byteCount, bytes.size - offset)
            bytes.copyInto(writerScratch, 0, offset, offset + first)
            if (first < packet.byteCount) bytes.copyInto(writerScratch, first, 0, packet.byteCount - first)
        }
        writerTransferred = true
        return writerScratch
    }
    @Synchronized fun completePacket(packet: Packet) {
        require(writing === packet)
        writing = null
        headInScratch = false
        writerTransferred = false
    }
    @Synchronized fun fenceMayExecute(token: Fence): Boolean {
        require(token.owner === this && !token.completed)
        check(prefixDrained(token))
        return terminal == null
    }
    @Synchronized fun completeFence(token: Fence) {
        require(token.owner === this && !token.completed)
        token.completed = true
        if (deferredPause === token) deferredPause = null
        fenceCount--
        if (token.admissionPaused) pausedFences--
        check(fenceCount >= 0 && pausedFences >= 0)
    }
    /** Keep the control's FIFO ownership while releasing only its native-admission pause. */
    @Synchronized fun releaseFencePause(token: Fence) {
        require(token.owner === this && !token.completed)
        check(prefixDrained(token) && deferredPause !== token)
        if (token.admissionPaused) {
            token.admissionPaused = false
            pausedFences--
        }
        check(pausedFences >= 0)
    }
    @Synchronized fun stop(preserveInFlight: Boolean) {
        if (terminal == null || (terminal == Terminal.TEARDOWN && !preserveInFlight)) {
            terminal = if (preserveInFlight) Terminal.TEARDOWN else Terminal.STOP
        }
    }
    @Synchronized fun inputFailed() { if (terminal != Terminal.WRITER_FAILURE) terminal = Terminal.INPUT_FAILURE }
    @Synchronized fun writerFailed() {
        terminal = Terminal.WRITER_FAILURE
        events.fill(null); eventHead = 0; eventCount = 0
    }
    private fun outstandingPackets() = eventCount + (if (reading != null) 1 else 0) + (if (writing != null) 1 else 0)
    // Physical ownership follows capture order. A transferred packet still owns its fence in writer scratch.
    private fun ringBytesInUse(): Int {
        val writerLease = if (writerTransferred) null else writing?.lease
        val oldest = writerLease ?: events[eventHead]?.lease ?: reading ?: return 0
        return (tail - oldest.start).toInt()
    }
    private fun outstandingBytes() = ringBytesInUse() + if (writerTransferred) checkNotNull(writing).byteCount else 0
    @Synchronized fun status() = Status(terminal, outstandingBytes(), highWaterBytes,
        outstandingPackets(), highWaterPackets, reading != null, fenceCount != 0)
    @Synchronized fun exhaustionFailure() = if (terminal == Terminal.EXHAUSTED) exhaustion else null
    // Native completion or the last pause release owns resumption. Capacity remains an
    // admission check so a full ring still reports exhaustion instead of silently parking.
    @Synchronized fun canScheduleRead(): Boolean = terminal == null && pausedFences == 0 && reading == null
    @Synchronized fun shouldRescheduleRead(): Boolean {
        if (terminal != null) return false
        check(reading == null) { "Native acknowledgement left its lease owned" }
        return pausedFences == 0
    }
    @Synchronized fun hasQueuedPackets(): Boolean = eventCount != 0
    @Synchronized fun isDrained() = reading == null && writing == null && eventCount == 0 && !forcedStopReleasePending
    private fun enqueue(event: Packet) {
        check(eventCount < events.size)
        events[(eventHead + eventCount) % events.size] = event; eventCount++
    }
}

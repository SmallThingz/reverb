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
    private external fun nativeTotal(frame: Int, max: Int, capacity: Int, slots: Int): Long
    val totalPcmBytes = nativeTotal(frameBytes, maxReadBytes, ringBytes, packetCount).also { require(it > 0) }

    companion object {
        init { System.loadLibrary("reverb_file_move") }
        @JvmStatic private external fun nativeFormat(rate: Int, channels: Int, width: Int): IntArray?

        fun forFormat(rate: Int, channels: Int, bytesPerSample: Int): CapturePcmBudget {
            val values = requireNotNull(nativeFormat(rate, channels, bytesPerSample))
            return CapturePcmBudget(values[0], values[1], values[2], values[3])
        }
    }
}

/**
 * The monitor serializes the Rust FIFO, its VM references and PCM moves together.
 * It is never held across AudioRecord, a writer callback or an Android transition.
 */
internal class CapturePcmRing(val budget: CapturePcmBudget) {
    companion object {
        const val MAX_CONSECUTIVE_EMPTY_READS = 250
        // Same wire operations as native/capture/ring.rs.
        private const val STATUS = 0
        private const val RESERVE = 1
        private const val ACK = 2
        private const val POLL = 3
        private const val TRANSFER = 4
        private const val FENCE = 6
        private const val OPTIONAL = 7
        private const val STOP_FENCE = 8
        private const val PREFIX = 9
        private const val PREPARE = 10
        private const val MAY_EXECUTE = 11
        private const val RELEASE_PAUSE = 12
        private const val UNBLOCKS = 14
        private const val AFTER = 15
        private const val BEGIN_RELEASE = 16
        private const val END_RELEASE = 17
        private const val STOP = 18
        private const val INPUT_FAILED = 19
        private const val WRITER_FAILED = 20
        private const val TAKE = 21
        private const val KICK_READ = 22
        private const val RETRY_READ = 24
        private const val REVOKE = 25
        private const val RETIRE = 26
        private const val CLAIM_FAILURE = 27
        private const val READ_POSTED = 28
        private const val PROCESSED_FRAMES = 29
        private const val SETTLE_FENCE = 30
        private const val TAKE_FENCED = 31
        private const val SETTLE_PACKET = 32
        private const val COMMAND_FENCE = 33
        private const val LIVE = 36 // JNI combines visual and foreground bits with RESERVE.

        // Packed nativePump result; zero never owns a packet.
        private const val SLOT_MASK = 1023
        private const val SCATTER = 1024
        const val POST_WRITER = 2048
        const val POST_READER = 4096
        private const val INLINE_ACK_BIT = 1L shl 62
        const val INLINE_READER = 1 shl 30

        init { System.loadLibrary("reverb_file_move") }
    }
    enum class Terminal { EXHAUSTED, STOP, TEARDOWN, WRITER_FAILURE, INPUT_FAILURE }

    // A lease is published to the writer once, only after ACK. Do not allocate a
    // second packet for each 8 ms foreground read or retain mutable reader state.
    sealed class Lease(val sequence: Long, val requestedBytes: Int) : Packet() {
        abstract val identity: CaptureReadIdentity
        override val lease: Lease get() = this
    }

    private class BoundLease(sequence: Long, requested: Int, override val identity: CaptureReadIdentity) :
        Lease(sequence, requested)

    // No pooled mutable stamp: boot confirmation can outlive writer settlement.
    private class LiveLease(
        sequence: Long, requested: Int, stamp: CaptureReadStamp,
        override val startedAtNanos: Long, override val visualizationEpoch: Long?,
    ) : Lease(sequence, requested), CaptureReadIdentity, CaptureReadSource by stamp {
        override val identity: CaptureReadIdentity get() = this
    }

    sealed class Packet {
        abstract val lease: Lease
        var byteCount: Int = 0
            private set
        var endedAtNanos: Long = 0
            private set
        var captureStartedAtNanos: Long? = null
            private set
        var endedAtMillis: Long = 0
            private set

        internal fun publish(count: Int, end: Long, start: Long?, millis: Long) {
            byteCount = count
            endedAtNanos = end
            captureStartedAtNanos = start
            endedAtMillis = millis
        }
    }
    class Fence internal constructor(
        internal val owner: CapturePcmRing, internal val id: Long,
        internal val waitForNativeReturn: Boolean,
    ) {
        internal var completedAfter = -1L
        val afterSequence: Long get() = owner.after(this)
    }
    data class Status(val terminal: Terminal?, val occupiedBytes: Int, val highWaterBytes: Int,
        val occupiedPackets: Int, val highWaterPackets: Int, val reading: Boolean, val fence: Boolean)

    private external fun nativeBytes(): Int
    private external fun nativeInit(storage: ByteBuffer, frame: Int, max: Int, capacity: Int, slots: Int): Int
    private external fun nativeStep(storage: ByteBuffer, op: Int, a: Long, b: Long): Long

    private external fun nativePump(storage: ByteBuffer, commands: ByteBuffer, op: Int, a: Long, b: Long): Long

    // One allocation per input epoch, not a native handle. A late callback keeps
    // this owner live; retiring an input cannot free or repurpose the storage.
    private val state = ByteBuffer.allocateDirect(nativeBytes()).order(java.nio.ByteOrder.nativeOrder())
    private val base = nativeInit(state, budget.frameBytes, budget.maxReadBytes, budget.ringBytes, budget.packetCount)
        .also { check(it >= 0) }
    private val pages = word(1).toInt().let { size -> Array(budget.ringBytes / size) { ByteArray(size) } }
    private var writerScratch = ByteArray(budget.maxReadBytes)
    val writerScratchBytes: Int get() = writerScratch.size
    private val events = arrayOfNulls<Packet>(budget.packetCount)
    private var reading: Lease? = null
    private var writing: Packet? = null
    private var exhaustion: IOException? = null

    private fun word(index: Int) = state.getLong(base + index * 8)
    private fun step(op: Int, a: Long = 0, b: Long = 0) = nativeStep(state, op, a, b)
    private fun flag(index: Int) = word(index) != 0L
    private fun terminal() = Terminal.entries.getOrNull(word(3).toInt() - 1)

    @Synchronized fun reserve(identity: CaptureReadIdentity, requestedBytes: Int): Lease? {
        val sequence = reserveSequence(requestedBytes, identity.frameBytes)
        if (sequence == 0L) return null
        return BoundLease(sequence, word(1).toInt(), identity).also { reading = it }
    }

    @Synchronized fun reserveLive(
        foreground: Boolean, stamp: CaptureReadStamp, startedAtNanos: Long, visualizationEpoch: Long?,
    ): Lease? {
        val op = LIVE or (if (visualizationEpoch != null) 1 else 0) or (if (foreground) 2 else 0)
        val sequence = reserveSequence(stamp.sampleRate, stamp.frameBytes, op)
        if (sequence == 0L) return null
        return LiveLease(sequence, word(1).toInt(), stamp, startedAtNanos, visualizationEpoch).also { reading = it }
    }

    private fun reserveSequence(sizeOrRate: Int, frameBytes: Int, op: Int = RESERVE): Long {
        val sequence = step(op, sizeOrRate.toLong(), frameBytes.toLong())
        if (sequence > 0) return sequence
        val requestedBytes = if (op == RESERVE) sizeOrRate else word(4).toInt()
        if (sequence < 0) {
            check(reading == null)
            require(frameBytes == budget.frameBytes && requestedBytes in 1..budget.maxReadBytes &&
                requestedBytes % budget.frameBytes == 0)
            error("Capture sequence or byte position overflow")
        }
        if (exhaustion == null && terminal() == Terminal.EXHAUSTED) {
            exhaustion = IOException("Capture PCM backlog exhausted: ${word(1)}/${budget.ringBytes} ring bytes, " +
                "${word(2)}/${events.size} packet slots, $requestedBytes bytes requested")
        }
        return sequence
    }

    fun complete(
        lease: Lease, source: ByteBuffer, count: Int, endedAtNanos: Long,
        captureStartedAtNanos: Long?, endedAtMillis: Long,
    ) = publish(null, lease, source, count, endedAtNanos, captureStartedAtNanos, endedAtMillis) > 0

    @Synchronized fun publish(
        commands: ByteBuffer?, lease: Lease, source: ByteBuffer, count: Int, endedAtNanos: Long,
        captureStartedAtNanos: Long?, endedAtMillis: Long,
    ): Int {
        require(reading === lease && source.limit() >= count)
        val result = if (commands == null) step(ACK, lease.sequence, count.toLong())
            else nativePump(state, commands, ACK, lease.sequence, count.toLong())
        if (result == -2L) {
            // The final lease stays live until the input owner has published the error.
            throw IOException("AudioRecord returned zero bytes on $MAX_CONSECUTIVE_EMPTY_READS consecutive blocking reads")
        }
        require(result >= 0)
        reading = null
        // A zero-byte ACK can grant just a delayed reader retry, never a PCM slot.
        if (result == 0L || count == 0) return result.toInt()
        val plan = result.toInt() and 8191
        source.position(0)
        if (plan and SCATTER == 0) {
            source.get(writerScratch, 0, count)
        } else {
            // Rust transfer_plan: whole page 0..3 or up to two byte ranges.
            val move = (result and INLINE_ACK_BIT.inv()) ushr 13
            val page = pages[move.toInt() and 3]
            if (move < 4L) {
                source.get(page, 0, count)
            } else {
                val first = (move ushr 28).toInt()
                val offset = (move.toInt() ushr 4) and 0xffffff
                source.get(page, offset, first)
                if (first < count) source.get(pages[(move.toInt() ushr 2) and 3], 0, count - first)
            }
        }
        lease.publish(count, endedAtNanos, captureStartedAtNanos, endedAtMillis)
        events[(plan and SLOT_MASK) - 1] = lease
        return if (result and INLINE_ACK_BIT != 0L) plan or INLINE_READER else plan
    }

    @Synchronized fun reserveCommandFence(mode: Int): Fence? {
        val id = step(COMMAND_FENCE, mode.toLong())
        check(id >= 0)
        return if (id == 0L) null else Fence(this, id, flag(2))
    }

    @Synchronized fun reserveFence(
        pauseAdmission: Boolean, waitForNativeReturn: Boolean = true,
        deferPauseUntilPrefixDrained: Boolean = false,
    ): Fence {
        check(waitForNativeReturn || pauseAdmission)
        require(!deferPauseUntilPrefixDrained || (pauseAdmission && waitForNativeReturn))
        val flags = (if (pauseAdmission) 1L else 0L) or (if (waitForNativeReturn) 2L else 0L) or
            (if (deferPauseUntilPrefixDrained) 4L else 0L)
        return Fence(this, step(FENCE, flags).also { check(it > 0) }, waitForNativeReturn)
    }
    @Synchronized fun tryReserveOptionalFence(): Fence? {
        val id = step(OPTIONAL)
        check(id >= 0)
        return if (id == 0L) null else Fence(this, id, true)
    }
    @Synchronized fun reserveStopFence(onlyIfReading: Boolean): Fence {
        val id = step(STOP_FENCE, if (onlyIfReading) 1 else 0)
        check(id > 0)
        return Fence(this, id, onlyIfReading && reading == null)
    }

    private fun control(op: Int, token: Fence, other: Long = 0L): Long {
        require(token.owner === this && token.completedAfter < 0)
        return step(op, token.id, other).also { check(it >= 0) }
    }
    @Synchronized private fun after(token: Fence) =
        if (token.completedAfter >= 0) token.completedAfter else control(AFTER, token)
    @Synchronized fun prefixDrained(token: Fence) = control(PREFIX, token) != 0L
    @Synchronized fun prepareFenceForExecution(token: Fence) = control(PREPARE, token) != 0L
    @Synchronized fun fenceMayExecute(token: Fence) = control(MAY_EXECUTE, token) != 0L
    @Synchronized fun stopCanUnblockFence(stop: Fence, blocked: Fence): Boolean {
        require(blocked.owner === this && blocked.completedAfter < 0)
        return control(UNBLOCKS, stop, blocked.id) != 0L
    }
    private fun settleFence(token: Fence, requirePrefix: Boolean): Boolean? {
        val health = control(SETTLE_FENCE, token, if (requirePrefix) 1 else 0)
        if (health == 0L) return null
        token.completedAfter = word(1)
        return health == 1L
    }
    @Synchronized fun retireFenceIfDrained(token: Fence) = settleFence(token, true)
    @Synchronized fun completeFence(token: Fence) { settleFence(token, false) }
    @Synchronized fun releaseFencePause(token: Fence) { control(RELEASE_PAUSE, token) }
    @Synchronized fun beginForcedStopRelease() = step(BEGIN_RELEASE) == 1L
    @Synchronized fun finishForcedStopRelease() { check(step(END_RELEASE) == 1L) }

    @Synchronized fun takeDispatched(commands: ByteBuffer): Packet? =
        claim(nativePump(state, commands, TAKE, Long.MAX_VALUE, 0))

    private fun claim(plan: Long): Packet? {
        check(plan >= 0)
        if (plan == 0L) return null
        val sequence = plan ushr 11
        val index = (plan.toInt() and SLOT_MASK) - 1
        val packet = checkNotNull(events[index])
        check(packet.lease.sequence == if (sequence == 0L) word(0) else sequence)
        events[index] = null
        writing = packet
        if (plan.toInt() and SCATTER != 0) copyToScratch(packet, word(1))
        return packet
    }

    private fun copyToScratch(packet: Packet, move: Long) {
        val index = move.toInt() and 3
        val page = pages[index]
        if (move < 4L) {
            pages[index] = writerScratch
            writerScratch = page
            return
        }
        val offset = (move.toInt() ushr 4) and 0xffffff
        val first = (move ushr 28).toInt()
        System.arraycopy(page, offset, writerScratch, 0, first)
        if (first < packet.byteCount) {
            System.arraycopy(pages[(move.toInt() ushr 2) and 3], 0, writerScratch, first, packet.byteCount - first)
        }
    }

    @Synchronized fun takeForWriter(throughSequence: Long): Packet? =
        claim(step(TAKE, throughSequence))

    @Synchronized fun takeForWriter(fence: Fence?): Packet? {
        if (fence != null) require(fence.owner === this && fence.completedAfter < 0)
        return claim(step(if (fence == null) TAKE else TAKE_FENCED, fence?.id ?: Long.MAX_VALUE))
    }

    fun writerBytes(packet: Packet): ByteArray {
        check(packet === writing)
        return writerScratch
    }
    @Synchronized fun poll(throughSequence: Long = Long.MAX_VALUE): Packet? = claim(step(POLL, throughSequence))
    @Synchronized fun transferToWriter(packet: Packet): ByteArray {
        require(writing === packet)
        val grant = step(TRANSFER, packet.lease.sequence)
        check(grant > 0)
        if (grant != 1L) copyToScratch(packet, grant - 2)
        return writerScratch
    }
    @Synchronized fun completePacket(
        packet: Packet, delivered: Boolean = false, control: Boolean = false, failure: Boolean = false,
    ): Boolean {
        require(writing === packet)
        val flags = (if (delivered) 1L else 0L) or (if (control) 2L else 0L) or (if (failure) 4L else 0L)
        val result = step(SETTLE_PACKET, packet.lease.sequence, flags)
        check(result > 0)
        writing = null
        return result == 2L
    }

    @Synchronized fun stop(preserveInFlight: Boolean) { check(step(STOP, if (preserveInFlight) 1 else 0) == 1L) }
    @Synchronized fun inputFailed() { check(step(INPUT_FAILED) == 1L) }
    @Synchronized fun writerFailed() {
        check(step(WRITER_FAILED) == 1L)
        events.fill(null)
    }
    @Synchronized fun isReading() = reading != null
    @Synchronized fun status(): Status {
        check(step(STATUS) == 1L)
        return Status(terminal(), word(4).toInt(), word(5).toInt(),
            word(6).toInt(), word(7).toInt(), flag(8), flag(9))
    }
    @Synchronized fun exhaustionFailure() = if (terminal() == Terminal.EXHAUSTED) exhaustion else null
    @Synchronized fun canScheduleRead(): Boolean = flag(10)
    @Synchronized fun claimReadKick(pending: Boolean): Boolean = step(KICK_READ, if (pending) 1 else 0) == 1L
    @Synchronized fun claimReadRetryMillis(): Long {
        val result = step(RETRY_READ)
        check(result >= 0) { "Native acknowledgement left its lease owned" }
        return result - 1 // -1: no post; otherwise a delay in milliseconds.
    }
    @Synchronized fun revokeInput() { check(step(REVOKE) == 1L) }
    @Synchronized fun retireInput(matchingRecord: Boolean): Boolean {
        val result = step(RETIRE, if (matchingRecord) 1 else 0)
        check(result >= 0) { "Input release overtook accepted PCM/native return" }
        return result == 1L
    }
    @Synchronized fun claimFailure() = step(CLAIM_FAILURE) == 1L
    @Synchronized fun readPosted() = step(READ_POSTED) == 1L
    @Synchronized fun processedFrames() = step(PROCESSED_FRAMES)
    @Synchronized fun hasQueuedPackets() = flag(12)
    @Synchronized fun isDrained() = flag(11)
}

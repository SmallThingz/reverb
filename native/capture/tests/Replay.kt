package app.smallthingz.reverb

import java.io.IOException
import java.nio.ByteBuffer

private object Probe {
    external fun open(epoch: Long, frame: Int, max: Int, capacity: Int, slots: Int): Boolean
    external fun step(epoch: Long, op: Int, a: Long, b: Long, reply: LongArray): Boolean
    external fun close(epoch: Long): Boolean
}

private fun Boolean.bit() = if (this) 1L else 0L

/** Compare every production adapter transition (or a historical Kotlin oracle) with the C probe. */
private class Replay(val epoch: Long, val budget: CapturePcmBudget) {
    private val q = CapturePcmRing(budget)
    private val identity = CaptureReadIdentity(epoch, 2, 3, 0, 44100, 1, budget.frameBytes, 2, 0)
    private val source = ByteBuffer.allocateDirect(budget.maxReadBytes)
    private val scratch = ByteArray(budget.maxReadBytes)
    private val fifo = ByteArray(budget.ringBytes)
    private val fences = mutableMapOf<Long, CapturePcmRing.Fence>()
    private var next = 0L
    private var read: CapturePcmRing.Lease? = null
    private var writer: CapturePcmRing.Packet? = null
    private var staged = false
    // Current VM leases deliberately retain no ring positions. Independently
    // reconstruct those for the C oracle; old revisions have the real member.
    private val starts = mutableMapOf<Long, Long>()
    private var tail = 0L
    private var transferred = false
    @Suppress("EXTENSION_SHADOWED_BY_MEMBER")
    private val CapturePcmRing.Lease.start: Long get() = starts.getValue(sequence)
    private val actual = LongArray(13)

    init {
        check(Probe.open(epoch, budget.frameBytes, budget.maxReadBytes, budget.ringBytes, budget.packetCount))
        check(!Probe.step(epoch + 1, 1, 2, 2, actual))
        check(!Probe.close(epoch + 1))
    }

    private fun step(op: Int, a: Long = 0, b: Long = 0, result: Long = 1, x: Long = 0, y: Long = 0): Long {
        val s = q.status()
        val expected = longArrayOf(result, x, y, ((s.terminal?.ordinal ?: -1) + 1).toLong(),
            s.occupiedBytes.toLong(), s.highWaterBytes.toLong(), s.occupiedPackets.toLong(),
            s.highWaterPackets.toLong(), s.reading.bit(), s.fence.bit(), q.canScheduleRead().bit(),
            q.isDrained().bit(), q.hasQueuedPackets().bit())
        check(Probe.step(epoch, op, a, b, actual))
        check(expected.contentEquals(actual)) {
            "epoch=$epoch op=$op a=$a b=$b expected=${expected.toList()} actual=${actual.toList()}"
        }
        println("$epoch\t$op\t$a\t$b\t" + expected.joinToString("\t"))
        return result
    }

    fun reserve(n: Int = budget.maxReadBytes): Int {
        val lease = q.reserve(identity, n)
        if (lease != null) {
            if (q.status().occupiedPackets == (if (transferred) 2 else 1)) tail = 0L
            starts[lease.sequence] = tail
            read = lease
        }
        step(1, n.toLong(), budget.frameBytes.toLong(), lease?.sequence ?: 0,
            lease?.requestedBytes?.toLong() ?: 0, lease?.start ?: 0)
        return lease?.requestedBytes ?: 0
    }

    fun ack(n: Int) {
        val lease = checkNotNull(read)
        val idle = q.status().occupiedPackets == 1
        source.clear()
        repeat(n) { source.put((lease.sequence * 13 + it * 57).toByte()) }
        val kept = try {
            q.complete(lease, source, n, 7, null, 8)
        } catch (_: IOException) {
            step(2, lease.sequence, n.toLong(), -2)
            return
        } catch (_: IllegalArgumentException) {
            step(2, lease.sequence, n.toLong(), -1)
            return
        }
        read = null
        step(2, lease.sequence, n.toLong(), kept.bit(), (kept && idle).bit(),
            if (kept) lease.start % budget.ringBytes else 0)
        if (kept) {
            tail += n
            if (actual[1] != 0L) staged = true
            repeat(n) { i ->
                if (actual[1] != 0L) scratch[i] = source[i]
                else fifo[(actual[2].toInt() + i) % fifo.size] = source[i]
            }
        }
    }

    fun poll(through: Long = Long.MAX_VALUE): Boolean {
        val p = q.poll(through)
        writer = p
        step(3, through, result = p?.lease?.sequence ?: 0, x = p?.byteCount?.toLong() ?: 0,
            y = p?.lease?.start ?: 0)
        return p != null
    }

    fun transfer() {
        val p = checkNotNull(writer)
        val bytes = q.transferToWriter(p)
        transferred = true
        step(4, p.lease.sequence)
        repeat(p.byteCount) { i ->
            if (!staged) scratch[i] = fifo[((p.lease.start + i) % fifo.size).toInt()]
            check(bytes[i] == scratch[i] && bytes[i] == (p.lease.sequence * 13 + i * 57).toByte())
        }
    }

    fun done() {
        val p = checkNotNull(writer)
        q.completePacket(p)
        writer = null
        starts.remove(p.lease.sequence)
        transferred = false
        staged = false
        step(5, p.lease.sequence)
    }

    fun drain() { while (poll()) { transfer(); done() } }

    fun fence(flags: Int = 2, op: Int = 6): Long {
        val f = try {
            when (op) {
                7 -> q.tryReserveOptionalFence()
                8 -> q.reserveStopFence(flags != 0)
                else -> q.reserveFence(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0)
            }
        } catch (_: IllegalStateException) { return step(op, flags.toLong(), result = -1) }
        if (f == null) return step(op, flags.toLong(), result = 0)
        fences[++next] = f
        return step(op, flags.toLong(), result = next, x = f.afterSequence)
    }

    fun control(op: Int, id: Long, other: Long = 0): Long {
        val f = fences.getValue(id)
        val result = try {
            when (op) {
                9 -> q.prefixDrained(f).bit()
                10 -> q.prepareFenceForExecution(f).bit()
                11 -> q.fenceMayExecute(f).bit()
                12 -> { q.releaseFencePause(f); 1L }
                13 -> { q.completeFence(f); 1L }
                14 -> q.stopCanUnblockFence(f, fences.getValue(other)).bit()
                15 -> f.afterSequence
                else -> error("unknown op")
            }
        } catch (_: IllegalStateException) { -1L } catch (_: IllegalArgumentException) { -1L }
        return step(op, id, other, result)
    }

    fun event(op: Int, preserve: Boolean = false) {
        val result = when (op) {
            16 -> q.beginForcedStopRelease().bit()
            17 -> { q.finishForcedStopRelease(); 1L }
            18 -> { q.stop(preserve); 1L }
            19 -> { q.inputFailed(); 1L }
            20 -> { q.writerFailed(); 1L }
            else -> error("unknown op")
        }
        step(op, preserve.bit(), result = result)
    }

    fun close() {
        step(0)
        check(Probe.close(epoch) == (q.isDrained() && !q.status().fence))
    }
}

// This deliberately measures the cost of five separate test JNI round trips, NOT
// the cost of an integrated native recorder. The native side moves metadata only.
private fun measure() {
    val epoch = 13L
    val q = CapturePcmRing(CapturePcmBudget(2, 8, 26, 8))
    val input = ByteBuffer.allocateDirect(2)
    val identity = CaptureReadIdentity(epoch, 2, 3, 0, 44100, 1, 2, 2, 0)
    check(Probe.open(epoch, 2, 8, 26, 8))
    val result = LongArray(13)
    val clock = java.lang.management.ManagementFactory.getThreadMXBean()
    val iterations = 100_000
    val kotlin = mutableListOf<Long>()
    val jni = mutableListOf<Long>()
    repeat(8) { trial ->
        val before = clock.currentThreadCpuTime
        repeat(iterations) {
            val read = checkNotNull(q.reserve(identity, 2))
            check(q.complete(read, input, 2, 7, null, 8))
            val packet = checkNotNull(q.poll())
            q.transferToWriter(packet)
            q.completePacket(packet)
        }
        val middle = clock.currentThreadCpuTime
        repeat(iterations) {
            check(Probe.step(epoch, 1, 2, 2, result))
            val sequence = result[0]
            check(Probe.step(epoch, 2, sequence, 2, result) && result[0] == 1L)
            check(Probe.step(epoch, 3, Long.MAX_VALUE, 0, result) && result[0] == sequence)
            check(Probe.step(epoch, 4, sequence, 0, result) && result[0] == 1L)
            check(Probe.step(epoch, 5, sequence, 0, result) && result[11] == 1L)
        }
        val end = clock.currentThreadCpuTime
        if (trial >= 3) {
            kotlin += (middle-before)/iterations
            jni += (end-middle)/iterations
        }
    }
    check(Probe.close(epoch))
    System.err.println("Median thread ns/packet: queue under test (2 bytes) = ${kotlin.sorted()[2]}, " +
        "test JNI metadata only (5 calls) = ${jni.sorted()[2]}")
}

fun main(args: Array<String>) {
    System.load(args.single())
    check(!Probe.open(1, 2, 7, 32, 8))
    val small = CapturePcmBudget(2, 8, 26, 8)
    // Charge short reads exactly, wrap, then exhaust while a transferred writer owns a prefix.
    Replay(1, small).apply {
        reserve(); ack(6); reserve(); ack(8); reserve(); ack(8)
        poll(); transfer(); reserve(); ack(8)
        check(reserve() == 2); ack(2); check(reserve() == 0)
        close(); done(); drain(); close()
    }
    Replay(2, CapturePcmBudget(2, 8, 32, 2)).apply {
        repeat(2) { reserve(); ack(2) }
        reserve(); drain(); close()
    }
    Replay(3, small).apply {
        reserve(); ack(8); poll(); transfer()
        val cut = fence(7)
        reserve(); control(10, cut); fence(0, 7)
        done(); control(10, cut); control(15, cut); reserve()
        ack(4); drain(); control(10, cut); control(11, cut); control(12, cut)
        reserve(); control(13, cut); control(13, cut); ack(6); drain(); close()
    }
    Replay(4, small).apply {
        reserve()
        val blocked = fence(3)
        val stop = fence(1, 8)
        control(14, stop, blocked); control(12, blocked); event(16); event(16)
        event(18); ack(8); control(9, blocked); close(); event(17)
        control(9, blocked); control(11, blocked); control(13, stop); control(13, blocked); close()
    }
    Replay(5, small).apply { reserve(); event(18, true); ack(8); drain(); close() }
    Replay(6, small).apply { reserve(); event(18, true); event(18); ack(8); close() }
    Replay(7, small).apply {
        reserve(); ack(8); poll(); transfer()
        reserve(); ack(8); reserve()
        val cut = fence(3)
        event(20); event(19); control(9, cut); done(); ack(8)
        control(11, cut); control(13, cut); close()
    }
    Replay(8, small).apply {
        repeat(249) { reserve(); ack(0) }
        reserve(); ack(2); drain()
        repeat(250) { reserve(); ack(0) }
        close(); ack(0); close()
    }
    Replay(9, small).apply {
        reserve(4); ack(5); ack(3); event(19); ack(0); close()
    }
    Replay(10, small).apply {
        val cut = fence(7)
        reserve(); val later = fence(3)
        control(15, cut); control(10, cut); ack(8); drain()
        control(12, cut); reserve(); control(13, cut); control(13, later)
        val all = List(68) { fence() }
        fence(); close(); all.forEach { control(13, it) }
        val optional = fence(0, 7); control(13, optional); close()
    }
    Replay(11, CapturePcmBudget.forFormat(96000, 2, 4)).apply {
        for (n in listOf(6144, 30720, 768000)) { reserve(n); ack(n) }
        drain(); close()
    }
    Replay(12, small).apply {
        repeat(512) { i ->
            reserve(); ack(2 + 2 * (i % 4))
            reserve(); ack(8); poll(); transfer()
            reserve(); ack(6); done(); drain()
        }
        close()
    }
    measure()
}

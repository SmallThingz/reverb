package app.smallthingz.reverb

import android.content.Context
import android.media.AudioRecord
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** Identical fixture on both revisions: compare isolated APKs, never ship a baseline queue. */
internal fun verifyCaptureIngestBenchmark(context: Context, report: StringBuilder) {
    check(context.packageName == "app.smallthingz.reverb.reliability")
    check(Looper.myLooper() != Looper.getMainLooper())
    val file = File.createTempFile("capture-ingest-", ".json", context.filesDir)
    val cases = JSONArray()
    val result = JSONObject().put("selector", "capture_ingest_benchmark").put("workload", "fixed-pcm-v1")
        .put("scope", "Saturated synthetic Handler pipeline; cadence defines payload, not real-time pacing. No microphone, service, disk sink, screen-off or battery claim.")
        .put("cpu_scope", "Reader admission to next admission excluding fake input wait; writer drain excluding byte verification. Raw per-thread CPU, no calibration subtraction.")
        .put("allocation_scope", "Owned PCM capacities and explicit object counts. Thread allocation counters null if unsupported or no progress. No RSS or process-wide attribution.")
        .put("cases", cases).put("passed", false)
    try {
        verifyIngestWrap()
        result.put("wrap_order_exact", true)
        for (ms in intArrayOf(8, 40, 1000)) {
            val row = IngestCase(44_100, 1, 2, ms, if (ms == 1000) 48 else 256).run()
            cases.put(row)
        }
        cases.put(IngestCase(96_000, 2, 4, 1000, 16).run())
        result.put("passed", true)
    } catch (failure: Throwable) {
        result.put("failure", failure.stackTraceToString())
        throw failure
    } finally {
        file.writeText(result.toString(2))
        report.appendLine("capture_ingest_benchmark evidence=${file.absolutePath}")
    }
    report.appendLine("PASS capture_ingest_benchmark cases=${cases.length()} exact_outputs=true")
}

// Keep three 8-byte packets live in a 26-byte FIFO. Both the slot index and byte offsets wrap.
private fun verifyIngestWrap() {
    val ring = CapturePcmRing(CapturePcmBudget(2, 8, 26, 4))
    val source = ByteBuffer.allocateDirect(8)
    val id = CaptureReadIdentity(1, 1, 1, 0, 44_100, 1, 2, 2, 0)
    fun consume(sequence: Long) {
        check(ring.poll(sequence - 1) == null)
        val packet = checkNotNull(ring.poll(sequence))
        check(packet.lease.sequence == sequence && packet.byteCount == 8)
        check(ByteBuffer.wrap(ring.transferToWriter(packet)).long == sequence)
        ring.completePacket(packet)
    }
    for (n in 1L..128L) {
        source.putLong(0, n)
        check(ring.complete(checkNotNull(ring.reserve(id, 8)), source, 8, n, null, 0))
        if (n >= 3) consume(n - 2)
    }
    consume(127); consume(128)
    check(ring.isDrained())
}

private const val ROUNDS = 8 // first round warm-up

private class IngestClock(private val batch: Int) {
    private val cpu = LongArray(ROUNDS)
    private val clockCost = LongArray(257)
    private var start = 0L
    private var nanos = 0L
    private var bytesBefore = 0
    private var bytesAfter = 0
    private var samples = 0

    @Suppress("DEPRECATION")
    fun begin() {
        if (samples == 0) {
            for (i in clockCost.indices) {
                val now = Debug.threadCpuTimeNanos()
                clockCost[i] = Debug.threadCpuTimeNanos() - now
            }
        }
        if (samples == batch) bytesBefore = Debug.getThreadAllocSize()
        nanos = 0
        resume()
    }
    fun resume() { start = Debug.threadCpuTimeNanos() }
    fun pause() { nanos += Debug.threadCpuTimeNanos() - start }
    @Suppress("DEPRECATION")
    fun finish() {
        pause()
        cpu[samples / batch] += nanos
        if (++samples == batch * ROUNDS) bytesAfter = Debug.getThreadAllocSize()
    }
    fun result(): JSONObject {
        check(samples == batch * ROUNDS && cpu.all { it > 0 })
        val measured = cpu.drop(1).map { it / batch }.sorted()
        val median = measured[measured.size / 2]
        clockCost.sort()
        return JSONObject().put("warmup_cpu_ns", cpu[0]).put("cpu_ns_by_batch", JSONArray(cpu.drop(1)))
            .put("median_ns_per_packet", median)
            .put("mad_ns_per_packet", measured.map { kotlin.math.abs(it - median) }.sorted()[measured.size / 2])
            .put("clock_pair_ns_median", clockCost[128]).put("clock_pair_ns_p95", clockCost[243])
            .put("thread_allocated_bytes", if (bytesBefore >= 0 && bytesAfter > bytesBefore) bytesAfter - bytesBefore else JSONObject.NULL)
    }
}

private class IngestCase(
    private val rate: Int, private val channels: Int, private val width: Int,
    private val ms: Int, private val batch: Int,
) : CaptureAudioInput {
    private val count = rate * ms / 1000 * channels * width
    private val packets = ROUNDS * batch
    private val storage = CaptureIoCoordinator.Storage(CapturePcmBudget.forFormat(rate, channels, width))
    private val expected = ByteArray(storage.budget.maxReadBytes)
    private val reference = ByteBuffer.wrap(expected).order(ByteOrder.nativeOrder())
    private val readerCpu = IngestClock(batch)
    private val writerCpu = IngestClock(batch)
    private val gate = Semaphore(1)
    private val done = CountDownLatch(2)
    private val failed = AtomicReference<Throwable>()
    private var reads = 0
    private var writes = 0
    private var separatePackets = 0

    override val state = AudioRecord.STATE_INITIALIZED
    override val recordingState = AudioRecord.RECORDSTATE_RECORDING
    override fun startRecording() = error("No AudioRecord lifecycle is allowed")
    override fun release() = error("No AudioRecord lifecycle is allowed")
    override fun stop() = error("No AudioRecord lifecycle is allowed")
    override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int {
        readerCpu.pause()
        check(sizeInBytes == count && readMode == AudioRecord.READ_BLOCKING && buffer === storage.native)
        check(gate.tryAcquire(5, TimeUnit.SECONDS))
        check(failed.get() == null)
        buffer.putInt(0, reads).putInt(count - 4, reads.inv())
        reads++
        readerCpu.resume()
        return count
    }
    private fun admit(ring: CapturePcmRing): CapturePcmRing.Lease? {
        if (reads != 0) readerCpu.finish()
        if (reads == packets || failed.get() != null) {
            ring.stop(true)
            done.countDown()
            return null
        }
        readerCpu.begin()
        return checkNotNull(ring.reserve(CaptureReadIdentity(1, 1, 1, 0, rate, channels, width, 2, reads.toLong()), count))
    }
    private fun verify(packet: CapturePcmRing.Packet, bytes: ByteArray) {
        writerCpu.pause()
        check(packet.lease.sequence == writes + 1L && packet.lease.identity.startedAtNanos == writes.toLong())
        check(packet.byteCount == count)
        reference.putInt(0, writes).putInt(count - 4, writes.inv())
        check(bytes.contentEquals(expected)) { "PCM mismatch at packet $writes" }
        if (packet !== (packet.lease as Any)) separatePackets++
        writes++
        writerCpu.resume()
    }
    private fun fail(error: Throwable) {
        failed.compareAndSet(null, error)
        gate.release()
        done.countDown(); done.countDown()
    }
    private fun <T> on(handler: Handler, action: () -> T): T {
        val task = FutureTask { action() }
        check(handler.post(task))
        return task.get(5, TimeUnit.SECONDS)
    }

    fun run(): JSONObject {
        for (i in 0 until count) expected[i] = (i * 47 + i / 93).toByte()
        storage.native.put(expected).clear()
        val thread = HandlerThread("ingest-qa-writer").apply { start() }
        val writer = Handler(thread.looper)
        lateinit var drain: Runnable
        val dispatch = Runnable {
            try {
                val before = writes
                if (before < packets) writerCpu.begin()
                drain.run()
                if (writes > before) {
                    writerCpu.finish()
                    gate.release()
                    if (writes == packets) done.countDown()
                }
            } catch (error: Throwable) { fail(error) }
        }
        val io = CaptureIoCoordinator(writer, { _, packet, bytes -> verify(packet, bytes) },
            { _, error -> fail(error) }, ::fail, ::fail, dispatchWriter = { drain = it; writer.post(dispatch) })
        var input: CaptureIoCoordinator.Input? = null
        try {
            val owner = on(writer) { io.install(this, 1, 1, storage, ::admit, { true }, { false }) }
            input = owner
            val start = SystemClock.elapsedRealtimeNanos()
            io.resumeInput()
            check(done.await(20, TimeUnit.SECONDS)) { "Synthetic capture timeout, $reads reads, $writes writes" }
            failed.get()?.let { throw it }
            on(owner.handler) { Unit }
            on(writer) { check(io.detach(this)) }
            val elapsed = SystemClock.elapsedRealtimeNanos() - start
            failed.get()?.let { throw it }
            check(reads == packets && writes == packets && owner.processedFrames == packets.toLong() * count / (width * channels))
            check(storage.ring.isDrained())
            val status = storage.ring.status()
            return JSONObject().put("rate", rate).put("channels", channels).put("width", width)
                .put("cadence_ms", ms).put("packet_bytes", count).put("packets_per_batch", batch)
                .put("verified_packets_including_warmup", packets).put("wall_ns_including_validation", elapsed)
                .put("reader", readerCpu.result()).put("writer", writerCpu.result())
                .put("owned_pcm_bytes", storage.budget.totalPcmBytes).put("fifo_bytes", storage.budget.ringBytes)
                .put("direct_input_bytes", storage.native.capacity()).put("scratch_bytes", storage.ring.writerScratchBytes)
                .put("identity_objects", reads).put("lease_objects", reads).put("additional_packet_objects", separatePackets)
                .put("high_water_bytes", status.highWaterBytes).put("high_water_packets", status.highWaterPackets)
        } finally {
            gate.release()
            input?.thread?.quitSafely()
            thread.quitSafely()
            input?.thread?.join(5000)
            thread.join(5000)
            check(!thread.isAlive && input?.thread?.isAlive != true) { "Synthetic worker cleanup failed" }
        }
    }
}

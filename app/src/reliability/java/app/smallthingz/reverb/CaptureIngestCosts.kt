package app.smallthingz.reverb

import android.content.Context
import android.os.Debug
import android.os.Looper
import java.io.File
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject

private const val ROUNDS = 8

// Isolate small kernels *outside* the end-to-end fixture and away from Handler
// scheduling. This source also compiles against the pre-migration Kotlin API.
internal fun verifyCaptureIngestCosts(context: Context, report: StringBuilder) {
    check(context.packageName == "app.smallthingz.reverb.reliability")
    check(Looper.myLooper() != Looper.getMainLooper())
    val file = File.createTempFile("capture-costs-", ".json", context.filesDir)
    val rows = JSONArray()
    val result = JSONObject().put("selector", "capture_ingest_costs").put("rows", rows)
        .put("scope", "Single-thread kernels, one warmup and seven raw CPU batches. Empty poll includes monitor and state transition; split queue is NOT the fused production pump. No subtraction or end-to-end attribution.")
        .put("passed", false)
    try {
        val ring = CapturePcmRing(CapturePcmBudget.forFormat(44_100, 1, 2))
        rows.put(ingestCost("empty_poll", 0, 4096) { check(ring.poll() == null) })
        rows.put(ingestCost("drained_flag", 0, 4096) { check(ring.isDrained()) })
        for (size in intArrayOf(704, 3528, 88_200, 768_000)) {
            val stereo = size == 768_000
            val rate = if (stereo) 96_000 else 44_100
            val channels = if (stereo) 2 else 1
            val width = if (stereo) 4 else 2
            val budget = CapturePcmBudget.forFormat(rate, channels, width)
            val q = CapturePcmRing(budget)
            val id = CaptureReadIdentity(1, 1, 1, 0, rate, channels, width, 2, 0)
            val expected = ByteArray(size) { (it * 47 + it / 93).toByte() }
            val source = ByteBuffer.allocateDirect(size).apply { put(expected) }
            val target = ByteArray(size)
            val batch = minOf(2048, 16 * 1024 * 1024 / size)
            rows.put(ingestCost("direct_to_array", size, batch) {
                source.position(0)
                source.get(target, 0, size)
            })
            check(target.contentEquals(expected))
            var sequence = 0L
            var last: ByteArray? = null
            rows.put(ingestCost("split_queue", size, batch) {
                val lease = checkNotNull(q.reserve(id, size))
                check(q.complete(lease, source, size, 4, null, 5))
                val packet = checkNotNull(q.poll())
                check(packet.lease === lease && lease.sequence == ++sequence)
                last = q.transferToWriter(packet)
                q.completePacket(packet)
            })
            check(sequence == ROUNDS.toLong() * batch && q.isDrained())
            check(checkNotNull(last).copyOf(size).contentEquals(expected))

            // A stable depth of two exposes the second move that an idle
            // queue avoids. Exercise repeated slot and byte wrap. Count backing
            // changes separately; never inspect bytes after releasing a packet.
            var submitted = 0
            var drained = 0
            var swaps = 0
            fun append() {
                val stamp = (++submitted).toByte()
                source.put(0, stamp).put(size - 1, stamp.toInt().inv().toByte())
                check(q.complete(checkNotNull(q.reserve(id, size)), source, size, 4, null, 5))
            }
            fun consume() {
                val packet = checkNotNull(q.poll())
                check(packet.lease.sequence == ++sequence)
                val bytes = q.transferToWriter(packet)
                val stamp = (++drained).toByte()
                check(bytes[0] == stamp && bytes[size - 1] == stamp.toInt().inv().toByte())
                if (bytes !== last) swaps++
                last = bytes
                q.completePacket(packet)
            }
            append(); append()
            val backlog = ingestCost("split_queue_backlog", size, batch) { append(); consume() }
            rows.put(backlog.put("scratch_changes", swaps).put("measured_and_warmup_packets", drained))
            consume(); consume()
            check(q.isDrained() && submitted == drained && drained == ROUNDS * batch + 2)
        }
        result.put("passed", true)
    } catch (failure: Throwable) {
        result.put("failure", failure.stackTraceToString())
        throw failure
    } finally {
        file.writeText(result.toString(2))
        report.appendLine("capture_ingest_costs evidence=${file.absolutePath}")
    }
    report.appendLine("PASS capture_ingest_costs rows=${rows.length()}")
}

private inline fun ingestCost(name: String, size: Int, batch: Int, op: () -> Unit): JSONObject {
    val cpu = LongArray(ROUNDS)
    for (r in cpu.indices) {
        val start = Debug.threadCpuTimeNanos()
        repeat(batch) { op() }
        cpu[r] = Debug.threadCpuTimeNanos() - start
        check(cpu[r] > 0)
    }
    val medians = cpu.drop(1).map { it / batch }.sorted()
    return JSONObject().put("operation", name).put("bytes", size).put("batch", batch)
        .put("warmup_cpu_ns", cpu[0]).put("cpu_ns_by_batch", JSONArray(cpu.drop(1)))
        .put("median_ns_per_op", medians[medians.size / 2])
}

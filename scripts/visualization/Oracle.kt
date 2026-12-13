// Host-only DTOs. Compile with the actual production AudioVisualizationAnalyzer.kt.
package app.smallthingz.reverb

import java.io.DataOutputStream
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

internal enum class PcmSampleFormat(val bytesPerSample: Int) { PCM_8(1), PCM_16(2), PCM_FLOAT(4) }
internal object ReverbService {
    enum class BufferSlot { ONE_SHOT, LOOPING }
    data class VisualizationFrame(
        val activity: Float, val bins: FloatArray, val silenceSuppressed: Boolean = false,
        val bufferSlot: BufferSlot? = null, val captureCommandGeneration: Long = Long.MIN_VALUE,
        val captureContinuityGeneration: Long = Long.MIN_VALUE,
    ) {
        companion object { val EMPTY = VisualizationFrame(0f, FloatArray(8)) }
    }
}

private data class Case(val reset: Boolean, val format: PcmSampleFormat, val channels: Int,
    val rate: Int, val bytes: ByteArray, val count: Int)

private fun fixtures(): List<Case> = buildList {
    val random = java.util.Random(72819L)
    fun sample(format: PcmSampleFormat, channels: Int, rate: Int, frames: Int, mode: Int,
               reset: Boolean = false, partial: Boolean = false) {
        val width = format.bytesPerSample
        val count = frames * channels.coerceAtLeast(1) * width + if (partial) width - 1 else 0
        val b = ByteBuffer.allocate(count + 16).order(ByteOrder.nativeOrder()).position(7)
        repeat(frames) { f -> repeat(channels.coerceAtLeast(1)) { ch ->
            val tone = sin(2 * PI * 723 * f / rate.coerceAtLeast(1) + 0.7)
            val v = when (mode) {
                0 -> 0.0
                1 -> 0.20 * tone
                2 -> if (ch == 0) -0.13 * tone else 0.13 * tone
                3 -> if (ch == 0) 0.0 else 0.06 * tone
                4 -> if (f in 2..21) tone else 0.0
                5 -> 0.011 * random.nextGaussian()
                6 -> 0.0008 * tone
                7 -> when (f % 4) { 0 -> Double.NaN; 1 -> Double.POSITIVE_INFINITY; 2 -> -4.0; else -> 8.0 }
                else -> random.nextDouble() * 2 - 1
            }
            when (format) {
                PcmSampleFormat.PCM_8 -> b.put((128 + v * 127).toInt().toByte())
                PcmSampleFormat.PCM_16 -> b.putShort((v * 32767).toInt().toShort())
                PcmSampleFormat.PCM_FLOAT -> b.putFloat(v.toFloat())
            }
        } }
        add(Case(reset, format, channels, rate, b.array(), count))
    }
    for (fmt in PcmSampleFormat.entries) {
        for (rate in intArrayOf(7350, 16000, 44100, 48000, 96000)) {
            for (channels in intArrayOf(1, 2, 1)) {
                for ((index, n) in intArrayOf(0,1,7,93,127,255,256,257,384,768,4096).withIndex()) {
                    sample(fmt, channels, rate, n, index % 7, partial=true)
                }
                repeat(36) { i -> sample(fmt, channels, rate, rate*8/1000,
                    when (i) { in 0..25 -> 5; 26 -> 0; 27 -> 1; else -> i%7 }, reset=i==0) }
                sample(fmt, channels, rate, rate, 4)
            }
        }
        sample(fmt, 3, 48000, 120, 8)
        sample(fmt, 0, 0, 81, 8)
    }
    repeat(5) { sample(PcmSampleFormat.PCM_FLOAT, 2, 48000, 1024, 7) }
}
private fun VisualizationEngine.process(c: Case): ReverbService.VisualizationFrame {
    if (c.reset) reset()
    return analyze(c.bytes, 7, c.count, c.format, c.channels, c.rate)
}
fun main(args: Array<String>) {
    val cases = fixtures()
    val analyzer: VisualizationEngine = if (args.getOrNull(1) == "jni") RustVisualization() else AudioVisualizationAnalyzer()
    DataOutputStream(File(args[0]).outputStream().buffered()).use { out ->
        for (c in cases) {
            val frame = analyzer.process(c)
            out.writeBoolean(c.reset); out.writeByte(c.format.bytesPerSample)
            out.writeInt(c.channels); out.writeInt(c.rate); out.writeInt(c.count)
            out.write(c.bytes, 7, c.count)
            out.writeFloat(frame.activity); frame.bins.forEach(out::writeFloat)
        }
    }
    val owned = cases.first { it.count >= 128 }
    fun tagged() = analyzer.analyze(owned.bytes, 7, owned.count, owned.format, owned.channels,
        owned.rate, true, ReverbService.BufferSlot.LOOPING, 17L, 38L)
    val frame = tagged()
    val saved = frame.bins.copyOf()
    check(frame.silenceSuppressed && frame.bufferSlot == ReverbService.BufferSlot.LOOPING)
    check(frame.captureCommandGeneration == 17L && frame.captureContinuityGeneration == 38L)
    check(tagged().bins !== frame.bins && frame.bins.contentEquals(saved))
    check(analyzer.process(cases.first()) === ReverbService.VisualizationFrame.EMPTY)
    val bean = ManagementFactory.getThreadMXBean()
    check(bean.isCurrentThreadCpuTimeSupported && bean.isThreadCpuTimeEnabled)
    val workload = cases.filter { it.rate > 0 && it.channels in 1..2 &&
        it.count == it.rate * 8 / 1000 * it.channels * it.format.bytesPerSample }
    var checksum = 0L
    repeat(11) { run ->
        analyzer.reset()
        val before = bean.currentThreadCpuTime
        repeat(8) {
            for (c in workload) {
                val r = analyzer.process(c)
                checksum += r.activity.toRawBits()
                for (x in r.bins) checksum += x.toRawBits()
            }
        }
        val nanos = bean.currentThreadCpuTime - before
        if (run >= 4) println("kotlin_ns_per_batch " + nanos / (8*workload.size))
    }
    println("cases=${cases.size} workload=${workload.size} checksum=$checksum")
}

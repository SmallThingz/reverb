package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.lang.management.ManagementFactory
import kotlin.math.*

internal enum class PcmSampleFormat(val bytesPerSample: Int) { PCM_8(1), PCM_16(2), PCM_FLOAT(4) }

private fun pcm(rate: Int, channels: Int, format: PcmSampleFormat, frames: Int, kind: Int): ByteArray {
    val b = ByteBuffer.allocate(frames * channels * format.bytesPerSample).order(ByteOrder.nativeOrder())
    val rng = java.util.Random(90)
    repeat(frames) { i ->
        fun tone(hz: Double) = sin(2 * PI * i * hz / rate + 0.34)
        val x = when (kind) {
            0 -> 0.0
            1 -> 0.125
            2 -> 0.2 * tone(20.0)
            3 -> 0.02 * tone(rate / 2.0 - 0.5)
            4 -> 0.00316227766 * tone(997.0)
            5 -> if (i < 8) 0.22 else 0.0
            6 -> if (i >= frames - 7) -0.71 else 0.0
            7 -> 0.011 * rng.nextGaussian()
            8 -> 0.11 * tone(20.1) + 0.05 * tone(20000.0) + 0.001 * rng.nextGaussian()
            9 -> when (i % 4) { 0 -> Double.NaN; 1 -> Double.POSITIVE_INFINITY; 2 -> Double.NEGATIVE_INFINITY; else -> 1.5 }
            else -> when {
                i < rate/4 -> 0.0
                i < rate/2 -> 0.14 * tone(997.0)
                i < 2*rate -> 0.0022 * tone(997.0)
                i > frames-22 -> 0.25
                else -> 0.0
            }
        }
        repeat(channels) { ch ->
            val v = if (ch == 0) x else -x
            when (format) {
                PcmSampleFormat.PCM_8 -> b.put((128 + 127*v).toInt().toByte())
                PcmSampleFormat.PCM_16 -> b.putShort((32767*v).toInt().toShort())
                PcmSampleFormat.PCM_FLOAT -> b.putFloat(v.toFloat())
            }
        }
    }
    return b.array()
}

private class Sink : SilenceGateOutput {
    val events = mutableListOf<String>()
    val output = ByteArrayOutputStream()
    override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {
        events.add("audio $sourceFrame $count")
        output.write(bytes, offset, count)
    }
    override fun audioRun(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long, hopFrames: Int) {
        events.add("run $hopFrames")
        audio(bytes, offset, count, sourceFrame)
    }
    override fun gap() { events.add("gap") }
}

fun main(args: Array<String>) {
    val fast = args.contains("fast")
    var cases = 0; var decisions = 0; var graphChanges = 0; var streams = 0
    var worst = 0f
    for (limit in listOf(20, 21, 3675, 4000, 5512, 8000, 12000, 19999, 20000)) {
        for (clearance in listOf(-6f, -0.5f, 0f, 0.125f, 6f, 17.5f, 18f)) {
            repeat(96) { k ->
                val peaks = List(96) { i -> if (i==k) -24.5f else -84.625f }
                check(oracleSampledSilenceCurve(peaks,limit,clearance) == sampledSilenceCurve(peaks,limit,clearance))
            }
        }
    }
    val configs = listOf(SilenceGateConfig(true), SilenceGateConfig(true, listOf(
        SilencePoint(20, -75), SilencePoint(100, -62), SilencePoint(750, -30),
        SilencePoint(6000, -70), SilencePoint(20000, -61))))
    for (rate in if (fast) listOf(8000, 48000) else listOf(7350, 8000, 11025, 44100, 48000, 96000, 192000)) {
        for (ch in 1..2) for (fmt in PcmSampleFormat.entries) {
            val a = OracleSpectrum(rate,ch,fmt)
            val b = SilenceSpectrum(rate,ch,fmt)
            val h = a.hop
            val thresholds = configs.map { a.thresholdPowers(it) }
            for (n in listOf(1, 2, h-1, h, h+1, a.size-1, a.size)) for (kind in 0..9) {
                if (kind == 9 && fmt != PcmSampleFormat.PCM_FLOAT) continue
                val desc = "$rate/$ch/$fmt/$n/$kind"
                val bytes = pcm(rate,ch,fmt,n,kind)
                a.analyze(bytes,n,true); b.analyze(bytes,n,true)
                check(a.invalidSamples == b.invalidSamples) { desc }
                for (start in listOf(false,true)) check(a.boundaryTransientChannels(start,1e-5) ==
                    b.boundaryTransientChannels(start,1e-5)) { "transient $desc" }
                for (i in configs.indices) for (scale in listOf(1.0,0.251188643150958,0.75)) {
                    val expected = a.classify(thresholds[i], configs[i], scale)
                    val actual = b.classify(thresholds[i], configs[i], scale)
                    check(expected == actual) { "class $desc $i $scale $expected $actual" }
                    decisions++
                }
                val x = a.graph(); val y = b.graph()
                for (i in x.indices) if (x[i].toRawBits()!=y[i].toRawBits()) {
                    graphChanges++
                    val diff = abs(x[i]-y[i])
                    if (diff>worst) { worst=diff; println("graph $desc $i: ${x[i]} vs ${y[i]}") }
                }
                cases++
            }
            if (rate > 96000) continue
            val bytes = pcm(rate,ch,fmt,rate*3+17,10)
            for (config in configs) {
                val left = Sink(); val right = Sink()
                val old = OracleStream(rate,ch,fmt,config,left)
                val new = SilenceGateStream(rate,ch,fmt,config,right)
                var at = 0
                val frame = fmt.bytesPerSample * ch
                var i = 0
                while (at < bytes.size) {
                    val count = minOf(bytes.size-at, frame * when (i%4) {0->1; 1->h-1; 2->h+2; else->rate/2})
                    old.accept(bytes,at,count,true); new.accept(bytes,at,count,true)
                    if (i==7) { old.flush(); new.flush() }
                    check(old.suppressingSilence==new.suppressingSilence && old.retainedFrames==new.retainedFrames &&
                        old.skippedFrames==new.skippedFrames)
                    at+=count; i++
                }
                old.finish(); new.finish()
                check(left.events==right.events && left.output.toByteArray().contentEquals(right.output.toByteArray()))
                streams++
            }
        }
    }
    println("windows=$cases decisions=$decisions streams=$streams graphChanges=$graphChanges worstDb=$worst")
    check(graphChanges == 0)
    if (!fast && !args.contains("debug")) bench()
}

private fun bench() {
    val clock = ManagementFactory.getThreadMXBean()
    for (kind in listOf(0,7,8)) {
        val config = SilenceGateConfig(true)
        val sink = object : SilenceGateOutput {
            override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) {}
            override fun gap() {}
        }
        val a = OracleStream(48000,2,PcmSampleFormat.PCM_16,config,sink)
        val b = SilenceGateStream(48000,2,PcmSampleFormat.PCM_16,config,sink)
        val bytes = pcm(48000,2,a.format,1024,kind)
        val times = Array(2) { mutableListOf<Long>() }
        repeat(11) { run ->
            for (path in listOf(run%2,1-run%2)) {
                val start = clock.currentThreadCpuTime
                repeat(64) {
                    if (path==0) a.accept(bytes,0,bytes.size)
                    else b.accept(bytes,0,bytes.size)
                }
                if (run>=4) times[path].add((clock.currentThreadCpuTime-start)/64)
            }
            check(a.retainedFrames==b.retainedFrames && a.skippedFrames==b.skippedFrames)
        }
        println("kind=$kind kotlinNs=${times[0].sorted()[3]} jniNs=${times[1].sorted()[3]} kept=${b.retainedFrames}")
    }
}

package app.smallthingz.reverb

import kotlin.random.Random

fun main() {
    val random = Random(314159)
    val edges = listOf(Int.MIN_VALUE, -1, 0, 1, 7, 8, 7350, 8192, 8193, 11025, 44100, 48000,
        96000, 192000, 655350, 655351, 786431, 786432, Int.MAX_VALUE)
    for (rate in edges) {
        check(CapturePolicy.bufferBytes(rate) == if (rate <= 0) 0 else maxOf(16384, rate * 2))
        for (channels in -1..3) for (format in ExportFormat.entries) for (codec in ExportCodec.entries) {
            check(isExportConfigurationSupported(format, codec, rate, channels) ==
                oracleSupports(format, codec, rate, channels))
        }
    }
    repeat(10000) {
        val rates = List(random.nextInt(40)) { edges.random(random) }
        val requested = edges.random(random)
        check(orderSampleRatesByPreference(rates, requested) == oracleOrder(rates, requested))
    }
    var checks = 0
    for (frame in edges) for (capacity in edges) {
        val cadence = CaptureCadence(frame, capacity)
        repeat(100) {
            val rate = if (it < edges.size) edges[it] else random.nextInt()
            for (mode in 0..3) {
                val visual = mode and 1 != 0
                val foreground = mode and 2 != 0
                val expected = oracleRead(rate, frame, capacity, visual, foreground)
                repeat(2) {
                    check(cadence.requested(rate, visual, foreground) == expected)
                    checks++
                }
            }
        }
    }
    println("PASS $checks read sizes, 10000 orderings, buffer and codec boundaries")
    val cadence = CaptureCadence(4, 192000)
    val calls = 1000000
    // Same mode for 1024 consecutive reservations, then toggle visualizer & foreground.
    fun run(kind: Int): Long {
        var sum = 0L
        repeat(calls) {
            val visual = it and 1024 != 0
            val foreground = it and 2048 != 0
            sum += when (kind) {
                0 -> oracleRead(48000, 4, 192000, visual, foreground)
                1 -> captureReadByteCount(48000, 4, 192000, visual, foreground)
                else -> cadence.requested(48000, visual, foreground)
            }
        }
        return sum
    }
    val expected = run(0)
    repeat(4) { for (kind in 0..2) check(run(kind) == expected) }
    val results = Array(3) { LongArray(9) }
    repeat(9) { round ->
        for (k in 0..2) {
            val kind = (round + k) % 3
            val start = System.nanoTime()
            check(run(kind) == expected)
            results[kind][round] = System.nanoTime() - start
        }
    }
    println("Host ns/reservation (oracle, uncached JNI, cached): " +
        results.map { it.sorted()[4].toDouble() / calls })
}

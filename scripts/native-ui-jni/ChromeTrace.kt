package app.smallthingz.reverb
fun main() {
    for (count in intArrayOf(-1,0,1,2,Int.MAX_VALUE)) for (flags in 0..2047)
        println(LibraryRouter.route(0x4c430000 or flags,count))
    for (flags in 0..127) println(LibraryRouter.route(0x4c530000, flags))
    for (facts in 0..31) for (sample in floatArrayOf(-1f, 0f, .3f, .7f, 1f, 3f, Float.NaN, Float.POSITIVE_INFINITY))
        println(LibraryRouter.pendingProgress(.5f, sample, facts))
    for (flags in 0..63) println(LibraryRouter.route(0x4c4d0000, flags))
    for (flags in 0..1023) println(LibraryRouter.route(0x53540000, flags))
    for (flags in 0..8191) println(LibraryRouter.route(0x53540001, flags))
    for (flags in 0..127) println(LibraryRouter.route(0x53540002, flags))
    for (flags in 0..143) println(LibraryRouter.route(0x53540003, flags))
    for (flags in 0..32767) println(LibraryRouter.route(0x53540004, flags))
    for (flags in 0..4095) println(LibraryRouter.route(0x4f430000, flags))
    for (flags in 0..4095) println(LibraryRouter.route(0x4f430001, flags))
    for (pager in 0..2047) println(LibraryRouter.route(0x4f430000, (pager shl 12) or 5))
    for (count in intArrayOf(-1, 0, 7, 8)) for (flags in 0..255)
        println(LibraryRouter.duration(0x51540000, count, 8, flags))
    for (slot in 0..7) for (facts in 0..2047) println(LibraryRouter.duration(0x51540000, 8, 8,
        (facts and 255) or ((facts and 768) shl (2 * slot)) or ((facts and 1024) shl (14 + slot))))
    for (limit in intArrayOf(-1, 0, 59, 60, 120)) for (flags in 0..511)
        println(LibraryRouter.duration(0x51540001, 60, limit, flags or (limit.coerceAtLeast(1) shl 9)))
    for (start in -99..100) for (outside in booleanArrayOf(false, true))
        println(LibraryRouter.touchAxis(start.toFloat(), start + 48f, 96f, 48f, outside))
    for (slot in 0..10) for (width in intArrayOf(0, 199, 1081)) for (height in intArrayOf(0, 421, 2321))
        for (density in floatArrayOf(1f, 1.5f, 2.625f, 3.5f)) for (child in intArrayOf(-1, 0, 100, 201))
            println(LibraryRouter.layout(slot, width, height, density, 3, 91, 4, 89, 128, child, 95))
    for (x in floatArrayOf(0f, 13f, 50f, 87f, 100f)) {
        val start = LibraryRouter.drag(0, 0L, 0, x, 100f)
        println(start)
        val first = LibraryRouter.drag(1, start, 0, 0f, 10f)
        for (delta in floatArrayOf(-15f, 3f, 10f, 74f)) {
            val moved = LibraryRouter.drag(1, first, 0, delta, 10f)
            println(moved)
            for (flags in 0..8) println(LibraryRouter.drag(1, moved, flags, 1f, 64f))
        }
    }
    for (delta in -200..600) println(LibraryRouter.drag(2, 0L, 80, 120f, delta.toFloat()))
    for (raw in 0..100) println(LibraryRouter.drag(3, 0L, (raw / 100f).toRawBits(), .25f, .4f))
    for (mode in 0..1) for (flags in 0..31) for (pose in floatArrayOf(0f, .2f, .5f, 1f))
        println(LibraryRouter.drag(4, (pose.toRawBits().toLong() shl 32) or mode.toLong(), flags, .5f, .2f))
    for (flags in 0..255) println(LibraryRouter.drag(5, 0L, flags, 0f, 0f))
    for (route in 0..7) for (delta in -50..50)
        println(LibraryRouter.drag(6, 0x3e8000003f000000L, route, delta.toFloat(), 100f))
    for (flags in 0..15) for (event in 0..8) for (pose in floatArrayOf(0f, .2f, .5f, 1f))
        println(LibraryRouter.drag(7, 0x3f40000000000000L or flags.toLong(), event, pose, .3f))
    for (facts in 0..1023) println(LibraryRouter.route(0x41430000, facts))
    for (facts in 0..2047) println(LibraryRouter.navigate(0L, 0x4c590000, facts, 0f, 0f))
    for (facts in 0..2047) {
        val geometry = LibraryRouter.navigate(0L, 0x4c590000, facts, 0f, 0f).toInt() and 0x3ffe0
        for (density in floatArrayOf(1f, 1.25f, 2.625f, 3.5f))
            for (inset in intArrayOf(0, 89)) for (child in intArrayOf(-2, -1, 1084))
                println(LibraryRouter.layout(11, 1081, 2321, density, 3, 91, 4, inset, geometry, child, 100))
    }
    for (event in 0..8) for (target in 0..2) for (duration in intArrayOf(0, 41, 50, 1000, Int.MAX_VALUE))
        for (value in intArrayOf(Int.MIN_VALUE, -1, 0, 17, 80, .5f.toRawBits(), Int.MAX_VALUE))
            println(LibraryRouter.seek(event * 4 + target, duration, 10, 75, value, 1f.toRawBits()))
    for (op in intArrayOf(36, 37, 40, 41, 44, 45, 48, 49))
        for (duration in floatArrayOf(0f, .02f, 10f, 16777216f))
            for (request in floatArrayOf(-1f, .05f, 4f, duration))
                println(LibraryRouter.seek(op, duration.toRawBits(), 1f.toRawBits(), 5f.toRawBits(),
                    request.toRawBits(), .05f.toRawBits()))
    for (facts in 0..4095) println(LibraryRouter.route(0x504c0002, facts))
    for (facts in 0..511) println(LibraryRouter.route(0x504c0001,
        (facts and 63) or ((facts and 64) shl 1) or ((facts and 384) shl 6)))
    for (facts in 0..8191) println(LibraryRouter.route(0x504c0000, facts))
    for (word in 0..511) println(LibraryRouter.route(0x504c0003, (word and 7) or ((word ushr 3) shl 13)))
    for (hz in intArrayOf(20, 21, 999, 19999, 20000)) for (db in -96..0)
        println(LibraryRouter.curveControls(if (hz == 20) 0 else 20, hz, if (hz == 20000) 0 else 20000, db))
    for (dx in -190..190) for (dy in intArrayOf(-111, -4, 0, 81))
        println(LibraryRouter.curveDrag(217f, 132f, dx.toFloat(), dy.toFloat(), 8f, 37f, 31f, 360f, 192f))
    for (size in listOf(false, true)) for (value in doubleArrayOf(-1.0, 0.0, 1.5, 35791395.0, Double.MAX_VALUE))
        println(LibraryRouter.retentionAmount(size, value))
    for (facts in 0..31) for (rate in listOf(0, 48000)) for (time in listOf(-1, 0, 3))
        for (bytes in listOf(-1L, 0L, 1L, 4097L, Long.MAX_VALUE))
            println(LibraryRouter.retentionForm(facts, rate, 4, time, 0, bytes, 0))
    println(LibraryRouter.route(0x484f0000, 0))
    for (facts in 0..16383) println(LibraryRouter.route(0x484f0001, facts))
    for (facts in 0..31) println(LibraryRouter.route(0x484f0002, facts))
    for (facts in 0..16383) for (sequence in -1L..1L)
        println(LibraryRouter.homeSnapshot(1, 1, sequence, 0, facts))
    for (saved in 0L..15L) {
        val initial = LibraryRouter.navigate(saved, 0, -1, 0f, 0f)
        for (event in intArrayOf(0, 1, 2, 4, 8, 1001, 1002, 1003, 1004)) {
            val state = LibraryRouter.navigate(initial, event, -1, 52f, 100f)
            println(state)
            for (bits in 0..63) {
                val facts = (bits and 15) or ((bits and 48) shl 4)
                println(LibraryRouter.navigate(state, 0x4c590001, facts, 0f, 0f))
            }
        }
    }
    for (flags in 0..255) for (elapsed in longArrayOf(-1L, 0L, 1L, 1001L, Long.MAX_VALUE))
        println(LibraryRouter.incident(0, flags, elapsed))
    for (flags in 0..31) println(LibraryRouter.incident(1, flags, 0L))
    for (delay in longArrayOf(500L, 1000L, 16000L, 30000L)) println(LibraryRouter.incident(2, 0, delay))
    for (facts in 0..255) println(LibraryRouter.route(0x4c530003, facts))
    for (facts in 0..511) println(LibraryRouter.route(0x4c530004, facts))
    for (old in intArrayOf(0, 48, 57, 80, 255)) for (holder in 0..63) for (facts in intArrayOf(0, 3, 12, 16, 511))
        println(LibraryRouter.route(0x4c530004, (old shl 16) or (holder shl 10) or 512 or facts))
    for (facts in 0..511) println(LibraryRouter.route(0x4c530006, facts))
    for (word in 0..255) println(LibraryRouter.route(0x4c530007, word))
    for (rows in intArrayOf(0, 1, 5, 512, 65535)) for (owners in intArrayOf(0, 1, 2, 3, 255, 256, 65535))
        println(LibraryRouter.route(0x4c530005, (rows shl 16) or owners))
    for (facts in 0..8191) {
        println(LibraryRouter.route(0x4c530001, facts))
        println(LibraryRouter.route(0x4c530002, facts))
    }
}

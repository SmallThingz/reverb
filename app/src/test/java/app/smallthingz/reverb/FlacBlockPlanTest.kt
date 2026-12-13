package app.smallthingz.reverb

import kotlin.math.roundToLong
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class FlacBlockPlanTest {
    @Test fun rawAndCodecBlocksMatchReleasedTimestampWindow() {
        val random = Random(163)
        val rates = intArrayOf(1, 8000, 22051, 44100, 48000, 96000, 655350)
        val total = 0xF_FFFF_FFFFL
        repeat(16384) {
            val rate = rates.random(random)
            val width = if (random.nextBoolean()) 2 else 4
            val stamp = random.nextLong(0, total * 1_000_000 / rate)
            val first = (stamp.toDouble() * rate / 1_000_000.0).roundToLong()
            val available = random.nextInt(1, 65537)
            val bytes = available * width
            val target = (first + random.nextInt(-5, 70000)).coerceIn(0, total)
            val remaining = random.nextLong(0, 100000).coerceAtMost(total - target)
            for (raw in listOf(true, false)) {
                val plan = FlacWire.slice(rate, total, width, stamp, bytes, target, remaining, raw)
                when {
                    first > total - available -> assertEquals(-2L, plan)
                    first > target -> assertEquals(-3L, plan)
                    else -> {
                        val skip = (target - first).coerceIn(0L, available.toLong())
                        val take = minOf(available - skip, remaining)
                        if (raw) {
                            assertEquals(first, plan ushr 17)
                            assertEquals(take, plan and 0x1ffff)
                        } else {
                            assertEquals(skip, plan ushr 32)
                            assertEquals(take, plan and 0xffffffffL)
                        }
                    }
                }
            }
        }
    }

    @Test fun eosSizesBoundsAndHalfFrameTiesAreNotInterchangeable() {
        fun codec(stamp: Long, bytes: Int, next: Long) =
            FlacWire.slice(500000, 65536, 4, stamp, bytes, next, 65536 - next, false)
        assertEquals(0L, codec(120, 0, 0)) // empty EOS is not a dropped frame
        assertEquals(-1L, codec(0, 1, 0))
        assertEquals(1L, codec(-1, 4, 0))
        assertEquals(-2L, codec(-2, 4, 0))
        assertEquals(-3L, codec(1, 4, 0))
        assertEquals(-2L, codec(131072, 4, 65536))
        assertEquals(65536L, FlacWire.slice(44100, 65536, 2, 0, 131072, 0, 65536, true))
        for (bytes in listOf(0, 3, 131074, Int.MAX_VALUE))
            assertEquals(-1L, FlacWire.slice(44100, 65536, 2, 0, bytes, 0, 65536, true))
    }
}

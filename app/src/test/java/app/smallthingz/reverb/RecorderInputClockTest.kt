package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RecorderInputClockTest {
    @Test fun rejectedReadNeverPublishesAStaleClockOrConfusesItWithTheMinimumLong() {
        val scratch = longArrayOf(42)
        assertNull(captureReadStartNanos(4, 4, 9, 44100, 8, scratch))
        assertEquals(42L, scratch.single())
        assertEquals(Long.MIN_VALUE, captureReadStartNanos(4, 4, Long.MIN_VALUE, 44100, 8, scratch))
        assertNull(captureReadStartNanos(3, 4, Long.MIN_VALUE, 44100, 8, scratch))
        assertNull(captureReadStartNanos(5, 4, Long.MAX_VALUE, 44100, Long.MAX_VALUE, scratch))
    }

    @Test fun readClockMatchesCheckedFloorMappingAtUnalignedRatesAndLargeFramePositions() {
        val scratch = LongArray(1)
        val random = kotlin.random.Random(904)
        for (rate in listOf(1, 11025, 44100, 48000, 192000, Int.MAX_VALUE)) {
            repeat(2048) {
                val first = random.nextLong(0, 40_000_000_000L)
                val captured = random.nextLong(0, 40_000_000_000L)
                val stamp = random.nextLong(1, Long.MAX_VALUE)
                val delta = first - captured
                val expected = try {
                    val whole = Math.multiplyExact(Math.floorDiv(delta, rate.toLong()), 1_000_000_000L)
                    val fraction = Math.floorMod(delta, rate.toLong()) * 1_000_000_000L / rate
                    Math.addExact(stamp, Math.addExact(whole, fraction))
                } catch (_: ArithmeticException) { null }
                assertEquals(expected, captureReadStartNanos(first, captured, stamp, rate, Long.MAX_VALUE, scratch))
            }
        }
    }
}

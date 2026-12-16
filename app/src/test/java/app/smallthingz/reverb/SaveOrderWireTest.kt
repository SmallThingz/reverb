package app.smallthingz.reverb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveOrderWireTest {
    @Test
    fun invalidCountsCannotTouchScratch() {
        val scratch = longArrayOf(Long.MIN_VALUE, -99, Long.MAX_VALUE)
        val before = scratch.copyOf()
        for (count in intArrayOf(Int.MIN_VALUE, -1, 2, Int.MAX_VALUE)) {
            assertFalse(CapturePolicy.orderSaves(scratch, count))
            assertArrayEquals(before, scratch)
        }
        assertTrue(CapturePolicy.orderSaves(scratch, 0))
        assertArrayEquals(before, scratch)
    }

    @Test
    fun signedTimeAndOriginalOrderSurviveBothSortPathsWithoutChangingTimestampsOrTail() {
        val keys = longArrayOf(Long.MAX_VALUE, Long.MIN_VALUE, -1, Long.MIN_VALUE, 1, 0, Long.MAX_VALUE)
        for (count in intArrayOf(1, 7, 128, 256, 257, 4096)) {
            val times = LongArray(count) { keys[it % keys.size] }
            val untouched = Long.MIN_VALUE + 11
            val scratch = LongArray(count * 2 + 3) { untouched }
            times.copyInto(scratch)
            val expected = times.indices.sortedWith(compareByDescending<Int> { times[it] }.thenBy { it })
                .map(Int::toLong).toLongArray()
            assertTrue(CapturePolicy.orderSaves(scratch, count))
            assertArrayEquals(times, scratch.copyOfRange(0, count))
            assertArrayEquals(expected, scratch.copyOfRange(count, count * 2))
            assertArrayEquals(LongArray(3) { untouched }, scratch.copyOfRange(count * 2, scratch.size))
        }
    }
}

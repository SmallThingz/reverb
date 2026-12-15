package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

/** Differential checks against the frozen fine-seek and boundary fixtures. */
class InlineTransportTest {
    private class Player(duration: Int) {
        val words = longArrayOf(0, 0, 0, duration.toLong(), 0, duration.toLong(), Double.NaN.toRawBits())
        fun run(event: Int, value: Long = 0L, allow: Boolean = false, arg: Int = 0) =
            PlaybackWire.step(words, 0x4900 or event, value, allow, arg)
        fun prepare() { run(1); run(2, words[1], arg = words[3].toInt()) }
    }

    @Test fun committedAndPredictedMotionUsesTheExactReleasedRemainder() {
        for (length in listOf(1, 49, 50, 51, 600, 30_000, Int.MAX_VALUE)) {
            for (target in InlineFineSeekTarget.entries) {
                val p = Player(length)
                if (target != InlineFineSeekTarget.PLAYHEAD) p.prepare()
                p.run(22, arg = target.ordinal)
                p.run(16)
                val old = InlineFineSeekPosition()
                var values = InlineFineSeekValues(0, 0, length)
                val deltas = floatArrayOf(0.0002f, -0.0001f, 0.0004f, 0.03f, 4f, -0.567f, -1e10f, 1e10f, -0.0015f)
                repeat(100) { index ->
                    val delta = deltas[index % deltas.size]
                    val expected = projectInlineFineSeekPosition(old, values, target, delta, length)
                    val before = p.words.copyOf()
                    assertEquals(expected, Double.fromBits(p.run(20, arg = delta.toRawBits())) / 1000.0, 0.0)
                    assertArrayEquals(before, p.words)
                    values = adjustInlineFineSeekPosition(old, values, target, delta, length)
                    p.run(19, arg = delta.toRawBits())
                    val cursor = when (target) {
                        InlineFineSeekTarget.PLAYHEAD -> values.cursorMillis
                        InlineFineSeekTarget.TRIM_START -> values.startMillis
                        InlineFineSeekTarget.TRIM_END -> values.endMillis
                    }
                    assertEquals(cursor.toLong(), p.words[2])
                    assertEquals(values.startMillis.toLong(), p.words[4])
                    assertEquals(values.endMillis.toLong(), p.words[5])
                }
            }
        }
    }

    @Test fun oldEpochCannotRestartOrSettleAReplacementPreview() {
        val p = Player(30_000)
        p.prepare()
        p.run(9, allow = true, arg = 500)
        val stale = p.words[1]
        p.run(12, stale)
        p.run(6, arg = 1700)
        p.run(9, allow = true, arg = 2500)
        val current = p.words[1]
        val before = p.words.copyOf()
        for (event in 11..15) assertEquals(0L, p.run(event, stale, arg = 9900))
        assertArrayEquals(before, p.words)
        p.run(12, current)
        p.run(11, current, arg = 3500)
        assertEquals(3500L, p.words[2])
        p.run(13, current)
        assertEquals(30000L, p.words[2])
        for (event in 11..15) assertEquals(0L, p.run(event, current, arg = 100))
    }
}

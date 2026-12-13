package app.smallthingz.reverb

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class ExportSelectionTest {
    @Test fun liveQuickTailAndSnapshotClippingMatchReleasedCoordinates() {
        val rnd = Random(743)
        val durations = doubleArrayOf(-0.0, 0.0, Double.MIN_VALUE, 1.25, 11_185.0 - 1.0 / 48000, Double.MAX_VALUE)
        repeat(4096) { i ->
            val duration = if (i % 2 == 0) durations.random(rnd) else rnd.nextDouble(1e8)
            val end = duration.toFloat()
            val choices = floatArrayOf(-0f, 0f, -1f, 1f, Float.NaN, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Math.nextDown(end), end, Math.nextUp(end), Float.fromBits(rnd.nextInt()))
            val a = choices.random(rnd)
            val b = choices.random(rnd)
            val limit = doubleArrayOf(0.0, 60.0, 11_185.0, Double.POSITIVE_INFINITY).random(rnd)
            fun check(mode: ExportSelection, first: Float, left: Double, right: Double) {
                val to = right.coerceAtLeast(left)
                withExportRange(mode, duration, first, b, limit) { start, stop ->
                    assertEquals(maxOf(left, to - limit).toBits(), start.toBits())
                    assertEquals(to.toBits(), stop.toBits())
                }
            }
            fun exact(value: Float) = if (value == end) duration else value.toDouble().coerceIn(0.0, duration)
            val valid = a.isFinite() && b.isFinite() && duration > 0.0
            check(ExportSelection.SNAPSHOT, a, if (valid) exact(a) else 0.0,
                if (valid) maxOf(exact(a), exact(b)) else 0.0)
            val start = a.toDouble().coerceIn(0.0, duration)
            check(ExportSelection.LIVE, a, start, b.toDouble().coerceIn(start, duration))
            check(ExportSelection.TAIL, a, maxOf(0.0, duration - a.toDouble().coerceAtLeast(0.0)), duration)
            val seconds = rnd.nextInt(1, 86401)
            check(ExportSelection.QUICK, seconds.toFloat(), maxOf(0.0, duration - seconds), duration)
        }
    }
}

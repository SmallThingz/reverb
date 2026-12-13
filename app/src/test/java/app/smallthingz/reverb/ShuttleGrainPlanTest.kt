package app.smallthingz.reverb

import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test

class ShuttleGrainPlanTest {
    @Test fun projectionSeekHandoffAndDeadlineDecisionsMatchOriginalWorker() {
        val rng = Random(0x712feL)
        val rates = floatArrayOf(.05f, .25f, .499999f, .5f, .99f, 1f, 1.01f, 1.6f, 2f, 8f, 4096f)
        val ages = longArrayOf(-1L, 0L, 7_999_999L, 8_000_000L, 23_999_999L, 24_000_000L, 60_000_000L)
        val interval = LongArray(ShuttlePcmNative.GRAIN_WORDS)
        repeat(12_000) { index ->
            val rate = rates[index % rates.size] * if (rng.nextBoolean()) 1 else -1
            val direction = if (rate > 0f) 1 else -1
            val lower = rng.nextDouble() * 100_000
            val upper = lower + when (index % 7) { 0 -> 0.0; 1 -> .001; 2 -> .024; else -> rng.nextDouble() }
            val target = when (index % 5) { 0 -> lower; 1 -> upper; else -> lower + (upper - lower) * rng.nextDouble() }
            val age = ages[rng.nextInt(ages.size)]
            val since = ages[rng.nextInt(ages.size)]
            val primed = rng.nextBoolean()
            val prior = when (index % 8) {
                0 -> null; 1 -> lower; 2 -> upper; 3 -> target - direction * .064
                4 -> target - direction * .016; else -> target + rng.nextDouble() * .2 - .1
            }
            val held = prior?.takeIf { rng.nextInt(5) == 0 }
            val oldEdge = prior?.takeIf { held == null && rng.nextInt(4) == 0 }
            val continuous = shuttleUsesContinuousGrains(rate)
            val sparse = abs(rate) < 1f && !continuous
            val cadenced = continuous || sparse
            val fresh = age in 0L until 24_000_000L
            val projected = if (cadenced && fresh) shuttleUnityTargetSeconds(target, rate, 0, age).coerceIn(lower, upper) else target
            val reset = fresh && held == null && shuttleSourceRequiresReanchor(prior, projected, rate)
            val previous = if (reset) null else prior
            val settled = if (reset) null else oldEdge
            val atBoundary = settled != null && (if (direction > 0) settled >= upper else settled <= lower)
            val anchor = when {
                atBoundary || (!fresh && primed) -> null
                held != null -> held.coerceIn(lower, upper)
                settled != null -> settled.takeIf { (it - projected) * direction <= if (cadenced) .008 * abs(rate) else 0.0 }
                cadenced -> nextContinuousShuttleGrainAnchorSeconds(previous, projected, rate)?.coerceIn(lower, upper)
                else -> nextShuttleSourceAnchorSeconds(previous, target, rate)
            }
            val hz = when (index % 3) { 0 -> 44_100; 1 -> 48_000; else -> 96_000 }
            val native = index % 2 == 0
            val cachedStart = if (index % 5 == 0) Double.NaN else maxOf(lower, target - .12)
            val cachedEnd = if (index % 4 == 0) target else minOf(upper, target + .12)
            val tail = prior?.takeIf { index % 3 != 0 }
            interval.fill(-1L)
            val result = ShuttlePcmNative.grainStep(target, lower, upper, rate, shuttleAudibleSpeed(rate),
                continuous, age, since, primed, prior ?: Double.NaN, held ?: Double.NaN, oldEdge ?: Double.NaN,
                hz, native, cachedStart, cachedEnd, tail ?: Double.NaN, interval)
            fun flag(mask: Int) = result and mask != 0
            assertEquals(fresh, flag(ShuttlePcmNative.FRESH))
            assertEquals(reset, flag(ShuttlePcmNative.RESET))
            assertEquals(anchor == null, flag(ShuttlePcmNative.WAIT))
            if (anchor == null) {
                assertTrue(interval.all { it == -1L })
                val late = sparse && since >= 8_000_000 && sparseShuttleWaitExceedsOverlap(previous, projected, rate)
                assertEquals(!fresh || late, flag(ShuttlePcmNative.FINISH))
                assertEquals(cadenced && fresh, flag(ShuttlePcmNative.SHORT_WAIT))
            } else {
                val preserve = held != null || settled != null || cadenced && previous != null
                val duration = shuttleSourceGrainSeconds(rate)
                val from = if (rate < 0f) (anchor - duration).coerceAtLeast(lower)
                    else if (preserve) anchor else minOf(anchor, upper - duration).coerceAtLeast(lower)
                val to = if (rate > 0f) (from + duration).coerceAtMost(upper)
                    else if (preserve) anchor else maxOf(anchor, lower + duration).coerceAtMost(upper)
                val completed = shuttleAnchorAfterGrain(anchor - lower, from - lower, to - lower, upper - lower, rate) + lower
                val boundary = completed != anchor || rate > 0f && to >= upper || rate < 0f && from <= lower
                val late = sparse && sparseShuttleWaitExceedsOverlap(anchor, projected + rate * .008, rate)
                assertEquals(boundary, flag(ShuttlePcmNative.BOUNDARY))
                assertEquals(!fresh || boundary || late, flag(ShuttlePcmNative.ISOLATE))
                val refill = cachedStart.isNaN() || from < cachedStart - .5 / hz || to > cachedEnd + .5 / hz
                val first = (anchor - .136).coerceAtLeast(lower)
                val aligned = maxOf(floor(first * hz), ceil(lower * hz)) / hz
                val origin = if (!refill) cachedStart else if (native && aligned in lower..from) aligned else first
                val nominal = (((if (rate >= 0) from else to) - origin) * hz).roundToInt()
                val retained = if (reset || tail == null) 0.0 else abs((tail - origin) * hz - nominal)
                val slip = abs(abs(rate) - shuttleAudibleSpeed(rate)) * .016 * hz
                val shift = if (continuous && (abs(rate) != 1f || retained >= .5))
                    ceil(maxOf(slip * 2, retained)).toInt() + 2 else 0
                assertArrayEquals(longArrayOf(anchor.toRawBits(), from.toRawBits(), to.toRawBits(),
                    completed.toRawBits(), (if (refill) origin else Double.NaN).toRawBits(),
                    (if (refill) (anchor + .136).coerceAtMost(upper) else Double.NaN).toRawBits(),
                    shift.toLong()), interval)
            }
        }
    }

    @Test fun cacheEdgesIncludeExactlyHalfAFrameButNotTheNextUlp() {
        val interval = LongArray(ShuttlePcmNative.GRAIN_WORDS)
        val start = .25
        val end = start + .024
        for (hz in intArrayOf(44_100, 48_000, 96_000)) {
            val first = start + .5 / hz
            val last = end - .5 / hz
            fun hit(left: Double, right: Double): Boolean {
                val flags = ShuttlePcmNative.grainStep(start, 0.0, 1.0, 1f, 1f, true, 0, -1,
                    false, Double.NaN, Double.NaN, Double.NaN, hz, true, left, right, Double.NaN, interval)
                assertEquals(0, flags and ShuttlePcmNative.WAIT)
                return Double.fromBits(interval[4]).isNaN()
            }
            assertTrue(hit(first, last))
            assertFalse(hit(Math.nextUp(first), last))
            assertFalse(hit(first, Math.nextDown(last)))
        }
    }
}

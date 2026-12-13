package app.smallthingz.reverb

import java.util.Random
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class ShuttleGrainPlanTest {
    @Test fun projectionSeekHandoffAndDeadlineDecisionsMatchOriginalWorker() {
        val rng = Random(0x712feL)
        val rates = floatArrayOf(.05f, .25f, .499999f, .5f, .99f, 1f, 1.01f, 1.6f, 2f, 8f, 4096f)
        val ages = longArrayOf(-1L, 0L, 7_999_999L, 8_000_000L, 23_999_999L, 24_000_000L, 60_000_000L)
        val interval = LongArray(4)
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
            interval.fill(-1L)
            val result = ShuttlePcmNative.grainStep(target, lower, upper, rate, shuttleAudibleSpeed(rate),
                continuous, age, since, primed, prior ?: Double.NaN, held ?: Double.NaN, oldEdge ?: Double.NaN, interval)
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
                assertArrayEquals(longArrayOf(anchor.toRawBits(), from.toRawBits(), to.toRawBits(), completed.toRawBits()), interval)
            }
        }
    }
}

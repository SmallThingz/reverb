package app.smallthingz.reverb

import kotlin.math.abs
import kotlin.math.log2
import org.junit.Assert.*
import org.junit.Test

class ShuttleCommandTest {
    @Test fun aDirectionChangeRestartsButContractedBoundsOnlyRetireTheQueue() {
        var ticks = 0L
        var previous: ShuttleCommand? = null
        fun update(rate: Float, start: Double = 1.0): ShuttleCommand =
            ShuttleCommand(Double.NaN, rate, start, 10.0, previous) { ++ticks }.also { previous = it }

        val first = update(1f)
        assertEquals(0L, first.transportEpoch)
        assertEquals(1L, first.observedNanos)
        assertEquals(0.0, first.positionSeconds, 0.0)
        val tightened = update(1f, 1.25)
        assertTrue(tightened.motion.retires)
        assertFalse(tightened.motion.reverses)
        assertEquals(1L, tightened.transportEpoch)
        assertFalse(update(Float.NEGATIVE_INFINITY).motion.retires)
        assertEquals((-0f).toRawBits(), update(-0f).rate.toRawBits())
        val reversed = update(-Float.MAX_VALUE)
        assertTrue(reversed.motion.reverses)
        assertEquals(-4096f, reversed.rate, 0f)
        assertEquals(2L, reversed.transportEpoch)
        assertEquals(5L, reversed.observedNanos)
        assertEquals(5L, ticks)
        assertTrue(first.motion.unity)
        assertFalse(reversed.motion.unity)
        assertTrue(ShuttleCommand::class.java.declaredFields.none {
            it.type == ShuttleCommand::class.java || it.type == Function0::class.java
        })
    }

    @Test fun renderingAndGestureRatesPreserveFloatBitsAndHopThresholds() {
        val random = java.util.Random(27L)
        val edges = floatArrayOf(0f, -0f, .5f, .49999997f, .9999f, 1f, 1.0001f, 1.5f, 4096f,
            Float.MAX_VALUE, Float.NaN, Float.NEGATIVE_INFINITY)
        repeat(16_384) { trial ->
            val rate = when {
                trial < edges.size -> edges[trial]
                trial % 2 == 0 -> Float.fromBits(random.nextInt())
                else -> random.nextFloat() * 6 - 3
            }
            val bounded = if (rate.isFinite()) rate.coerceIn(-4096f, 4096f) else 0f
            val motion = ShuttleCommand(0.0, rate, 0.0, 1.0, null) { 0L }.motion
            assertEquals(bounded.toRawBits(), motion.rate.toRawBits())
            fun pitch(speed: Float) = if (!speed.isFinite() || speed <= 1f) 1f
                else (1f + log2(speed) * 0.06f).coerceAtMost(3f)
            val speed = abs(bounded)
            val pitch = pitch(speed)
            assertEquals(pitch.toRawBits(), motion.pitch.toRawBits())
            assertEquals(pitch(abs(rate)).toRawBits(), shuttleAudibleSpeed(rate).toRawBits())
            assertEquals(abs(speed - 1f) <= .0001f, motion.unity)
            assertEquals(abs(speed.toDouble() - pitch) * .016 <= pitch * .008, motion.continuous)
        }
    }
}

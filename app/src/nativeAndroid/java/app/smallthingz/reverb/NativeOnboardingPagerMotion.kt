package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.OnboardingViewport
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.exp

/** One Start-snap fling. Distances and delivered deltas are logical pixels. */
internal class NativeOnboardingPagerMotion(
    private val distancePx: Float,
    physicalVelocityX: Float,
    rtl: Boolean,
) {
    private val sign = if (rtl) 1f else -1f
    private val initialVelocity = physicalVelocityX * sign
    // Critical damping, stiffness 400, unit mass: displacement = (a + b*t) exp(-20*t).
    private val a = -distancePx.toDouble()
    private val b = initialVelocity + 20.0 * a
    private val extremum = if (b == 0.0) 0.0 else initialVelocity / (20.0 * b)
    private var previousFrame: Long? = null
    private var playTimeNanos = 0.0
    private var sampledVelocity = initialVelocity
    private var consumedPx = 0f
    private var residual: Float? = null

    val remainingDistancePx: Float get() = distancePx - consumedPx

    private fun displacement(seconds: Double) = (a + b * seconds) * exp(-20.0 * seconds)

    // The released duration is the last crossing of the one-pixel threshold, in whole ms.
    private fun settledBy(seconds: Double): Boolean =
        abs(displacement(seconds)) <= 1.0 && (extremum <= seconds || abs(displacement(extremum)) <= 1.0)

    /** Null requests another frame. A terminal result is signed physical X velocity in px/s. */
    fun frame(frameTimeNanos: Long, durationScale: Float, consumeLogicalDelta: (Float) -> Float): Float? {
        residual?.let { return it }
        require(durationScale >= 0f)
        val snap = durationScale == 0f
        val previous = previousFrame
        previousFrame = frameTimeNanos
        if (!snap && previous != null) {
            playTimeNanos += (frameTimeNanos - previous).coerceAtLeast(0L) / durationScale.toDouble()
        }
        val millis = playTimeNanos.toFloat().toLong() / 1_000_000L
        val seconds = millis / 1000.0
        val settled = settledBy(seconds + .001)
        val value = if (snap || settled) distancePx else (distancePx + displacement(seconds)).toFloat()
        if (!snap) {
            sampledVelocity = if (settled) 0f else
                ((initialVelocity - 20.0 * b * seconds) * exp(-20.0 * seconds)).toFloat()
        }
        val bounded = OnboardingViewport.coerceAnimationValue(value, distancePx)
        val delta = bounded - consumedPx
        val used = try {
            consumeLogicalDelta(delta)
        } catch (_: CancellationException) {
            return finish(false)
        }
        consumedPx += used
        if (snap) return finish(used == delta)
        if (settled || bounded != value || abs(delta - used) > .5f) return finish(remainingDistancePx == 0f)
        return null
    }

    private fun finish(consumed: Boolean): Float {
        val velocity = if (consumed) 0f else sign * OnboardingViewport.coerceAnimationValue(sampledVelocity, initialVelocity)
        residual = velocity
        return velocity
    }
}

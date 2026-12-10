package app.smallthingz.reverb

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** Critically damped slide and fade, stiffness 400, with independent visibility thresholds. */
internal class NativeFeedbackVisibilityMotion {
    private class Spring(val threshold: Double) {
        var value = 0.0
        var velocity = 0.0
        var goal = 0.0
        val moving get() = value != goal || velocity != 0.0

        fun step(seconds: Double, snap: Boolean) {
            val delta = value - goal
            val slope = velocity + 20 * delta
            val decay = exp(-20 * seconds)
            value = goal + (delta + slope * seconds) * decay
            velocity = (velocity - 20 * slope * seconds) * decay
            if (snap || abs(value - goal) < threshold && abs(velocity) < threshold * 20) {
                value = goal
                velocity = 0.0
            }
        }
    }

    private val fade = Spring(.01)
    private val slide = Spring(1.0)
    private var previous: Long? = null
    var composed = false
        private set
    val alpha get() = fade.value.toFloat().coerceIn(0f, 1f)
    val offsetY get() = slide.value.roundToInt()
    val offsetX get() = 0
    val running get() = composed && (fade.moving || slide.moving)

    fun target(visible: Boolean, contentHeight: Int) {
        if (!composed && !visible) return
        if (!running) previous = null
        if (!composed) slide.value = (contentHeight / 2).toDouble()
        composed = true
        fade.goal = if (visible) 1.0 else 0.0
        slide.goal = if (visible) 0.0 else (contentHeight / 2).toDouble()
        if (!visible && !running) reset()
    }

    fun frame(timeNanos: Long, durationScale: Float) {
        if (!running) return
        val elapsed = timeNanos - (previous ?: timeNanos)
        previous = timeNanos
        val seconds = if (durationScale > 0f) elapsed.coerceAtLeast(0) / (1e9 * durationScale) else 0.0
        fade.step(seconds, durationScale == 0f)
        slide.step(seconds, durationScale == 0f)
        if (!running && fade.goal == 0.0) reset()
    }

    fun reset() {
        composed = false
        previous = null
        fade.goal = 0.0
        slide.goal = 0.0
        fade.step(0.0, true)
        slide.step(0.0, true)
    }
}

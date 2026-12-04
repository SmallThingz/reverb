package app.smallthingz.reverb

import android.hardware.SensorManager
import android.view.Choreographer
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

/** The catalog's page spring and Android spline share one frame request and measured consumer. */
internal class NativeCatalogScrollMotion(
    density: Float,
    private val clock: NativeWaveformClock,
    private val durationScale: () -> Float,
    private val beginNestedScroll: () -> Unit,
    private val endNestedScroll: () -> Unit,
    private val consumePhysical: (Float) -> Float,
    private val flingAtEdge: (Int) -> Unit,
) {
    private val friction = ViewConfiguration.getScrollFriction() *
        (SensorManager.GRAVITY_EARTH * 39.37f * density * 160f * .84f)
    private var pending: Choreographer.FrameCallback? = null
    val running get() = pending != null

    fun cancel() {
        val active = pending ?: return
        pending = null
        clock.remove(active)
        endNestedScroll()
    }

    fun page(distance: Float) {
        start(distance, null)
    }

    fun fling(velocity: Int) {
        if (abs(velocity.toLong()) <= 1L) { cancel(); return }
        val deceleration = ln((.35 * abs(velocity.toDouble())) / friction)
        val duration = (1000 * exp(deceleration / (rate - 1))).toLong().coerceAtLeast(1)
        val distance = (friction * exp(rate / (rate - 1) * deceleration)).toFloat() * velocity.toFloat().sign
        start(distance, duration)
    }

    private fun start(target: Float, durationMillis: Long?) {
        cancel()
        durationScale() // Warm Android's scale read before the first display callback.
        var previousTime: Long? = null
        var playNanos = 0.0
        var consumed = 0f
        val frame = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (pending !== this) return
                val scale = durationScale()
                val interval = (time - (previousTime ?: time)).coerceAtLeast(0)
                previousTime = time
                if (scale > 0f) playNanos += interval.toDouble() / scale
                val millis = (playNanos / 1_000_000).toLong()
                val value = when {
                    scale <= 0f -> target
                    durationMillis != null -> {
                        val t = (millis.toFloat() / durationMillis).coerceIn(0f, 1f) * 100
                        val i = t.toInt()
                        if (i == 100) target else target * (spline[i] + (t - i) * (spline[i + 1] - spline[i]))
                    }
                    else -> {
                        val t = sqrt(1500.0) * millis / 1000.0
                        val remaining = target * (1 + t) * exp(-t)
                        if (abs(remaining) <= .01) target else (target - remaining).toFloat()
                    }
                }
                val delta = value - consumed
                val used = -consumePhysical(-delta)
                if (pending !== this) return
                consumed += used
                val hitEdge = abs(delta - used) > .5f
                if (value == target || hitEdge) {
                    pending = null
                    try {
                        if (hitEdge && durationMillis != null && scale > 0f) {
                            // Velocity of the spline where scrolling actually stopped, even when
                            // this frame crossed the boundary partway through its displacement.
                            val fraction = (consumed / target).coerceIn(0f, 1f)
                            val found = spline.binarySearch(fraction)
                            val index = (if (found >= 0) found else -found - 2).coerceIn(0, 99)
                            val velocity = target * (spline[index + 1] - spline[index]) * 100_000f / durationMillis
                            flingAtEdge(velocity.roundToInt())
                        }
                    } finally { endNestedScroll() }
                } else clock.post(this)
            }
        }
        pending = frame
        beginNestedScroll()
        if (pending === frame) clock.post(frame)
    }

    private companion object {
        val rate = ln(.78) / ln(.9)

        // Android OverScroller's 100-sample cubic spline (AOSP, Apache License 2.0).
        // Keep its time-zero table entry and its interpolation between samples.
        val spline by lazy {
            var lower = 0f
            FloatArray(101) { i ->
                if (i == 100) 1f else {
                    var upper = 1f
                    var x: Float
                    var coefficient: Float
                    while (true) {
                        x = (lower + upper) / 2f
                        coefficient = 3f * x * (1f - x)
                        val time = coefficient * ((1f - x) * .175f + x * .35f) + x * x * x
                        if (abs(time - i / 100f) < .00001f) break
                        if (time < i / 100f) lower = x else upper = x
                    }
                    coefficient * ((1f - x) * .5f + x) + x * x * x
                }
            }
        }
    }
}

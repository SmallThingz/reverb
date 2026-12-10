package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.IBinder
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import kotlin.math.sqrt

/** Body center and radius are frozen in window pixels while the outgoing capture control is mounted. */
internal data class NativeHomeRangeSource(val cx: Float, val cy: Float, val radius: Float, val window: IBinder)

internal class NativeHomeRangeOpening(private val target: View, private val requestSamples: () -> Unit) {
    private var pending: NativeHomeRangeSource? = null
    private var layer: ViewGroup? = null
    private var body: Material? = null
    private var animation: ValueAnimator? = null
    private var ready = false
    private var played = false
    val blocking get() = pending != null || (body?.progress ?: 1f) < 1f

    fun yieldToInput() {
        if (!blocking && body != null) cancel()
    }

    fun prepare(source: NativeHomeRangeSource?) {
        if (!played) pending = source
    }

    /** Called by measured attachment/layout, including when the target already has a size. */
    fun readyToSample(): Boolean {
        val source = pending ?: return body == null || ready
        pending = null
        played = true
        val host = target.rootView.findViewById<ViewGroup>(android.R.id.content)
        if (host == null || source.window != target.windowToken || !ValueAnimator.areAnimatorsEnabled()) return true
        val value = TypedValue()
        val color = if (target.context.theme.resolveAttribute(android.R.attr.colorAccent, value, true)) {
            if (value.resourceId != 0) target.context.getColorStateList(value.resourceId).defaultColor else value.data
        } else android.graphics.Color.WHITE
        val shape = Material(source, host, color)
        layer = host
        body = shape
        shape.setBounds(0, 0, host.width, host.height)
        target.alpha = 0f
        host.overlay.add(shape)
        animate(760L, { progress ->
            shape.progress = progress
            if (!ready && progress >= .96f) {
                ready = true
                requestSamples()
            }
        }) { revealIfReady() }
        return false
    }

    fun samplesAvailable(values: FloatArray) {
        val shape = body ?: return
        if (shape.samples == null) shape.samples = values
        revealIfReady()
    }

    private fun revealIfReady() {
        val shape = body ?: return
        if (animation != null || shape.progress < 1f || shape.samples == null) return
        animate(140L, { shape.reveal = it }) { cancel() }
    }

    private fun animate(millis: Long, frame: (Float) -> Unit, complete: () -> Unit) {
        val next = ValueAnimator.ofFloat(0f, 1f)
        animation = next
        next.duration = millis
        next.interpolator = LinearInterpolator()
        next.addUpdateListener {
            frame(it.animatedValue as Float)
            body?.invalidateSelf()
        }
        next.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animator: Animator) {
                if (animation !== animator) return
                animation = null
                complete()
            }
        })
        next.start()
    }

    fun cancel() {
        pending = null
        val previous = animation
        animation = null
        previous?.cancel()
        body?.let { layer?.overlay?.remove(it) }
        body = null
        layer = null
        target.alpha = 1f
    }

    /** A single path from the measured circle to the selected snapshot's envelope. */
    private inner class Material(
        val source: NativeHomeRangeSource, val host: ViewGroup, color: Int,
    ) : Drawable() {
        var progress = 0f
        var reveal = 0f
        var samples: FloatArray? = null
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color }
        private val path = Path()
        private val origin = IntArray(2)
        private val destination = IntArray(2)
        override fun draw(canvas: Canvas) {
            host.getLocationInWindow(origin)
            target.getLocationInWindow(destination)
            val t = progress * progress * (3 - 2 * progress)
            fun mix(a: Float, b: Float) = a + (b - a) * t
            val cx = mix(source.cx, destination[0] + target.width * .5f) - origin[0]
            val cy = mix(source.cy, destination[1] + target.height * .5f) - origin[1]
            val radius = source.radius
            if (t == 0f) {
                canvas.drawCircle(cx, cy, radius, pen)
                return
            }
            val halfWidth = mix(radius, target.width * .5f)
            val signal = samples
            fun amplitude(i: Int): Float {
                val u = i / 128f
                val x = 2 * u - 1
                val circle = radius * sqrt((1 - x * x).coerceAtLeast(0f))
                var level = 0f
                if (signal != null && signal.isNotEmpty()) {
                    val values = signal
                    val index = u * values.lastIndex
                    val left = index.toInt()
                    level = values[left] + (values[(left + 1).coerceAtMost(values.lastIndex)] - values[left]) * (index - left)
                }
                return mix(circle, target.height * (.035f + .44f * reveal * level))
            }
            path.rewind()
            for (i in 0..128) {
                val x = cx + halfWidth * (i / 64f - 1f)
                val y = cy - amplitude(i)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            for (i in 128 downTo 0) path.lineTo(cx + halfWidth * (i / 64f - 1f), cy + amplitude(i))
            path.close()
            canvas.drawPath(path, pen)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

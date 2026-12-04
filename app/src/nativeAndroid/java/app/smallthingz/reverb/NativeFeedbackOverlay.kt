package app.smallthingz.reverb

import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.annotation.Keep
import kotlin.math.roundToInt

/** A window sibling of the scrolling route, measured within the inset host's available space. */
@Keep
internal class NativeFeedbackOverlay(private val host: FrameLayout) {
    private var card: FrameLayout? = null
    private var current: FeedbackEvent? = null
    private var currentDark = false
    private var home = false

    private val motion = NativeFeedbackVisibilityMotion()
    private val clock = Choreographer.getInstance()
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(timeNanos: Long) {
            motion.frame(timeNanos, ValueAnimator.getDurationScale())
            applyPose()
            if (motion.running) clock.postFrameCallback(this)
        }
    }

    private fun applyPose() {
        card?.apply {
            alpha = motion.alpha
            translationX = motion.offsetX.toFloat()
            translationY = motion.offsetY.toFloat()
        }
    }

    private fun target(visible: Boolean, height: Int) {
        motion.target(visible, height)
        applyPose()
        clock.removeFrameCallback(frame)
        if (motion.running) clock.postFrameCallback(frame)
    }

    fun reset() {
        clock.removeFrameCallback(frame)
        motion.reset()
        card?.let(host::removeView)
        card = null
        current = null
    }

    fun bind(event: FeedbackEvent?, route: String, dark: Boolean) {
        if (event == current && (event == null || (currentDark == dark && home == (route == "home")))) return
        val next = event?.let {
            val density = host.resources.displayMetrics.density
            fun dp(value: Int) = (density * value).roundToInt()
            FrameLayout(host.context).apply {
                ReverbAndroidRuntime.ensureLoaded()
                mount(this, it.message, it.tone.name, dark, density)
                layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                    setMargins(dp(18), 0, dp(18), dp(if (route == "home") 104 else 20))
                }
            }
        }
        card?.let(host::removeView)
        card = next
        if (next == null) {
            target(false, 0)
        } else {
            applyPose()
            next.addOnLayoutChangeListener { view, _, top, _, bottom, _, _, _, _ ->
                if (card === view) target(true, bottom - top)
            }
            host.addView(next)
        }
        current = event
        currentDark = dark
        home = route == "home"
    }

    private external fun mount(parent: FrameLayout, message: String, tone: String, dark: Boolean, density: Float)
}

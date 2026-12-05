package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.DialogFeedbackJni
import app.smallthingz.nativecomponents.reverb.FeedbackVisibilityMotion
import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.annotation.Keep
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/** General feedback stays in shell coordinates while the panel compositor moves its pages. */
@Keep
internal class NativeFeedbackOverlay(private val host: FrameLayout) {
    private var card: FrameLayout? = null
    private var current: FeedbackEvent? = null
    private var currentDark = false
    private var placementRoute = "home"
    private var navigationBottom = 0

    private val motion = FeedbackVisibilityMotion()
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

    private fun place(view: FrameLayout) {
        val density = host.resources.displayMetrics.density
        val side = (18 * density).roundToInt()
        val panel = placementRoute == "library" || placementRoute == "incidents"
        val bottom = ((if (placementRoute == "home") 104 else 20) * density).roundToInt() +
            if (panel) navigationBottom else 0
        val params = view.layoutParams as FrameLayout.LayoutParams
        if (params.leftMargin != side || params.rightMargin != side || params.bottomMargin != bottom) {
            params.setMargins(side, 0, side, bottom)
            view.layoutParams = params
        }
    }

    fun bind(event: FeedbackEvent?, route: String, dark: Boolean) {
        placementRoute = route
        if (event == current && (event == null || currentDark == dark)) {
            card?.let(::place)
            return
        }
        val next = event?.let {
            val density = host.resources.displayMetrics.density
            FrameLayout(host.context).apply {
                ReverbAndroidRuntime.ensureLoaded()
                DialogFeedbackJni.mountFeedback(this, it.message, it.tone.name, dark, density)
                layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            }
        }
        card?.let(host::removeView)
        card = next
        if (next == null) {
            target(false, 0)
        } else {
            val bars = WindowInsetsCompat.Type.navigationBars()
            navigationBottom = ViewCompat.getRootWindowInsets(host)?.getInsets(bars)?.bottom ?: 0
            place(next)
            ViewCompat.setOnApplyWindowInsetsListener(next) { _, insets ->
                if (next === card) {
                    navigationBottom = insets.getInsets(bars).bottom
                    place(next)
                }
                insets
            }
            applyPose()
            next.addOnLayoutChangeListener { view, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (card === view && (!motion.composed || bottom - top != oldBottom - oldTop)) target(true, bottom - top)
            }
            host.addView(next)
        }
        current = event
        currentDark = dark
    }
}

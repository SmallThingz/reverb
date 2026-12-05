package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator
import androidx.activity.BackEventCompat
import kotlin.math.roundToLong

/** Identity distinguishes two gestures on the same pair of pages. */
internal class NativeOnboardingBackPhase(val source: Int, val previous: Int, val edge: Int)

internal interface NativeOnboardingBackOwner {
    fun backSource(): Int?
    fun beginBackPhase(phase: NativeOnboardingBackPhase): Boolean
    fun ownsBackPhase(phase: NativeOnboardingBackPhase): Boolean
    fun endBackPhase(phase: NativeOnboardingBackPhase, commit: Boolean)
}

internal interface NativeOnboardingBackViewport {
    fun prepareBack(source: Int): Boolean
    fun showBackPhase(phase: NativeOnboardingBackPhase, progress: Float): Boolean
    fun endBackPhase(phase: NativeOnboardingBackPhase, page: Int)
}

internal class NativeOnboardingBack(
    private val screen: NativeOnboardingBackOwner,
    private val mounted: () -> NativeOnboardingBackViewport?,
) {
    private class Gesture(val phase: NativeOnboardingBackPhase, val viewport: NativeOnboardingBackViewport) {
        var progress = 0f
        var invoked = false
    }

    private var active: Gesture? = null
    private var animator: ValueAnimator? = null
    private var ending = false
    private var revokedDuringEnd = false

    fun start(event: BackEventCompat): Boolean {
        if (ending) return true
        clear()
        return begin(event.swipeEdge, event.progress)
    }

    private fun begin(edge: Int, progress: Float): Boolean {
        // Sample the settled source before either owner can cancel an ordinary page animation.
        val source = screen.backSource()?.takeIf { it > 0 } ?: return false
        val viewport = mounted() ?: return false
        val ready = viewport.prepareBack(source)
        if (active != null || ending) return true
        if (!ready || mounted() !== viewport || screen.backSource() != source) return false
        val gesture = Gesture(NativeOnboardingBackPhase(source, source - 1, edge), viewport)
        active = gesture
        if (screen.beginBackPhase(gesture.phase)) {
            paint(gesture, progress)
        } else if (active === gesture) {
            finish(gesture, commit = false)
        }
        // From admission onwards the stream belongs to onboarding, including a revoked first frame.
        return true
    }

    private fun owns(gesture: Gesture) =
        mounted() === gesture.viewport && screen.ownsBackPhase(gesture.phase)

    private fun paint(gesture: Gesture, progress: Float) {
        if (active !== gesture) return
        val value = if (progress.isNaN()) gesture.progress else progress.coerceIn(0f, 1f)
        gesture.progress = value
        if (!owns(gesture) || !gesture.viewport.showBackPhase(gesture.phase, value) || !owns(gesture)) {
            finish(gesture, commit = false)
        }
    }

    fun progress(event: BackEventCompat) {
        val gesture = active ?: return
        if (!gesture.invoked) paint(gesture, event.progress)
    }

    fun refresh() {
        val gesture = active ?: return
        // A retained host can retire a body while keeping the same window and screen.
        paint(gesture, gesture.progress)
    }

    fun cancel() = clear()

    fun clear() {
        if (ending) revokedDuringEnd = true
        active?.let { finish(it, commit = false) }
    }

    fun pressed(tracked: Boolean = false): Boolean {
        if (ending) return true
        val previous = active
        refresh()
        if (previous != null && active !== previous) return true
        if (active == null) {
            if (tracked) return true
            if (!begin(BackEventCompat.EDGE_NONE, 0f)) return false
        }
        val gesture = active ?: return true
        if (gesture.invoked) return true
        gesture.invoked = true
        val remaining = 1f - gesture.progress
        if (remaining == 0f || !ValueAnimator.areAnimatorsEnabled()) {
            complete(gesture)
            return true
        }
        val clock = ValueAnimator.ofFloat(gesture.progress, 1f)
        animator = clock
        clock.duration = (220f * remaining).roundToLong().coerceAtLeast(1)
        clock.interpolator = PathInterpolator(.4f, 0f, .2f, 1f)
        clock.addUpdateListener {
            if (animator === clock) paint(gesture, it.animatedValue as Float)
        }
        clock.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator !== clock) return
                animator = null
                complete(gesture)
            }
        })
        clock.start()
        return true
    }

    private fun complete(gesture: Gesture) {
        paint(gesture, 1f)
        finish(gesture, commit = true)
    }

    private fun finish(gesture: Gesture, commit: Boolean) {
        if (active !== gesture) return
        active = null
        val clock = animator
        animator = null
        ending = true
        revokedDuringEnd = false
        try {
            clock?.cancel()
            val advance = commit && owns(gesture)
            var snapped = false
            try {
                val page = if (advance) gesture.phase.previous else gesture.phase.source
                gesture.viewport.endBackPhase(gesture.phase, page)
                snapped = true
            } finally {
                screen.endBackPhase(gesture.phase, snapped && advance && !revokedDuringEnd && owns(gesture))
            }
        } finally {
            ending = false
        }
    }
}

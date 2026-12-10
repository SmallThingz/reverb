package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Picture
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToLong

/** A frozen waveform follows the measured opening path backwards. The input view stays mounted. */
internal class NativeHomeRangeBackMotion(private val host: ViewGroup, private val detached: () -> Unit = {}) {
    private var frame: Waveform? = null
    private var animator: ValueAnimator? = null
    private var committing = false
    private var anchor = 0f
    private var held = 0f
    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) { clear(); detached() }
    }

    fun start(view: View, source: NativeHomeRangeSource, raw: Float): Boolean {
        if (committing) return true
        if (!view.isAttachedToWindow || view.rootView !== host.rootView || !host.hasWindowFocus() ||
            source.window != view.windowToken || view.width <= 0 || view.height <= 0) {
            clear()
            return false
        }
        val old = frame
        anchor = if (ValueAnimator.areAnimatorsEnabled()) raw.coerceIn(0f, 1f) else 0f
        if (old?.view === view) {
            view.alpha = 0f
            stopAnimator()
            held = old.progress
            return true
        }
        clear()
        if (view.alpha != 1f || !view.isShown) return false
        val picture = Picture()
        val canvas = picture.beginRecording(view.width, view.height)
        try { view.draw(canvas) } finally { picture.endRecording() }
        val next = Waveform(view, source, picture)
        held = anchor
        next.progress = held
        next.setBounds(0, 0, host.width, host.height)
        frame = next
        host.overlay.add(next)
        view.alpha = 0f
        view.addOnAttachStateChangeListener(detach)
        return true
    }

    fun progress(raw: Float) {
        val current = frame ?: return
        if (animator != null || committing || !ValueAnimator.areAnimatorsEnabled()) return
        val p = raw.coerceIn(0f, 1f)
        current.progress = when {
            p == anchor -> held
            p < anchor -> held * p / anchor
            else -> held + (1f - held) * (p - anchor) / (1f - anchor)
        }
        current.invalidateSelf()
    }

    fun cancel(complete: () -> Unit = {}) {
        if (!committing) settle(0f, 160L, complete)
    }

    /** The caller revalidates the same draft before dismissing at the terminal frame. */
    fun commit(dismiss: () -> Unit): Boolean {
        val current = frame ?: return false
        if (!committing) {
            committing = true
            settle(1f, (220 * (1f - current.progress)).roundToLong(), dismiss)
        }
        return true
    }

    private fun settle(end: Float, millis: Long, complete: () -> Unit) {
        val current = frame ?: return
        stopAnimator()
        if (current.progress == end || !ValueAnimator.areAnimatorsEnabled() || millis == 0L) {
            clear()
            complete()
            return
        }
        val next = ValueAnimator.ofFloat(current.progress, end)
        animator = next
        next.duration = millis
        next.addUpdateListener {
            current.progress = it.animatedValue as Float
            current.invalidateSelf()
        }
        next.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator !== animation) return
                clear()
                complete()
            }
        })
        next.start()
    }

    private fun stopAnimator() {
        val old = animator
        animator = null
        old?.cancel()
    }

    fun clear() {
        stopAnimator()
        frame?.let {
            it.view.removeOnAttachStateChangeListener(detach)
            host.overlay.remove(it)
            it.view.alpha = 1f
        }
        frame = null
        committing = false
    }

    private inner class Waveform(val view: View, val source: NativeHomeRangeSource, val picture: Picture) : Drawable() {
        var progress = 0f
        private val target = IntArray(2)
        private val origin = IntArray(2)
        private val rect = RectF()
        override fun draw(canvas: Canvas) {
            host.getLocationInWindow(origin)
            view.getLocationInWindow(target)
            val p = progress
            fun mix(a: Float, b: Float) = a + (b - a) * p
            val cx = mix(target[0] + view.width * .5f, source.cx) - origin[0]
            val cy = mix(target[1] + view.height * .5f, source.cy) - origin[1]
            val w = mix(view.width * .5f, source.radius)
            val h = mix(view.height * .5f, source.radius)
            rect.set(cx - w, cy - h, cx + w, cy + h)
            canvas.drawPicture(picture, rect)
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

/** The renderer admits the physical view. Home owns the snapshot, input lease and dismissal. */
internal class NativeHomeRangeBack(
    host: ViewGroup,
    private val mounted: () -> Pair<String, View>?,
    private val beginRangeBack: (String) -> NativeHomeRangeSource?,
    private val cancelRangeBack: (String) -> Unit,
    private val commitRangeBack: (String) -> Boolean,
    private val closeRangeWithoutMotion: (String) -> Boolean,
) {
    private var active: Pair<String, View>? = null
    private enum class Acquisition { STARTED, NO_SOURCE, UNAVAILABLE, REVOKED }
    private var rollingBack: Pair<String, View>? = null
    private var withoutSource: Pair<String, View>? = null
    private var invoked = false
    private var staleGesture = false
    private val motion = NativeHomeRangeBackMotion(host) { rollingBack = null; revoke() }

    private fun revoke() {
        val old = active ?: return
        active = null
        staleGesture = !invoked
        invoked = false
        cancelRangeBack(old.first)
    }

    fun refresh() {
        if (rollingBack != null && rollingBack != mounted()) {
            rollingBack = null
            motion.clear()
        }
        if (withoutSource != null && withoutSource != mounted()) {
            withoutSource = null
            staleGesture = true
        }
        if (active != null && active != mounted()) {
            motion.clear()
            revoke()
        }
    }

    fun start(raw: Float): Boolean {
        refresh()
        if (active != null) return true
        staleGesture = false
        withoutSource = null
        val pair = mounted() ?: return false
        if (acquire(pair, raw) == Acquisition.NO_SOURCE && mounted() == pair) withoutSource = pair
        return true // Activity owns the terminal event even if visual setup failed.
    }

    private fun acquire(pair: Pair<String, View>, raw: Float): Acquisition {
        val (id, view) = pair
        var started = false
        try {
            val source = beginRangeBack(id)
            if (mounted() != pair) return Acquisition.REVOKED
            if (source == null) return Acquisition.NO_SOURCE
            started = motion.start(view, source, raw)
            if (!started) return Acquisition.UNAVAILABLE
            rollingBack = null
            active = pair
            return Acquisition.STARTED
        } finally {
            if (!started) {
                if (rollingBack != null) {
                    rollingBack = null
                    motion.clear()
                }
                cancelRangeBack(id)
            }
        }
    }

    fun progress(raw: Float) {
        refresh()
        if (active != null) motion.progress(raw)
    }

    fun cancel() {
        if (invoked) return
        val old = active
        withoutSource = null
        active = null
        staleGesture = false
        if (old != null) {
            rollingBack = old
            motion.cancel { rollingBack = null }
            cancelRangeBack(old.first)
        }
    }

    fun pressed(tracked: Boolean = false): Boolean {
        refresh()
        if (staleGesture) {
            staleGesture = false
            return true
        }
        if (active == null) {
            if (tracked) {
                val expected = withoutSource
                withoutSource = null
                if (expected != null && mounted() == expected) closeRangeWithoutMotion(expected.first)
                return true
            }
            val candidate = mounted() ?: return false
            when (acquire(candidate, 0f)) {
                Acquisition.REVOKED -> return true
                Acquisition.NO_SOURCE, Acquisition.UNAVAILABLE -> return mounted() != candidate
                Acquisition.STARTED -> Unit
            }
        }
        val expected = active ?: return false
        invoked = true
        return motion.commit {
            active = null
            invoked = false
            if (mounted() != expected || !commitRangeBack(expected.first)) cancelRangeBack(expected.first)
        }
    }

    fun clear() {
        motion.clear()
        revoke()
        rollingBack = null
        withoutSource = null
        staleGesture = false
    }
}

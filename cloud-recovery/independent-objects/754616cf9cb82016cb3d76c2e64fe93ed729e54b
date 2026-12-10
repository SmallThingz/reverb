package app.smallthingz.reverb

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.PathInterpolator
import androidx.activity.BackEventCompat
import kotlin.math.roundToLong

/** Shared platform clock for the expanded player and the selection toolbar. */
internal class NativeLibraryDetailBack<T : Any>(
    private val current: () -> T?,
    private val frame: (T, Boolean, Float, Int) -> Unit,
    private val commit: (T) -> Unit,
    private val cancelOwner: (T) -> Unit,
    private val admitsHardwareBack: () -> Boolean = { true },
    private val isCurrent: (T) -> Boolean = { current() === it },
) {
    private var owner: T? = null
    private var animator: ValueAnimator? = null
    private var invoking = false
    private var delivering = false
    private var pose = 0f
    private var edge = BackEventCompat.EDGE_NONE
    private var anchor: Float? = null
    private var held = 0f

    val handlingBack: Boolean get() = owner != null || delivering

    fun start(event: BackEventCompat): Boolean {
        refresh()
        if (invoking || delivering) return true
        val token = current() ?: return false
        val returning = animator != null && owner === token
        stopClock()
        owner = token
        anchor = if (returning) event.progress.coerceIn(0f, 1f) else null
        held = if (returning) pose else 0f
        edge = if (returning) event.swipeEdge else BackEventCompat.EDGE_NONE
        publish(held)
        return true
    }

    fun progress(event: BackEventCompat) {
        refresh()
        if (owner == null || invoking || animator != null) return
        edge = event.swipeEdge
        val raw = event.progress.coerceIn(0f, 1f)
        val start = anchor
        val value = when {
            start == null -> raw
            raw == start -> held
            raw < start -> held * raw / start
            else -> held + (1f - held) * (raw - start) / (1f - start)
        }
        publish(value)
    }

    fun cancel() {
        refresh()
        if (owner != null && !invoking && animator == null) animate(0f, 160L) { clear() }
    }

    fun pressed(tracked: Boolean = false): Boolean {
        refresh()
        if (invoking || delivering) return true
        if (!tracked && !admitsHardwareBack()) {
            clear()
            return false
        }
        if (tracked && owner == null) return true
        val token = owner ?: current() ?: return false
        val starting = owner == null
        owner = token
        invoking = true
        if (starting) {
            publish(0f)
            refresh()
            if (owner !== token) return true
        }
        animate(1f, (220 * (1f - pose)).roundToLong().coerceAtLeast(1L)) {
            if (owner === token) finish(commitCurrent = isCurrent(token))
        }
        return true
    }

    fun refresh() {
        val token = owner ?: return
        if (!isCurrent(token)) clear()
    }

    fun clear() = finish(commitCurrent = false)

    private fun finish(commitCurrent: Boolean) {
        stopClock()
        val old = owner
        owner = null
        invoking = false
        pose = 0f
        anchor = null
        edge = BackEventCompat.EDGE_NONE
        if (old != null) {
            delivering = commitCurrent
            try {
                try { if (commitCurrent) commit(old) else cancelOwner(old) }
                finally { frame(old, false, 0f, BackEventCompat.EDGE_NONE) }
            } finally { delivering = false }
        }
    }

    private fun publish(value: Float) {
        pose = value
        owner?.let { frame(it, true, value, edge) }
    }

    private fun stopClock() {
        val old = animator
        animator = null
        old?.cancel()
    }

    private fun animate(end: Float, duration: Long, complete: () -> Unit) {
        stopClock()
        if (pose == end || duration == 0L || !ValueAnimator.areAnimatorsEnabled()) {
            val token = owner
            publish(end)
            if (owner === token) complete()
            return
        }
        val next = ValueAnimator.ofFloat(pose, end)
        animator = next
        next.duration = duration
        next.interpolator = PathInterpolator(.4f, 0f, .2f, 1f)
        next.addUpdateListener {
            refresh()
            if (animator === next) publish(it.animatedValue as Float)
        }
        next.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator !== animation) return
                animator = null
                complete()
            }
        })
        next.start()
    }
}

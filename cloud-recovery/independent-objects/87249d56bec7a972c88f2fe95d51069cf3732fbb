package app.smallthingz.reverb

import android.view.Choreographer
import android.view.animation.PathInterpolator

internal interface NativeWaveformClock {
    fun post(frame: Choreographer.FrameCallback)
    fun remove(frame: Choreographer.FrameCallback)
}

internal class DisplayWaveformClock : NativeWaveformClock {
    private val choreographer = Choreographer.getInstance()
    override fun post(frame: Choreographer.FrameCallback) = choreographer.postFrameCallback(frame)
    override fun remove(frame: Choreographer.FrameCallback) = choreographer.removeFrameCallback(frame)
}

internal data class NativeWaveformFrame(
    val morphProgress: Float,
    val visibleCoarseFraction: Float,
    val visibleDetailFraction: Float,
    val wobblePhaseSeconds: Float,
)

/** One decorative clock per inline waveform. Transport position has its own sampled clock. */
internal class NativeLibraryWaveformMotion(
    private val clock: NativeWaveformClock,
    private val durationScale: () -> Float,
    private val publish: (NativeWaveformFrame) -> Unit,
) : AutoCloseable {
    private val easing = PathInterpolator(.4f, 0f, .2f, 1f)
    private inner class Front(val durationMillis: Int) {
        var value = 0f
        var target = 0f
            private set
        private var from = 0f
        private var elapsedMillis = 0.0

        fun retarget(next: Float) {
            if (next == target) return
            target = next
            from = value
            elapsedMillis = 0.0
        }

        fun advance(deltaMillis: Double) {
            if (value == target || deltaMillis <= 0.0) return
            elapsedMillis += deltaMillis
            value = if (elapsedMillis >= durationMillis) target else
                from + (target - from) * easing.getInterpolation((elapsedMillis / durationMillis).toFloat())
        }
    }

    private val coarse = Front(430)
    private val detail = Front(330)
    private val morph = Front(760)
    private var phase = 0.0
    private var loading: Boolean? = null
    private var settlingFrames = 0
    private var active = true
    private var closed = false
    private var lastNanos: Long? = null
    private var pending: Choreographer.FrameCallback? = null
    val framePending get() = pending != null
    private var lastFrame: NativeWaveformFrame? = null

    fun bind(coarseFraction: Float, detailFraction: Float, loading: Boolean, morphStarted: Boolean) {
        if (closed) return
        coarse.retarget(coarseFraction.coerceIn(0f, 1f))
        detail.retarget(detailFraction.coerceIn(0f, 1f))
        morph.retarget(if (morphStarted) 1f else 0f)
        if (this.loading != loading) {
            settlingFrames = if (this.loading == true && !loading) 14 else 0
            this.loading = loading
        }
        update()
    }

    fun setPresentationActive(value: Boolean) {
        if (closed || active == value) return
        active = value
        if (active) update() else unschedule()
    }

    private fun systemScale() = durationScale().takeIf { it.isFinite() && it >= 0f } ?: 1f

    private fun update(scale: Float = systemScale()) {
        if (!active || closed || loading == null) return
        if (scale == 0f) {
            coarse.value = coarse.target
            detail.value = detail.target
            morph.value = morph.target
            settlingFrames = 0
            unschedule()
        }
        val frame = NativeWaveformFrame(morph.value, coarse.value, detail.value, phase.toFloat())
        if (lastFrame != frame) {
            lastFrame = frame
            publish(frame)
        }
        if (!active || closed || pending != null) return
        if (scale == 0f || (loading != true && settlingFrames == 0 &&
                coarse.value == coarse.target && detail.value == detail.target && morph.value == morph.target)) {
            lastNanos = null
            return
        }
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (pending !== this) return
                pending = null
                val scale = systemScale()
                if (scale > 0f) {
                    val previous = lastNanos ?: time
                    val seconds = (time - previous).coerceAtLeast(0L) / (1e9 * scale)
                    lastNanos = maxOf(time, previous)
                    coarse.advance(seconds * 1000)
                    detail.advance(seconds * 1000)
                    morph.advance(seconds * 1000)
                    if (loading == true || settlingFrames > 0) phase += seconds
                    if (settlingFrames > 0) settlingFrames--
                }
                update(scale)
            }
        }
        pending = callback
        clock.post(callback)
    }

    private fun unschedule() {
        pending?.let(clock::remove)
        pending = null
        lastNanos = null
    }

    override fun close() {
        closed = true
        unschedule()
    }
}

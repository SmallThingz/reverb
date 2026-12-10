package app.smallthingz.reverb

import app.smallthingz.reverb.ReverbService.BufferSlot
import kotlin.math.abs

/** The owner supplies physical post-slop deltas and frame times, renders the resulting
 * face, then delivers the optional terminal selection to Home. */
internal class NativeHomeBufferMotion(initialSelection: BufferSlot) {
    private var observed = initialSelection
    private var source = initialSelection
    private var target: BufferSlot? = null
    private var pending = false
    private var saving = false
    private var dragging = false
    private var pixels = 0f
    private var from = 0f
    private var goal = 0f
    private var elapsed = 0.0
    private var previous: Long? = null
    var progress = 0f
        private set
    val running get() = target != null && !dragging
    val displayedBuffer get() = source
    val renderedBuffer get() = target?.takeIf { progress >= .5f } ?: source
    val pivotFractionX get() = .5f
    val degrees: Float get() {
        val next = target ?: return 0f
        val direction = if (next == BufferSlot.ONE_SHOT) 1f else -1f
        return direction * (if (progress < .5f) progress else progress - 1f) * 180f
    }
    val depthScale get() = .94f + .06f * abs(2f * progress - 1f)

    fun reset(selectedBuffer: BufferSlot) {
        source = selectedBuffer
        observed = selectedBuffer
        retire()
    }

    private fun retire() {
        target = null
        dragging = false
        pending = false
        pixels = 0f
        progress = 0f
        previous = null
    }

    fun bind(selectedBuffer: BufferSlot, isSaving: Boolean, durationScale: Float = 1f) {
        // A saving change ends pointer ownership. A released selection is validated
        // by Home at terminal delivery, when saving may already have finished.
        if (isSaving && dragging) dragCancelled(durationScale)
        saving = isSaving
        if (selectedBuffer == observed) return
        val wasSettling = running
        observed = selectedBuffer
        dragging = false
        pending = false
        if (selectedBuffer != source) target = selectedBuffer
        val end = if (selectedBuffer == source) 0f else 1f
        if (target != null && (!wasSettling || goal != end)) settle(end, durationScale)
    }

    fun requestSelection(next: BufferSlot, durationScale: Float = 1f) {
        if (saving || target != null || next == source) return
        target = next
        pending = true
        settle(1f, durationScale)
    }

    fun dragStarted() {
        if (saving || target != null) return
        dragging = true
        pixels = 0f
        target = if (source == BufferSlot.ONE_SHOT) BufferSlot.LOOPING else BufferSlot.ONE_SHOT
    }

    fun dragged(amount: Float, width: Float): Boolean {
        if (!dragging) return false
        pixels += amount
        val forward = if (source == BufferSlot.ONE_SHOT) -pixels else pixels
        progress = if (width > 0f) (forward / width).coerceIn(0f, 1f) else 0f
        return true
    }

    fun dragEnded(durationScale: Float = 1f) {
        if (!dragging) return
        pending = progress >= .16f
        dragging = false
        if (pending) settle(1f, durationScale) else returnToSource(durationScale)
    }

    fun dragCancelled(durationScale: Float = 1f) {
        if (!dragging) return
        dragging = false
        returnToSource(durationScale)
    }

    private fun returnToSource(durationScale: Float) {
        pending = false
        if (progress <= .001f) retire() else settle(0f, durationScale)
    }

    private fun settle(end: Float, durationScale: Float) {
        // A retarget starts at the last delivered frame, even if the next frame is late.
        // At zero scale the sampled face changes immediately; frame() still owns delivery.
        if (previous != null && durationScale <= 0f) progress = end
        from = progress
        goal = end
        elapsed = 0.0
    }

    fun frame(timeNanos: Long, durationScale: Float): BufferSlot? {
        if (!running) return null
        val delta = (timeNanos - (previous ?: timeNanos)).coerceAtLeast(0L)
        previous = timeNanos
        if (durationScale > 0f) elapsed += delta / (260_000_000.0 * durationScale)
        if (durationScale > 0f && elapsed < 1.0 && from != goal) {
            progress = from + (goal - from) * fastOutSlowIn(elapsed)
            return null
        }
        if (goal == 1f) source = requireNotNull(target)
        val commit = source.takeIf { pending && goal == 1f }
        retire()
        return commit
    }

    // Default tween easing: cubic Bezier (0.4, 0), (0.2, 1).
    private fun fastOutSlowIn(x: Double): Float {
        if (x == 0.0) return 0f
        var lo = 0.0
        var hi = 1.0
        repeat(20) {
            val t = (lo + hi) / 2
            val u = 1 - t
            if (3 * u * t * (.4 * u + .2 * t) + t * t * t < x) lo = t else hi = t
        }
        val t = (lo + hi) / 2
        return (t * t * (3 - 2 * t)).toFloat()
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.HomeRangeMath.homeRangeEndpointsValid

/** One pinned Home draft. The controller delivers deltas and owns their batching and final drain. */
internal class NativeHomeFineSeek(
    private val duration: Double,
    private val preview: NativeHomeRangePreview,
    private val ready: () -> Boolean,
    private val editingEnd: () -> Boolean,
    private val endpoints: (DoubleArray) -> Unit,
    private val onChange: EndpointChange,
    private val cancelMarker: () -> Unit,
) {
    fun interface EndpointChange {
        fun apply(previousStart: Double, previousEnd: Double, start: Double, end: Double)
    }

    private val slots = DoubleArray(2)
    private var model: NativeFineSeekModel? = null
    private var active: Gesture? = null

    fun model(enabled: Boolean): NativeFineSeekModel {
        val previous = model
        if (previous != null && previous.enabled == enabled && previous.playing == preview.playing) return previous
        val key = previous?.interactionKey ?: Any()
        return (previous?.copy(enabled = enabled, playing = preview.playing) ?: NativeFineSeekModel(
            key, duration.toFloat(), preview.playing, enabled, compact = false,
            begin = { rate -> begin(key, rate) },
            toggle = {
                if (admits(key) && active == null) {
                    cancelMarker()
                    if (admits(key)) {
                        endpoints(slots)
                        val (start, end) = slots
                        preview.toggle(start, end, editingEnd())
                    }
                }
            },
            captureAdmission = { captureAdmission(key) },
        )).also { model = it }
    }

    private fun admits(key: Any): Boolean = model?.interactionKey === key && model?.enabled == true && ready()

    private fun captureAdmission(key: Any): () -> Boolean {
        val admittedAtDown = admits(key)
        return { admittedAtDown && admits(key) }
    }

    fun revoke() {
        model = null
        active?.cancel()
    }

    private fun begin(key: Any, rate: Float): NativeFineSeekGesture? {
        if (!rate.isFinite() || !admits(key) || active != null) return null
        val gesture = Gesture(key, editingEnd(), preview.playing)
        active = gesture
        try {
            cancelMarker()
            if (gesture.current()) preview.resetCursor()
            if (gesture.current()) RecordingPlayback.pauseCurrent()
            if (gesture.current()) {
                endpoints(slots)
                val (start, end) = slots
                preview.startShuttle(if (gesture.endTarget) end else start, rate, start, end)
                if (gesture.current()) return gesture
            }
        } catch (failure: Throwable) {
            closePreservingPrimaryFailure(failure, gesture::cancel)
            throw failure
        }
        gesture.cancel()
        return null
    }

    private inner class Gesture(val key: Any, val endTarget: Boolean, val resume: Boolean) : NativeFineSeekGesture {
        private val precision = NativeFineSeekPosition()
        private val minimum: Double
        private val maximum: Double
        init {
            HomeRangeMath.limits(duration, endTarget, slots)
            minimum = slots[0]
            maximum = slots[1]
        }
        fun current() = active === this && admits(key) && editingEnd() == endTarget

        override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            endpoints(slots)
            val (start, end) = slots
            return precision.advance(if (endTarget) end else start, deltaSeconds, minimum, maximum) { requested ->
                HomeRangeMath.moved(duration, endTarget, requested, start, end, slots)
                val (first, last) = slots
                if (!homeRangeEndpointsValid(duration, first, last)) return@advance null
                if (first != start || last != end) onChange.apply(start, end, first, last)
                if (!current()) null else if (endTarget) last else first
            }
        }

        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            if (!rate.isFinite() || !pendingSeconds.isFinite()) return false
            endpoints(slots)
            val (start, end) = slots
            val position = precision.project(if (endTarget) end else start, pendingSeconds, minimum, maximum)
            preview.updateShuttle(position, rate, start, end)
            return true
        }

        override fun finish(): Boolean {
            val accepted = current()
            cancel()
            if (accepted && resume && admits(key) && active == null) {
                endpoints(slots)
                val (start, end) = slots
                preview.toggle(start, end, endTarget)
            }
            return accepted
        }

        override fun cancel() {
            if (active !== this) return
            active = null
            preview.stopShuttle()
        }
    }
}

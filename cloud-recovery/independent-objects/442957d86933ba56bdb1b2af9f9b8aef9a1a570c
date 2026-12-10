package app.smallthingz.reverb

/** One pinned Home draft. The controller delivers deltas and owns their batching and final drain. */
internal class NativeHomeFineSeek(
    private val duration: Double,
    private val preview: NativeHomeRangePreview,
    private val ready: () -> Boolean,
    private val editingEnd: () -> Boolean,
    private val endpoints: () -> Pair<Double, Double>,
    private val apply: (Double, Double) -> Unit,
    private val cancelMarker: () -> Unit,
) {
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
                        val (start, end) = endpoints()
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
                val (start, end) = endpoints()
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
        private val limits = homeRangeEndpointLimits(duration, endTarget)
        fun current() = active === this && admits(key) && editingEnd() == endTarget

        override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            val (start, end) = endpoints()
            return precision.advance(if (endTarget) end else start, deltaSeconds, limits.start, limits.endInclusive) { requested ->
                val (first, last) = homeRangeMovedEndpoints(duration, endTarget, requested, start, end)
                if (!homeRangeEndpointsValid(duration, first, last)) return@advance null
                if (first != start || last != end) apply(first, last)
                if (!current()) null else if (endTarget) last else first
            }
        }

        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            if (!rate.isFinite() || !pendingSeconds.isFinite()) return false
            val (start, end) = endpoints()
            val position = precision.project(if (endTarget) end else start, pendingSeconds, limits.start, limits.endInclusive)
            preview.updateShuttle(position, rate, start, end)
            return true
        }

        override fun finish(): Boolean {
            val accepted = current()
            cancel()
            if (accepted && resume && admits(key) && active == null) {
                val (start, end) = endpoints()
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

package app.smallthingz.reverb

import kotlin.math.roundToInt

internal data class SilenceCurvePlot(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    fun x(fraction: Float) = left + fraction * width
    fun y(fraction: Float) = top + fraction * height
}

internal fun SilenceCurvePlot.x(hz: Int): Float = x(silenceFrequencyFraction(hz.toDouble()).toFloat())
internal fun SilenceCurvePlot.y(db: Int): Float = y(-db / 96f)

internal data class SilenceCurveEdit(val points: List<SilencePoint>, val selected: Int, val changed: Boolean)

/** A graph gesture owns one existing point. Adding/removing points belongs to explicit controls. */
internal class SilenceCurveGesture {
    var points: List<SilencePoint> = SilenceGateConfig().points
        private set
    var selected: Int = 1.coerceAtMost(points.lastIndex)
        private set
    private var boundPoints = points
    private var boundSelected = selected
    private var editable = true
    private var drag: Drag? = null
    val active: Boolean get() = drag != null

    private class Drag(
        val original: List<SilencePoint>,
        val previousSelection: Int,
        val pointIndex: Int,
        val downX: Float,
        val downY: Float,
        val plot: SilenceCurvePlot,
        val slop: Float,
    ) {
        var moved = false
    }

    fun bind(model: List<SilencePoint>, selectedPoint: Int, enabled: Boolean): Boolean {
        val enabledChanged = editable != enabled
        editable = enabled
        val nextSelection = selectedPoint.coerceIn(model.indices)
        val wasActive = active
        if (wasActive) {
            // Ordinary Compose/palette/sample updates must not overwrite a held drag. A new
            // model or selection, however, revokes it before the old UP can publish stale edits.
            if (enabled && model == boundPoints && nextSelection == boundSelected) return false
            cancel()
        }
        val modelChanged = points != model
        val selectionChanged = selected != nextSelection
        if (modelChanged) points = model.toList()
        selected = nextSelection
        acceptCurrentModel()
        return wasActive || modelChanged || selectionChanged || enabledChanged
    }

    fun begin(x: Float, y: Float, plot: SilenceCurvePlot, hitRadius: Float, touchSlop: Float): Boolean {
        cancel()
        if (!editable || !x.isFinite() || !y.isFinite() || plot.width <= 0f || plot.height <= 0f) return false
        if (x < plot.left - hitRadius || x > plot.right + hitRadius ||
            y < plot.top - hitRadius || y > plot.bottom + hitRadius) return false
        var nearest = -1
        var distance = hitRadius * hitRadius
        for (index in points.indices) {
            val dx = plot.x(points[index].hz) - x
            val dy = plot.y(points[index].db) - y
            val squared = dx * dx + dy * dy
            if (squared < distance || (squared == distance && (nearest == -1 || index == selected))) {
                nearest = index
                distance = squared
            }
        }
        if (nearest == -1) return false
        val previous = selected
        selected = nearest
        drag = Drag(points, previous, nearest, x, y, plot, touchSlop.coerceAtLeast(0f))
        return true
    }

    fun move(x: Float, y: Float) {
        val owner = drag ?: return
        if (!x.isFinite() || !y.isFinite()) { cancel(); return }
        val dx = x - owner.downX
        val dy = y - owner.downY
        if (!owner.moved && dx * dx + dy * dy <= owner.slop * owner.slop) return
        owner.moved = true
        val original = owner.original[owner.pointIndex]
        // Preserve where the finger grabbed the handle instead of snapping its center to DOWN.
        val hz = when (owner.pointIndex) {
            0 -> 20
            owner.original.lastIndex -> 20_000
            else -> silenceFrequencyAt(((owner.plot.x(original.hz) + dx - owner.plot.left) / owner.plot.width).toDouble())
                .coerceIn(owner.original[owner.pointIndex - 1].hz + 1, owner.original[owner.pointIndex + 1].hz - 1)
        }
        val db = (-96f * (owner.plot.y(original.db) + dy - owner.plot.top) / owner.plot.height)
            .roundToInt().coerceIn(-96, 0)
        val replacement = SilencePoint(hz, db)
        if (points[owner.pointIndex] != replacement) {
            points = points.toMutableList().apply { set(owner.pointIndex, replacement) }
        }
    }

    fun finish(): SilenceCurveEdit? {
        val owner = drag ?: return null
        drag = null
        val result = SilenceCurveEdit(points.toList(), selected, points != owner.original)
        acceptCurrentModel()
        return result
    }

    fun cancel() {
        val owner = drag ?: return
        points = owner.original
        selected = owner.previousSelection
        drag = null
    }

    fun selectPoint(index: Int): Boolean {
        cancel()
        val next = index.coerceIn(points.indices)
        if (next == selected) return false
        selected = next
        acceptCurrentModel()
        return true
    }

    fun setCutoff(db: Int): SilenceCurveEdit? {
        takeControl()
        return applyCutoff(db)
    }

    fun adjustCutoff(delta: Int): SilenceCurveEdit? {
        takeControl()
        return applyCutoff(points[selected].db + delta)
    }

    fun canAdjustFrequency(direction: Int): Boolean {
        if (!editable || selected == 0 || selected == points.lastIndex) return false
        return when {
            direction < 0 -> points[selected].hz > points[selected - 1].hz + 1
            direction > 0 -> points[selected].hz < points[selected + 1].hz - 1
            else -> false
        }
    }

    fun adjustFrequency(direction: Int): SilenceCurveEdit? {
        if (!editable || direction == 0) return null
        takeControl()
        val point = points[selected]
        val hz = if (selected == 0 || selected == points.lastIndex) point.hz else {
            // Step along the same logarithmic axis as dragging, without crossing a neighbor.
            silenceFrequencyAt(silenceFrequencyFraction(point.hz.toDouble()) + direction.coerceIn(-1, 1) / 100.0)
                .coerceIn(points[selected - 1].hz + 1, points[selected + 1].hz - 1)
        }
        return applyPoint(point.copy(hz = hz))
    }

    private fun takeControl() {
        // A keyboard/accessibility action addresses the displayed point, but must not commit
        // an unfinished pointer preview or derive its relative adjustment from that preview.
        val target = selected
        cancel()
        selected = target
    }

    private fun applyCutoff(db: Int): SilenceCurveEdit? = applyPoint(points[selected].copy(db = db.coerceIn(-96, 0)))

    private fun applyPoint(value: SilencePoint): SilenceCurveEdit? {
        val changed = points[selected] != value
        val selectionChanged = selected != boundSelected
        if (changed) points = points.toMutableList().apply { set(selected, value) }
        acceptCurrentModel()
        return if (changed || selectionChanged) SilenceCurveEdit(points.toList(), selected, changed) else null
    }

    private fun acceptCurrentModel() {
        boundPoints = points
        boundSelected = selected
    }
}

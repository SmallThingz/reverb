package app.smallthingz.reverb

import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout

/** Rotate only the foreground art. The Button, its ripple and its input bounds stay in place. */
internal class NativeHomeGlyphDrawable(layers: Array<Drawable>, density: Float, dpi: Int) : LayerDrawable(layers) {
    private val camera = Camera().apply { setLocation(0f, 0f, -24f * density / dpi) }
    private var degrees = 0f
    private var depth = 1f
    private var shown = true

    fun pose(angle: Float, scale: Float, visibleFace: Boolean) {
        if (angle == degrees && scale == depth && shown == visibleFace) return
        degrees = angle
        depth = scale
        shown = visibleFace
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (!shown) return
        if (degrees == 0f && depth == 1f) { super.draw(canvas); return }
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val save = canvas.save()
        try {
            canvas.translate(cx, cy)
            camera.save()
            camera.rotateY(-degrees)
            camera.applyToCanvas(canvas)
            camera.restore()
            canvas.scale(1f, depth)
            canvas.translate(-cx, -cy)
            super.draw(canvas)
        } finally { canvas.restoreToCount(save) }
    }
}

internal class NativeHomeBufferProjection {
    private class Readout(val view: View) {
        val alpha = view.alpha
        val distance = view.cameraDistance
    }
    private val readouts = ArrayList<Readout>(2)
    private val glyphs = ArrayList<NativeHomeGlyphDrawable>(3)
    private var displayed: ReverbService.BufferSlot? = null
    private var rendered: ReverbService.BufferSlot? = null
    private var degrees = 0f
    private var depth = 1f

    fun bind(controls: ViewGroup, id: String, cx: Float, cy: Float) {
        displayed = if (id == "home.capture.one") ReverbService.BufferSlot.ONE_SHOT else ReverbService.BufferSlot.LOOPING
        val suffix = id.substringAfterLast('.')
        for (i in 0 until controls.childCount) {
            val view = controls.getChildAt(i)
            when (view.tag) {
                "home.primary", "home.secondary" -> {
                    val bounds = view.layoutParams as FrameLayout.LayoutParams
                    readouts.add(Readout(view))
                    view.pivotX = cx - bounds.leftMargin
                    view.pivotY = cy - bounds.topMargin
                    view.cameraDistance = 24f * view.resources.displayMetrics.density
                }
                "home.full.$suffix", "home.range.$suffix", "home.clear.$suffix" ->
                    ((view as? Button)?.foreground as? NativeHomeGlyphDrawable)?.let(glyphs::add)
            }
        }
        apply()
    }

    fun pose(slot: ReverbService.BufferSlot, angle: Float, scale: Float) {
        rendered = slot
        degrees = angle
        depth = scale
        apply()
    }

    private fun apply() {
        val shown = rendered == null || rendered == displayed
        for (readout in readouts) {
            readout.view.alpha = if (shown) readout.alpha else 0f
            readout.view.rotationY = degrees
            readout.view.scaleY = depth
        }
        for (glyph in glyphs) glyph.pose(degrees, depth, shown)
    }

    fun unbind() {
        for (readout in readouts) {
            val view = readout.view
            view.rotationY = 0f
            view.scaleY = 1f
            view.alpha = readout.alpha
            view.cameraDistance = readout.distance
            view.resetPivot()
        }
        readouts.clear()
        for (glyph in glyphs) glyph.pose(0f, 1f, true)
        glyphs.clear()
        displayed = null
    }
}

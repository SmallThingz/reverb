package app.smallthingz.reverb

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import org.smallthingz.ui.ChoiceStyle

private const val MATERIAL_FLAGS = Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG

/** Reverb's field material inside the Choice row's grouped outline. The row owns input and ripple. */
internal class ReverbChoiceSurface(
    private val style: ChoiceStyle,
    shader: BitmapShader,
    private val first: Boolean,
    private val last: Boolean,
    private val popup: Boolean,
) : Drawable() {
    private val fill = Paint(MATERIAL_FLAGS)
    private val grain = Paint(MATERIAL_FLAGS).also { it.shader = shader }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
    private val outline = Path()

    override fun onBoundsChange(bounds: Rect) {
        val top = if (first && !popup) style.dp(16).toFloat() else 0f
        val bottom = if (last && !popup) style.dp(16).toFloat() else 0f
        outline.reset()
        outline.addRoundRect(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(),
            floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom), Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val width = bounds.width().toFloat()
        val height = bounds.height().toFloat()
        val checkpoint = canvas.save()
        try {
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            val inside = canvas.save()
            if (!popup && (first || last)) canvas.clipPath(outline) else canvas.clipRect(0f, 0f, width, height)
            fill.color = style.field
            grain.alpha = style.grainAlpha
            canvas.drawRect(0f, 0f, width, height, fill)
            canvas.drawRect(0f, 0f, width, height, grain)
            if (popup) return

            // A grouped row leaves its bottom open by one dp and carries the sides through the seam.
            val seam = style.dp(1).toFloat()
            if (!last) canvas.clipRect(0f, 0f, width, height - seam)
            border.color = style.edge
            border.strokeWidth = 2 * seam
            canvas.drawPath(outline, border)
            canvas.restoreToCount(inside)
            if (!last) {
                border.strokeWidth = seam
                val half = seam / 2
                canvas.drawLine(half, height - seam, half, height, border)
                canvas.drawLine(width - half, height - seam, width - half, height, border)
            }
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated by Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

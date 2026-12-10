package app.smallthingz.reverb

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class NativeAboutColumn(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val available = width - paddingLeft - paddingRight
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility == GONE) continue
            val centered = paddingLeft + ((available - child.width) / 2f).roundToInt()
            child.offsetLeftAndRight(centered - child.left)
        }
    }
}

/** Paints the About identity in its own bounds, including on narrower-than-square panels. */
internal class NativeAboutBrandView(context: Context, attrs: AttributeSet) : ImageView(context, attrs) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val stroke = Paint(ink).apply {
        style = Paint.Style.STROKE
        strokeWidth = ReverbBrandStrokes.strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val grain = (requireNotNull(context.getDrawable(R.drawable.reverb_brand_grain_tile)).mutate() as BitmapDrawable).apply {
        setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        isFilterBitmap = false
        setDither(true)
        alpha = 128
    }
    private val clip = Path()
    private val cacheRect = Rect()
    private var foregroundImage: Bitmap? = null
    private var surfaceColor = context.getColor(R.color.reverb_brand_background)

    init {
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, width, height, minOf(width, height) / 2f)
            }
        }
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = resources.getDimensionPixelSize(R.dimen.native_about_brand_size)
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val radius = minOf(w, h) / 2f
        clip.rewind()
        clip.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, Path.Direction.CW)
        grain.setBounds(0, 0, w, h)
        foregroundImage = null
        invalidateOutline()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshPalette()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshPalette()
    }

    private fun refreshPalette() {
        surfaceColor = context.getColor(R.color.reverb_brand_background)
        foregroundImage = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        foregroundImage = null
        super.onDetachedFromWindow()
    }

    override fun draw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated) {
            super.draw(canvas)
            return
        }
        val checkpoint = canvas.save()
        try {
            canvas.clipPath(clip)
            super.draw(canvas)
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        ink.color = surfaceColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), ink)
        grain.draw(canvas)
        val image = foregroundImage ?: rasterize().also { foregroundImage = it }
        ink.color = Color.WHITE
        canvas.drawBitmap(image, cacheRect, cacheRect, ink)
    }

    private fun rasterize(): Bitmap {
        // Keep the released FillBounds float operations. At fractional density the ceil-sized
        // cache can be one pixel wider than the view. It is blitted 1:1 and clipped by the plate.
        val density = resources.displayMetrics.density
        val intrinsic = (ReverbBrandStrokes.intrinsicDp * density / density) * density
        val drawWidth = intrinsic * (width / intrinsic)
        val drawHeight = intrinsic * (height / intrinsic)
        cacheRect.set(0, 0, ceil(drawWidth).toInt(), ceil(drawHeight).toInt())
        val image = Bitmap.createBitmap(cacheRect.width(), cacheRect.height(), Bitmap.Config.ARGB_8888)
        val target = Canvas(image)
        target.scale(drawWidth / ReverbBrandStrokes.viewport, drawHeight / ReverbBrandStrokes.viewport)
        target.translate(ReverbBrandStrokes.originX, 0f)
        for (layer in ReverbBrandStrokes.layers) {
            val color = context.getColor(layer.color)
            stroke.color = color
            stroke.alpha = (Color.alpha(color) / 255f * layer.opacity * 255f).roundToInt()
            val checkpoint = target.save()
            target.translate(layer.offset, 0f)
            for (path in ReverbBrandStrokes.paths) target.drawPath(path, stroke)
            target.restoreToCount(checkpoint)
        }
        image.prepareToDraw()
        return image
    }
}

package app.smallthingz.reverb

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Outline
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import app.smallthingz.nativecomponents.reverb.AboutBrandJni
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
    private val plate = AboutBrandJni(context, R.drawable.reverb_brand_grain_tile,
        R.color.reverb_brand_background, R.color.reverb_brand_main, R.color.reverb_brand_accent)

    init {
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                AboutBrandJni.outline(outline, width, height)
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
        plate.resize(w, h)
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
        plate.refresh(context)
        invalidate()
    }

    override fun onDetachedFromWindow() {
        plate.detach()
        super.onDetachedFromWindow()
    }

    override fun draw(canvas: Canvas) {
        val checkpoint = plate.beginDraw(canvas)
        try {
            super.draw(canvas)
        } finally {
            if (checkpoint != 0) canvas.restoreToCount(checkpoint)
        }
    }

    override fun onDraw(canvas: Canvas) = plate.paint(context, canvas, width, height)
}

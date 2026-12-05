package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Protect visible system edges without painting a second backdrop underneath the renderer. */
internal class NativeWindowInsetsFrame(
    context: Context,
    private val material: (View, Boolean, Boolean) -> Drawable = ReverbMaterialBinding::windowEdge,
) : FrameLayout(context) {
    private var status = Insets.NONE
    private var barsAndCutout = Insets.NONE
    private val viewport = Rect()
    private val insideStatus = Rect()
    private val insideBars = Rect()
    private var dark: Boolean? = null
    private var pageMaterial: Drawable? = null
    private var statusMaterial: Drawable? = null

    init {
        val bars = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            status = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            barsAndCutout = insets.getInsets(bars)
            updateBounds()
            val safe = insets.getInsets(bars or WindowInsetsCompat.Type.ime())
            setPadding(safe.left, safe.top, safe.right, safe.bottom)
            invalidate()
            insets
        }
    }

    /** The Activity supplies its effective palette while started and null on Stop. */
    fun setMaterialTheme(dark: Boolean?) {
        if (this.dark == dark) return
        this.dark = dark
        pageMaterial = null
        if (dark == null) statusMaterial = null
        invalidate()
    }

    override fun onDetachedFromWindow() {
        pageMaterial = null
        statusMaterial = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) {
            pageMaterial = null
            statusMaterial = null
        }
        updateBounds()
    }

    private fun updateBounds() {
        viewport.set(0, 0, width, height)
        insideStatus.setInterior(status)
        insideBars.setInterior(barsAndCutout)
    }

    private fun Rect.setInterior(insets: Insets) {
        val width = viewport.width()
        val height = viewport.height()
        val left = insets.left.coerceAtMost(width)
        val top = insets.top.coerceAtMost(height)
        set(left, top, (width - insets.right).coerceAtLeast(left), (height - insets.bottom).coerceAtLeast(top))
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val pageDark = dark ?: return
        if (!insideStatus.isEmpty && insideStatus != insideBars) {
            val page = pageMaterial ?: material(this, pageDark, false).also { pageMaterial = it }
            drawEdges(canvas, page, insideStatus, insideBars)
        }
        if (!viewport.isEmpty && viewport != insideStatus) {
            val protection = statusMaterial ?: material(this, true, true).also { statusMaterial = it }
            drawEdges(canvas, protection, viewport, insideStatus)
        }
    }

    private fun drawEdges(canvas: Canvas, drawable: Drawable, outer: Rect, inner: Rect) {
        val saved = canvas.save()
        try {
            if (!canvas.clipRect(outer)) return
            if (!inner.isEmpty && !canvas.clipOutRect(inner)) return
            // The tile origin is the window origin, even for a side or bottom bar.
            drawable.bounds = viewport
            drawable.draw(canvas)
        } finally {
            canvas.restoreToCount(saved)
        }
    }
}

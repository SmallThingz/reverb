package app.smallthingz.reverb

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.text.LineBreaker
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.roundToInt

/** main 142bae74, native-ui c337da02: ReverbBrandMarkView, NativeLayeredMarkView and NativeTypography. */
internal object ReleasedAboutReference {
    private const val FLAGS = Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG
    private const val TILE_RGBA_SHA256 = "a12e56ca38bc6a178e36f3c99e388283e1be392ed978dd609889f14965d7341d"

    // Read only the raw nodpi texels. Never render the app's plate or foreground as the oracle.
    private fun grainTile(resources: Resources): Bitmap {
        val options = BitmapFactory.Options().apply { inScaled = false; inPremultiplied = false }
        val decoded = requireNotNull(BitmapFactory.decodeResource(resources, R.drawable.reverb_brand_grain_tile, options))
        val pixels = IntArray(64 * 64)
        try {
            assertEquals(64, decoded.width)
            assertEquals(64, decoded.height)
            decoded.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        } finally {
            decoded.recycle()
        }
        val hash = MessageDigest.getInstance("SHA-256")
        for (pixel in pixels) {
            hash.update(Color.red(pixel).toByte())
            hash.update(Color.green(pixel).toByte())
            hash.update(Color.blue(pixel).toByte())
            hash.update(Color.alpha(pixel).toByte())
        }
        assertEquals(TILE_RGBA_SHA256, hash.digest().joinToString("") { "%02x".format(it) })
        return Bitmap.createBitmap(pixels, 64, 64, Bitmap.Config.ARGB_8888).apply { density = Bitmap.DENSITY_NONE }
    }

    fun drawMark(resources: Resources, canvas: Canvas, width: Int, height: Int) {
        val radius = minOf(width, height) / 2f
        val clip = canvas.save()
        try {
            canvas.clipPath(Path().apply {
                addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, Path.Direction.CW)
            })
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint(FLAGS).apply { color = 0xff0e0e0e.toInt() })
            val tile = grainTile(resources)
            try {
                BitmapDrawable(resources, tile).apply {
                    setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                    setFilterBitmap(false)
                    setDither(true)
                    alpha = 128
                    setBounds(0, 0, width, height)
                }.draw(canvas)
            } finally {
                tile.recycle()
            }
            drawStrokes(resources, canvas, width, height)
        } finally {
            canvas.restoreToCount(clip)
        }
    }

    private fun drawStrokes(resources: Resources, canvas: Canvas, width: Int, height: Int) {
        val density = resources.displayMetrics.density
        val intrinsic = ((108f * density) / density) * density
        val drawWidth = intrinsic * (width / intrinsic)
        val drawHeight = intrinsic * (height / intrinsic)
        val cacheWidth = ceil(drawWidth).toInt()
        val cacheHeight = ceil(drawHeight).toInt()
        val ink = resources.getColor(android.R.color.system_on_surface_dark, null)
        val accent = resources.getColor(android.R.color.system_primary_dark, null)
        val body = Path().apply {
            moveTo(127.686f, 358f)
            lineTo(156.357f, 154f)
            lineTo(222.357f, 154f)
            cubicTo(272.357f, 154f, 301.859f, 186f, 295.676f, 230f)
            cubicTo(289.492f, 274f, 250.995f, 306f, 200.995f, 306f)
            lineTo(134.995f, 306f)
        }
        val leg = Path().apply { moveTo(196.995f, 306f); lineTo(281.686f, 358f) }
        val paint = Paint(FLAGS).apply {
            style = Paint.Style.STROKE
            strokeWidth = 26f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeMiter = 4f
        }
        val cache = Bitmap.createBitmap(cacheWidth, cacheHeight, Bitmap.Config.ARGB_8888)
        try {
            val glyph = Canvas(cache)
            glyph.scale(drawWidth / 512f, drawHeight / 512f)
            glyph.translate(28.5f, 0f)
            fun layer(offset: Float, color: Int, opacity: Float) {
                val saved = glyph.save()
                glyph.translate(offset, 0f)
                paint.color = color
                paint.alpha = (Color.alpha(color) * opacity).roundToInt()
                glyph.drawPath(body, paint)
                glyph.drawPath(leg, paint)
                glyph.restoreToCount(saved)
            }
            layer(56f, accent, .16f)
            layer(28f, accent, .34f)
            layer(0f, ink, 1f)
            val bounds = Rect(0, 0, cacheWidth, cacheHeight)
            canvas.translate(((width - drawWidth.roundToInt()) / 2f).roundToInt().toFloat(),
                ((height - drawHeight.roundToInt()) / 2f).roundToInt().toFloat())
            canvas.drawBitmap(cache, bounds, bounds, Paint(FLAGS))
        } finally {
            cache.recycle()
        }
    }

    // Independent natural font metrics and line breaking for the English About labels.
    // The headline distributes leading equally, including the first and last lines.
    // BodyMedium trims first ascent and last descent but retains its inter-baseline distance.
    fun assertLabel(view: TextView, text: String, width: Int, headline: Boolean): Int {
        val metrics = view.resources.displayMetrics
        val enlarged = view.resources.configuration.fontScale == 1.3f
        val sizeSp = if (headline) 24f else 14f
        val heightSp = if (headline) 32f else 20f
        val sizeDp = if (!enlarged) sizeSp else if (headline) 26.4f else 18.8f
        val size = metrics.density * sizeDp
        val leading = ceil(if (enlarged) heightSp / sizeSp * size else heightSp * metrics.density).toInt()
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            hinting = Paint.HINTING_ON
            isSubpixelText = false
            isLinearText = false
            density = metrics.density
            typeface = Typeface.create(if (headline) Typeface.SANS_SERIF else Typeface.DEFAULT, 400, false)
            textSize = size
        }
        val textWidth = minOf(width, ceil(Layout.getDesiredWidth(text, paint)).toInt())
        assertEquals("measured width of $text", textWidth, view.measuredWidth)
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, textWidth)
            .setIncludePad(false)
            .setUseLineSpacingFromFallbacks(true)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setUseBoundsForWidth(false)
            .build()
        val lines = layout.lineCount
        val ascent = layout.getLineAscent(0)
        val descent = layout.getLineDescent(0)
        val natural = descent - ascent
        val baseline = if (headline) leading - descent - ceil((leading - natural) * .5f).toInt() else -ascent
        val height = if (headline) lines * leading else natural + (lines - 1) * leading
        assertEquals(text, view.text.toString())
        assertEquals("text size of $text", size, view.textSize, .01f)
        assertEquals(paint.typeface, view.typeface)
        assertEquals(0f, view.letterSpacing, 0f)
        assertFalse(view.includeFontPadding)
        assertEquals("lines of $text", lines, view.lineCount)
        assertEquals("measured height of $text", height, view.measuredHeight)
        assertEquals("first baseline of $text", baseline, view.baseline)
        val actual = requireNotNull(view.layout)
        for (i in 1 until lines) {
            assertEquals("baseline distance in $text", leading, actual.getLineBaseline(i) - actual.getLineBaseline(i - 1))
        }
        return height
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/** Compare the packaged renderer on both edges with main's independently phased Android shader. */
@RunWith(AndroidJUnit4::class)
class NativeWindowInsetsMaterialTest {
    @Test fun nativeMaterialsShareTileAndKeepStatusPhaseAcrossThemeChanges() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val frame = NativeWindowInsetsFrame(context)
        val width = 128
        val height = 48
        val band = 12
        frame.layout(0, 0, width, height)
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, band, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, band))
            .build()
        ViewCompat.dispatchApplyWindowInsets(frame, insets)
        val actual = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val expected = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            var previousTile: Bitmap? = null
            for (dark in listOf(false, true)) {
                actual.eraseColor(Color.MAGENTA)
                frame.setMaterialTheme(dark)
                frame.draw(Canvas(actual))
                val tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
                previousTile?.let { assertSame(it, tile) }
                previousTile = tile
                val reference = Canvas(expected)
                expected.eraseColor(Color.MAGENTA)
                fun stripe(top: Int, bottom: Int, base: Int, alpha: Int, seed: Int) {
                    val shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                    if (seed != 0) {
                        shader.setLocalMatrix(Matrix().apply {
                            setTranslate(Math.floorMod(seed * 37, tile.width).toFloat(),
                                Math.floorMod(seed * 61, tile.height).toFloat())
                        })
                    }
                    // Match NoiseDrawable's two full-bounds rects under the edge clip.
                    val flags = Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG
                    val fill = Paint(flags).apply { color = base }
                    val grain = Paint(flags).also {
                        it.color = Color.BLACK
                        it.shader = shader
                        it.alpha = alpha
                    }
                    val save = reference.save()
                    reference.clipRect(0, top, width, bottom)
                    reference.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
                    reference.drawRect(0f, 0f, width.toFloat(), height.toFloat(), grain)
                    reference.restoreToCount(save)
                }
                stripe(0, band, Color.BLACK, 255, 0x5A17)
                stripe(height - band, height,
                    context.getColor(if (dark) R.color.reverb_window_dark else R.color.reverb_window_light),
                    if (dark) 255 else 56, 0)
                for (y in 0 until height) for (x in 0 until width) {
                    assertEquals("dark=$dark ($x,$y)", expected.getPixel(x, y), actual.getPixel(x, y))
                }
            }
        } finally {
            frame.setMaterialTheme(null)
            actual.recycle()
            expected.recycle()
        }
    }
}

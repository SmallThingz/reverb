package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.ShapeDrawable
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReverbLightSurfaceGrainTest {
    @Test fun backdropLayersPreserveExactPaintCoverageAndPixelsThroughThemeRoundTrip() {
        val tile = Bitmap.createBitmap(intArrayOf(0x11000000, 0x11ffffff, 0x05000000, 0x05ffffff),
            2, 2, Bitmap.Config.ARGB_8888)
        val actual = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
        val oracle = Bitmap.createBitmap(actual.width, actual.height, Bitmap.Config.ARGB_8888)
        val panel = View(RuntimeEnvironment.getApplication())
        var light: IntArray? = null
        try {
            for (dark in listOf(false, true, false)) {
                val fill = if (dark) Color.BLACK else 0xfff6f6f6.toInt()
                val alpha = if (dark) 255 else 56
                val grain = ReverbMaterialBinding.grainLayer(tile, alpha, 0, 0) as ShapeDrawable
                assertEquals(255, grain.alpha)
                assertEquals(alpha, grain.paint.alpha)
                assertTrue(grain.paint.isDither && grain.paint.isFilterBitmap)
                panel.background = ReverbMaterialBinding(arrayOf<Drawable>(ColorDrawable(fill), grain), fill, 0, alpha, 1f)
                panel.layout(0, 0, actual.width, actual.height)
                panel.draw(Canvas(actual))
                oracle.eraseColor(fill)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
                paint.shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                paint.alpha = alpha
                Canvas(oracle).drawRect(0f, 0f, actual.width.toFloat(), actual.height.toFloat(), paint)
                assertTrue(oracle.sameAs(actual))
                val pixels = IntArray(actual.width * actual.height)
                actual.getPixels(pixels, 0, actual.width, 0, 0, actual.width, actual.height)
                assertTrue(pixels.toSet().size > 1)
                if (light == null) light = pixels else if (!dark) assertArrayEquals(light, pixels)
            }
        } finally {
            ReverbMaterialBinding.release(panel)
            oracle.recycle()
            actual.recycle()
            tile.recycle()
        }
    }
}

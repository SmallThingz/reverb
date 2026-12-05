package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReverbMaterialBindingTest {
    @Test fun nativeWindowEdgeResolvesBothPresetsAndPhasesFromOneTile() = runOnDeviceMain {
        val host = View(InstrumentationRegistry.getInstrumentation().targetContext)
        val page = ReverbMaterialBinding.windowEdge(host, false, false)
        val tile = requireNotNull(ReverbMaterialBinding.cachedGrain())
        assertEquals(1024, tile.width)
        assertEquals(1024, tile.height)

        fun verify(drawable: LayerDrawable, fill: Int, alpha: Int, x: Float, y: Float) {
            val base = drawable.getDrawable(0) as GradientDrawable
            assertEquals(fill, requireNotNull(base.color).defaultColor)
            val grain = drawable.getDrawable(1) as ShapeDrawable
            assertEquals(255, grain.alpha)
            assertEquals(alpha, grain.paint.alpha)
            val phase = Matrix()
            (grain.paint.shader as BitmapShader).getLocalMatrix(phase)
            val origin = floatArrayOf(0f, 0f)
            phase.mapPoints(origin)
            assertArrayEquals(floatArrayOf(x, y), origin, 0f)
            assertSame(tile, ReverbMaterialBinding.cachedGrain())
        }

        verify(page as LayerDrawable, 0xfff6f6f6.toInt(), 56, 0f, 0f)
        val night = ReverbMaterialBinding.windowEdge(host, true, false)
        verify(night as LayerDrawable, 0xff000000.toInt(), 255, 0f, 0f)
        for (dark in listOf(false, true)) {
            val status = ReverbMaterialBinding.windowEdge(host, dark, true)
            assertNotSame(night, status)
            verify(status as LayerDrawable, 0xff000000.toInt(), 255, 339f, 891f)
        }
        // Creating edge drawables leaves ownership (including release) with the caller.
        assertNull(host.background)
    }
}

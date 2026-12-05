package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
class NativeWindowInsetsFrameTest {
    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun preEdgeToEdgeBarsExposeTheCurrentWindowBackdrop() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            assertEquals(Color.TRANSPARENT, activity.get().window.navigationBarColor)
            assertEquals(Color.TRANSPARENT, activity.get().window.statusBarColor)
        } finally {
            activity.destroy()
        }
    }

    @Test
    @Config(sdk = [35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun zeroFrameReleasesBothMaterialsAndOnlyTheNextVisibleDrawRemountsThem() {
        val created = mutableListOf<Pair<Boolean, Boolean>>()
        val frame = NativeWindowInsetsFrame(RuntimeEnvironment.getApplication()) { _, dark, status ->
            created += dark to status
            ColorDrawable(if (status) Color.BLUE else Color.GREEN)
        }
        val renderer = View(frame.context)
        frame.addView(renderer, -1, -1)
        fun resize(width: Int, height: Int) {
            fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
            frame.measure(exact(width), exact(height))
            frame.layout(0, 0, width, height)
        }
        val bitmap = Bitmap.createBitmap(30, 40, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            frame.setMaterialTheme(false)
            resize(30, 40)
            ViewCompat.dispatchApplyWindowInsets(frame, WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 3, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 5))
                .build())
            val materials = listOf(false to false, true to true)
            frame.draw(canvas)
            assertEquals(materials, created)
            for ((width, height) in listOf(0 to 8, 30 to 0)) {
                resize(30, 8)
                assertEquals(0, renderer.height)
                bitmap.eraseColor(Color.TRANSPARENT)
                val prior = created.toList()
                frame.draw(canvas)
                assertEquals(prior, created)
                assertEquals(Color.BLUE, bitmap.getPixel(15, 0))
                assertEquals(Color.GREEN, bitmap.getPixel(15, 7))

                resize(width, height)
                for (name in listOf("pageMaterial", "statusMaterial")) {
                    val field = NativeWindowInsetsFrame::class.java.getDeclaredField(name)
                    field.isAccessible = true
                    assertNull(name, field.get(frame))
                }
                frame.draw(canvas)
                resize(30, 40)
                assertEquals(prior, created)
                bitmap.eraseColor(Color.TRANSPARENT)
                frame.draw(canvas)
                assertEquals(prior + materials, created)
                assertEquals(Color.BLUE, bitmap.getPixel(15, 0))
                assertEquals(Color.GREEN, bitmap.getPixel(15, 39))
            }
        } finally { bitmap.recycle() }
    }

    @Test
    @Config(sdk = [35])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun protectsStatusEdgesAndReservesKeyboardSpaceWithoutColoringIt() {
        val created = mutableListOf<Pair<Boolean, Boolean>>()
        val frame = NativeWindowInsetsFrame(RuntimeEnvironment.getApplication()) { _, dark, status ->
            created += dark to status
            ColorDrawable(if (status) Color.BLUE else if (dark) Color.DKGRAY else Color.LTGRAY)
        }
        frame.setMaterialTheme(false)
        frame.setBackgroundColor(Color.WHITE)
        frame.layout(0, 0, 30, 40)
        val bitmap = Bitmap.createBitmap(30, 40, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun apply(status: Insets) {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), status)
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 8))
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(6, 0, 0, 0))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 13))
                .build()
            ViewCompat.dispatchApplyWindowInsets(frame, insets)
            frame.draw(canvas)
        }

        apply(Insets.of(2, 3, 4, 5))
        assertEquals(13, frame.paddingBottom)
        assertEquals(6, frame.paddingLeft)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val expected = when {
                x < 2 || x >= 26 || y < 3 || y >= 35 -> Color.BLUE
                x < 6 || y >= 32 -> Color.LTGRAY
                else -> Color.WHITE
            }
            assertEquals("pixel ($x,$y)", expected, bitmap.getPixel(x, y))
        }
        val lightPage = false to false
        val darkStatus = true to true
        val darkPage = true to false
        apply(Insets.NONE)
        assertEquals(Color.LTGRAY, bitmap.getPixel(15, 39))
        assertEquals(Color.WHITE, bitmap.getPixel(15, 28))
        assertEquals(listOf(lightPage, darkStatus), created)

        frame.setMaterialTheme(true)
        apply(Insets.of(0, 3, 0, 0))
        assertEquals(Color.DKGRAY, bitmap.getPixel(15, 39))
        assertEquals(Color.BLUE, bitmap.getPixel(15, 0))
        assertEquals(listOf(lightPage, darkStatus, darkPage), created)

        frame.setMaterialTheme(null)
        frame.draw(canvas)
        assertEquals(Color.WHITE, bitmap.getPixel(15, 0))
        assertEquals(Color.WHITE, bitmap.getPixel(15, 39))
        frame.setMaterialTheme(true)
        frame.draw(canvas)
        assertEquals(listOf(lightPage, darkStatus, darkPage, darkPage, darkStatus), created)
        bitmap.recycle()
    }
}

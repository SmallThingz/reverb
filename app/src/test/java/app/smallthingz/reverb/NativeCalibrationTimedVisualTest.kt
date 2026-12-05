package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeCalibrationTimedVisualTest {
    private class Frames : NativeWaveformClock {
        var next: Choreographer.FrameCallback? = null
            private set
        override fun post(frame: Choreographer.FrameCallback) { check(next == null); next = frame }
        override fun remove(frame: Choreographer.FrameCallback) { if (next === frame) next = null }
        fun at(millis: Long) {
            val scheduled = checkNotNull(next)
            next = null
            scheduled.doFrame(millis * 1_000_000)
        }
    }

    private class Mount(val activity: Activity, val layer: FrameLayout) {
        val frames = Frames()
        val actions = mutableListOf<String>()
        val slots = NativeSettingsCalibrationSlots(frames) { id, value ->
            assertEquals("calibration.press", id)
            actions += value
        }
        var dark = false
        fun bind(mode: String, progress: Float?, sample: Long? = 1, live: Boolean = true): NativeCalibrationPressButton {
            val labelId = when (mode) {
                "holding" -> R.string.silence_release_to_finish
                "timed" -> R.string.common_cancel
                else -> R.string.silence_calibrate
            }
            val item = NativeItem("calibration.press", activity.getString(labelId), mode, "settings-calibration",
                calibrationProgress = progress, calibrationSampleId = sample)
            slots.bind(layer, item, dark, intArrayOf(0, 0, 0, 320, 64), 0, preview = !live)
            layer.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY))
            layer.layout(0, 0, 320, 64)
            return (layer.getChildAt(0) as NativeCalibrationPressButton).also {
                assertTrue(it.isAttachedToWindow && it.isShown && it.windowVisibility == View.VISIBLE)
            }
        }
    }

    private fun mounted(block: Mount.() -> Unit) {
        // Legacy Robolectric sessions read this flag when registering the decor.
        val option = "robolectric.areWindowsMarkedVisible"
        val previousVisibility = System.setProperty(option, "true")
        val controller = try {
            Robolectric.buildActivity(Activity::class.java).setup().visible().windowFocusChanged(true)
        } finally {
            if (previousVisibility == null) System.clearProperty(option) else System.setProperty(option, previousVisibility)
        }
        val activity = controller.get()
        val mount = Mount(activity, FrameLayout(activity))
        val previous = ReverbMaterialBinding.cachedGrain()
        val tile = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val scale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            Canvas(tile).drawPaint(Paint().apply { shader = NativeSurfaceMaterial.grainShader() })
            ReverbMaterialBinding.publishGrain(tile)
            setScale.invoke(null, 1f)
            activity.setContentView(mount.layer)
            mount.block()
        } finally {
            mount.slots.clear()
            controller.pause().stop().destroy()
            ReverbMaterialBinding.publishGrain(previous)
            setScale.invoke(null, scale)
        }
    }

    private fun raster(view: View) = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        .also { view.draw(Canvas(it)) }

    @Test fun onlyTimedCancelPaintsTheLeadingCloseAtReleasedSizeGapAndInk() = mounted {
        for (night in listOf(false, true)) for (rtl in listOf(false, true)) {
            dark = night
            layer.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val button = bind("idle", null, null)
            assertNull(button.compoundDrawablesRelative[0])
            assertSame(button, bind("holding", null))
            assertNull(button.compoundDrawablesRelative[0])
            assertSame(button, bind("timed", 0f))
            assertEquals(activity.getString(R.string.common_cancel), button.contentDescription)
            val ink = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.NEUTRAL_INK)
            assertEquals(ink, button.currentTextColor)
            val actual = raster(button)
            val glyph = requireNotNull(button.compoundDrawablesRelative[0])
            glyph.alpha = 0
            val expected = try { raster(button) } finally { glyph.alpha = 255 }
            assertFalse("Timed face must actually paint Close", expected.sameAs(actual))
            val labelWidth = ceil(Layout.getDesiredWidth(button.text, button.paint).toDouble()).toInt()
            val left = ((320 - labelWidth - 20 - 8) / 2f + if (rtl) labelWidth + 8 else 0).roundToInt()
            requireNotNull(activity.getDrawable(R.drawable.reverb_icon_close)).mutate().apply {
                setTint(ink)
                setBounds(left, 22, left + 20, 42)
                draw(Canvas(expected))
            }
            assertTrue("Timed Close pixels, dark=$night rtl=$rtl", actual.sameAs(expected))
            assertEquals(8, button.compoundDrawablePadding)
        }
        val button = bind("timed", .2f, 2)
        fun touch(action: Int, time: Long) {
            val event = MotionEvent.obtain(100, time, action, 40f, 30f, 0)
            try { button.dispatchTouchEvent(event) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 100)
        bind("timed", .3f, 3)
        touch(MotionEvent.ACTION_UP, 132)
        assertTrue(actions.isEmpty())
        assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf("click"), actions)
        bind("idle", null, null)
        assertNull(button.compoundDrawablesRelative[0])
    }

    @Test fun finiteSamplesRetargetFromPaintedVelocityWhileSemanticsReportTheNewTarget() = mounted {
        for (rtl in listOf(false, true)) {
            dark = rtl
            layer.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            bind("idle", null, null)
            val button = bind("timed", 0f)
            val empty = raster(button)
            val primary = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.FILLED_FILL)
            val full = empty.copy(Bitmap.Config.ARGB_8888, true)
            Canvas(full).drawRect(0f, 0f, 320f, 64f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = (primary and 0xffffff) or (56 shl 24)
            })
            fun assertFill(fraction: Double) {
                val actual = raster(button)
                val edge = 320 * fraction
                for (x in 12 until 308) {
                    val logical = if (rtl) 320 - x - .5 else x + .5
                    if (abs(logical - edge) < 1) continue // Only the subpixel boundary is antialiased.
                    val ref = if (logical < edge) full else empty
                    assertEquals("fraction=$fraction rtl=$rtl x=$x", ref.getPixel(x, 8), actual.getPixel(x, 8))
                }
            }
            assertSame(button, bind("timed", .8f))
            assertEquals("80%", ViewCompat.getStateDescription(button))
            assertEquals(.8f, button.createAccessibilityNodeInfo().rangeInfo.current, 0f)
            frames.at(1000)
            assertFill(0.0)
            frames.at(1050)
            val at50 = .8 * (1 - 2 * exp(-1.0))
            assertFill(at50)
            bind("timed", .95f)
            assertFill(at50)
            assertEquals("95%", ViewCompat.getStateDescription(button))
            // At 50 ms the first sample's velocity is 0.8 * 400 * .05 * exp(-1).
            val offset = at50 - .95
            val slope = 16 * exp(-1.0) + 20 * offset
            frames.at(1100)
            assertFill(.95 + (offset + slope * .05) * exp(-1.0))
            bind("timed", .95f)
            frames.at(2000)
            assertFill(.95)
            assertNull(frames.next)
            bind("timed", .5f)
            val stale = checkNotNull(frames.next)
            bind("timed", .125f, 2)
            stale.doFrame(2_100_000_000)
            assertFill(0.0)
            bind("timed", .625f, 2, live = false)
            assertNull(frames.next)
            assertFill(.625)
            assertFalse(button.performClick())
            assertTrue(actions.isEmpty())
            bind("timed", 1f, 2)
            layer.visibility = View.INVISIBLE
            assertNull(frames.next)
            layer.visibility = View.VISIBLE
            assertFill(1.0)
            bind("timed", .5f, 2)
            val removed = checkNotNull(frames.next)
            slots.clear()
            removed.doFrame(2_200_000_000)
            assertNull(frames.next)
            assertFalse(button.isAttachedToWindow)
        }
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton
import app.smallthingz.nativecomponents.reverb.NativeSettingsCalibrationSlots

import app.smallthingz.nativecomponents.reverb.NativeWaveformClock
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.text.BoringLayout
import android.text.Layout
import android.text.TextDirectionHeuristics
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
        val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources, frames) { id, value ->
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

    @Test fun calibrationRippleUsesMeasuredRadiusAfterResizeAndThemeRebind() = mounted {
        val originalButton = bind("idle", null, sample = null)
        val originalRipple = originalButton.foreground
        for (darkTheme in listOf(false, true)) {
            val idle = bind("idle", null, sample = null)
            idle.isPressed = true
            dark = darkTheme
            val button = bind("idle", null, sample = null)
            assertSame(originalButton, button)
            assertSame(originalRipple, button.foreground)
            assertTrue(button.isPressed)
            button.isPressed = false
            fun assertRadius(expected: Int) {
                val ripple = button.foreground as android.graphics.drawable.RippleDrawable
                assertEquals(expected, ripple.radius)
                val mask = ripple.findDrawableByLayerId(android.R.id.mask) as android.graphics.drawable.ColorDrawable
                assertEquals(android.graphics.Color.WHITE, mask.color)
            }
            // This fixture is mdpi. Values come from the released row's diagonal/2 + 10dp rule.
            assertRadius(173) // 320 x 64
            for ((w, h, expected) in listOf(Triple(40, 40, 38), Triple(120, 20, 71), Triple(1, 1, 11))) {
                button.layout(0, 0, w, h)
                assertRadius(expected)
            }
            val same = bind("timed", .5f)
            assertSame(button, same)
            assertRadius(173)
        }
    }

    @Test fun calibrationDoesNotInheritFrameworkButtonElevationInEitherTheme() = mounted {
        for ((theme, darkTheme) in listOf(R.style.Theme_Reverb_Light to false, R.style.Theme_Reverb_Dark to true)) {
            val themed = android.view.ContextThemeWrapper(activity, theme)
            // The real app theme must exercise the platform default that this owner replaces.
            val stock = android.widget.Button(themed)
            assertNotNull(stock.stateListAnimator)
            stock.stateListAnimator = null
            val button = NativeCalibrationPressButton(themed, ReverbCalibrationFaceIds.press, Frames()) { }
            fun assertFlat() {
                assertNull(button.stateListAnimator)
                assertEquals(0f, button.elevation, 0f)
                assertEquals(0f, button.translationZ, 0f)
            }
            try {
                assertFlat()
                layer.addView(button, 320, 64)
                button.layout(0, 0, 320, 64)
                for (mode in listOf("idle", "holding", "timed")) {
                    val label = when (mode) {
                        "holding" -> R.string.silence_release_to_finish
                        "timed" -> R.string.common_cancel
                        else -> R.string.silence_calibrate
                    }
                    button.bind(NativeItem("calibration.press", themed.getString(label), mode,
                        "settings-calibration", calibrationSampleId = 77L, calibrationProgress = .5f), darkTheme)
                    for (enabled in listOf(true, false)) for (pressed in listOf(true, false)) {
                        button.isEnabled = enabled
                        button.isPressed = pressed
                        button.jumpDrawablesToCurrentState()
                        assertFlat()
                    }
                }
                layer.removeView(button)
                layer.addView(button, 320, 64)
                assertFlat()
            } finally {
                button.retire()
                layer.removeView(button)
            }
        }
    }

    @Test fun calibrationLabelInkTracksBaseCoverageAndPreferredColorOnOneButton() = mounted {
        val button = bind("idle", null, null)
        val light = 0xfffcfcfc.toInt()
        val dark = 0xff0e0e0e.toInt()
        val gray = 0xff717171.toInt()
        // Same base and requested ink: the stronger grain range crosses the 4.5 threshold.
        assertEquals(gray, button.settledLabelInk(light, 51, gray))
        assertEquals(0xff000000.toInt(), button.settledLabelInk(light, 128, gray))
        assertEquals(0xffffffff.toInt(), button.settledLabelInk(dark, 128, gray))
        val readable = 0xffdddddd.toInt()
        assertEquals(readable, button.settledLabelInk(dark, 128, readable))
        assertEquals(0x61717171, button.settledLabelInk(dark, 128, 0x61717171))
        assertEquals(gray, button.settledLabelInk(light, 0, gray))
        assertEquals(gray, button.settledLabelInk(0x66fcfcfc, 128, gray))
    }

    @Test fun onlyTimedCancelPaintsTheLeadingCloseAtReleasedSizeGapAndInk() = mounted {
        for (night in listOf(false, true)) for (rtl in listOf(false, true)) {
            dark = night
            bind("idle", null, null, live = false) // Compare the settled glyph and label.
            layer.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            val button = bind("idle", null, null)
            assertNull(button.compoundDrawablesRelative[0])
            assertSame(button, bind("holding", null))
            assertNull(button.compoundDrawablesRelative[0])
            assertSame(button, bind("timed", 0f))
            assertEquals(activity.getString(R.string.common_cancel), button.contentDescription)
            val preferred = NativeSurfaceMaterial.color(activity, dark, NativeSurfaceMaterial.NEUTRAL_INK)
            val material = button.background as ReverbMaterialBinding
            val base = material.getDrawable(0) as android.graphics.drawable.GradientDrawable
            val grain = material.getDrawable(1) as android.graphics.drawable.ShapeDrawable
            val ink = NativeSurfaceMaterial.pageInk(requireNotNull(base.color).defaultColor, grain.paint.alpha, preferred).toInt()
            assertEquals(ink, button.currentTextColor)
            val actual = raster(button)
            val glyph = requireNotNull(button.compoundDrawablesRelative[0])
            glyph.alpha = 0
            val expected = try { raster(button) } finally { glyph.alpha = 255 }
            assertFalse("Timed face must actually paint Close", expected.sameAs(actual))
            val direction = if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR
            val metrics = BoringLayout.isBoring(button.text, button.paint, direction, true, null)
            val advance = metrics?.width?.toFloat()
                ?: ceil(Layout.getDesiredWidth(button.text, button.paint))
            assertFalse(button.useBoundsForWidth)
            assertFalse(button.shiftDrawingOffsetForStartOverhang)
            assertTrue(button.letterSpacing != 0f)
            val labelWidth = ceil(advance + 0.5f).toInt()
            assertEquals(labelWidth, button.width - button.compoundPaddingLeft - button.compoundPaddingRight)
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
            // This geometry oracle needs a settled palette in both directions.
            bind("idle", null, null, live = false)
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

    @Test fun liveBodyRebindPreservesTheDisplayedFillAndInkUntilAFrameOrHide() = mounted {
        dark = false
        val press = bind("timed", 1f)
        fun fill() = requireNotNull(((press.background as ReverbMaterialBinding)
            .getDrawable(0) as android.graphics.drawable.GradientDrawable).color).defaultColor
        val lightFill = fill()
        val lightInk = press.currentTextColor
        dark = true
        assertSame(press, bind("timed", 1f))
        assertEquals(lightFill, fill())
        // Rebinding switches grain coverage immediately, but not the raw foreground.
        val material = press.background as ReverbMaterialBinding
        val alpha = (material.getDrawable(1) as android.graphics.drawable.ShapeDrawable).paint.alpha
        val raw = NativeSurfaceMaterial.color(activity, false, NativeSurfaceMaterial.NEUTRAL_INK)
        assertEquals(NativeSurfaceMaterial.pageInk(lightFill, alpha, raw).toInt(), press.currentTextColor)
        layer.visibility = View.INVISIBLE
        layer.visibility = View.VISIBLE
        val darkFill = fill()
        val darkInk = press.currentTextColor
        assertNotEquals(lightFill, darkFill)
        val preferred = NativeSurfaceMaterial.color(activity, true, NativeSurfaceMaterial.NEUTRAL_INK)
        assertEquals(NativeSurfaceMaterial.pageInk(darkFill, alpha, preferred).toInt(), darkInk)
        assertNotEquals(lightInk, darkInk)
        assertSame(press, bind("timed", 1f, live = false))
        assertEquals(darkFill, fill())
        assertEquals(darkInk, press.currentTextColor)
        assertTrue(actions.isEmpty())
    }

    @Test fun liveThemeSwitchStartsAtDisplayedOverlayAndHidingSettlesTheNewTint() = mounted {
        dark = false
        bind("timed", 1f, live = false)
        val press = bind("timed", 1f)
        fun tint(night: Boolean) =
            (NativeSurfaceMaterial.color(activity, night, NativeSurfaceMaterial.FILLED_FILL) and 0xffffff) or (56 shl 24)
        val light = tint(false)
        val night = tint(true)
        assertNotEquals(light, night)
        fun expected(color: Int): Int {
            val bitmap = Bitmap.createBitmap(press.width, press.height, Bitmap.Config.ARGB_8888)
            return try {
                val canvas = Canvas(bitmap)
                press.background.draw(canvas)
                canvas.drawColor(color)
                bitmap.getPixel(160, 6)
            } finally { bitmap.recycle() }
        }
        fun pixel(): Int = raster(press).let { try { it.getPixel(160, 6) } finally { it.recycle() } }
        dark = true
        assertSame(press, bind("timed", 1f))
        assertNotEquals(expected(light), expected(night))
        assertEquals(expected(light), pixel()) // No Android frame has elapsed since this retarget.
        layer.visibility = View.INVISIBLE
        layer.visibility = View.VISIBLE
        assertEquals(expected(night), pixel())
        assertTrue(actions.isEmpty())
    }

    @Test fun heldPulseUsesOneReversingPlatformAnimatorWhileTheCurrentFaceIsAttached() = mounted {
        val button = bind("holding", null)
        val field = button.javaClass.getDeclaredField("heldPulse").apply { isAccessible = true }
        fun current() = field.get(button) as? ValueAnimator
        val pulse = requireNotNull(current())
        assertEquals(900L, pulse.duration)
        assertEquals(ValueAnimator.REVERSE, pulse.repeatMode)
        assertEquals(ValueAnimator.INFINITE, pulse.repeatCount)
        assertTrue(pulse.interpolator is android.view.animation.AccelerateDecelerateInterpolator)
        fun sample(time: Long, opacity: Float): Int {
            pulse.currentPlayTime = time
            assertEquals(opacity, pulse.animatedValue as Float, .0001f)
            return raster(button).getPixel(20, 8)
        }
        val low = sample(0L, .45f)
        val mid = sample(450L, .725f)
        val high = sample(900L, 1f)
        assertNotEquals(low, high)
        assertNotEquals(low, mid)
        assertEquals(mid, sample(1350L, .725f))
        assertSame(button, bind("holding", null))
        assertSame(pulse, current())
        assertEquals(activity.getString(R.string.silence_sampling), ViewCompat.getStateDescription(button))

        bind("timed", .4f)
        assertNull(current())
        assertFalse(pulse.isStarted)
        bind("holding", null, sample = 2L, live = false)
        assertNull(current())
        assertSame(button, bind("holding", null, sample = 2L))
        val again = requireNotNull(current())
        assertNotSame(pulse, again)
        layer.removeView(button)
        assertNull(current())
        assertFalse(again.isStarted)
        layer.addView(button)
        val visible = requireNotNull(current())
        button.retire()
        assertNull(current())
        assertFalse(visible.isStarted)
        assertTrue(actions.isEmpty())
    }

    @Test fun closingDetachedPreviewLeavesSameSampleLiveFrameAndClickOwned() = mounted {
        val live = bind("timed", 0f, sample = 31L)
        assertSame(live, bind("timed", .75f, sample = 31L))
        val scheduled = requireNotNull(frames.next)
        val detached = FrameLayout(activity)
        val preview = app.smallthingz.nativecomponents.reverb.NativeSettingsPreviewFaces(detached,
            ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources,
            R.string.compression_faster, R.string.compression_smaller, reverbTypography)
        lateinit var copy: NativeCalibrationPressButton
        try {
            val item = NativeItem("calibration.press", activity.getString(R.string.common_cancel),
                "timed", "settings-calibration", calibrationProgress = .25f, calibrationSampleId = 31L)
            preview.place(listOf(item), intArrayOf(64, 0, 0, 0, 320, 64), dark, 1f)
            assertEquals(1, detached.childCount)
            copy = detached.getChildAt(0) as NativeCalibrationPressButton
            assertNotSame(live, copy)
            assertFalse(copy.isAttachedToWindow)
            assertEquals(.25f, copy.createAccessibilityNodeInfo().rangeInfo.current, 0f)
            assertFalse(copy.performClick())
        } finally {
            preview.close()
        }
        assertNull(copy.parent)
        assertFalse(copy.performClick())
        assertSame(layer, live.parent)
        assertSame(scheduled, frames.next)
        frames.at(1000)
        assertNotNull(frames.next) // Live animation is still admitted and schedules its successor.
        assertEquals(.75f, live.createAccessibilityNodeInfo().rangeInfo.current, 0f)
        assertTrue(actions.isEmpty())
        assertTrue(live.performClick())
        assertEquals(listOf("click"), actions)
    }

    @Test fun heldPointerAndFrameworkClickCannotConsumeEachOthersTerminal() = mounted {
        val press = bind("idle", null, sample = null)
        var frameworkClicks = 0
        press.setOnClickListener { frameworkClicks++ }
        fun touch(action: Int, time: Long) {
            val event = MotionEvent.obtain(1000L, time, action, press.width / 2f, press.height / 2f, 0)
            try { assertTrue(press.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, 1000L)
        assertEquals(listOf("down"), actions)
        // Even before the owner publishes holding, the physical pointer already owns DOWN.
        assertFalse(press.performClick())
        assertSame(press, bind("holding", null, sample = 37L))
        assertFalse(press.performClick())
        assertEquals(0, frameworkClicks)
        assertEquals(listOf("down"), actions)
        touch(MotionEvent.ACTION_UP, 1032L)
        assertEquals(listOf("down", "tap"), actions)

        // Pointer is gone, but a still-published holding sample is not a timed Cancel.
        assertFalse(press.performClick())
        assertSame(press, bind("timed", .25f, sample = 37L))
        assertTrue(press.performClick())
        assertSame(press, bind("idle", null, sample = null))
        assertTrue(press.performClick())
        assertEquals(2, frameworkClicks)
        assertEquals(listOf("down", "tap", "click", "click"), actions)
    }

    @Test fun frameworkClickMustStillOwnTheVisibleAttachmentAfterItsListener() = mounted {
        val button = bind("timed", .5f, sample = 19L)
        var frameworkClicks = 0
        button.setOnClickListener { frameworkClicks++; layer.visibility = View.INVISIBLE }
        assertTrue(button.performClick())
        assertFalse(button.isShown)
        assertFalse(button.performClick())
        assertEquals(1, frameworkClicks)
        assertTrue(actions.isEmpty())

        layer.visibility = View.VISIBLE
        button.setOnClickListener {
            frameworkClicks++
            val params = button.layoutParams
            layer.removeView(button)
            layer.addView(button, params)
        }
        // The exact same sample, parent, and View are visible again before the listener returns.
        // The old click was admitted, but the new attachment must not receive its action.
        assertTrue(button.performClick())
        assertTrue(button.isAttachedToWindow && button.isShown)
        assertEquals(2, frameworkClicks)
        assertTrue(actions.isEmpty())

        button.setOnClickListener(null)
        assertTrue(button.performClick())
        assertEquals(listOf("click"), actions)
    }

    @Test fun calibrationTraversalFollowsItsBindingRatherThanItsPaint() = mounted {
        val press = bind("idle", null, sample = null)
        fun inTraversal(): Boolean {
            val candidates = ArrayList<View>()
            layer.addFocusables(candidates, View.FOCUS_FORWARD, View.FOCUSABLES_ALL)
            return press in candidates
        }
        assertTrue(inTraversal())
        val idle = NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration")
        val hint = activity.getString(R.string.silence_calibration_hint)
        assertTrue(press.contentDescription.contains(hint))
        press.bind(idle.copy(enabled = false))
        assertEquals(idle.label, press.contentDescription)
        assertFalse(press.isFocusable)
        assertFalse(inTraversal())
        assertSame(press, bind("idle", null, sample = null, live = false))
        assertTrue(press.isEnabled)
        assertEquals(activity.getString(R.string.silence_calibrate), press.contentDescription)
        assertFalse(inTraversal())
        assertSame(press, bind("idle", null, sample = null))
        assertTrue(press.contentDescription.contains(hint))
        assertTrue(inTraversal())
        press.retire()
        assertFalse(press.isFocusable)
        assertFalse(inTraversal())
    }

    @Test fun cancelDuringBindCannotPlaceTheObsoleteRowOverTheNewPublication() = mounted {
        for (replace in listOf(false, true)) {
            val idle = NativeItem("calibration.press", activity.getString(R.string.silence_calibrate),
                "idle", "settings-calibration")
            val fresh = idle.copy(label = activity.getString(R.string.common_cancel), value = "timed",
                calibrationSampleId = 8L, calibrationProgress = 1f)
            val events = mutableListOf<String>()
            lateinit var owner: NativeSettingsCalibrationSlots
            fun place(item: NativeItem, left: Int) = owner.bindRow(layer, item, false,
                intArrayOf(0, left, 4, left + 190, 58), 0, false, true, 0, 0) as NativeCalibrationPressButton?
            var newest: NativeCalibrationPressButton? = null
            owner = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press,
                clearanceDialResources, frames) { _, command ->
                events += command
                if (command == "cancel") {
                    if (replace) owner.clear()
                    newest = place(fresh, 21)
                }
            }
            try {
                val first = requireNotNull(place(idle, 0))
                first.layout(0, 4, 190, 58)
                val down = MotionEvent.obtain(10L, 10L, MotionEvent.ACTION_DOWN, 12f, 12f, 0)
                try { assertTrue(first.dispatchTouchEvent(down)) } finally { down.recycle() }
                assertNull(place(idle.copy(enabled = false), 73))
                val current = requireNotNull(newest)
                assertEquals(1, layer.childCount)
                assertSame(current, layer.getChildAt(0))
                if (replace) assertNull(first.parent) else assertSame(first, current)
                assertEquals(21, (current.layoutParams as FrameLayout.LayoutParams).leftMargin)
                assertEquals(fresh.label, current.text.toString())
                assertEquals(fresh.label, current.contentDescription)
                assertTrue(current.isEnabled && current.isFocusable)
                assertEquals(listOf("down", "cancel"), events)
            } finally { owner.clear() }
        }
    }

    @Test fun throwingStartReleasesOnlyItsPressAndDoesNotCancelAnUnconfirmedSample() = mounted {
        for (nested in listOf(false, true)) {
            val failure = IllegalStateException("start failed")
            val events = mutableListOf<String>()
            var throwOnce = true
            lateinit var button: NativeCalibrationPressButton
            fun touch(action: Int, time: Long) {
                val e = MotionEvent.obtain(10L, time, action, 12f, 12f, 0)
                try { assertTrue(button.dispatchTouchEvent(e)) } finally { e.recycle() }
            }
            button = NativeCalibrationPressButton(activity, ReverbCalibrationFaceIds.press, frames) { event ->
                events += event
                if (event == "down" && throwOnce) {
                    throwOnce = false
                    if (nested) touch(MotionEvent.ACTION_DOWN, 10L) // Same pointer id and timestamp.
                    throw failure
                }
            }
            layer.addView(button, 320, 64)
            try {
                button.layout(0, 0, 320, 64)
                button.bind(NativeItem("calibration.press", activity.getString(R.string.silence_calibrate),
                    "idle", "settings-calibration"), false)
                assertSame(failure, assertThrows(IllegalStateException::class.java) { touch(MotionEvent.ACTION_DOWN, 10L) })
                assertEquals(nested, button.isPressed)
                touch(MotionEvent.ACTION_UP, 11L)
                assertEquals(if (nested) listOf("down", "down", "tap") else listOf("down"), events)
                assertTrue(button.performClick())
                assertEquals("click", events.last())
            } finally {
                button.retire()
                layer.removeView(button)
            }
        }
    }

    @Test fun frameworkClickThatRebindsToPreviewCannotDispatchTheLiveAction() = mounted {
        val press = bind("timed", .5f, sample = 19L)
        var frameworkClicks = 0
        press.setOnClickListener {
            frameworkClicks++
            assertSame(press, bind("timed", .5f, sample = 19L, live = false))
        }
        assertTrue(press.performClick()) // Framework accepted the original live click.
        assertEquals(1, frameworkClicks)
        assertFalse(press.isFocusable)
        assertTrue(press.isEnabled) // Preview keeps the enabled appearance, not the action.
        assertTrue(actions.isEmpty())
        assertFalse(press.performClick())
        assertEquals(1, frameworkClicks)
        press.setOnClickListener(null)
        assertSame(press, bind("timed", .5f, sample = 19L))
        assertTrue(press.performClick())
        assertEquals(listOf("click"), actions)
    }

    @Test fun naturalHeightMeasureKeepsTimedCloseGlyphButExactShortHeightClampsIt() = mounted {
        val press = bind("timed", .5f)
        val width = View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
        fun glyphHeight(height: Int, mode: Int): Int {
            press.measure(width, View.MeasureSpec.makeMeasureSpec(height, mode))
            return requireNotNull(press.compoundDrawablesRelative[0]).bounds.height()
        }
        // At this fixture's mdpi, Close is 20px with 8px top and bottom padding.
        assertEquals(20, glyphHeight(0, View.MeasureSpec.UNSPECIFIED))
        assertEquals(4, glyphHeight(20, View.MeasureSpec.EXACTLY))
        assertEquals(0, glyphHeight(0, View.MeasureSpec.EXACTLY))
        assertEquals(20, glyphHeight(65, View.MeasureSpec.EXACTLY))
    }
}

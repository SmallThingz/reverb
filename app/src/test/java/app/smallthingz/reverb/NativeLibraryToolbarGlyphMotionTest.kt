package app.smallthingz.reverb

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Picture
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Button
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.ButtonPresentation
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryToolbarGlyphMotionTest {
    // The original Reverb path recipe aligns 128 equally spaced points per contour by winding and
    // minimum squared distance, and opens both warning cutouts from (12,12). The independent masks
    // sample the two shipped XML paths at the checkpoints below; grey excludes antialiased edges.
    private val masks by lazy {
        requireNotNull(javaClass.getResourceAsStream("/toolbar/library-back-incidents.png")).use {
            requireNotNull(BitmapFactory.decodeStream(it))
        }
    }
    private val steps = listOf(0f, .2f, .25f, .5f, .6f, .625f, .7f, .75f, 1f)

    private inner class Window(val rtl: Boolean) : AutoCloseable {
        val panel = NativePanelFrames("library")
        val host = panel.host
        val motion = host.motion
        private val glyphSize = 46
        private val buttonSize = 92
        private val left = if (rtl) motion.width - 28 - buttonSize else 28
        private val top = 12
        private val startX = left + (buttonSize - glyphSize) / 2
        private val startY = top + (buttonSize - glyphSize) / 2
        private val frame = Bitmap.createBitmap(motion.width, motion.height, Bitmap.Config.ARGB_8888)

        init {
            motion.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            mount(motion.content, true)
            motion.preview = { route ->
                val layer = FrameLayout(host.activity).apply { layoutDirection = motion.layoutDirection }
                mount(layer, route == "home")
                motion.prepareLibraryGlyphPreview(route, layer)
                Picture().apply {
                    val canvas = beginRecording(layer.width, layer.height)
                    try { layer.draw(canvas) } finally { endRecording() }
                }
            }
        }

        private fun mount(root: FrameLayout, home: Boolean) {
            root.removeAllViews()
            root.setBackgroundColor(if (home) Color.BLUE else Color.RED)
            val button = Button(host.activity).apply {
                tag = if (home) "nav:incidents" else "nav:back"
                text = if (home) "Incidents" else "Back"
                layoutDirection = motion.layoutDirection
                background = null
                stateListAnimator = null
                setPadding(0, 0, 0, 0)
                // Both inks use full green. Blue independently distinguishes the endpoint tints.
                setTextColor(if (home) Color.CYAN else Color.GREEN)
            }
            reverbButtonPresentation.bind(button, if (home) ButtonPresentation.INCIDENTS else ButtonPresentation.BACK,
                23, false, Color.TRANSPARENT)
            root.addView(button, FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.LEFT or Gravity.TOP).apply {
                leftMargin = left
                topMargin = top
            })
            root.measure(View.MeasureSpec.makeMeasureSpec(motion.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(motion.height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, motion.width, motion.height)
        }

        fun open() {
            panel.open()
            mount(motion.content, false)
        }

        fun ordinaryClose() {
            panel.back()
            mount(motion.content, true)
        }

        fun settled() {
            panel.settle()
            val home = host.routes.current == "home"
            if (motion.content.getChildAt(0)?.tag != (if (home) "nav:incidents" else "nav:back")) {
                mount(motion.content, home)
            }
        }

        fun glyph(progress: Float) {
            frame.eraseColor(Color.TRANSPARENT)
            motion.draw(Canvas(frame))
            val row = (steps.indexOf(progress).also { assertTrue(it >= 0) } + if (rtl) steps.size else 0) * glyphSize
            for (y in 0 until glyphSize) for (x in 0 until glyphSize) {
                val expected = Color.red(masks.getPixel(x, row + y))
                if (expected == 127) continue
                val pixel = frame.getPixel(startX + x, startY + y)
                val seen = Color.green(pixel)
                if ((expected == 255 && seen < 237) || (expected == 0 && seen > 18)) {
                    fail("Glyph $progress RTL=$rtl pixel ($x,$y) expected green=$expected, saw $seen")
                }
                if (expected == 255 && kotlin.math.abs(Color.blue(pixel) - 255 * progress) > 20) {
                    fail("Glyph $progress at ($x,$y) has unexpected tint 0x${pixel.toUInt().toString(16)}")
                }
            }
            // A second glyph travelling with either page has to cross this strip. Only the
            // stationary toolbar may contain green; the two real compositor backgrounds are red/blue.
            for (y in top + buttonSize until frame.height step 2) {
                for (x in startX until startX + glyphSize step 2) {
                    if (Color.green(frame.getPixel(x, y)) > 50) fail("Duplicate glyph below toolbar at ($x,$y)")
                }
            }
        }

        override fun close() { panel.close(); frame.recycle() }
    }

    private fun checkpoints(run: Window.() -> Unit) {
        for (rtl in listOf(false, true)) Window(rtl).use { it.run() }
    }

    @Test fun libraryToolbar_backBeforeTheFirstOpeningFrameKeepsTheHomeEndpointThroughCancellation() = checkpoints {
        open(); panel.begin(); glyph(1f)
        panel.cancel(); panel.seek(.25f); glyph(.75f)
        settled(); glyph(0f)
    }

    @Test fun libraryToolbar_partialOpeningHandsItsBackGlyphToPredictiveMotionWithoutASwap() = checkpoints {
        open(); panel.seek(.3f); glyph(0f)
        panel.begin(); glyph(0f)
        panel.progress(.5f); glyph(.5f)
        panel.progress(0f); glyph(0f)
        panel.cancel(); panel.seek(.8f); glyph(0f)
        settled(); glyph(0f)
    }

    @Test fun libraryToolbar_partialOpeningAcceptedCloseReopenAndPreviewShareTheHeldGlyph() = checkpoints {
        open(); panel.seek(.4f); glyph(0f)
        ordinaryClose(); glyph(0f)
        panel.seek(.2f); glyph(.5f)
        open(); glyph(.5f)
        panel.seek(.3f); glyph(.25f)
        panel.begin(); glyph(.25f)
        panel.progress(.5f); glyph(.625f)
        panel.progress(1f); glyph(1f)
    }

    @Test fun libraryToolbar_previewCleanupDoesNotResetAnIntermediateGlyph() = checkpoints {
        open(); panel.seek(.4f); panel.begin(); panel.progress(.5f); glyph(.5f)
        panel.cancel(); glyph(.5f)
        panel.seek(.3f); glyph(.25f)
        settled(); glyph(0f)
    }

    @Test fun libraryToolbar_acceptedOrdinaryCloseMorphsToHomeAndRetiresItsLatch() = checkpoints {
        open(); settled()
        panel.commitBack(); glyph(0f)
        panel.seek(.75f); glyph(.25f)
        panel.seek(.25f); glyph(.75f)
        assertEquals("library", host.routes.current)
        settled(); assertEquals("home", host.routes.current); glyph(1f)
        open(); panel.seek(.25f); glyph(0f)
    }

    @Test fun libraryToolbar_interruptedCloseReopensAlongTheSameMorph() = checkpoints {
        open(); settled(); ordinaryClose()
        panel.seek(.4f); glyph(.6f)
        open(); glyph(.6f)
        panel.seek(.8f); glyph(.2f)
        settled(); glyph(0f)
    }

    @Test fun libraryToolbar_initialAndCancelledOpeningNeverStartACloseMorph() = checkpoints {
        val slop = ViewConfiguration.get(host.activity).scaledTouchSlop
        host.touch.one(MotionEvent.ACTION_DOWN, 20f, 900f)
        for (p in listOf(.2f, .6f, .3f)) {
            host.touch.one(MotionEvent.ACTION_MOVE, 20f, 900f - slop - p * motion.height)
            glyph(0f)
        }
        host.touch.one(MotionEvent.ACTION_CANCEL, 20f, 500f)
        settled(); glyph(1f)
        open(); panel.seek(.4f); glyph(0f)
        settled(); glyph(0f)
    }

    @Test fun jumpAfterCommittedClosePaintsTheHomeEndpointAndClearsTheHeldMorph() = checkpoints {
        open(); settled(); panel.begin()
        panel.progress(.7f); glyph(.7f)
        val animator = android.animation.ValueAnimator::class.java
        val setter = animator.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
        val scale = android.animation.ValueAnimator.getDurationScale()
        try {
            setter.isAccessible = true
            setter.invoke(null, 0f)
            panel.commitBack()
            assertEquals("home", host.routes.current)
            assertFalse(motion.moving)
            settled(); glyph(1f)
        } finally { setter.invoke(null, scale) }
        open(); panel.seek(.7f); glyph(0f)
        settled(); glyph(0f)
    }

    @Test fun libraryToolbar_predictiveReversalAndCancellationKeepTheirExistingProgress() = checkpoints {
        open(); settled(); panel.begin()
        panel.progress(.7f); glyph(.7f)
        panel.progress(.2f); glyph(.2f)
        panel.progress(0f); glyph(0f)
        panel.cancel(); glyph(0f)
        panel.commitBack(); settled(); glyph(1f)
    }

    @Test fun detachedPreviewDoesNotTakeTheReplacementButtonsSavedVectorAlpha() = checkpoints {
        fun art(tag: String): android.graphics.drawable.Drawable {
            val button = requireNotNull(motion.content.findViewWithTag<Button>(tag))
            val layers = button.foreground as android.graphics.drawable.LayerDrawable
            return layers.getDrawable(layers.numberOfLayers - 1)
        }
        fun drawLive() {
            val picture = Picture()
            val canvas = picture.beginRecording(motion.width, motion.height)
            try { motion.draw(canvas) } finally { picture.endRecording() }
        }

        val home = art("nav:incidents")
        home.alpha = 73
        open()
        assertEquals("Home vector separated for the source picture", 0, home.alpha)
        val back = art("nav:back")
        assertNotSame(home, back)
        back.alpha = 149
        panel.seek(.4f)
        drawLive()
        assertEquals("Replaced drawable restores its own alpha", 73, home.alpha)
        assertEquals(0, back.alpha)

        // The fixture binds a different real Home Button, separates it, and records it
        // into a detached Picture. It must neither release nor take over the live hold.
        assertNotNull(motion.preview("home"))
        assertEquals(0, back.alpha)
        drawLive()
        assertSame(back, art("nav:back"))
        assertEquals(0, back.alpha)
        settled()
        assertEquals("library", host.routes.current)
        assertSame(back, art("nav:back"))
        assertEquals(149, back.alpha)
        assertEquals(73, home.alpha)
    }
}

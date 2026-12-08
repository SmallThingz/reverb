package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerHost

import app.smallthingz.nativecomponents.reverb.NativeCompressionExpansion

import app.smallthingz.nativecomponents.reverb.NativeCompressionClip
import app.smallthingz.nativecomponents.reverb.NativeCompressionSlider
import android.graphics.Rect
import android.os.Bundle
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCompressionExpansionWindowTest {
    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun descendants(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(descendants(root.getChildAt(i)))
    }

    private fun slider(root: View): NativeCompressionSlider? =
        descendants(root).filterIsInstance<NativeCompressionSlider>().singleOrNull()

    private fun row(root: View, label: Int): TextView = descendants(root).filterIsInstance<TextView>().single {
        it.isClickable && it.text.toString().substringBefore('\n') == root.resources.getString(label)
    }

    private fun layout(root: ViewGroup) {
        fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        root.measure(exact(root.width), exact(root.height))
        root.layout(root.left, root.top, root.right, root.bottom)
    }

    private fun bounds(root: ViewGroup, view: View) = Rect(0, 0, view.width, view.height).also {
        root.offsetDescendantRectToMyCoords(view, it)
    }

    // Deliver only the callback the mounted production owner actually requested. Keep the two
    // time inputs local to that owner; the device animator setting and other windows keep running.
    private class Frames(val owner: NativeCompressionExpansion<NativePage, NativeItem>) {
        private val pending = owner.javaClass.getDeclaredField("pending").apply { isAccessible = true }
        private val deliver = owner.javaClass.getDeclaredMethod("deliver", Choreographer.FrameCallback::class.java,
            Long::class.javaPrimitiveType, Float::class.javaPrimitiveType).apply { isAccessible = true }

        fun callback() = pending.get(owner) as? Choreographer.FrameCallback
        fun at(millis: Long, scale: Float) {
            val frame = requireNotNull(callback()) { "Mounted compression owner did not request a frame at ${millis}ms" }
            Choreographer.getInstance().removeFrameCallback(frame)
            deliver.invoke(owner, frame, millis * 1_000_000L, scale)
        }
    }

    private fun settled(root: View): Boolean = slider(root)?.let { face ->
        val clip = face.parent as? NativeCompressionClip
        clip != null && clip.height > 0 && clip.height == face.height && clip.alpha == 1f
    } == true

    /** Runs entirely in one main-thread turn against each route's real publisher and renderer. */
    private fun exercise(root: ViewGroup, owner: NativeCompressionExpansion<NativePage, NativeItem>, page: () -> NativePage,
                         publish: () -> Unit, retireRoute: () -> Unit) {
        val face = requireNotNull(slider(root))
        val clip = face.parent as NativeCompressionClip
        val frames = Frames(owner)
        val initial = page().items.single { it.kind == "compression-slider" }
        val full = face.measuredHeight
        assertTrue(full > 0)
        assertSame(face, clip.getChildAt(0))
        assertTrue(clip.clipChildren)
        assertEquals(full, clip.height)
        fun aroundToggle(view: View): Int = bounds(root, view).top - bounds(root, row(root, R.string.output_compression)).bottom
        val toggleBounds = bounds(root, row(root, R.string.output_compression))
        val band = bounds(root, clip)
        assertEquals(toggleBounds.bottom, band.top)
        assertEquals(toggleBounds.left, band.left)
        assertEquals(toggleBounds.right, band.right)
        val following = R.string.silence_title
        val gap = aroundToggle(row(root, following)) - full

        fun toggle() {
            assertTrue(row(root, R.string.output_compression).performClick())
            publish()
            layout(root)
        }
        fun sample(millis: Long, scale: Float) {
            frames.at(millis, scale)
            layout(root)
        }
        fun assertGeometry(expected: Int) {
            assertSame(face, slider(root))
            assertEquals(0, aroundToggle(clip))
            assertEquals(expected, clip.height)
            assertEquals(full, face.height)
            assertEquals(clip.width, face.width)
            assertEquals(0, face.left)
            assertEquals(0, face.top)
            // Rust scales the following row's gap from its two rounded endpoints at system font scale.
            assertTrue(abs(aroundToggle(row(root, following)) - expected - gap) <= 1)
        }

        toggle()
        assertFalse(owner.targetVisible)
        val collapsed = page()
        assertFalse(collapsed.items.any { it.kind == "compression-slider" })
        val outgoing = owner.visualPage(collapsed).items.single { it.kind == "compression-slider" }
        assertEquals(initial.copy(enabled = false), outgoing)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, face.importantForAccessibility)
        assertGeometry(full)

        sample(0, 2f)
        sample(160, 2f) // Eighty spring milliseconds at twice the animator duration.
        val remaining = (1.0 + 1.6) * exp(-1.6)
        assertEquals(remaining.toFloat(), clip.alpha, .00001f)
        assertGeometry((full * remaining).roundToInt())
        val heldAlpha = clip.alpha
        val heldHeight = clip.height
        assertEquals(heldHeight, owner.previewHeight(full))
        owner.previewHeight(full * 2)
        assertEquals(heldAlpha, owner.alpha, 0f)

        toggle()
        val reopened = page().items.single { it.kind == "compression-slider" }
        assertNotEquals(initial.id, reopened.id)
        assertEquals(reopened.id, face.tag)
        assertGeometry(heldHeight)
        assertEquals(heldAlpha, clip.alpha, 0f)
        sample(162, 2f)
        assertTrue("Reversal carries the exiting fade velocity", clip.alpha < heldAlpha)
        sample(402, 0f)
        assertGeometry(full)
        assertEquals(1f, clip.alpha, 0f)
        assertNull(frames.callback())

        toggle()
        sample(1000, 1f)
        // The released spring ends at the final threshold crossing, in whole milliseconds.
        fun finishMillis(amplitude: Double, threshold: Double) = (0..1000).first { ms ->
            val t = .02 * (ms + 1)
            amplitude * (1 + t) * exp(-t) <= threshold
        }
        val fadeEnd = finishMillis(1.0, .01)
        val heightEnd = finishMillis(full.toDouble(), 1.0)
        val firstEnd = minOf(fadeEnd, heightEnd)
        val lastEnd = maxOf(fadeEnd, heightEnd)
        sample(1000L + firstEnd - 1, 1f)
        assertSame(face, slider(root))
        if (firstEnd < lastEnd) {
            sample(1000L + firstEnd, 1f)
            assertSame(face, slider(root))
            if (firstEnd == fadeEnd) assertEquals(0f, clip.alpha, 0f) else assertEquals(0, clip.height)
            assertNotNull(frames.callback())
        }
        sample(1000L + lastEnd, 1f)
        assertNull(frames.callback())
        assertNull(slider(root))
        assertFalse(face.isAttachedToWindow)
        val afterExit = page()
        assertSame(afterExit, owner.visualPage(afterExit))
        assertTrue(abs(aroundToggle(row(root, following)) - gap) <= 1)

        toggle()
        sample(3000, 1f)
        sample(3064, 1f)
        val replacement = requireNotNull(slider(root))
        assertNotSame(face, replacement)
        assertTrue((replacement.parent as NativeCompressionClip).height in 1 until full)
        val late = requireNotNull(frames.callback())
        retireRoute()
        assertFalse(replacement.isAttachedToWindow)
        late.doFrame(4_000_000_000L)
        assertNull(frames.callback())
        assertNull(slider(root))
    }

    @Test fun settingsCompressionReflowsFromTheTopAndRetiresAfterBothSprings() = withNativeDropdownDevice {
        await("editable Settings draft") { settingsOwner.featureInputReady() }
        runOnDeviceMain {
            val draft = settingsOwner.state.displayed
            settingsOwner.draft.edited(draft.copy(snapshot = draft.snapshot.copy(
                format = ExportFormat.FLAC, sampleFormat = PcmSampleFormat.PCM_16, flacCompression = 2)))
        }
        await("settled physical Settings slider") { settled(surface) }
        runOnDeviceMain {
            exercise(surface, renderer.field("compressionExpansion") as NativeCompressionExpansion<NativePage, NativeItem>,
                screen::page, ::invalidate, { renderer.present("incidents", NativePage("", emptyList())) })
        }
    }

    @Test fun onboardingAudioReflowsItsMountedBodyAndRetiresAfterBothSprings() {
        val saved = Bundle().apply {
            putBundle("native_onboarding_draft", Bundle().apply {
                putInt("audio_editor_version", 1)
                putBoolean("original_compression", false)
                putBoolean("compression", true)
                putInt("original_level", 7)
                putInt("level", 2)
            })
        }
        withOnboardingPager(2, 360, 540, true, saved = saved) {
            await("settled physical Audio slider") { settled(pageScroll()) }
            runOnDeviceMain {
                val pagerHost = views().filterIsInstance<NativeOnboardingPagerHost<*, *>>().single()
                val bodies = pagerHost.field("bodies") as List<*>
                val owner = requireNotNull(bodies[2]).field("compression") as NativeCompressionExpansion<NativePage, NativeItem>
                exercise(pageScroll(), owner, { requireNotNull(screen.page().onboardingPager).pages[2] },
                    { window.present("onboarding", screen.page()) },
                    { window.present("incidents", NativePage("", emptyList())) })
            }
        }
    }
}

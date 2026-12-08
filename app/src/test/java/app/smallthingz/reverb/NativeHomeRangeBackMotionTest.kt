package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBack
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeBackMotion
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Binder
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeHomeRangeBackMotionTest {
    private class Scene(val fixture: NativeMotionHostFixture, width: Int) {
        val host = fixture.motion.content
        val target = View(fixture.activity).apply { setBackgroundColor(Color.RED) }
        val controller = NativeHomeRangeBackMotion(host)
        val source: NativeHomeRangeSource
        init {
            host.setBackgroundColor(Color.BLUE)
            host.addView(target, FrameLayout.LayoutParams(width, 60))
            target.layout(10, 120, 10 + width, 180)
            val origin = IntArray(2)
            host.getLocationInWindow(origin)
            source = NativeHomeRangeSource(origin[0] + 50f, origin[1] + 40f, 10f, host.windowToken)
        }
        fun bounds(left: Int, top: Int, right: Int, bottom: Int) {
            val bitmap = Bitmap.createBitmap(host.width, 200, Bitmap.Config.ARGB_8888)
            try {
                host.draw(Canvas(bitmap))
                for (y in 0 until 200) for (x in 0 until host.width) {
                    val color = if (x in left until right && y in top until bottom) Color.RED else Color.BLUE
                    val actual = bitmap.getPixel(x, y)
                    if (actual != color) assertEquals("($x,$y)", color, actual)
                }
                assertSame(host, target.parent)
            } finally { bitmap.recycle() }
        }
    }

    @Test fun compactAndExpandedMoveMeasuredWaveformBackToFrozenBlobAndReverse() {
        for (width in listOf(100, 400)) NativeMotionHostFixture().use { fixture ->
            val scene = Scene(fixture, width)
            with(scene) {
                assertTrue(controller.start(target, source, 0f))
                bounds(10, 120, 10 + width, 180)
                controller.progress(.5f)
                bounds(25, 75, (10 + width + 60) / 2, 115)
                controller.progress(1.5f)
                bounds(40, 30, 60, 50)
                controller.progress(-1f)
                bounds(10, 120, 10 + width, 180)
                controller.cancel()
                assertEquals(1f, target.alpha, 0f)
            }
        }
    }

    @Test fun cancellationAndRetakePreserveFrameUntilTerminalCommit() = NativeMotionHostFixture().use {
        with(Scene(it, 100)) {
            assertTrue(controller.start(target, source, 0f))
            controller.progress(.5f)
            controller.cancel()
            assertTrue(controller.start(target, source, .2f))
            controller.progress(.2f)
            bounds(25, 75, 85, 115)
            controller.progress(1f)
            var calls = 0
            assertTrue(controller.commit { calls++ })
            assertFalse(controller.commit { calls++ })
            assertEquals(1, calls)
            assertEquals(1f, target.alpha, 0f)
        }
    }

    @Test fun detachRevokesPendingDismissAndOtherWindowCannotBorrowSource() = NativeMotionHostFixture().use {
        with(Scene(it, 100)) {
            assertFalse(controller.start(target, source.copy(window = Binder()), 0f))
            assertTrue(controller.start(target, source, 0f))
            var calls = 0
            assertTrue(controller.commit { calls++ })
            assertTrue(controller.commit { calls++ })
            host.removeView(target)
            assertFalse(controller.start(target, source, 0f))
            assertFalse(controller.commit { calls++ })
            assertEquals(0, calls)
            assertEquals(1f, target.alpha, 0f)
        }
    }

    @Test fun admittedOpeningBalancesTakeoverAndOnlyInvokesTheOriginalDraft() = NativeMotionHostFixture().use {
        with(Scene(it, 100)) {
            var mounted: Pair<String, View>? = "first" to target
            val events = mutableListOf<String>()
            target.alpha = 0f
            val back = NativeHomeRangeBack(host, { mounted }, { id ->
                events += "begin $id"
                target.alpha = 1f
                source
            }, { events += "cancel $it" }, { id -> events += "commit $id"; true }, { error("unexpected nonvisual close") })
            assertTrue(back.start(0f))
            back.progress(.5f)
            back.cancel()
            assertEquals(listOf("begin first", "cancel first"), events)
            assertTrue(back.start(0f))
            mounted = "replacement" to target
            back.refresh()
            assertTrue(back.pressed())
            assertEquals(listOf("begin first", "cancel first", "begin first", "cancel first"), events)
            assertTrue(back.start(0f))
            back.progress(1f)
            assertTrue(back.pressed())
            assertEquals(listOf("begin replacement", "commit replacement"), events.takeLast(2))
        }
    }

    @Test fun failedWindowOrMissingSourceBalancesEachBegin() = NativeMotionHostFixture().use {
        with(Scene(it, 100)) {
            var available: NativeHomeRangeSource? = null
            val events = mutableListOf<String>()
            val back = NativeHomeRangeBack(host, { "draft" to target },
                { events += "begin $it"; available }, { events += "cancel $it" }, { error("unexpected commit") }, { error("unexpected nonvisual close") })
            assertTrue(back.start(0f))
            available = source.copy(window = Binder())
            assertTrue(back.start(0f))
            assertEquals(listOf("begin draft", "cancel draft", "begin draft", "cancel draft"), events)
            assertEquals(1f, target.alpha, 0f)
        }
    }

    @Test fun coveringDraftDuringCancellationImmediatelyRestoresTheMountedWaveform() = NativeMotionHostFixture().use {
        with(Scene(it, 100)) {
            var mounted: Pair<String, View>? = "draft" to target
            val released = mutableListOf<String>()
            val back = NativeHomeRangeBack(host, { mounted }, { source }, { released.add(it) },
                { error("unexpected commit") }, { error("unexpected nonvisual close") })
            assertTrue(back.start(0f))
            back.progress(.6f)
            back.cancel()
            assertEquals(0f, target.alpha, 0f)
            mounted = null
            back.refresh()
            assertEquals(1f, target.alpha, 0f)
            bounds(10, 120, 110, 180)
            assertEquals(listOf("draft"), released)
        }
    }
}

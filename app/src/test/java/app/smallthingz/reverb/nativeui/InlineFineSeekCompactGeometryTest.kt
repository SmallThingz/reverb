package app.smallthingz.reverb.nativeui

import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.nativecomponents.reverb.NativeFineSeekPuck
import app.smallthingz.reverb.NativeFineSeekProbe
import app.smallthingz.reverb.NativeReverbWindow
import app.smallthingz.reverb.ReverbAndroidRuntime
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import kotlin.math.roundToInt

@Config(qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class InlineFineSeekCompactGeometryTest : InlineLibraryPlaybackFixture() {
    private class Geometry(width: Int, height: Int, density: Float, logicalHeight: Int = -1, deltaY: Float = 0f) {
        private val values = FloatArray(7).also {
            NativeFineSeekProbe.geometry(width, height, logicalHeight, density, .2f, deltaY, it)
        }
        val inputTravel get() = values[0]
        val gestureTravel get() = values[1]
        val drawTravel get() = values[2]
        val rawPull get() = values[3]
        val hitWidth get() = values[4]
        val hitHeight get() = values[5]
        val restingTop get() = values[6]
    }

    @Before fun loadHostRenderer() {
        ReverbAndroidRuntime.ensureLoaded()
        // The fixture shadows the platform loader so the host product JNI needs an explicit load.
        System.loadLibrary("reverb_ui")
    }

    @Test fun visualBandShrinkPreservesTheOriginalLogicalVerticalGestureGain() {
        assertMountedLibraryGeometry()
        for (density in listOf(1f, 1.5f, 2.75f)) {
            fun px(dp: Float) = (dp * density).roundToInt()
            for (originalDp in listOf(104f, 120f)) {
                for (availableDp in listOf(32f, 64f, 80f, 96f, 100f, 104f, 120f, 160f)) {
                    val available = px(availableDp)
                    val originalHeight = minOf(px(originalDp), available)
                    val visualHeight = minOf(px(96f), available)
                    for (deltaDp in listOf(-120f, -30f, 0f, 45f, 240f)) {
                        val dy = deltaDp * density
                        val original = Geometry(300, originalHeight, density, deltaY = dy)
                        val compact = Geometry(300, visualHeight, density, originalHeight, dy)
                        val sample = "density=$density logical=$originalDp available=$availableDp delta=$deltaDp"
                        assertEquals(sample, original.inputTravel, compact.gestureTravel, 0f)
                        assertEquals(sample, .2f + dy / (original.inputTravel * 2.35f), original.rawPull, 0f)
                        assertEquals(sample, original.rawPull, compact.rawPull, 0f)
                        assertEquals(sample, minOf(visualHeight, px(64f)).toFloat(), compact.hitHeight, 0f)
                        if (availableDp >= 64f) assertTrue(sample, compact.hitHeight >= px(48f))
                    }
                }
            }
        }
    }

    @Test fun untouchedCallersKeepTheirOriginalGainAndPuckGeometry() {
        for (height in listOf(32, 64, 104, 120, 132)) {
            val original = Geometry(320, height, 1f)
            assertEquals(original.inputTravel, original.gestureTravel, 0f)
        }
        val compact = Geometry(320, 96, 1f, 120)
        assertEquals(64f, compact.hitHeight, 0f)
        assertEquals(64f, compact.hitWidth, 0f)
        assertEquals(14f, compact.drawTravel, 0f)
        assertEquals(14f, compact.inputTravel, 0f)
        assertEquals(26f, compact.gestureTravel, 0f)
        assertEquals(16f, compact.restingTop, 0f)
    }

    private fun assertMountedLibraryGeometry() {
        val range = open(a)
        val root = ReflectionHelpers.getField<FrameLayout>(activity, "root")
        val window = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        fun render() {
            window.present("library", library.page())
            ReflectionHelpers.callInstanceMethod<Unit>(window, "render",
                ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
            // Binding changes the mounted child's layout params. Let ViewRootImpl apply them.
            val decor = activity.window.decorView
            var traversed = false
            val listener = ViewTreeObserver.OnGlobalLayoutListener { traversed = true }
            decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
            try {
                decor.requestLayout()
                val main = shadowOf(Looper.getMainLooper())
                repeat(4) { frameIndex ->
                    main.idleFor(Duration.ofMillis(17))
                    if (frameIndex > 0 && traversed && !decor.isLayoutRequested && !root.isLayoutRequested) return
                }
                fail("Library layout did not settle (globalLayout=$traversed, decorRequested=${decor.isLayoutRequested})")
            } finally {
                decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }
        window.setStarted(true)
        frame()
        render()
        for (logicalDp in listOf(120, 104)) {
            if (logicalDp == 104) {
                action("trim")
                InlineRecordingPreviewShadow.preparations.single().ready(range.duration)
                render()
            }
            val viewport = checkNotNull(window.libraryViewport)
            val originalBottom = viewport.paddingBottom
            try {
                for (available in listOf(160, 100, 64)) {
                    val bottom = viewport.height - viewport.paddingTop - available
                    assertTrue("Viewport must fit the requested mdpi height", bottom >= 0)
                    viewport.setPadding(viewport.paddingLeft, viewport.paddingTop, viewport.paddingRight, bottom)
                    render()
                    val id = range.id + ".fine-seek"
                    val puck = checkNotNull(root.findViewWithTag<NativeFineSeekPuck>(id))
                    val active = checkNotNull(window.libraryViewport)
                    val renderedHeight = ReflectionHelpers.getField<Int>(window, "lastHeight")
                    val rows = checkNotNull(library.page().libraryWindow).itemRows
                    val logical = puck.verticalGestureHeightPx
                    val expectedBand = minOf(96, available)
                    val sample = "available=$available logicalDp=$logicalDp viewport=${active.height} " +
                        "padding=${active.paddingTop},${active.paddingBottom} rendered=$renderedHeight " +
                        "slot=${rows[id]} logicalPx=$logical requested=${puck.layoutParams.height} " +
                        "measured=${puck.measuredHeight} laidOut=${puck.height}"
                    assertSame(sample, viewport, active)
                    assertEquals(sample, available, active.height - active.paddingTop - active.paddingBottom)
                    assertEquals(sample, available, renderedHeight)
                    assertNotNull(sample, rows[id])
                    assertEquals(sample, rows[range.id], rows[id])
                    assertSame(range.view, root.findViewWithTag<View>(range.id))
                    assertSame(range.view.parent, puck.parent)
                    assertTrue(range.view.isAttachedToWindow && range.view.height > 0 && puck.top >= range.view.bottom)
                    assertEquals(1f, puck.resources.displayMetrics.density, 0f)
                    assertEquals(sample, expectedBand, puck.layoutParams.height)
                    assertEquals(sample, expectedBand, puck.measuredHeight)
                    assertEquals(sample, expectedBand, puck.height)
                    assertEquals(sample, minOf(logicalDp, available), checkNotNull(logical))

                    val expected = Geometry(puck.width, puck.height, 1f, logical)
                    val state = ReflectionHelpers.getField<FloatArray>(puck, "state")
                    assertEquals(expected.hitWidth, state[2] - state[0], 0f)
                    assertEquals(expected.hitHeight, state[3] - state[1], 0f)
                    assertEquals(expected.restingTop, state[1], 0f)
                }
            } finally {
                viewport.setPadding(viewport.paddingLeft, viewport.paddingTop, viewport.paddingRight, originalBottom)
            }
        }
    }
}

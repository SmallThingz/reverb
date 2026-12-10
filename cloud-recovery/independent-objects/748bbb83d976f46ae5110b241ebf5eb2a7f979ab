package app.smallthingz.reverb

import android.app.Application
import android.graphics.Color
import android.view.View
import androidx.activity.BackEventCompat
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
class IncidentsPanelMotionTest {
    private fun panel(width: Int = 1080, run: NativePanelFrames.() -> Unit) {
        NativePanelFrames("incidents", width).use { it.run() }
    }

    @Test fun overlayLifetime_retainsPartialFramesUntilClosed() = panel {
        open()
        visible(true)
        checkPose(0f)
        seek(.25f)
        seek(.75f)
        back()
        visible(true)
        checkPose(.75f)
        seek(.5f)
        seek(.2f)
        seek(.2f)
        settle()
        visible(false)
        checkPose(0f)
        open()
        checkPose(0f)
        seek(.4f)
        begin()
        checkPose(.4f)
        progress(.6f)
        checkPose(.16f)
        begin()
        checkPose(.16f)
        back()
        checkPose(.16f)
        seek(.08f)
        open()
        checkPose(.08f)
        seek(.2f)
        back()
        settle()
        visible(false)
        checkPose(0f)
    }

    @Test fun closedEndpoint_hasNoVisibleRemainder() {
        for (width in listOf(320, 1080, 2400)) panel(width) {
            open()
            settle()
            begin()
            for (raw in listOf(1f, 1.2f)) { progress(raw); checkPose(0f) }
        }
    }

    @Test fun openEndpoint_coversEveryPixel() {
        for (width in listOf(320, 1080, 2400)) panel(width) {
            open()
            settle()
            begin()
            for (raw in listOf(0f, -.2f)) { progress(raw); checkPose(1f) }
        }
    }

    @Test fun revealAndReverse_traverseFullWidth() = panel {
        open()
        checkPose(0f)
        listOf(.25f, .5f, .75f).forEach(::seek)
        settle()
        checkPose(1f)
        begin()
        for (p in listOf(1f, .75f, .5f, .25f, 0f)) { progress(1f - p); checkPose(p) }
    }

    @Test fun backFromEitherEdgeSlidesRightAndFadesTheWholePanel() = panel(320) {
        // The green window material and opaque red content must composite as one layer.
        host.motion.setBackgroundColor(Color.GREEN)
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            host.motion.layoutDirection = direction
            assertEquals(direction, host.motion.layoutDirection)
            for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT, BackEventCompat.EDGE_NONE)) {
                open()
                settle()
                host.motion.startBack("incidents", edge)
                progress(.5f)
                checkPose(.5f)
                cancel()
                seek(.75f)
                settle()
                checkPose(1f)
                host.motion.startBack("incidents", edge)
                progress(.5f)
                commitBack()
                seek(.25f)
                assertEquals("incidents", host.routes.current)
                settle()
                assertEquals("home", host.routes.current)
                checkPose(0f)
            }
        }
    }

    @Test fun cancelledReverse_returnsToOpen() = panel {
        open()
        settle()
        begin()
        for (raw in listOf(.4f, .2f, 0f)) { progress(raw); checkPose(1f - raw) }
        cancel()
        checkPose(1f)
    }

    @Test fun committedReverse_staysOffscreen() = panel {
        open()
        settle()
        begin()
        progress(1f)
        checkPose(0f)
        back()
        visible(false)
        checkPose(0f)
    }

    @Test fun backDuringOpening_stopsForwardClock() = panel {
        open()
        host.frame(80f / 220f)
        val held = host.pose
        assertTrue(held in .001f.. .999f)
        begin()
        stopped()
        checkPose(held)
    }

    @Test fun cancelledBackDuringOpening_resumesWithoutJump() = panel {
        open()
        seek(.4f)
        begin()
        checkPose(.4f)
        cancel()
        checkPose(.4f)
        settle()
        checkPose(1f)
    }

    @Test fun newBackDuringCancelledReturn_ownsVisibleFrame() = panel {
        open()
        seek(.4f)
        begin()
        cancel()
        seek(.6f)
        begin()
        checkPose(.6f)
        progress(.5f)
        checkPose(.3f)
        begin()
        stopped()
        checkPose(.3f)
    }

    @Test fun revokedPreview_continuesAcceptedClose() = panel {
        open()
        seek(.7f)
        begin()
        progress(.5f)
        back()
        checkPose(.35f)
        progress(.9f)
        checkPose(.35f)
        settle()
        checkPose(0f)
    }
}

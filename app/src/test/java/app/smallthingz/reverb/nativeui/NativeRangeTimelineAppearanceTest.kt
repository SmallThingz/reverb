package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.app.Application
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.NativeHomeRangeContent
import app.smallthingz.nativecomponents.reverb.NativeHomeTimelineAppearance
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.reverb.nativeHomeTimelineControls
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeRangeTimelineAppearanceTest {
    @Test fun appearanceMovesWaveformHitTargetsAndBubblesWhileTimeUsesFloatGeometry() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val activity = controller.get()
            val context = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                densityDpi = 208
            })
            val host = FrameLayout(context)
            activity.setContentView(host)
            val density = context.resources.displayMetrics.density
            assertEquals(208, context.resources.displayMetrics.densityDpi)
            assertEquals(1.3f, density, Math.ulp(1.3f))
            val timeline = Rect(0, 0, 300, 250)
            NativeHomeRangeContent(context, 120.0, { pass, _ -> FloatArray(pass.bucketCount) }, { _, _ -> }).use { owner ->
                owner.bind(30.0, 120.0)
                val defaults = NativeHomeTimelineAppearance()
                val slot = defaults.waveformBounds(timeline, density)
                RangeViewSlots.mount(host, owner.id, slot.left, slot.top, slot.width(), slot.height())
                val wave = checkNotNull(host.findViewWithTag<NativeLibraryRangeView>(owner.id))
                val controls = checkNotNull(nativeHomeTimelineControls(wave))
                controls.mount(host, timeline) { target -> target.isAttachedToWindow && target.isShown }
                host.measure(exact(300), exact(250))
                host.layout(0, 0, 300, 250)
                assertEquals(Rect(16, 55, 284, 245), wave.bounds())
                assertEquals(Rect(54, 55, 111, 245), controls.endpoint(false).bounds())
                assertEquals(Rect(191, 4, 300, 40), controls.bubble(true).bounds())
                assertEquals(268.8f, controls.timelineWidthPixels(), .001f)
                assertEquals(82.8f, controls.markerCenterPixels(false), .001f)
                assertEquals(30.0, controls.secondsForWaveformX(67.2f), .001)

                controls.appearance = defaults.copy(sideInsetDp = 13f, waveformTopDp = 33f,
                    waveformHeightDp = 120f, endpointWidthDp = 37f, bubbleWidthDp = 96f,
                    bubbleHeightDp = 32f, bubbleTopDp = 5f)
                host.measure(exact(300), exact(250))
                host.layout(0, 0, 300, 250)
                assertEquals(Rect(17, 43, 283, 199), wave.bounds())
                assertEquals(Rect(59, 43, 107, 199), controls.endpoint(false).bounds())
                assertEquals(Rect(175, 7, 300, 49), controls.bubble(true).bounds())
                assertEquals(266.2f, controls.timelineWidthPixels(), .001f)
                assertEquals(83.45f, controls.markerCenterPixels(false), .001f)
                assertEquals(30.0, controls.secondsForWaveformX(66.55f), .001)
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun View.bounds() = Rect(left, top, right, bottom)
    private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
}

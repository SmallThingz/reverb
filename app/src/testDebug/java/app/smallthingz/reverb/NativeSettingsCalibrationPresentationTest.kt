package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve
import app.smallthingz.nativecomponents.reverb.NativeSettingsCalibrationSlots
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurveModel
import app.smallthingz.nativecomponents.reverb.SilenceCurvePlot
import app.smallthingz.nativecomponents.reverb.SilencePoint

import android.app.Application
import android.content.Context
import android.graphics.Paint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "en-mdpi")
class NativeSettingsCalibrationPresentationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun noInputUntilUsableCapacityAndOverLimitDraftIsPreserved() {
        assertEquals(SettingsTileDurationField(null, null, false), settingsTileDurationField(false, 60, null, 30))
        assertEquals(SettingsTileDurationField(null, R.string.tiles_ui_loading, false), settingsTileDurationField(true, null, null, 30))
        assertNull(settingsTileDurationField(true, null, "Read failed", 30).status)
        assertEquals(SettingsTileDurationField(null, R.string.tiles_ui_unavailable, false), settingsTileDurationField(true, 0, null, 30))
        assertEquals(SettingsTileDurationField(1020, null, true), settingsTileDurationField(true, 1030, null, 1080))
        assertEquals(SettingsTileDurationField(1020, null, false), settingsTileDurationField(true, 1030, null, 1020))
    }

    @Test fun bothBuffersShowTheComplementaryEstimateFromTheLiveFormat() {
        val draft = SettingsSnapshot(sampleRate = 48000, channelMode = ChannelMode.MONO,
            oneShotRetentionTime = 60, loopingRetentionTime = 120,
            oneShotRetentionSizeBytes = 96000L * 60, loopingRetentionSizeBytes = 96000L * 90)
        val e = nativeSettingsRetentionEstimates(draft)
        assertEquals("≈ 5 MiB", settingsRetentionEstimate(context, RetentionMode.TIME, e.oneShotSizeMb, e.oneShotSeconds))
        assertEquals("≈ 11 MiB", settingsRetentionEstimate(context, RetentionMode.TIME, e.loopingSizeMb, e.loopingSeconds))
        assertEquals("≈ 1 min", settingsRetentionEstimate(context, RetentionMode.SIZE, e.oneShotSizeMb, e.oneShotSeconds))
        assertEquals("≈ 1.5 min", settingsRetentionEstimate(context, RetentionMode.SIZE, e.loopingSizeMb, e.loopingSeconds))
    }

    private fun touch(view: View, action: Int, x: Float, y: Float, elapsed: Long = 0) {
        val event = MotionEvent.obtain(100, 100 + elapsed, action, x, y, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun retainedButtonConvertsTheSameSampleOnTapAndFinishesOnHold() {
        val events = mutableListOf<String>()
        val slots = NativeSettingsCalibrationSlots(ReverbCalibrationFaceIds.curve, ReverbCalibrationFaceIds.press, clearanceDialResources) { _, value -> events.add(value) }
        val layer = FrameLayout(context)
        val bounds = intArrayOf(0, 0, 0, 200, 64)
        val idle = NativeItem("calibration.press", "Calibrate", "idle", "settings-calibration")
        val held = idle.copy(label = "Release to finish", value = "holding")
        slots.bind(layer, idle, false, bounds, 0)
        val button = layer.getChildAt(0)
        button.layout(0, 0, 200, 64)
        val timeout = ViewConfiguration.getLongPressTimeout().toLong()
        for (duration in listOf(timeout - 1, timeout)) {
            slots.bind(layer, idle, false, bounds, 0)
            touch(button, MotionEvent.ACTION_DOWN, 20f, 20f)
            slots.bind(layer, held, false, bounds, 0)
            assertSame(button, layer.getChildAt(0))
            touch(button, MotionEvent.ACTION_UP, 20f, 20f, duration)
        }
        slots.bind(layer, idle, false, bounds, 0)
        touch(button, MotionEvent.ACTION_DOWN, 20f, 20f)
        touch(button, MotionEvent.ACTION_MOVE, 180f, 20f, 25)
        touch(button, MotionEvent.ACTION_UP, 180f, 20f, 40)
        // This fixture drives raw touch directly on an unattached layer. A separate framework
        // activation must not escape that unmounted button.
        assertFalse(button.isAttachedToWindow)
        assertFalse(button.performClick())
        assertEquals(listOf("down", "tap", "down", "release", "down", "cancel"), events)
        slots.clear()
        assertEquals(0, layer.childCount)
    }

    @Test fun draggingTheRenderedHandlePublishesOnUpAndNewRevisionRevokesAnOldDrag() {
        val commits = mutableListOf<String>()
        val view = NativeSettingsCurve(context, ReverbCalibrationFaceIds.curve) { commits.add(it) }
        val model = NativeSettingsCurveModel(SilenceGateConfig().points, 1, null, 20000, 9L)
        val item = NativeItem("curve.graph", "Cutoff", kind = "settings-curve", curve = model)
        view.bind(item, false)
        view.layout(0, 0, 360, 245)
        val plot = renderedPlot()
        val grab = model.points[1]
        fun drag() {
            touch(view, MotionEvent.ACTION_DOWN, plot.x(grab.hz), plot.y(grab.db))
            touch(view, MotionEvent.ACTION_MOVE, plot.x(800), plot.y(-24), 20)
        }
        drag()
        assertTrue(commits.isEmpty())
        view.bind(item, false)
        touch(view, MotionEvent.ACTION_UP, plot.x(800), plot.y(-24), 30)
        val edit = requireNotNull(model.decodeEdit(commits.single()))
        assertEquals(1, edit.selected)
        assertEquals(-24, edit.points[1].db)
        assertTrue(edit.points[1].hz in 799..801)
        assertEquals(model.points.filterIndexed { i, _ -> i != 1 }, edit.points.filterIndexed { i, _ -> i != 1 })
        view.bind(item, false)
        drag()
        view.bind(item.copy(curve = model.copy(revision = 10)), false)
        touch(view, MotionEvent.ACTION_UP, plot.x(800), plot.y(-24), 30)
        assertEquals(1, commits.size)
        assertNull(model.copy(revision = 10).decodeEdit(commits.single()))
        assertNull(model.decodeEdit("9:0:300:-36"))
    }
    private fun renderedPlot(): SilenceCurvePlot {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val density = context.resources.displayMetrics.density
        fun textHeight(sp: Float): Float {
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, context.resources.displayMetrics)
            return paint.fontMetrics.let { it.bottom - it.top }
        }
        val header = textHeight(12f)
        val tick = textHeight(11f)
        return SilenceCurvePlot(paint.measureText("-96") + 8*density, header + 8*density + tick/2,
            360 - 16*density, 245 - tick - 8*density)
    }

    @Test fun accessibilityEditTakesOverDragAndLateUpCannotOverwriteIt() {
        val commits = mutableListOf<String>()
        val view = NativeSettingsCurve(context, ReverbCalibrationFaceIds.curve) { commits.add(it) }
        val model = NativeSettingsCurveModel(SilenceGateConfig().points, 2, null, 20000, 7L)
        val item = NativeItem("curve.graph", "Cutoff", kind = "settings-curve", curve = model)
        view.bind(item, false)
        view.layout(0, 0, 360, 245)
        val plot = renderedPlot()
        val grabbed = model.points[1]
        touch(view, MotionEvent.ACTION_DOWN, plot.x(grabbed.hz), plot.y(grabbed.db))
        touch(view, MotionEvent.ACTION_MOVE, plot.x(900), plot.y(-20), 20)
        assertTrue(view.performAccessibilityAction(R.id.silence_curve_higher_frequency_action, null))
        touch(view, MotionEvent.ACTION_UP, plot.x(900), plot.y(-20), 30)
        val edit = requireNotNull(model.decodeEdit(commits.single()))
        assertEquals(1, edit.selected)
        assertEquals(model.points.toMutableList().apply { set(1, SilencePoint(214, grabbed.db)) }, edit.points)
    }

    @Test fun cancelAndDisabledRebindDiscardPreviewThenEndpointDragClamps() {
        val commits = mutableListOf<String>()
        val view = NativeSettingsCurve(context, ReverbCalibrationFaceIds.curve) { commits.add(it) }
        val model = NativeSettingsCurveModel(SilenceGateConfig().points, 1, null, 20000, 7L)
        val item = NativeItem("curve.graph", "Cutoff", kind = "settings-curve", curve = model)
        view.bind(item, false)
        view.layout(0, 0, 360, 245)
        val plot = renderedPlot()
        val point = model.points.first()
        fun dragEndpoint() {
            touch(view, MotionEvent.ACTION_DOWN, plot.x(point.hz), plot.y(point.db))
            touch(view, MotionEvent.ACTION_MOVE, plot.right, plot.top - 40, 20)
        }
        dragEndpoint()
        touch(view, MotionEvent.ACTION_CANCEL, plot.right, plot.top, 25)
        dragEndpoint()
        view.bind(item.copy(enabled = false), false)
        view.bind(item, false)
        touch(view, MotionEvent.ACTION_UP, plot.right, plot.top, 30)
        assertTrue(commits.isEmpty())
        dragEndpoint()
        touch(view, MotionEvent.ACTION_UP, plot.right, plot.top - 40, 30)
        val edit = requireNotNull(model.decodeEdit(commits.single()))
        assertEquals(0, edit.selected)
        assertEquals(model.points.toMutableList().apply { set(0, point.copy(db = 0)) }, edit.points)
    }
}

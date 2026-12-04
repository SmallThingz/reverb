package app.smallthingz.reverb

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import app.smallthingz.reverb.nativeui.RustRangePlayheadView
import smallthingz.ui.components.waveform.WaveformPlayheadView
import smallthingz.ui.reverb.ReverbEnvironment
import smallthingz.ui.reverb.ReverbRangeEditorSnapshot
import smallthingz.ui.reverb.ReverbRangeTimelineView

/** Exercise the actual mounted timeline and compare its sole cursor with the previous Canvas painter. */
internal fun verifyRangePlayheadCanvas(
    timeline: ReverbRangeTimelineView, state: ReverbRangeEditorSnapshot,
    frame: NativeRangeExportPresentation, environment: ReverbEnvironment,
) {
    val waveform = timeline.waveformInput
    check(waveform.childCount == 2 && waveform.getChildAt(0) === timeline.waveform)
    val cursor = waveform.getChildAt(1) as RustRangePlayheadView
    check(cursor.width > 0 && cursor.height > 0 && cursor.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO)
    val width = cursor.width
    val height = cursor.height
    val density = environment.textDensity.density
    val reference = WaveformPlayheadView(cursor.context, density)
    reference.layout(0, 0, width, height)
    val expected = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val actual = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        val anchor = PlaybackPositionAnchor(2_000, 1, false, 8_000, 2, Any())
        fun compare(sample: PlaybackPositionAnchor, ready: Boolean, visible: Boolean) {
            timeline.bind(state.copy(playbackAnchor = sample), frame.copy(interactionReady = ready))
            expected.eraseColor(0)
            actual.eraseColor(0)
            reference.bind(environment.palette.waveformStyle, density, visible)
            val fraction = (sample.positionMillis / (state.durationSeconds.toDouble() * 1000)).toFloat()
            reference.setPosition(fraction)
            reference.draw(Canvas(expected))
            cursor.draw(Canvas(actual))
            check(actual.sameAs(expected)) { "Range playhead raster differs (ready=$ready, visible=$visible)" }
            if (visible) check(actual.getPixel((width * fraction).toInt(), height / 2) ushr 24 != 0)
        }
        compare(anchor, true, true)
        compare(anchor, false, false)
        compare(anchor.copy(epoch = 1), true, false)
        compare(anchor.copy(transportIdentity = Any(), epoch = 0, positionMillis = 4_000), true, true)
    } finally {
        expected.recycle()
        actual.recycle()
        timeline.bind(state, frame)
    }
}

package app.smallthingz.reverb.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.view.View
import smallthingz.ui.animation.view.ViewColorTransition
import smallthingz.ui.common.PlaybackPositionAnchor
import smallthingz.ui.components.waveform.WaveformStyle
import smallthingz.ui.reverb.ReverbRangePlayhead

internal class RustRangePlayheadView(context: Context) : View(context), ReverbRangePlayhead {
    override val view: View get() = this
    private val model = RustRangePlayhead()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = IntArray(5)
    private val sample = IntArray(5)
    private var shownLine = false
    private var density = 1f
    private var colors: ViewColorTransition? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    override fun bind(durationSeconds: Float, snapshotReady: Boolean, interactionReady: Boolean,
                      anchor: PlaybackPositionAnchor?, style: WaveformStyle, density: Float) {
        this.density = density
        model.bind(durationSeconds, snapshotReady, interactionReady, anchor)
        val color = style.markerColor
        val transition = colors ?: ViewColorTransition(this, intArrayOf(color), {
            sampleAt(SystemClock.elapsedRealtime())
        }).also { colors = it }
        transition.retarget(color)
    }

    override fun sampleAt(elapsedMillis: Long) {
        val color = colors?.color(0) ?: return
        val visible = model.lineAt(elapsedMillis, width, height, density, color, sample)
        if (visible == shownLine && (!visible || sample.contentEquals(line))) return
        shownLine = visible
        if (visible) sample.copyInto(line)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        sampleAt(SystemClock.elapsedRealtime())
    }

    override fun onDraw(canvas: Canvas) {
        if (!shownLine) return
        val x = Float.fromBits(line[0])
        paint.strokeWidth = Float.fromBits(line[3])
        paint.color = line[4]
        canvas.drawLine(x, Float.fromBits(line[1]), x, Float.fromBits(line[2]), paint)
    }

    override fun needsFrameAt(elapsedMillis: Long, windowVisible: Boolean) =
        model.needsFrameAt(elapsedMillis, windowVisible)

    override fun close() {
        model.close()
        colors?.close()
        colors = null
        shownLine = false
        invalidate()
    }
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.roundToInt

internal fun nativeHomeTimelineControls(view: NativeLibraryRangeView): NativeHomeTimelineControls? =
    view.getTag(R.id.native_home_timeline_controls) as? NativeHomeTimelineControls

/** UI-thread owner for a single draft. The caller retains ownership of its pinned snapshot. */
internal class NativeHomeRangeContent(
    context: Context,
    private val durationSeconds: Double,
    private val readPass: (RangeWaveformPass, (Int, Float) -> Boolean) -> FloatArray,
    private val onSelection: (Double, Double) -> Unit,
) : AutoCloseable {
    constructor(context: Context, snapshot: ReverbService.TimelineSnapshot, onSelection: (Double, Double) -> Unit) :
        this(context, snapshot.durationSeconds, snapshot::readWaveformEnvelopeProgressive, onSelection) {
        source = snapshot
    }

    init { require(durationSeconds.isFinite() && durationSeconds > 0) }

    val id = "home.range." + UUID.randomUUID()
    var admitsMenu: () -> Boolean = { false }
    var admitsInput: () -> Boolean = { true }
    var onTargetSelected: ((editingEnd: Boolean) -> Unit)? = null
    var onGestureStart: (() -> Unit)? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var source: ReverbService.TimelineSnapshot? = null
    private var shuttle: TimelineAudioPreviewController? = null
    private var reading: Job? = null
    private var coarse: FloatArray? = null
    private var finished = false
    private var covered = false
    private var closed = false
    private var anchor: PlaybackPositionAnchor? = null
    private val durationMs = (durationSeconds * 1000).roundToInt().coerceAtLeast(1)
    private val view: NativeLibraryRangeView = NativeLibraryRangeView(context, { _, _ -> }, ::cancelInput, {})
    private val opening = NativeHomeRangeOpening(view, ::readIfMeasured)
    val fineInputReady: Boolean
        get() = !closed && !covered && !opening.blocking && view.tag == id && view.isEnabled &&
            view.isAttachedToWindow && view.isShown && view.hasWindowFocus() && admitsInput()

    private val visibleBounds = android.graphics.Rect()
    val menuInputReady: Boolean
        get() = !closed && !covered && !opening.blocking && view.tag == id && view.isAttachedToWindow &&
            view.isEnabled && view.isShown && view.windowVisibility == View.VISIBLE &&
            view.getLocalVisibleRect(visibleBounds) && admitsMenu()

    private val input = NativeHomeRangeInput(view, durationSeconds,
        startLabelId = R.string.range_start_accessibility, endLabelId = R.string.range_end_accessibility,
        admitted = { fineInputReady },
        menuAdmitted = { menuInputReady },
        begin = { opening.yieldToInput(); onGestureStart?.invoke() },
        preview = { position, rate ->
            source?.takeIf { !closed && !covered && admitsInput() }?.let { snapshot ->
                val player = shuttle
                if (player == null) shuttle = TimelineAudioPreviewController().also {
                    it.startShuttle(snapshot, position, rate)
                } else player.updateShuttle(position, rate, untilSeconds = durationSeconds)
            }
        },
        endGesture = { shuttle?.close(); shuttle = null },
        paintRange = ::paintRange, commit = onSelection,
        targetSelected = {
            nativeHomeTimelineControls(view)?.update()
            onTargetSelected?.invoke(it)
        })

    private val controls = NativeHomeTimelineControls(view, durationSeconds,
        position = { end -> if (end) input.end else input.start },
        selectedEnd = { input.editingEnd },
        ready = { menu -> if (menu) menuInputReady else fineInputReady },
        edit = input::editEndpoint)

    private val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused) readIfMeasured() else {
            cancelInput()
            opening.cancel()
        }
    }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> readIfMeasured() }
    private val attach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnWindowFocusChangeListener(focus)
            readIfMeasured()
        }
        override fun onViewDetachedFromWindow(v: View) {
            if (v.viewTreeObserver.isAlive) v.viewTreeObserver.removeOnWindowFocusChangeListener(focus)
            opening.cancel()
            reading?.cancel()
            reading = null
            cancelInput()
        }
    }

    init {
        view.addOnAttachStateChangeListener(attach)
        view.addOnLayoutChangeListener(layout)
        view.setTag(R.id.native_home_timeline_controls, controls)
        for (end in listOf(false, true)) {
            controls.endpoint(end).setOnTouchListener { target, event -> input.endpointTouch(target, end, event) }
        }
        input.waveformPosition = { x ->
            if (view.parent != null && controls.endpoint(false).parent === view.parent)
                controls.secondsForWaveformX(x)
            else (x / view.width).coerceIn(0f, 1f).toDouble() * durationSeconds
        }
        paintRange(0.0, durationSeconds)
        view.tag = id
        RangeViewSlots.publish(id, view)
    }

    var openingSource: NativeHomeRangeSource? = null
        private set
    private var openingAssigned = false

    fun openFrom(source: NativeHomeRangeSource?) {
        if (closed || openingAssigned) return
        openingAssigned = true
        openingSource = source
        opening.prepare(source)
    }

    /** UI thread, before the first predictive frame. A cancelled close keeps the live raster. */
    fun takeOverOpening(): NativeHomeRangeSource? {
        if (closed) return null
        openingAssigned = true
        opening.cancel()
        cancelInput()
        readIfMeasured()
        return openingSource
    }

    fun setEditingEnd(editingEnd: Boolean) {
        if (!closed && input.editingEnd != editingEnd) {
            input.setEditingEnd(editingEnd)
            controls.update()
        }
    }

    fun bind(startSeconds: Double, endSeconds: Double) {
        if (!closed) input.bind(startSeconds, endSeconds)
    }

    fun bindPlayback(anchor: PlaybackPositionAnchor?) {
        if (closed || this.anchor == anchor) return
        this.anchor = anchor
        paintRange(input.start, input.end)
    }

    fun cancelInput() {
        nativeHomeTimelineControls(view)?.cancelKeys()
        input.cancel()
    }

    fun setCovered(covered: Boolean) {
        if (closed || this.covered == covered) return
        this.covered = covered
        if (covered) {
            opening.cancel()
            cancelInput()
            reading?.cancel()
            reading = null
        } else readIfMeasured()
    }

    private fun paintRange(start: Double, end: Double) {
        if (!closed) view.bind(durationMs, (start / durationSeconds * durationMs).roundToInt(),
            (end / durationSeconds * durationMs).roundToInt(), anchor)
        nativeHomeTimelineControls(view)?.update()
    }

    private fun readIfMeasured() {
        if (closed || covered || finished || reading != null || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return
        if (!opening.readyToSample()) return
        reading = scope.launch {
            readHomeRangeWaveform(coarse, readPass, onSamples = { first, data ->
                coarse = first
                view.samples(first, data)
                opening.samplesAvailable(data)
            }, onFailure = { failure ->
                opening.cancel()
                val app = view.context.applicationContext
                RecordingIncidentStore.recordUnexpectedErrorInBackground(app, "Home range waveform", failure)
                AppFeedbackCenter.post(actionableErrorMessage(app, app.getString(R.string.waveform_load_failed), failure), FeedbackTone.ERROR)
            })
            finished = true
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        opening.cancel()
        scope.cancel()
        input.cancel()
        view.setTag(R.id.native_home_timeline_controls, null)
        input.waveformPosition = null
        for (end in listOf(false, true)) controls.endpoint(end).setOnTouchListener(null)
        controls.close()
        RangeViewSlots.retire(id)
        view.removeOnAttachStateChangeListener(attach)
        view.removeOnLayoutChangeListener(layout)
        input.close()
        view.isEnabled = false
        view.close()
        source = null
        openingSource = null
        coarse = null
        onTargetSelected = null
        onGestureStart = null
    }
}

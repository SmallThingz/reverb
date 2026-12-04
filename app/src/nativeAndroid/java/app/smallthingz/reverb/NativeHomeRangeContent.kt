package app.smallthingz.reverb

import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.roundToInt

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

    private val input = NativeHomeRangeInput(view, durationSeconds,
        admitted = { fineInputReady },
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
        targetSelected = { onTargetSelected?.invoke(it) })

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
        paintRange(0.0, durationSeconds)
        view.tag = id
        NativeLibraryRangeSlots.publish(id, view)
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
        if (!closed) input.setEditingEnd(editingEnd)
    }

    fun bind(startSeconds: Double, endSeconds: Double) {
        if (!closed) input.bind(startSeconds, endSeconds)
    }

    fun bindPlayback(anchor: PlaybackPositionAnchor?) {
        if (closed || this.anchor == anchor) return
        this.anchor = anchor
        paintRange(input.start, input.end)
    }

    fun cancelInput() { input.cancel() }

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
        NativeLibraryRangeSlots.retire(id)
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

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.NativeHomeTimelineControls
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeOpening
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeSource
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import app.smallthingz.nativecomponents.reverb.readHomeRangeWaveform
import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import app.smallthingz.nativecomponents.reverb.HomeRangeBackLayer
import app.smallthingz.nativecomponents.reverb.HomeRangeBackLease
import app.smallthingz.nativecomponents.reverb.homeRangeBackMorph
import android.view.View
import android.view.ViewTreeObserver
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import kotlinx.coroutines.CoroutineStart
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
    private var coarse: FloatArray? = null // Only a normally completed pass is resumable.
    private var progressCoarse = FloatArray(RangeWaveformPass.COARSE.bucketCount)
    private var progressDetail = FloatArray(RangeWaveformPass.DETAIL.bucketCount)
    private var progressCoarseCount = 0
    private var progressDetailCount = 0
    private var detailAvailable = false
    private var loading = false
    private var finished = false
    private var covered = false
    private var closed = false
    private var anchor: PlaybackPositionAnchor? = null
    private val durationMs = (durationSeconds * 1000).roundToInt().coerceAtLeast(1)
    private val view: NativeLibraryRangeView = NativeLibraryRangeView(context, R.string.range_export_duration, R.id.native_home_timeline_controls, { _, _ -> }, ::cancelInput, {})
    private val opening = NativeHomeRangeOpening(view, ::readIfMeasured, view::homeOpeningMorph)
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
        startLabelId = R.string.range_start_accessibility,
        endLabelId = R.string.range_end_accessibility,
        earlierLabelId = R.string.range_endpoint_earlier,
        laterLabelId = R.string.range_endpoint_later,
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
        loading = true
        publishWaveform() // The existing reveal clock starts with the draft, not disk-read readiness.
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

    fun prepareRangeBack(): NativeHomeRangeSource? {
        if (closed || covered) return null
        openingAssigned = true
        cancelInput()
        return openingSource
    }

    fun acquireRangeBackBody(expected: NativeLibraryRangeView, source: NativeHomeRangeSource,
                             raw: Float, current: () -> Boolean): HomeRangeBackLease? {
        fun owns() = !closed && !covered && expected === view && openingSource === source &&
            source.window == view.windowToken && current()
        if (!owns()) return null
        val interrupted = opening.takeBodyForBack(source)
        if (interrupted == null && view.alpha != 1f) return null
        val lease = interrupted ?: run {
            val body = view.acquireHomeRangeBackBody(homeRangeBackMorph(1f - raw)) ?: return null
            HomeRangeBackLease(1f, object : HomeRangeBackLayer {
                override fun draw(canvas: Canvas, bounds: RectF, morph: Float,
                                  cx: Float, cy: Float, halfWidth: Float, waveformHeight: Float, liveAlpha: Float) =
                    body.draw(canvas, bounds, morph)
                override fun close() = body.close()
            })
        }
        var delivered = false
        var primary: Throwable? = null
        try {
            if (!owns()) return null
            if (interrupted == null) opening.cancel()
            readIfMeasured()
            if (!owns()) return null
            delivered = true
            return lease
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (!delivered) closePreservingPrimaryFailure(primary) { lease.layer.close() }?.let { throw it }
        }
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
        view.setHomePresentationActive(!covered)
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

    private fun publishWaveform() {
        view.homeWaveformProgress(progressCoarse, progressCoarseCount, progressDetail, progressDetailCount,
            detailAvailable, loading)
    }

    private fun readIfMeasured() {
        if (closed || covered || finished || reading != null || !view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return
        if (!opening.readyToSample()) return
        lateinit var attempt: Job
        fun current() = !closed && !covered && reading === attempt && attempt.isActive && view.isAttachedToWindow
        // Assign before any synchronous publication/reentry from Main.immediate.
        attempt = scope.launch(start = CoroutineStart.LAZY) {
            try {
                readHomeRangeWaveform(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL,
                    { it.bucketCount }, coarse, readPass,
                    onPassStarted = { pass ->
                        if (current()) {
                            loading = true
                            if (pass == RangeWaveformPass.COARSE) {
                                progressCoarse = FloatArray(pass.bucketCount)
                                progressCoarseCount = 0
                                detailAvailable = false
                            } else {
                                coarse?.let { progressCoarse = it; progressCoarseCount = it.size }
                                detailAvailable = true // Pass start, not first nonzero detail bucket.
                            }
                            progressDetail = FloatArray(RangeWaveformPass.DETAIL.bucketCount)
                            progressDetailCount = 0
                            publishWaveform()
                        }
                    },
                    onSnapshot = { pass, snapshot ->
                        if (current()) {
                            if (pass == RangeWaveformPass.COARSE) {
                                progressCoarse = snapshot.values
                                progressCoarseCount = snapshot.builtCount
                            } else {
                                progressDetail = snapshot.values
                                progressDetailCount = snapshot.builtCount
                            }
                            publishWaveform()
                        }
                    },
                    onSamples = { pass, first, data ->
                        if (current()) {
                            coarse = first
                            // Successful returned arrays reconcile snapshots even for a reader
                            // which completes without bucket callbacks. They are not a guessed front.
                            progressCoarse = first
                            progressCoarseCount = first.size
                            if (pass == RangeWaveformPass.DETAIL) {
                                progressDetail = data
                                progressDetailCount = data.size
                            }
                            publishWaveform()
                        }
                    }, onFailure = { failure ->
                        if (current()) {
                            opening.cancel()
                            if (current()) {
                                val app = view.context.applicationContext
                                RecordingIncidentStore.recordUnexpectedErrorInBackground(app, "Home range waveform", failure)
                                AppFeedbackCenter.post(actionableErrorMessage(app, app.getString(R.string.waveform_load_failed), failure), FeedbackTone.ERROR)
                            }
                        }
                    })
                if (current()) {
                    loading = false
                    finished = true
                    publishWaveform()
                }
            } finally {
                if (reading === attempt) reading = null
            }
        }
        reading = attempt
        attempt.start()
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

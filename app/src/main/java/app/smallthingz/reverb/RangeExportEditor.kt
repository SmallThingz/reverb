package app.smallthingz.reverb

import android.os.SystemClock
import smallthingz.ui.common.UiInputGesture
import smallthingz.ui.runtime.getValue
import smallthingz.ui.runtime.mutableFloatStateOf
import smallthingz.ui.runtime.mutableIntStateOf
import smallthingz.ui.runtime.mutableStateOf
import smallthingz.ui.runtime.setValue
import smallthingz.ui.geometry.Rect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToLong

internal typealias RangeEditTarget = smallthingz.ui.reverb.RangeEditTarget

internal data class RangeDurationWheelInteraction(
    val target: RangeEditTarget? = null,
    val commitAllowed: Boolean = false,
    // Retain completed interactions so older pointer/frame callbacks cannot mistake idle for the same owner.
    val generation: Long = 0L,
) {
    val active: Boolean get() = target != null

    fun begin(target: RangeEditTarget): RangeDurationWheelInteraction =
        RangeDurationWheelInteraction(target = target, commitAllowed = true, generation = generation + 1L)

    fun invalidateCommit(): RangeDurationWheelInteraction =
        if (active && commitAllowed) copy(commitAllowed = false) else this

    fun end(): RangeDurationWheelInteraction = RangeDurationWheelInteraction(generation = generation)

    fun commitTarget(): RangeEditTarget? = target?.takeIf { commitAllowed }
}

/** Every continuous range input loses its whole gesture when the duration wheel takes admission. */
internal class RangeInputGesture(
    private val interactionAllowed: () -> Boolean,
    private val durationInteraction: () -> RangeDurationWheelInteraction,
    // Local cleanup always runs; editor/audio cleanup belongs only to the still-current owner.
    private val onCancel: (stillCurrent: Boolean) -> Unit,
) : UiInputGesture {
    private val durationGeneration = durationInteraction().generation
    private var terminal = false

    override fun perform(action: () -> Unit): Boolean {
        if (!admit()) return false
        action()
        return true
    }

    override fun finish(action: () -> Unit): Boolean {
        if (!admit()) return false
        terminal = true
        action()
        return true
    }

    override fun cancel() {
        if (terminal) return
        terminal = true
        val durationOwner = durationInteraction()
        onCancel(!durationOwner.active && durationOwner.generation == durationGeneration)
    }

    private fun admit(): Boolean {
        if (terminal) return false
        val durationOwner = durationInteraction()
        // A generic-scroll step can begin and end entirely between pointer events or frames.
        if (!interactionAllowed() || durationOwner.active || durationOwner.generation != durationGeneration) {
            cancel()
            return false
        }
        return true
    }
}

// Discrete transport commands from reverb_ui::range. Unlike the live
// sample clock, these are never dispatched on a pointer update or frame.
private const val STOP = 64
private const val PLAY = 128
private const val HANDOFF = 256
private const val PRIME = 512
private const val RETIRE = 1024
private const val AUDITION = 2048
private const val EDIT = 4096

internal typealias BoundaryCursorPreviewWindow = RangeHandles

internal fun boundaryCursorPreviewWindow(
    startSeconds: Float,
    endSeconds: Float,
    endBoundaryActive: Boolean,
) = BoundaryCursorPreviewWindow(
    LibraryRouter.seek(if (endBoundaryActive) 58 else 57, 0, startSeconds.toRawBits(), endSeconds.toRawBits(), 0, 0),
)

internal data class RangeEditValues(
    val startSeconds: Float,
    val endSeconds: Float,
)

internal data class RememberedRangeExport(
    val selectionLengthMillis: Long,
    val endOffsetMillis: Long,
)

internal typealias RestoredRangeExport = RangeHandles

internal fun restoreRememberedRangeExport(
    availableSeconds: Float,
    remembered: RememberedRangeExport?,
): RestoredRangeExport {
    val length = remembered?.selectionLengthMillis ?: 0L
    val offset = remembered?.endOffsetMillis ?: 0L
    return RangeHandles(LibraryRouter.seek(RESTORE_MEMORY, availableSeconds.toRawBits(),
        (length shr 32).toInt(), length.toInt(), (offset shr 32).toInt(), offset.toInt()))
}

internal fun rememberedRangeExportFromSavedRange(
    availableSeconds: Double,
    startSeconds: Float,
    endSeconds: Float,
    actualSelectionMillis: Long? = null,
): RememberedRangeExport? {
    val available = availableSeconds.takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: return null
    if (!startSeconds.isFinite() || !endSeconds.isFinite() || available <= 0.0) return null
    val start = rangeSnapshotStartSeconds(available, startSeconds, endSeconds)
    val end = rangeSnapshotEndSeconds(available, startSeconds, endSeconds)
    val requestedSelectionMillis = ((end - start) * 1_000.0).roundToLong()
    if (requestedSelectionMillis <= 0L) return null
    val availableMillis = (available * 1_000.0).roundToLong().coerceAtLeast(1L)
    val selectionMillis = actualSelectionMillis
        ?.takeIf { it > 0L }
        ?.coerceAtMost(availableMillis)
        ?: requestedSelectionMillis
    val endOffsetMillis = ((available - end) * 1_000.0).roundToLong().coerceAtLeast(0L)
    return RememberedRangeExport(selectionMillis, endOffsetMillis)
}

@JvmInline
internal value class RangeEditUpdate(val values: RangeEditValues)
internal const val RANGE_BLOB_MORPH_HANDOFF_PROGRESS = smallthingz.ui.reverb.RANGE_BLOB_MORPH_HANDOFF_PROGRESS
internal typealias RangeMorphSourceGeometry = smallthingz.ui.reverb.RangeMorphSourceGeometry

internal fun rangeBlobBaseRadiusFraction(active: Boolean, enabled: Boolean, activity: Float): Float =
    smallthingz.ui.reverb.rangeBlobBaseRadiusFraction(active, enabled, activity)

internal fun rangeMorphSourceGeometry(
    rootBoundsInRoot: Rect?, blobBoundsInRoot: Rect?, active: Boolean, enabled: Boolean, activity: Float,
    renderedBaseRadiusFraction: Float? = null,
): RangeMorphSourceGeometry? = smallthingz.ui.reverb.rangeMorphSourceGeometry(
    rootBoundsInRoot, blobBoundsInRoot, active, enabled, activity, renderedBaseRadiusFraction,
)

internal fun rangeBlobMorphStartScaleX(blobDiameterPx: Float, timelineWidthPx: Float): Float =
    smallthingz.ui.reverb.rangeBlobMorphStartScaleX(blobDiameterPx, timelineWidthPx)

internal fun rangeBlobMorphStartScaleY(blobDiameterPx: Float, timelineHeightPx: Float): Float =
    smallthingz.ui.reverb.rangeBlobMorphStartScaleY(blobDiameterPx, timelineHeightPx)

internal fun rangeBlobMorphTranslation(progress: Float, sourceCenterPx: Float, targetCenterPx: Float): Float =
    smallthingz.ui.reverb.rangeBlobMorphTranslation(progress, sourceCenterPx, targetCenterPx)

// Stable seek operations. These are f32 seconds, not the inline player's milliseconds.
private const val MOVE_HANDLE = 36
private const val RESIZE = 40
private const val LIMITS = 48
private const val RESTORE_MEMORY = 52
private const val REBIND_START = 53
private const val REBIND_END = 54

@JvmInline
internal value class RangeHandles(private val bits: Long) {
    constructor(startSeconds: Float, endSeconds: Float) : this(
        (startSeconds.toRawBits().toLong() shl 32) or (endSeconds.toRawBits().toLong() and 0xffffffffL))
    val startSeconds get() = start
    val endSeconds get() = end
    val valid get() = bits != -1L
    val start get() = Float.fromBits((bits ushr 32).toInt())
    val end get() = Float.fromBits(bits.toInt())
    fun update() = RangeEditUpdate(RangeEditValues(start, end))
}

private fun rangeHandles(op: Int, target: RangeEditTarget, duration: Float, start: Float = 0f,
    end: Float = 0f, request: Float = 0f, minimum: Float = 0f) = RangeHandles(
    LibraryRouter.seek(op or target.ordinal, duration.toRawBits(), start.toRawBits(), end.toRawBits(),
        request.toRawBits(), minimum.toRawBits())
)

internal fun rangeBounds(duration: Float, target: RangeEditTarget) = rangeHandles(LIMITS, target, duration)

internal fun adjustRangeEditTarget(
    values: RangeEditValues,
    target: RangeEditTarget,
    requestedSeconds: Float,
    durationSeconds: Float,
    minRangeSeconds: Float = 0.05f,
): RangeEditUpdate = rangeHandles(MOVE_HANDLE, target, durationSeconds, values.startSeconds,
    values.endSeconds, requestedSeconds, minRangeSeconds).update()

internal fun rangeSelectionDurationExactSeconds(startSeconds: Float, endSeconds: Float): Double =
    CapturePolicy.selectionDuration(false, 0.0, startSeconds, endSeconds)

internal fun rangeSelectionDurationExactSeconds(
    startSeconds: Float,
    endSeconds: Float,
    availableSeconds: Double,
): Double = CapturePolicy.selectionDuration(true, availableSeconds, startSeconds, endSeconds)

internal fun rangeExportSelectionWithinLimit(
    selectedDurationSeconds: Double,
    maximumDurationSeconds: Double,
): Boolean = selectedDurationSeconds.isFinite() &&
    maximumDurationSeconds.isFinite() &&
    selectedDurationSeconds > 0.0 &&
    maximumDurationSeconds >= 0.0 &&
    selectedDurationSeconds <= maximumDurationSeconds

internal fun rangeSelectionDurationReachableLimitSeconds(
    values: RangeEditValues,
    target: RangeEditTarget,
    timelineDurationSeconds: Float,
): Double = rangeSelectionDurationWheelLimitSeconds(values, target, timelineDurationSeconds, Double.MAX_VALUE)

internal fun rangeSelectionDurationWheelLimitSeconds(
    values: RangeEditValues,
    target: RangeEditTarget,
    timelineDurationSeconds: Float,
    exportLimitSeconds: Double,
    snapshotDurationSeconds: Double? = null,
): Double = CapturePolicy.durationWheelLimit(
    snapshotDurationSeconds != null, snapshotDurationSeconds ?: timelineDurationSeconds.toDouble(),
    values.startSeconds, values.endSeconds, exportLimitSeconds, target == RangeEditTarget.END,
)

internal fun resizeRangeSelectionDuration(
    values: RangeEditValues,
    target: RangeEditTarget,
    requestedDurationSeconds: Float,
    durationSeconds: Float,
    minRangeSeconds: Float = 0.05f,
): RangeEditUpdate = rangeHandles(RESIZE, target, durationSeconds, values.startSeconds,
    values.endSeconds, requestedDurationSeconds, minRangeSeconds).update()

internal const val RANGE_FINE_TUNE_PUCK_RADIUS_DP = smallthingz.ui.common.RANGE_FINE_TUNE_PUCK_RADIUS_DP
internal const val RANGE_FINE_TUNE_PUCK_HIT_RADIUS_DP = smallthingz.ui.common.RANGE_FINE_TUNE_PUCK_HIT_RADIUS_DP

internal typealias FineSeekInputSession = smallthingz.ui.common.FineSeekInputSession

internal fun rangeFineTunePuckContains(pointerX: Float, pointerY: Float, puckX: Float, puckY: Float, radius: Float) =
    smallthingz.ui.common.rangeFineTunePuckContains(pointerX, pointerY, puckX, puckY, radius)

internal fun rangeFineTuneMovementExceedsSlop(deltaX: Float, deltaY: Float, touchSlop: Float) =
    smallthingz.ui.common.rangeFineTuneMovementExceedsSlop(deltaX, deltaY, touchSlop)

internal fun fineSeekPointerTapInsideBounds(pointerX: Float, pointerY: Float, puckX: Float, puckY: Float, halfSize: Float) =
    smallthingz.ui.common.fineSeekPointerTapInsideBounds(pointerX, pointerY, puckX, puckY, halfSize)

internal fun rangeFineTuneHorizontalTouchPull(pointerX: Float, width: Float, horizontalTravel: Float) =
    smallthingz.ui.common.rangeFineTuneHorizontalTouchPull(pointerX, width, horizontalTravel)

internal fun rangeFineTuneSeekPull(horizontalVisualPull: Float) = smallthingz.ui.common.rangeFineTuneSeekPull(horizontalVisualPull)

internal fun rangeFineTuneVerticalDragPull(startRawVertical: Float, dragDeltaY: Float, verticalTravel: Float) =
    smallthingz.ui.common.rangeFineTuneVerticalDragPull(startRawVertical, dragDeltaY, verticalTravel)

internal fun rangeFineTuneConstrainedY(rawVerticalPull: Float, horizontalPull: Float) =
    smallthingz.ui.common.rangeFineTuneConstrainedY(rawVerticalPull, horizontalPull)

internal fun rangeFineTuneTimelineRate(horizontalPull: Float, verticalPull: Float = 0f) =
    smallthingz.ui.common.rangeFineTuneTimelineRate(horizontalPull, verticalPull)

internal fun rangeFineTuneDeltaSeconds(horizontalPull: Float, verticalPull: Float, durationSeconds: Float, dtSeconds: Float) =
    smallthingz.ui.common.rangeFineTuneDeltaSeconds(horizontalPull, verticalPull, durationSeconds, dtSeconds)

internal fun rangeFineTuneShuttleRate(horizontalPull: Float, verticalPull: Float, durationSeconds: Float) =
    smallthingz.ui.common.rangeFineTuneShuttleRate(horizontalPull, verticalPull, durationSeconds)

internal fun editTargetValue(values: RangeEditValues, target: RangeEditTarget): Float = when (target) {
    RangeEditTarget.START -> values.startSeconds
    RangeEditTarget.END -> values.endSeconds
}

internal fun rangeTimelineDurationSeconds(value: Float): Float =
    value.takeIf { it.isFinite() && it > 0f } ?: 0.05f

/** Optional visualization must not take down capture when a retained-chunk read fails. */
internal suspend fun constructRangeWaveform(
    build: suspend () -> Unit,
    onFailure: (Exception) -> Unit,
    onFinished: () -> Unit,
) {
    try {
        build()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        // A superseded owner may finish a blocking storage read after cancellation.
        currentCoroutineContext().ensureActive()
        onFailure(error)
    } finally {
        onFinished()
    }
}

internal class RangeExportEditorState(
    initialDurationSeconds: Float,
    rememberedRangeExport: RememberedRangeExport? = null,
    onPreviewReleaseFailure: (Throwable) -> Unit = {},
    private val onPreviewFailure: (Throwable) -> Unit = {},
    notifyNativeUiChanged: (() -> Unit)? = null,
) {
    private val previewController = TimelineAudioPreviewController(
        onTrackReleaseFailure = onPreviewReleaseFailure,
        onShuttleFailure = { error -> if (playbackAllowed) onPreviewFailure(error) },
    )

    var snapshot by rangeUiState(mutableStateOf<ReverbService.TimelineSnapshot?>(null), notifyNativeUiChanged)
        private set
    var durationSeconds by rangeUiState(mutableFloatStateOf(rangeTimelineDurationSeconds(initialDurationSeconds)), notifyNativeUiChanged)
        private set
    private val initialRestoredRange = restoreRememberedRangeExport(durationSeconds, rememberedRangeExport)
    private var pendingRange = rememberedRangeExport

    var startSeconds by rangeUiState(mutableFloatStateOf(initialRestoredRange.startSeconds), notifyNativeUiChanged)
        private set
    var endSeconds by rangeUiState(mutableFloatStateOf(initialRestoredRange.endSeconds), notifyNativeUiChanged)
        private set
    var lastTarget by rangeUiState(mutableStateOf(RangeEditTarget.START), notifyNativeUiChanged)
        private set
    var coarseWaveform by rangeUiState(mutableStateOf(FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS)), notifyNativeUiChanged)
        private set
    var coarseWaveformBuiltCount by rangeUiState(mutableIntStateOf(0), notifyNativeUiChanged)
        private set
    var detailWaveform by rangeUiState(mutableStateOf(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS)), notifyNativeUiChanged)
        private set
    var detailWaveformBuiltCount by rangeUiState(mutableIntStateOf(0), notifyNativeUiChanged)
        private set
    var waveformPass by rangeUiState(mutableStateOf(RangeWaveformPass.COARSE), notifyNativeUiChanged)
        private set
    var waveformLoading by rangeUiState(mutableStateOf(true), notifyNativeUiChanged)
        private set
    var isPlaying by rangeUiState(mutableStateOf(false), notifyNativeUiChanged)
        private set
    var playbackAnchor by rangeUiState(mutableStateOf<PlaybackPositionAnchor?>(null), notifyNativeUiChanged)
        private set
    private val previewClockIdentity = Any()
    private var previewClockEpoch = 0L
    var isScrubbing by rangeUiState(mutableStateOf(false), notifyNativeUiChanged)
        private set
    var selectionDurationInteraction by rangeUiState(mutableStateOf(RangeDurationWheelInteraction()), notifyNativeUiChanged)
        private set

    val selectionDurationEditing: Boolean
        get() = selectionDurationInteraction.active

    // Rust owns preview/scrub/shuttle transitions. Live audio and platform
    // references stay here; observable writes below retain their released order.
    private var transport = 1 or EDIT
    private val playbackAllowed get() = transport and 1 != 0
    private fun preview(event: Int, active: Boolean = false): Int {
        val facts = (if (snapshotReady) 1 else 0) or (if (durationSeconds > 0f) 2 else 0) or
            (if (active) 4 else 0)
        transport = LibraryRouter.seek(56, transport, event, facts, 0, 0).toInt()
        return transport
    }
    private val fineSeekPosition = FineSeekPosition<RangeEditTarget>()

    val selectionDurationExactSeconds: Double
        get() = snapshot?.let {
            rangeSelectionDurationExactSeconds(startSeconds, endSeconds, it.durationSeconds)
        } ?: rangeSelectionDurationExactSeconds(startSeconds, endSeconds)

    fun selectionDurationWheelLimitExactSeconds(exportLimitSeconds: Double): Double =
        rangeSelectionDurationWheelLimitSeconds(
            values = currentEditValues(),
            target = selectionDurationInteraction.target ?: lastTarget,
            timelineDurationSeconds = durationSeconds,
            exportLimitSeconds = exportLimitSeconds,
            snapshotDurationSeconds = snapshot?.durationSeconds,
        )

    val durationActionAvailable: Boolean
        get() = transport and EDIT != 0 && snapshotReady && !selectionDurationEditing && !isScrubbing

    val snapshotReady: Boolean
        get() = snapshot != null

    fun inputGesture(
        interactionAllowed: () -> Boolean,
        onCancel: (Boolean) -> Unit,
    ): RangeInputGesture = RangeInputGesture(
        interactionAllowed = { playbackAllowed && interactionAllowed() },
        durationInteraction = { selectionDurationInteraction },
        onCancel = onCancel,
    )

    fun attachSnapshot(value: ReverbService.TimelineSnapshot) {
        fineSeekPosition.reset()
        invalidateSelectionDurationCommit()
        val previousDuration = durationSeconds
        val nextDuration = rangeTimelineDurationSeconds(value.durationSeconds.toFloat())
        val previousEnd = endSeconds
        snapshot = value
        durationSeconds = nextDuration
        val remembered = pendingRange
        if (remembered != null) {
            val restored = restoreRememberedRangeExport(nextDuration, remembered)
            pendingRange = null
            startSeconds = restored.start
            endSeconds = restored.end
        } else {
            // Keep the released two synchronous writes. The end reads the committed start.
            val duration = nextDuration.toRawBits()
            startSeconds = Float.fromBits(LibraryRouter.seek(REBIND_START, duration, startSeconds.toRawBits(), 0, 0, 0).toInt())
            endSeconds = Float.fromBits(LibraryRouter.seek(REBIND_END, duration, startSeconds.toRawBits(),
                endSeconds.toRawBits(), previousDuration.toRawBits(), previousEnd.toRawBits()).toInt())
        }
    }

    /** Retain the rendered selection while its source lease transfers to the save owner. */
    fun detachSnapshotPresentation() {
        setPlaybackAllowed(false)
        invalidateSelectionDurationCommit()
        snapshot = null
    }

    fun resetWaveformConstruction() {
        coarseWaveform = FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS)
        coarseWaveformBuiltCount = 0
        detailWaveform = FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS)
        detailWaveformBuiltCount = 0
        waveformPass = RangeWaveformPass.COARSE
        waveformLoading = true
    }

    fun beginDetailedWaveformPass() {
        waveformPass = RangeWaveformPass.DETAIL
        detailWaveformBuiltCount = 0
    }

    fun publishWaveformSnapshot(pass: RangeWaveformPass, snapshot: ProgressiveWaveformSnapshot) {
        when (pass) {
            RangeWaveformPass.COARSE -> {
                if (snapshot.values.size != coarseWaveform.size) return
                coarseWaveform = snapshot.values
                coarseWaveformBuiltCount = snapshot.builtCount.coerceIn(0, coarseWaveform.size)
            }
            RangeWaveformPass.DETAIL -> {
                if (snapshot.values.size != detailWaveform.size) return
                detailWaveform = snapshot.values
                detailWaveformBuiltCount = snapshot.builtCount.coerceIn(0, detailWaveform.size)
            }
        }
    }

    fun finishWaveformConstruction() {
        waveformLoading = false
    }

    fun selectTarget(target: RangeEditTarget) {
        fineSeekPosition.reset()
        invalidateSelectionDurationCommit()
        lastTarget = target
    }

    fun editEndpointFromAction(
        target: RangeEditTarget,
        requestedSeconds: Double?,
        gesture: UiInputGesture,
    ): Boolean = runRangeEndpointAction(
        values = currentEditValues(),
        durationSeconds = durationSeconds,
        target = target,
        requestedSeconds = requestedSeconds,
        gesture = gesture,
        pause = ::pausePreview,
        apply = { update ->
            selectTarget(target)
            applyEditUpdate(update)
        },
    )

    fun setTarget(target: RangeEditTarget, requestedSeconds: Float) {
        selectTarget(target)
        applyEditUpdate(
            adjustRangeEditTarget(
                values = currentEditValues(),
                target = target,
                requestedSeconds = requestedSeconds,
                durationSeconds = durationSeconds,
            ),
        )
    }

    fun beginSelectionDurationEdit() {
        // Native wheel state settles after the pointer is released. Pin the edit owner now so
        // the delayed terminal commit and reachable cap belong to this exact interaction.
        selectionDurationInteraction = selectionDurationInteraction.begin(lastTarget)
        pausePreview()
    }

    fun setSelectionDuration(requestedDurationSeconds: Float) {
        val target = selectionDurationInteraction.commitTarget() ?: return
        fineSeekPosition.reset()
        applyEditUpdate(
            resizeRangeSelectionDuration(
                values = currentEditValues(),
                target = target,
                requestedDurationSeconds = requestedDurationSeconds,
                durationSeconds = durationSeconds,
            ),
        )
    }

    fun setSelectionDurationFromAction(requestedDurationSeconds: Float, maximumSeconds: Double) {
        val target = selectionDurationInteraction.commitTarget() ?: return
        setSelectionDuration(requestedDurationSeconds)
        applyEditUpdate(RangeEditUpdate(boundRangeDurationActionValues(
            currentEditValues(), target, maximumSeconds, snapshot?.durationSeconds,
        )))
    }

    fun endSelectionDurationEdit() {
        selectionDurationInteraction = selectionDurationInteraction.end()
    }

    private fun invalidateSelectionDurationCommit() {
        selectionDurationInteraction = selectionDurationInteraction.invalidateCommit()
    }

    private fun currentEditValues() = RangeEditValues(startSeconds, endSeconds)

    fun targetSeconds(target: RangeEditTarget): Float = targetValue(target)

    private fun applyEditUpdate(update: RangeEditUpdate) {
        startSeconds = update.values.startSeconds
        endSeconds = update.values.endSeconds
    }

    fun beginBoundaryEdit(target: RangeEditTarget) {
        selectTarget(target)
        pausePreview()
        auditionSelectedBoundary()
    }

    fun beginBoundaryScrub(target: RangeEditTarget) {
        selectTarget(target)
        beginScrub(1, 0f)
    }

    fun updateBoundaryScrub(target: RangeEditTarget, requestedSeconds: Float) = setTarget(target, requestedSeconds)
    fun endBoundaryScrub() = endScrub(3)
    fun beginFineAdjust(shuttleRate: Float) = beginScrub(2, shuttleRate)

    private fun beginScrub(event: Int, shuttleRate: Float) {
        val plan = preview(event)
        if (plan and HANDOFF == 0) return
        if (event == 2) {
            fineSeekPosition.reset()
            invalidateSelectionDurationCommit()
        }
        previewClockEpoch++
        playbackAnchor = null
        if (plan and STOP != 0) {
            previewController.stop()
            isPlaying = false
        }
        isScrubbing = true
        if (plan and PRIME != 0) {
            val source = snapshot ?: return
            RecordingPlayback.pauseCurrent()
            previewController.startShuttle(source, targetValue(lastTarget).toDouble(), shuttleRate,
                startSeconds.toDouble(), endSeconds.toDouble())
        }
    }

    fun updateFineAdjustShuttle(shuttleRate: Float, pendingDeltaSeconds: Float = 0f) {
        if (transport and 8 == 0) return
        previewController.updateShuttle(
            atSeconds = projectRangeFineSeekPosition(
                position = fineSeekPosition,
                values = currentEditValues(),
                target = lastTarget,
                pendingDeltaSeconds = pendingDeltaSeconds,
                durationSeconds = durationSeconds,
            ),
            rate = shuttleRate,
            fromSeconds = startSeconds.toDouble(),
            untilSeconds = endSeconds.toDouble(),
        )
    }

    fun fineAdjust(deltaSeconds: Float) {
        applyEditUpdate(adjustRangeFineSeekPosition(
            position = fineSeekPosition,
            values = currentEditValues(),
            target = lastTarget,
            deltaSeconds = deltaSeconds,
            durationSeconds = durationSeconds,
        ))
    }

    fun endFineAdjust() {
        fineSeekPosition.reset()
        endScrub(4)
    }

    private fun endScrub(event: Int) {
        val plan = preview(event)
        if (plan and RETIRE != 0) previewController.stopShuttle()
        isScrubbing = false
        if (plan and PLAY != 0) startPreview()
    }

    fun togglePreview() = applyPlayback(preview(0, transport and 18 != 0 && previewController.playbackActive))
    fun pausePreview() = applyPlayback(preview(5))
    fun setPlaybackAllowed(allowed: Boolean) = applyPlayback(preview(if (allowed) 7 else 6))

    private fun applyPlayback(plan: Int) {
        if (plan and PLAY != 0) return startPreview()
        if (plan and STOP == 0) return
        previewClockEpoch++
        val now = SystemClock.elapsedRealtime()
        playbackAnchor = playbackAnchor?.let { previous ->
            previous.copy(positionMillis = previous.positionAt(now), sampledAtElapsedRealtimeMillis = now,
                playing = false, epoch = previewClockEpoch)
        }
        fineSeekPosition.reset()
        isScrubbing = false
        previewController.stop()
        isPlaying = false
    }

    fun close() {
        setPlaybackAllowed(false)
        previewController.close()
    }

    private fun startPreview() {
        val readySnapshot = snapshot ?: return
        val window = boundaryCursorPreviewWindow(
            startSeconds = startSeconds,
            endSeconds = endSeconds,
            endBoundaryActive = lastTarget == RangeEditTarget.END,
        )
        val epoch = ++previewClockEpoch
        val startMillis = (window.startSeconds * 1_000.0).toInt()
        val endMillis = (window.endSeconds * 1_000.0).toInt()
        playbackAnchor = PlaybackPositionAnchor(startMillis, SystemClock.elapsedRealtime(), false,
            endMillis, epoch, previewClockIdentity, startMillis)
        isPlaying = false
        isScrubbing = false
        RecordingPlayback.pauseCurrent()
        val accepted = previewController.play(
            snapshot = readySnapshot,
            fromSeconds = window.startSeconds.toDouble(),
            untilSeconds = window.endSeconds.toDouble(),
            onStarted = started@{
                if (epoch != previewClockEpoch) return@started
                preview(9)
                isPlaying = true
            },
            onFinished = finished@{
                if (epoch != previewClockEpoch) return@finished
                preview(10)
                isPlaying = false
                playbackAnchor = PlaybackPositionAnchor(endMillis, SystemClock.elapsedRealtime(), false,
                    endMillis, epoch, previewClockIdentity, startMillis)
            },
            onError = { error ->
                preview(10)
                isPlaying = false
                val now = SystemClock.elapsedRealtime()
                playbackAnchor = playbackAnchor?.let { previous ->
                    previous.copy(positionMillis = previous.positionAt(now), sampledAtElapsedRealtimeMillis = now,
                        playing = false)
                }
                onPreviewFailure(error)
            },
            onClockSample = { sample ->
                if (epoch == previewClockEpoch) {
                    val position = (sample.positionSeconds * 1_000.0).toInt().coerceIn(startMillis, endMillis)
                    playbackAnchor = PlaybackPositionAnchor(position, sample.sampledAtElapsedRealtimeMillis, true,
                        (sample.queuedUntilSeconds * 1_000.0).toInt().coerceIn(position, endMillis),
                        epoch, previewClockIdentity, startMillis)
                }
            },
        )
        if (accepted && epoch == previewClockEpoch) preview(8)
    }

    private fun auditionSelectedBoundary() {
        if (preview(11) and AUDITION == 0) return
        val readySnapshot = snapshot ?: return
        RecordingPlayback.pauseCurrent()
        previewController.audition(readySnapshot, targetValue(lastTarget).toDouble(),
            startSeconds.toDouble(), endSeconds.toDouble())
    }

    private fun targetValue(target: RangeEditTarget): Float = when (target) {
        RangeEditTarget.START -> startSeconds
        RangeEditTarget.END -> endSeconds
    }
}


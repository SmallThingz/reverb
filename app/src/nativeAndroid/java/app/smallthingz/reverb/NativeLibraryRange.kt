package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.reverb.nativeui.ReverbAndroidTypography
import android.content.Context
import android.os.SystemClock
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.nativecomponents.reverb.TrimGeometry
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlin.math.roundToInt

internal class NativeLibraryRange(
    private val context: Context,
    val row: RecordingEntity,
    override val id: String,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val failed: (Throwable) -> Unit,
    private val waveformIo: CoroutineDispatcher = Dispatchers.IO,
) : NativeLibraryDetail {
    override var duration = row.durationMillis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        private set
    override var start = 0
        private set
    override var end = duration
        private set
    override var cursor = 0
        private set
    override var trimming = false
        private set
    override var previewPlaying = false
        private set
    override var loadingWaveform = false
        private set
    override var prepared = false
        private set
    override var touchedPosition = false
        private set
    private var previewStarting = false
    override val readoutPreparing: Boolean get() = if (trimming) previewStarting else
        service.matches(row) && recordingPlaybackPhase(service.playing, service.wantsPlayback) == RecordingPlaybackPhase.PREPARING
    private var generation = 0L
    private val previewIdentity = Any()
    private var previewAnchor: PlaybackPositionAnchor? = null
    private var service = RecordingPlayback.state.value
    private val preview = TimelineAudioPreviewController(onTrackReleaseFailure = failed)
    private var closed = false
    private var ordinaryGesture: RecordingScrubAuthority? = null
    private var activeStart = true
    private var gestureStart: Boolean? = null
    private var fineSeek: FineSeek? = null
    override var fineSeekKey: Any = Any()
        private set
    override val gestureActive get() = ordinaryGesture != null || gestureStart != null || fineSeek != null
    private var resumeTrimAfterWaveform = false
    override val view = NativeLibraryRangeView(context, { _, _ -> }, ::cancelGesture, {}, ::cancelFineSeek)

    private fun bindWaveformInput() {
        view.bindWaveformInput(trimming, ::beginGesture, ::moveGesture, ::finishGesture)
    }

    private fun beginGesture(fraction: Float, width: Int): Boolean {
        if (closed || !view.hostResumed || !view.isEnabled || width <= 0 || duration <= 0 ||
            (trimming && !prepared)) return false
        cancelFineSeek()
        cancelGesture()
        if (trimming) {
            val threshold = (duration * (24f * context.resources.displayMetrics.density) / width)
                .roundToInt().coerceAtLeast(1)
            activeStart = TrimGeometry.targetsStart((duration * fraction).toInt(), start, end, threshold, activeStart)
            gestureStart = activeStart
            fineSeekKey = Any()
            resumeTrimAfterWaveform = previewPlaying
            stopPreview()
        } else {
            val owner = RecordingPlayback.acquireScrub(row) ?: return false
            ordinaryGesture = owner
            if (owner.resumePlayback) RecordingPlayback.suspendForGesture(row, owner)
        }
        moveGesture(fraction)
        return true
    }

    private fun moveGesture(fraction: Float) {
        val millis = (fraction.toDouble() * duration).roundToInt().coerceIn(0, duration)
        if (trimming) {
            val handle = gestureStart ?: return
            val boundary = (fraction * duration).toInt()
            if (handle) setBounds(boundary, end) else setBounds(start, boundary)
            cursor = if (handle) start else end
        } else {
            val owner = ordinaryGesture ?: return
            if (!RecordingPlayback.isScrubCurrent(row, owner)) { cancelGesture(); return }
            cursor = millis
        }
        stoppedAnchor()
        changed()
    }

    private fun cancelGesture() {
        val owner = ordinaryGesture
        ordinaryGesture = null
        gestureStart = null
        resumeTrimAfterWaveform = false
        if (owner != null) {
            RecordingPlayback.finishScrub(owner)
            val live = RecordingPlayback.state.value
            if (!closed && !trimming && live.matches(row)) {
                cursor = live.positionMillis.coerceIn(0, duration)
                previewAnchor = null
                paint()
            }
        }
    }

    private fun acceptsFineInput() = !closed && view.hostResumed && view.isEnabled && view.isAttachedToWindow &&
        view.isShown && view.hasWindowFocus() && duration > 0 && (!trimming || prepared)

    private fun revokeFineKey() {
        cancelFineSeek()
        fineSeekKey = Any()
    }

    override fun cancelFineSeek() { fineSeek?.cancel() }

    override fun beginFineSeek(initialRate: Float, admitted: () -> Boolean): NativeFineSeekGesture? {
        if (!initialRate.isFinite() || !acceptsFineInput() || !admitted()) return null
        fineSeek?.let { if (it.current()) return null else it.cancel() }
        cancelGesture()
        val authority = if (trimming) null else RecordingPlayback.acquireScrub(row) ?: return null
        val resume = authority?.resumePlayback ?: previewPlaying
        if (trimming) {
            stopPreview()
            cursor = if (activeStart) start else end
        } else {
            val state = RecordingPlayback.state.value
            cursor = (state.playbackAnchor?.positionAt(SystemClock.elapsedRealtime()) ?: state.positionMillis).coerceIn(0, duration)
        }
        val session = FineSeek(authority, resume, admitted)
        fineSeek = session
        stoppedAnchor()
        try {
            session.startAudio(initialRate)
        } catch (failure: Exception) {
            session.cancel()
            failed(failure)
            return null
        }
        return session
    }

    private inner class FineSeek(
        private val authority: RecordingScrubAuthority?,
        private val resume: Boolean,
        private val admitted: () -> Boolean,
    ) : NativeFineSeekGesture {
        private val position = NativeFineSeekPosition()
        private val key = fineSeekKey
        private val trim = trimming
        private val fromStart = activeStart
        private val transport = RecordingPlayback.state.value
        private val seconds get() = cursor / 1000.0
        private val gap get() = minOf(duration, 50)
        private val minimum get() = if (trim && !fromStart) gap / 1000.0 else 0.0
        private val maximum get() = (if (trim && fromStart) duration - gap else duration) / 1000.0
        private val audioStart get() = if (trim) start / 1000.0 else 0.0
        private val audioEnd get() = if (trim) end / 1000.0 else Double.POSITIVE_INFINITY

        fun current(): Boolean {
            if (fineSeek !== this || key !== fineSeekKey || !acceptsFineInput() || !admitted()) return false
            if (authority != null) return RecordingPlayback.isScrubCurrent(row, authority)
            val live = RecordingPlayback.state.value
            return trimming && live.generation == transport.generation && live.transportIntentRevision == transport.transportIntentRevision
        }

        fun startAudio(rate: Float) {
            preview.startRecordingShuttle(context, row, seconds, rate, fromSeconds = audioStart, untilSeconds = audioEnd,
                ordinaryAuthority = authority, onStarted = {
                    if (!current()) cancel()
                    else if (authority != null && resume) RecordingPlayback.suspendForGesture(row, authority)
                }, onFailureAfterStart = {
                    // The service keeps sounding until the first queued grain took over.
                    if (current() && resume && (authority == null || authority.playbackSuspended)) finish() else cancel()
                })
        }

        override fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            return position.advance(seconds, deltaSeconds, minimum, maximum) { requested ->
                val millis = (requested * 1000.0).roundToInt()
                val previousStart = start
                val previousEnd = end
                if (trim && fromStart) setBounds(millis, end)
                else if (trim) setBounds(start, millis)
                if (!touchedPosition || cursor != millis || start != previousStart || end != previousEnd) {
                    cursor = millis
                    touchedPosition = true
                    stoppedAnchor()
                    changed()
                }
                // advance retains the unrounded request even if the displayed millisecond stayed put.
                if (current()) seconds else null
            }
        }

        override fun shuttle(rate: Float, pendingSeconds: Float): Boolean {
            if (!current()) { cancel(); return false }
            if (!rate.isFinite() || !pendingSeconds.isFinite()) return false
            val projected = position.project(seconds, pendingSeconds, minimum, maximum)
            preview.updateShuttle(projected, rate, fromSeconds = audioStart, untilSeconds = audioEnd)
            return true
        }

        private fun retire() {
            fineSeek = null
            try { preview.stopShuttle() } finally { authority?.let(RecordingPlayback::finishScrub) }
        }

        override fun finish(): Boolean {
            if (!current()) { cancel(); return false }
            retire()
            if (!trim) RecordingPlayback.seek(row, cursor, resume)
            else if (resume) {
                cursor = if (fromStart) start else (end - 3000).coerceAtLeast(start)
                togglePreview()
            }
            paint()
            changed()
            return true
        }

        override fun cancel() {
            if (fineSeek !== this) return
            retire()
            val state = RecordingPlayback.state.value
            if (!trim && state.matches(row)) {
                cursor = state.positionMillis.coerceIn(0, duration)
                previewAnchor = null
            }
            if (!closed) { paint(); changed() }
        }
    }

    private fun finishGesture(fraction: Float, allowResume: Boolean) {
        val owner = ordinaryGesture
        val handle = gestureStart
        if (owner == null && handle == null) return
        if (owner != null && !RecordingPlayback.isScrubCurrent(row, owner)) { cancelGesture(); return }
        moveGesture(fraction)
        val at = cursor
        val resume = allowResume && (owner?.resumePlayback ?: resumeTrimAfterWaveform)
        ordinaryGesture = null
        gestureStart = null
        resumeTrimAfterWaveform = false
        touchedPosition = true
        if (owner != null) {
            RecordingPlayback.finishScrub(owner)
            RecordingPlayback.seek(row, at, resume)
        } else if (resume) {
            cursor = if (handle == true) start else (end - 3000).coerceAtLeast(start)
            togglePreview()
        }
        changed()
    }

    init {
        bindWaveformInput()
        view.timeReadout = LibraryTimeReadout(
            id, ReverbAndroidTypography.port(), R.string.recording_playback_preparing,
            R.string.trim_start_accessibility, R.string.trim_end_accessibility, changed,
        ).also { it.update(this) }
        view.tag = id
        RangeViewSlots.publish(id, view)
    }
    private var load: Job? = null
    private var waveformFinished = false
    private var queuedAutomaticRead: AtomicBoolean? = null

    override fun loadWaveform(recording: RecordingEntity) = loadWaveform(recording, automatic = false)

    override fun loadWaveform(recording: RecordingEntity, automatic: Boolean) {
        if (closed || waveformFinished || load != null || !sameRecordingActionTarget(row, recording) ||
            row.fileIdentity != recording.fileIdentity || row.lastSeenAtMillis != recording.lastSeenAtMillis ||
            row.sizeBytes != recording.sizeBytes || row.durationMillis != recording.durationMillis) return
        // Install ownership before an immediate main dispatcher can finish a cached read.
        val queued = if (automatic) AtomicBoolean(true) else null
        queuedAutomaticRead = queued
        val task = scope.launch(start = CoroutineStart.LAZY) { readWaveform(recording, queued) }
        loadingWaveform = true
        load = task
        task.start()
    }

    override fun revokeQueuedWaveform(beforeRevoke: () -> Unit) {
        if (queuedAutomaticRead?.compareAndSet(true, false) == true) {
            beforeRevoke()
            revokeWaveform()
        }
    }

    override fun revokeWaveform() {
        val previous = load ?: return
        queuedAutomaticRead?.set(false)
        queuedAutomaticRead = null
        load = null
        previous.cancel()
        if (loadingWaveform) {
            loadingWaveform = false
            view.waveformProgress(FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS), 0,
                FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS), 0, false, false)
            changed()
        }
    }

    suspend fun awaitWaveform() { load?.join() }

    private suspend fun readWaveform(recording: RecordingEntity, queued: AtomicBoolean?) {
        val automatic = queued != null
        val owner = currentCoroutineContext()[Job]!!
        var coarse = FloatArray(RANGE_WAVEFORM_COARSE_BUCKETS)
        var detail = FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS)
        var coarseBuilt = 0
        var detailBuilt = 0
        fun publish(loading: Boolean) {
            if (load === owner && !closed)
                view.waveformProgress(coarse, coarseBuilt, detail, detailBuilt, loading, true)
        }
        try {
            val app = context.applicationContext
            val cached = if (recording.waveformRevision == recordingWaveformRevision(recording) &&
                recording.waveformRevision.isNotBlank()) decodeRecordingWaveform(recording.waveformData) else null
            if (cached != null) {
                detail = cached
                detailBuilt = cached.size
            } else {
                publish(true)
                buildProgressiveWaveform(
                    ioDispatcher = waveformIo,
                    firstPass = if (automatic) RangeWaveformPass.DETAIL else RangeWaveformPass.COARSE,
                    readPass = { pass, bucket ->
                        if (queued != null && !queued.compareAndSet(true, false))
                            throw CancellationException("Automatic waveform read retired before decoding")
                        owner.ensureActive()
                        readRecordingWaveformEnvelopeProgressive(app, recording, pass, RecordingReadCleanup.Propagate) { i, value ->
                            owner.ensureActive()
                            bucket(i, value)
                        }
                    },
                ) { pass, update ->
                    if (pass == RangeWaveformPass.COARSE) {
                        coarse = update.values
                        coarseBuilt = update.builtCount
                    } else {
                        detail = update.values
                        detailBuilt = update.builtCount
                    }
                    publish(true)
                }
            }
            if (automatic || cached != null) {
                coarse = coarseWaveformFromDetail(detail)
                coarseBuilt = coarse.size
            }
            owner.ensureActive()
            if (cached == null && detailBuilt == detail.size) {
                RecordingRepository.cacheWaveform(app, recording, encodeRecordingWaveform(detail), recordingWaveformRevision(recording))
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { if (load === owner && !closed) failed(error) }
        finally {
            if (load === owner && !closed && owner.isActive) {
                queuedAutomaticRead = null
                waveformFinished = true
                loadingWaveform = false
                publish(false)
                changed()
            }
        }
    }

    override fun setResumed(resumed: Boolean) {
        view.setResumed(resumed)
        if (!resumed && previewPlaying) {
            stopPreview()
            changed()
        }
    }

    override fun playback(state: RecordingPlaybackState) {
        val previous = service
        service = state
        if (!view.hostResumed) {
            if (!trimming && state.matches(row)) {
                cursor = state.positionMillis
                if (state.durationMillis > 0) { duration = state.durationMillis; end = duration }
            }
            return
        }
        val interactionChanged = (previous.matches(row) || state.matches(row) || trimming) &&
            (previous.generation != state.generation || previous.transportIntentRevision != state.transportIntentRevision ||
                previous.matches(row) != state.matches(row))
        if (interactionChanged) {
            revokeFineKey()
            changed()
        }
        fineSeek?.let { if (it.current()) { view.timeReadout?.update(this); return } else it.cancel() }
        if (trimming && (state.playing || state.wantsPlayback) && previewPlaying) stopPreview()
        val pointer = ordinaryGesture
        if (pointer != null) {
            if (RecordingPlayback.isScrubCurrent(row, pointer)) { view.timeReadout?.update(this); return }
            cancelGesture()
        }
        if (!trimming && state.matches(row)) {
            cursor = state.positionMillis
            if (state.durationMillis > 0) { duration = state.durationMillis; end = duration }
        }
        paint()
    }

    private var pendingInterval: Pair<Int, Int>? = null
    override val selectedStart: Int get() = pendingInterval?.first ?: start
    override val selectedEnd: Int get() = pendingInterval?.second ?: end

    override fun trim() = enterTrim(0, duration, interactive = true)
    override fun restoreTrim(from: Int, until: Int) = enterTrim(from, until, interactive = false)

    private fun enterTrim(restoredStart: Int, restoredEnd: Int, interactive: Boolean) {
        if (trimming || !canEnterInlineTrim(duration)) return
        revokeFineKey()
        cancelGesture()
        activeStart = true
        if (interactive) RecordingPlayback.pauseCurrent()
        pendingInterval = restoredStart to restoredEnd
        trimming = true
        bindWaveformInput()
        start = 0
        end = duration
        cursor = 0
        prepared = false
        preview.prepareRecording(context, row, onPrepared = { actual ->
            if (!closed && trimming) {
                duration = actual
                val upper = if (restoredEnd.toLong() == row.durationMillis || restoredEnd <= 0) actual else restoredEnd
                setBounds(restoredStart, upper)
                cursor = start
                pendingInterval = null
                prepared = true
                stoppedAnchor()
                changed()
            }
        }, onError = { error -> if (!closed) { leaveTrim(); failed(error) } }, onSourceCloseFailure = failed)
        paint()
        changed()
    }

    override fun boundary(isStart: Boolean, millis: Int) {
        if (!prepared || !trimming) return
        revokeFineKey()
        stopPreview()
        activeStart = isStart
        if (isStart) setBounds(millis, end) else setBounds(start, millis)
        cursor = if (isStart) start else end
        stoppedAnchor()
        changed()
    }

    override fun interval(lower: Int, upper: Int) {
        if (!prepared || !trimming || lower < 0 || upper > duration || lower >= upper) return
        revokeFineKey()
        stopPreview()
        if (lower == start && upper != end) activeStart = false
        if (upper == end && lower != start) activeStart = true
        setBounds(lower, upper)
        cursor = cursor.coerceIn(start, end)
        stoppedAnchor()
        changed()
    }

    // Keep the active handle at its requested time, pushing its partner when necessary.
    private fun setBounds(lower: Int, upper: Int) {
        val bounds = TrimGeometry.bounds(lower, upper, duration, activeStart)
        start = (bounds ushr 32).toInt()
        end = bounds.toInt()
    }

    override fun seek(millis: Int) {
        if (duration <= 0) return
        cancelFineSeek()
        touchedPosition = true
        if (trimming) {
            stopPreview()
            cursor = millis.coerceIn(start, end)
        } else {
            cursor = millis.coerceIn(0, duration)
            val current = RecordingPlayback.state.value
            if (current.matches(row)) RecordingPlayback.seek(row, cursor, current.playing || current.wantsPlayback)
        }
        stoppedAnchor()
        changed()
    }

    private fun stoppedAnchor() {
        previewAnchor = PlaybackPositionAnchor(cursor, SystemClock.elapsedRealtime(), false, end,
            generation, previewIdentity, start)
        paint()
    }

    override fun togglePreview() {
        if (!view.hostResumed || !prepared || !trimming) return
        cancelFineSeek()
        if (previewPlaying) { stopPreview(); changed(); return }
        val token = ++generation
        val from = when {
            cursor in start until end -> cursor
            !activeStart && cursor >= end -> maxOf(start, end - 3_000)
            else -> start
        }
        RecordingPlayback.pauseCurrent()
        previewPlaying = true
        previewStarting = true
        view.timeReadout?.update(this)
        val accepted = preview.playRecording(context, row, from, end, onProgress = { sample ->
            if (generation == token) {
                cursor = (sample.positionSeconds * 1000).toInt().coerceIn(from, end)
                val queued = (sample.queuedUntilSeconds * 1000).toInt().coerceIn(cursor, end)
                previewAnchor = PlaybackPositionAnchor(cursor, sample.sampledAtElapsedRealtimeMillis, true, queued,
                    token, previewIdentity, from)
                paint()
            }
        }, onStarted = {
            if (!closed && generation == token && previewStarting) {
                previewStarting = false
                view.timeReadout?.update(this)
            }
        }, onFinished = {
            if (generation == token) { cursor = end; previewStarting = false; previewPlaying = false; stoppedAnchor(); changed() }
        }, onError = { error ->
            if (generation == token) { previewStarting = false; previewPlaying = false; stoppedAnchor(); failed(error) }
        })
        if (!accepted && generation == token) { previewStarting = false; previewPlaying = false; stoppedAnchor(); failed(IllegalStateException(context.getString(R.string.audio_preview_failed))) }
        changed()
    }

    override fun stopPreview() {
        if (!previewPlaying) return
        cursor = previewAnchor?.positionAt(SystemClock.elapsedRealtime())?.coerceIn(start, end) ?: cursor
        generation++
        preview.stop()
        previewStarting = false
        previewPlaying = false
        stoppedAnchor()
    }

    override fun leaveTrim() {
        revokeFineKey()
        cancelGesture()
        stopPreview()
        generation++
        preview.stop()
        prepared = false
        trimming = false
        bindWaveformInput()
        pendingInterval = null
        touchedPosition = false
        start = 0
        end = duration
        previewAnchor = null
        playback(RecordingPlayback.state.value)
        if (!view.hostResumed) bindTimeline()
        changed()
    }

    private fun paint() {
        if (closed) return
        if (view.hostResumed) view.timeReadout?.update(this)
        bindTimeline()
    }

    private fun bindTimeline() {
        val anchor = when {
            trimming -> previewAnchor.takeIf { prepared }
            fineSeek != null || ordinaryGesture != null -> previewAnchor
            service.matches(row) -> if (service.prepared) service.playbackAnchor ?: previewAnchor.takeIf { touchedPosition } else null
            else -> previewAnchor.takeIf { touchedPosition }
        }
        view.bindLibrary(duration, start, end, anchor, trimming)
    }

    override fun close() {
        if (closed) return
        closed = true
        previewStarting = false
        cancelFineSeek()
        generation++
        load?.cancel()
        try { preview.close() } finally {
            RangeViewSlots.retire(id)
            view.close()
        }
    }
}

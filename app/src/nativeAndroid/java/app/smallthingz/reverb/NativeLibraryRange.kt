package app.smallthingz.reverb

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal class NativeLibraryRange(
    private val context: Context,
    val row: RecordingEntity,
    override val id: String,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val failed: (Throwable) -> Unit,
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
    override var loadingWaveform = true
        private set
    override var prepared = false
        private set
    override var touchedPosition = false
        private set
    private var generation = 0L
    private val previewIdentity = Any()
    private var previewAnchor: PlaybackPositionAnchor? = null
    private var service = RecordingPlayback.state.value
    private val preview = TimelineAudioPreviewController(onTrackReleaseFailure = failed)
    private var closed = false
    override val view = NativeLibraryRangeView(context) { fraction, down ->
        val millis = (fraction.toDouble() * duration).roundToInt()
        if (trimming) {
            val initial = down * duration
            boundary(abs(initial - start) <= abs(initial - end), millis)
        } else seek(millis)
    }

    init { NativeLibraryRangeSlots.publish(id, view) }
    private var load: Job? = null
    override fun loadWaveform(recording: RecordingEntity) {
        if (closed || load != null || !sameRecordingActionTarget(row, recording)) return
        load = scope.launch { readWaveform(recording) }
    }

    private suspend fun readWaveform(row: RecordingEntity) {
        try {
            val app = context.applicationContext
            val cached = isValidRecordingWaveformCache(row, row.waveformData, row.waveformRevision)
            val detail = withContext(Dispatchers.IO) {
                if (cached) checkNotNull(decodeRecordingWaveform(row.waveformData)) else {
                    val job = currentCoroutineContext()[Job]!!
                    readRecordingWaveformEnvelopeProgressive(app, row, RangeWaveformPass.DETAIL,
                        RecordingReadCleanup.Propagate) { _, _ -> job.ensureActive(); true }
                }
            }
            view.samples(coarseWaveformFromDetail(detail), detail)
            paint()
            if (!cached) RecordingRepository.cacheWaveform(app, row, encodeRecordingWaveform(detail), recordingWaveformRevision(row))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failed(error) }
        finally { loadingWaveform = false; if (!closed) changed() }
    }

    override fun playback(state: RecordingPlaybackState) {
        service = state
        if (trimming && (state.playing || state.wantsPlayback) && previewPlaying) stopPreview()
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
        if (interactive) RecordingPlayback.pauseCurrent()
        pendingInterval = restoredStart to restoredEnd
        trimming = true
        start = 0
        end = duration
        cursor = 0
        prepared = false
        preview.prepareRecording(context, row, onPrepared = { actual ->
            if (!closed && trimming) {
                duration = actual
                start = restoredStart.coerceIn(0, actual - 1)
                end = (if (restoredEnd == row.durationMillis.toInt() || restoredEnd <= 0) actual else restoredEnd)
                    .coerceIn(start + 1, actual)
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

    fun boundary(isStart: Boolean, millis: Int) {
        if (!prepared || !trimming) return
        stopPreview()
        if (isStart) start = millis.coerceIn(0, end - 1) else end = millis.coerceIn(start + 1, duration)
        cursor = if (isStart) start else end
        stoppedAnchor()
        changed()
    }

    override fun interval(lower: Int, upper: Int) {
        if (!prepared || !trimming || lower < 0 || upper > duration || lower >= upper) return
        stopPreview()
        start = lower
        end = upper
        cursor = cursor.coerceIn(lower, upper)
        stoppedAnchor()
        changed()
    }

    override fun seek(millis: Int) {
        if (duration <= 0) return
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
        if (!prepared || !trimming) return
        if (previewPlaying) { stopPreview(); changed(); return }
        val token = ++generation
        val from = if (cursor in start until end) cursor else start
        RecordingPlayback.pauseCurrent()
        previewPlaying = true
        val accepted = preview.playRecording(context, row, from, end, onProgress = { sample ->
            if (generation == token) {
                cursor = (sample.positionSeconds * 1000).toInt().coerceIn(from, end)
                val queued = (sample.queuedUntilSeconds * 1000).toInt().coerceIn(cursor, end)
                previewAnchor = PlaybackPositionAnchor(cursor, sample.sampledAtElapsedRealtimeMillis, true, queued,
                    token, previewIdentity, from)
                paint()
            }
        }, onStarted = {}, onFinished = {
            if (generation == token) { cursor = end; previewPlaying = false; stoppedAnchor(); changed() }
        }, onError = { error ->
            if (generation == token) { previewPlaying = false; stoppedAnchor(); failed(error) }
        })
        if (!accepted) { previewPlaying = false; failed(IllegalStateException(context.getString(R.string.audio_preview_failed))) }
        changed()
    }

    override fun stopPreview() {
        if (!previewPlaying) return
        cursor = previewAnchor?.positionAt(SystemClock.elapsedRealtime())?.coerceIn(start, end) ?: cursor
        generation++
        preview.stop()
        previewPlaying = false
        stoppedAnchor()
    }

    override fun leaveTrim() {
        stopPreview()
        generation++
        preview.stop()
        prepared = false
        trimming = false
        pendingInterval = null
        touchedPosition = false
        start = 0
        end = duration
        previewAnchor = null
        playback(RecordingPlayback.state.value)
        changed()
    }

    private fun paint() {
        val anchor = if (trimming) previewAnchor else service.takeIf { it.matches(row) }?.playbackAnchor
            ?: previewAnchor.takeIf { touchedPosition }
        view.bind(duration, start, end, anchor)
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        load?.cancel()
        try { preview.close() } finally {
            NativeLibraryRangeSlots.retire(id)
            view.close()
        }
    }
}

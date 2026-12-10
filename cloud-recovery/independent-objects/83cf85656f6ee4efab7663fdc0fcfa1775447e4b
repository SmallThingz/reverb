package app.smallthingz.reverb

import android.os.SystemClock
import kotlin.math.roundToInt

/** Maps the transport's seconds to the same bounded integer axis used by the Home waveform. */
internal class NativeHomeRangePreviewClock(
    private val duration: Double, private val from: Double, private val end: Double,
    private val identity: Any,
) {
    private val ticks = (duration * 1_000).roundToInt().coerceAtLeast(1)
    private val realtimeAxis = duration * 1_000 <= Int.MAX_VALUE.toDouble()
    private fun coordinate(seconds: Double) = (seconds / duration * ticks).roundToInt()
    private val first = coordinate(from)
    private val last = coordinate(end)
    private var latest: PreviewPlaybackSample? = null

    fun sample(value: PreviewPlaybackSample, epoch: Long): PlaybackPositionAnchor {
        latest = value
        val position = coordinate(value.positionSeconds.coerceIn(from, end))
        val queued = coordinate(value.queuedUntilSeconds.coerceIn(from, end)).coerceAtLeast(position)
        return PlaybackPositionAnchor(position, value.sampledAtElapsedRealtimeMillis, realtimeAxis,
            queued, epoch, identity, first)
    }

    fun paused(now: Long, epoch: Long): PlaybackPositionAnchor? {
        val sample = latest ?: return null
        val position = sample.positionSeconds.coerceIn(from, end)
        val queued = sample.queuedUntilSeconds.coerceIn(position, end)
        val at = sample.sampledAtElapsedRealtimeMillis
        val elapsedSeconds = if (at >= 0 && now >= at) (now - at) / 1_000.0 else 0.0
        val stopped = coordinate(minOf(position + elapsedSeconds, queued))
        return PlaybackPositionAnchor(stopped, now, false, coordinate(queued), epoch, identity, first)
    }

    fun finished(now: Long, epoch: Long) = PlaybackPositionAnchor(last, now, false, last, epoch, identity, first)
}

/** Playback borrows the draft snapshot. Only transport clock samples advance the waveform cursor. */
internal class NativeHomeRangePreview(
    private val snapshot: ReverbService.TimelineSnapshot,
    private val renderAnchor: (PlaybackPositionAnchor?) -> Unit,
    private val changed: () -> Unit,
    private val failed: (Throwable?) -> Unit,
    releaseFailed: (Throwable) -> Unit,
) : AutoCloseable {
    // The controller filters by transport generation before dispatching on main. Home's
    // gesture can end after the worker posts its failure but before main receives it.
    private var shuttleOwned = false
    private val player = TimelineAudioPreviewController(
        onTrackReleaseFailure = releaseFailed,
        onShuttleFailure = { error ->
            if (shuttleOwned) {
                shuttleOwned = false
                failed(error)
            }
        },
    )
    private val identity = Any()
    private var epoch = 0L
    private var anchor: PlaybackPositionAnchor? = null
    private var clock: NativeHomeRangePreviewClock? = null
    private var closed = false
    var playing = false
        private set

    fun toggle(start: Double, end: Double, endBoundary: Boolean) {
        if (closed) return
        if (playing) {
            pause()
            return
        }
        val from = if (endBoundary) maxOf(start, end - 3.0) else start
        if (!from.isFinite() || !end.isFinite() || from < 0 || from >= end || end > snapshot.durationSeconds) return
        stopShuttle()
        val token = ++epoch
        val session = NativeHomeRangePreviewClock(snapshot.durationSeconds, from, end, identity)
        clock = session
        RecordingPlayback.pauseCurrent()
        if (anchor != null) show(null)
        playing = true
        val accepted = player.play(snapshot, from, end,
            onStarted = {},
            onClockSample = { sample ->
                if (epoch == token) show(session.sample(sample, token))
            },
            onFinished = {
                if (epoch == token) {
                    playing = false
                    clock = null
                    show(session.finished(SystemClock.elapsedRealtime(), token))
                    changed()
                }
            },
            onError = { error ->
                if (epoch == token) {
                    pause()
                    failed(error)
                }
            })
        if (!accepted) {
            playing = false
            clock = null
            show(null)
            failed(null)
        }
        changed()
    }

    private fun show(next: PlaybackPositionAnchor?) {
        anchor = next
        renderAnchor(next)
    }

    fun pause() {
        stopShuttle()
        if (!playing) return
        ++epoch
        playing = false
        player.stop()
        val stopped = clock?.paused(SystemClock.elapsedRealtime(), epoch)
        clock = null
        show(stopped)
        changed()
    }

    fun resetCursor() {
        pause()
        if (anchor != null) show(null)
    }

    fun startShuttle(position: Double, rate: Float, start: Double, end: Double) {
        if (closed) return
        shuttleOwned = true
        player.startShuttle(snapshot, position, rate, start, end)
    }

    fun updateShuttle(position: Double, rate: Float, start: Double, end: Double) {
        if (shuttleOwned) player.updateShuttle(position, rate, start, end)
    }

    fun stopShuttle() {
        if (!shuttleOwned) return
        shuttleOwned = false
        player.stopShuttle()
    }

    override fun close() {
        if (closed) return
        closed = true
        shuttleOwned = false
        ++epoch
        playing = false
        clock = null
        player.close()
    }
}

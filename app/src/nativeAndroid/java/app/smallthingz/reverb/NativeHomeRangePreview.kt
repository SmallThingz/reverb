package app.smallthingz.reverb

import android.os.SystemClock

/** Playback borrows the draft snapshot. Only transport clock samples advance the waveform cursor. */
internal class NativeHomeRangePreview(
    private val snapshot: ReverbService.TimelineSnapshot,
    private val renderAnchor: (PlaybackPositionAnchor?) -> Unit,
    private val changed: () -> Unit,
    private val failed: (Throwable?) -> Unit,
    releaseFailed: (Throwable) -> Unit,
) : AutoCloseable {
    private val player = TimelineAudioPreviewController(onTrackReleaseFailure = releaseFailed)
    private val identity = Any()
    private var epoch = 0L
    private var anchor: PlaybackPositionAnchor? = null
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
        val token = ++epoch
        val first = (from * 1000).toInt()
        val last = (end * 1000).toInt()
        RecordingPlayback.pauseCurrent()
        if (anchor != null) show(null)
        playing = true
        val accepted = player.play(snapshot, from, end,
            onStarted = {},
            onClockSample = { sample ->
                if (epoch == token) {
                    val position = (sample.positionSeconds * 1000).toInt().coerceIn(first, last)
                    val queued = (sample.queuedUntilSeconds * 1000).toInt().coerceIn(position, last)
                    show(PlaybackPositionAnchor(position, sample.sampledAtElapsedRealtimeMillis,
                        true, queued, token, identity, first))
                }
            },
            onFinished = {
                if (epoch == token) {
                    playing = false
                    show(PlaybackPositionAnchor(last, SystemClock.elapsedRealtime(), false, last, token, identity, first))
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
        if (!playing) return
        ++epoch
        playing = false
        player.stop()
        val now = SystemClock.elapsedRealtime()
        show(anchor?.let { it.copy(positionMillis = it.positionAt(now), sampledAtElapsedRealtimeMillis = now,
            playing = false, epoch = epoch) })
        changed()
    }

    fun resetCursor() {
        pause()
        if (anchor != null) show(null)
    }

    override fun close() {
        if (closed) return
        closed = true
        ++epoch
        playing = false
        player.close()
    }
}

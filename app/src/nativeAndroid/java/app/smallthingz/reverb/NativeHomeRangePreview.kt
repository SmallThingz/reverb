package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.NativeHomeRangePreviewClock
import app.smallthingz.nativecomponents.reverb.NativeHomeFineSeek
import android.os.SystemClock

/** Playback borrows the draft snapshot. Only transport clock samples advance the waveform cursor. */
internal class NativeHomeRangePreview(
    private val snapshot: ReverbService.TimelineSnapshot,
    private val renderAnchor: (PlaybackPositionAnchor?) -> Unit,
    private val changed: () -> Unit,
    private val failed: (Throwable?) -> Unit,
    releaseFailed: (Throwable) -> Unit,
) : AutoCloseable, NativeHomeFineSeek.Preview {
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
    override var playing = false
        private set

    override fun toggle(start: Double, end: Double, endBoundary: Boolean) {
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
                if (epoch == token) show(session.sample(
                    sample.positionSeconds, sample.sampledAtElapsedRealtimeMillis, sample.queuedUntilSeconds, token))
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

    override fun resetCursor() {
        pause()
        if (anchor != null) show(null)
    }

    override fun startShuttle(position: Double, rate: Float, start: Double, end: Double) {
        if (closed) return
        shuttleOwned = true
        player.startShuttle(snapshot, position, rate, start, end)
    }

    override fun updateShuttle(position: Double, rate: Float, start: Double, end: Double) {
        if (shuttleOwned) player.updateShuttle(position, rate, start, end)
    }

    override fun stopShuttle() {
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

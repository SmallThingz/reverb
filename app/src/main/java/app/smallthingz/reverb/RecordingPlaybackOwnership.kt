package app.smallthingz.reverb

import android.media.session.PlaybackState

internal object PlaybackWire {
    init { System.loadLibrary("reverb_file_move") }
    const val REPLACE = 0
    const val PLAY = 1
    const val SUSPEND = 2
    const val PAUSE = 4
    const val RETIRE = 5
    const val SEEK = 6
    const val COMPLETE = 7
    const val CANCEL = 8
    const val SET_RESUME = 9
    external fun step(state: LongArray, event: Int, value: Long = 0, resume: Boolean = false, requested: Int = 0): Long
    external fun transfer(event: Int, current: Long, offered: Long, matches: Boolean, owner: Boolean): Long
    external fun scrub(duration: Int, matches: Boolean, owner: Boolean, pending: Boolean,
        prepared: Boolean, playing: Boolean, wants: Boolean): Int
    external fun route(state: Int, event: Int, matches: Boolean): Int
    enum class ServiceEvent { DELIVERY, START, FINISH, DESTROY }
    enum class ServiceEffect {
        TAKE_START, START_REQUEST, HAS_TICKET, SUPERSEDED, STOP_DELIVERY, MATCH_CONTROL, CONTROL,
        PAUSE_CONTROL, STOP_CONTROL, FOREGROUND, RESUME_INTENT, QUEUE_CURRENT, ACTIVE, PENDING_START,
        CLEAR_RETAINED_PAUSE, REMOVE_IDLE, MATCH_RECORDING, QUEUE_POSITION, CLOSE_SESSION,
        SELECT, OPEN_SESSION, PUBLISH, PROVIDER, DEADLINE, OPEN_SOURCE,
        REVOKE_SCRUB, CANCEL_QUIET, RETIRE, CANCEL_OPEN, REMOVE_PROGRESS, DETACH_MEDIA,
        RELEASE_PLAYER, CLOSE_SOURCE, ABANDON_FOCUS, RETAIN, SET_RETAINED_PAUSE, FINISHED,
        DESTROYED, PUBLISH_TERMINAL, STOP_FOREGROUND, CANCEL_NOTICE, STOP_SERVICE,
        RETAINED_PAUSE, MARK_DESTROYED, DETACH_SERVICE, CANCEL_SCOPE, UNREGISTER_NOISY, PAUSE_CURRENT,
    }
    external fun scrubLeaseTable(): ByteArray
    external fun service(event: Int, option: Boolean, effects: java.util.function.IntUnaryOperator)
}

internal object PlaybackEffect {
    const val IGNORE = 0L
    const val PUBLISH = 1L
    const val RESTORE = 2L
    const val SEEK = 3L
    const val RESUME = 4L
    const val PAUSE = 5L
    const val HOLD = 6L
    const val REWIND = 7L
    const val START = 8L
    const val RETAIN = 9L
    const val REARM = 10L
    const val FAIL = 11L
    const val STOP = 12L
    const val POST_TICK = 13L
    const val REMOVE_TICK = 14L
}

/** One Rust transport per service. Only Android allocates the process-unique generation. */
internal class RecordingPlaybackOwnership(private val nextGeneration: (() -> Long)? = null) {
    val seeks = InlinePlaybackSeekQueue()
    private val state get() = seeks.transport
    val generation get() = state[1]
    val transportIntentRevision get() = state[2]
    val active get() = state[0] and 1L != 0L
    val wantsPlayback get() = state[0] and 2L != 0L
    val idleRetirementAllowed get() = state[0] and 3L == 1L

    val prepared get() = state[0] and 32L != 0L
    val playing get() = state[0] and 64L != 0L
    val sessionState get() = PlaybackState.STATE_PAUSED + (state[0].toInt() ushr 13 and 7)
    val ready get() = state[0] and 512L != 0L
    val advancing get() = state[0] and 1024L != 0L
    val clockEpoch get() = state[4]
    val position get() = state[5].toInt()
    val duration get() = state[6].toInt()

    fun select(position: Int, duration: Long) = PlaybackWire.step(state, 10, duration, requested = position)
    fun discontinuity() = PlaybackWire.step(state, 11)
    fun prepared(duration: Int) = PlaybackWire.step(state, 12, duration.toLong())
    fun settled(position: Int) = PlaybackWire.step(state, 13, position.toLong())
    fun completed(scrub: Boolean) = PlaybackWire.step(state, 14, resume = scrub)
    fun delivered() = PlaybackWire.step(state, 15)
    fun requestPlay() = PlaybackWire.step(state, 16)
    fun awaitQuiet() = PlaybackWire.step(state, 17)
    fun afterQuiet() = PlaybackWire.step(state, 18)
    fun clearQuiet() = PlaybackWire.step(state, 19)
    fun started(observed: Boolean = false) = PlaybackWire.step(state, 20, resume = observed)
    fun handoff(hasPlayer: Boolean, resume: Boolean) = PlaybackWire.step(state, 21, if (hasPlayer) 1 else 0, resume)
    fun paused(position: Int = 0, sampled: Boolean = false) = PlaybackWire.step(state, 22, position.toLong(), sampled)
    fun observed(position: Int) = PlaybackWire.step(state, 24, position.toLong())
    fun detached() = PlaybackWire.step(state, 25)
    fun finished() = PlaybackWire.step(state, 26)
    fun idle(scrub: Boolean) = PlaybackWire.step(state, 27, resume = scrub)
    fun expired(pendingStart: Boolean) = PlaybackWire.step(state, 28, resume = pendingStart)
    fun cancelStarts() = PlaybackWire.step(state, 29)

    fun superseded(pending: Boolean) = PlaybackWire.step(state, 30, resume = pending)
    fun rename(pinned: Boolean) = PlaybackWire.step(state, 31, resume = pinned)
    fun observationChanged(observed: Boolean) = PlaybackWire.step(state, 32, resume = observed)
    fun beginTick(observed: Boolean) = PlaybackWire.step(state, 33, resume = observed)
    fun endTick(observed: Boolean) = PlaybackWire.step(state, 34, resume = observed)
    fun tickRejected() = PlaybackWire.step(state, 35)
    fun pauseCurrent() { PlaybackWire.step(state, 36) }
    fun seekWithIntent(target: Int, resume: Boolean) { PlaybackWire.step(state, 37, target.toLong(), resume) }

    fun replace(): Long {
        PlaybackWire.step(state, PlaybackWire.REPLACE, nextGeneration?.invoke() ?: (generation + 1))
        return generation
    }
    fun current(token: Long): Boolean = active && generation == token
    fun currentGesture(token: Long, intentToken: Long): Boolean = current(token) && transportIntentRevision == intentToken
    fun resume() { PlaybackWire.step(state, PlaybackWire.PLAY) }
    fun beginExternalCommand(target: Long, restart: Boolean, sessionSeek: Boolean): Long =
        PlaybackWire.step(state, if (sessionSeek) 39 else 38, target, restart).also {
            check(it ushr 32 in 1L..3L)
        }
    fun retire() { PlaybackWire.step(state, PlaybackWire.RETIRE) }
}

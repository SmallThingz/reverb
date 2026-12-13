package app.smallthingz.reverb

internal object PlaybackWire {
    init { System.loadLibrary("reverb_file_move") }
    const val REPLACE = 0
    const val PLAY = 1
    const val SUSPEND = 2
    const val EXTERNAL = 3
    const val PAUSE = 4
    const val RETIRE = 5
    const val SEEK = 6
    const val COMPLETE = 7
    const val CANCEL = 8
    const val SET_RESUME = 9
    external fun step(state: LongArray, event: Int, value: Long = 0, resume: Boolean = false): Long
    external fun route(state: Int, event: Int, matches: Boolean): Int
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

    fun replace(): Long {
        PlaybackWire.step(state, PlaybackWire.REPLACE, nextGeneration?.invoke() ?: (generation + 1))
        return generation
    }
    fun current(token: Long): Boolean = active && generation == token
    fun currentGesture(token: Long, intentToken: Long): Boolean = current(token) && transportIntentRevision == intentToken
    fun resume() { PlaybackWire.step(state, PlaybackWire.PLAY) }
    fun suspendForGesture() { PlaybackWire.step(state, PlaybackWire.SUSPEND) }
    fun beginExternalCommand(): Long {
        PlaybackWire.step(state, PlaybackWire.EXTERNAL)
        return transportIntentRevision
    }
    fun pause() { PlaybackWire.step(state, PlaybackWire.PAUSE) }
    fun retire() { PlaybackWire.step(state, PlaybackWire.RETIRE) }
}

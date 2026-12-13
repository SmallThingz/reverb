package app.smallthingz.reverb

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/** The primitive commandStep result is stored inline, including direction through a stop. */
@JvmInline
internal value class ShuttleMotion(private val bits: Long) {
    val rate: Float get() = Float.fromBits(bits.toInt())
    val pitch: Float get() = Float.fromBits(1f.toRawBits() + ((bits ushr 32).toInt() and 0xffffff))
    private val flags: Int get() = (bits ushr 56).toInt()
    val direction: Int get() = (flags and 3) - 1
    val retires: Boolean get() = flags and 4 != 0
    val reverses: Boolean get() = flags and 8 != 0
    val unity: Boolean get() = flags and 16 != 0
    val continuous: Boolean get() = flags and 32 != 0

    companion object {
        fun standalone(rate: Float, bounded: Boolean = false) =
            ShuttleMotion(ShuttlePcmNative.commandStep(rate, bounded, 0.0, 0.0, 0.0, 0.0, 0))
    }
}

/** Published atomically. Neither the preceding command nor the clock is retained. */
internal class ShuttleCommand(
    at: Double, sourceRate: Float, from: Double, until: Double, previous: ShuttleCommand?, clock: () -> Long,
) {
    val startSeconds = from.coerceAtLeast(0.0)
    val endSeconds = until.coerceAtLeast(from)
    val motion: ShuttleMotion = ShuttleMotion(ShuttlePcmNative.commandStep(sourceRate, true, startSeconds, endSeconds,
        previous?.startSeconds ?: startSeconds, previous?.endSeconds ?: endSeconds, if (previous == null) 0 else previous.motion.direction))
    val positionSeconds = sanitizedShuttlePositionSeconds(at)
    val rate get() = motion.rate
    val observedNanos = clock()
    val transportEpoch: Long = (previous?.transportEpoch ?: 0L) + if (motion.retires) 1L else 0L
}

/** Sample before validating the command, transport and authority. A signal
 * before wait is remembered; wait releases the only lock held here. Native
 * retirement handles retain only this counter, not a command, track or UI. */
internal class ShuttleWakeups {
    private val monitor = Object()
    private var waiters = 0
    @Volatile var revision = 0L
        private set

    fun signal() = synchronized(monitor) {
        revision++
        if (waiters != 0) monitor.notifyAll()
    }

    fun awaitChange(observed: Long) = synchronized(monitor) {
        waiters++
        try {
            while (observed == revision) monitor.wait()
        } finally {
            waiters--
        }
    }
}

/** One latest immutable command. Reading the audio path never takes the monitor. */
internal class ShuttleCommands {
    val wakeups = ShuttleWakeups()
    @Volatile private var latest: ShuttleCommand? = null
    fun get() = latest
    fun set(next: ShuttleCommand?) {
        latest = next
        wakeups.signal()
    }
}

/** Worker completion is transport authority even while its UI completion callback is delayed. */
internal class PreviewPlaybackRuns {
    private val owner = AtomicLong(0L)
    fun start(epoch: Long) { require(epoch > 0L); owner.set(epoch) }
    fun active(epoch: Long): Boolean = epoch > 0L && owner.get() == epoch
    fun finish(epoch: Long) { owner.compareAndSet(epoch, 0L) }
    fun cancel() { owner.set(0L) }
}

/** An immutable native observation; callers never receive or retain the AudioTrack itself. */
internal data class PreviewTrackObservation(
    val epoch: Long,
    val identity: Any,
    val playbackHeadFrames: Long,
    val underrunCount: Int,
    val playState: Int,
    val sampleRate: Int,
    val channelCount: Int,
    val bufferSizeInFrames: Int,
    val bufferCapacityInFrames: Int,
    val audioSessionId: Int,
    val acceptedWriteFrames: Long,
    val startThresholdInFrames: Int?,
    /** Head and accepted-write counters restart after a reusable queue reset. */
    val transportEpoch: Long = 0L,
)

internal enum class PreviewShuttleStage {
    SOURCE_FACTORY, CREATE_TRACK, QUIET_WAIT, READ_NORMALIZE, RENDER_GRAIN, FIRST_WRITE, CANCEL_REQUEST,
}

/** Opt-in timing metadata only; an old worker keeps its original epoch after cancellation. */
internal data class PreviewShuttleTiming(
    val epoch: Long,
    val stage: PreviewShuttleStage,
    val startedAtElapsedRealtimeNanos: Long,
    val elapsedNanos: Long,
    val threadCpuNanos: Long,
    val completed: Boolean,
    val currentAtEnd: Boolean,
    val outputBytes: Int?,
)

internal data class PreviewShuttleTimingBatch(val records: List<PreviewShuttleTiming>, val dropped: Int)

/** Legacy streaming readiness uses effective buffer size, which must fit actual queued PCM. */
internal inline fun playPrimedPreviewTrack(
    apiLevel: Int,
    firstWriteFrames: Int,
    setBufferSize: (Int) -> Int,
    play: () -> Unit,
) {
    require(firstWriteFrames > 0)
    if (apiLevel < 31) {
        val effectiveFrames = setBufferSize(maxOf(16, firstWriteFrames))
        if (effectiveFrames <= 0) {
            throw IOException("Audio preview buffer configuration failed (native result $effectiveFrames)")
        }
        if (effectiveFrames > firstWriteFrames) {
            throw IOException("Audio preview needs $effectiveFrames startup frames but only $firstWriteFrames are queued")
        }
    }
    play()
}

/** The primed track stays silent until the current UI-owned transport acknowledges handoff. */
internal fun awaitPreviewPlaybackHandoff(
    checkCurrent: () -> Unit,
    post: (() -> Unit) -> Boolean,
    action: () -> Unit,
) {
    val acknowledged = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>(null)
    check(post {
        try { checkCurrent(); action() } catch (error: Throwable) { failure.set(error) }
        finally { acknowledged.countDown() }
    }) { "Audio handoff dispatch was rejected" }
    while (!acknowledged.await(16L, TimeUnit.MILLISECONDS)) checkCurrent()
    checkCurrent()
    failure.get()?.let { throw it }
}

internal data class PreviewPlaybackSample(
    val positionSeconds: Double,
    val sampledAtElapsedRealtimeMillis: Long,
    val queuedUntilSeconds: Double,
    val acceptedWriteFrames: Long = 0L,
)

/** An exact source-frame interval. End is exclusive. */
internal data class PcmPreviewFrameRange(val first: Long, val endExclusive: Long) {
    init { require(first >= 0L && endExclusive >= first) }
    val frameCount: Long get() = endExclusive - first
}

internal fun previewFrameRange(
    startMillis: Int,
    endMillis: Int,
    sampleRate: Int,
    sourceFrames: Long,
    rounding: RecordingFrameRounding = RecordingFrameRounding.FLOOR,
    useDisplayedEnd: Boolean = false,
): PcmPreviewFrameRange {
    require(sampleRate > 0 && sourceFrames >= 0L)
    val first = recordingFrameAtMillis(startMillis.coerceAtLeast(0).toLong(), sampleRate, rounding).coerceAtMost(sourceFrames)
    val end = (if (useDisplayedEnd && endMillis > startMillis)
        recordingTrimEndFrame(endMillis.coerceAtLeast(0).toLong(), sampleRate, sourceFrames, rounding)
        else recordingFrameAtMillis(endMillis.coerceAtLeast(0).toLong(), sampleRate, rounding)).coerceIn(first, sourceFrames)
    return PcmPreviewFrameRange(first, end)
}

/** Exact source edges keep fractional-millisecond tails; interior trim edges use the save policy. */
internal fun recordingShuttleFrameRange(
    startSeconds: Double,
    endSeconds: Double,
    sampleRate: Int,
    sourceFrames: Long,
    trimRounding: RecordingFrameRounding,
): PcmPreviewFrameRange {
    val selected = previewFrameRange((startSeconds * 1_000.0).roundToInt(), (endSeconds * 1_000.0).roundToInt(),
        sampleRate, sourceFrames, trimRounding)
    val sourceEnd = sourceFrames.toDouble() / sampleRate
    return PcmPreviewFrameRange(
        when {
            startSeconds >= sourceEnd -> sourceFrames
            startSeconds <= 0.0 -> 0L
            else -> selected.first
        },
        if (endSeconds >= sourceEnd) sourceFrames else selected.endExclusive,
    )
}

/** No UI callback participates in admission or the terminal audio boundary. */
internal fun streamBoundedPcmFrames(
    range: PcmPreviewFrameRange,
    frameBytes: Int,
    maximumBatchFrames: Int,
    checkCurrent: () -> Unit,
    readFrames: (Long, Int) -> ByteArray,
    write: (ByteArray, Int, Int) -> Int,
): Long {
    require(frameBytes > 0 && maximumBatchFrames in 1..Int.MAX_VALUE / frameBytes)
    var frame = range.first
    while (frame < range.endExclusive) {
        checkCurrent()
        val count = minOf(maximumBatchFrames.toLong(), range.endExclusive - frame).toInt()
        val bytes = readFrames(frame, count)
        val expectedBytes = count * frameBytes
        if (bytes.size != expectedBytes) throw IOException("Incomplete bounded PCM preview batch")
        var offset = 0
        while (offset < expectedBytes) {
            checkCurrent()
            val written = write(bytes, offset, expectedBytes - offset)
            if (written <= 0 || written > expectedBytes - offset || written % frameBytes != 0) {
                throw IOException("Invalid bounded PCM preview write: $written")
            }
            offset += written
        }
        frame += count
    }
    checkCurrent()
    return range.frameCount
}

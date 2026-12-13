package app.smallthingz.reverb

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal val SILENCE_SAMPLE_STARTUP_TIMEOUT_MILLIS: Long
    get() = CapturePolicy.sampleDeadline(0, false, false) / 1_000_000L
internal const val SILENCE_SAMPLE_TIMING_UNAVAILABLE_MESSAGE = "Microphone timing is unavailable. Try again."

internal data class SilenceSampleState(
    val progress: Float = 0f,
    val sampleRate: Int = 0,
    val peaks: List<Float> = List(SILENCE_GRAPH_BINS) { -120f },
    val complete: Boolean = false,
    val error: String? = null,
    val cancelled: Boolean = false,
    val held: Boolean = false,
    val elapsedMillis: Long = 0L,
    val tooShort: Boolean = false,
    val errorCause: Throwable? = null,
    val awaitingRecorderCleanup: Boolean = false,
)

/** UI signals control changes; only the audio owner touches the analyzer and PCM. */
internal class SilenceSampleRequest(held: Boolean = false, private val startedAtNanos: Long = System.nanoTime()) {
    val cancelled = AtomicBoolean(false)
    private val controlLock = Any()
    // Writers hold controlLock. Only the winning release writes releasedAt,
    // before the volatile state change; the audio owner may read it lock-free.
    @Volatile private var control = if (held) HELD else TIMED
    private var releasedAt = 0L
    private val mode get() = control and 3
    private val mutableDeadline = MutableStateFlow(CapturePolicy.sampleDeadline(startedAtNanos, false, held))
    val deadlineNanos: StateFlow<Long> = mutableDeadline.asStateFlow()
    @Volatile private var controlWakeup: (() -> Unit)? = null
    private val mutableState = MutableStateFlow(SilenceSampleState(held = held))
    val state: StateFlow<SilenceSampleState> = mutableState.asStateFlow()
    private var analyzer: SilenceGateStream? = null
    private var sourceFormat: PcmSampleFormat? = null
    private var sourceRate = 0
    private var heldAudio = held
    // Audio owner only. Rust plans disjoint drain, analyze and copy spans; PCM stays in
    // Android-owned arrays and no new packet buffers are allocated during a hold.
    private val window = LongArray(15)
    private var frameWidth = 1
    private var tail = ByteArray(0)
    private val peaks = FloatArray(SILENCE_GRAPH_BINS) { -120f }

    // Last rows of the same immutable sampleControls table; not on the PCM path.
    internal fun bindingPlan(event: Int, phase: Int) = policy[200 + event * 4 + phase].toInt()

    private fun SilenceSampleState.permits(right: Int): Boolean {
        val key = (if (complete) 1 else 0) or (if (awaitingRecorderCleanup) 2 else 0) or
            (if (cancelled || error != null || this@SilenceSampleRequest.cancelled.get()) 4 else 0)
        return policy[192 + key].toInt() and right != 0
    }

    /** The caller holds controlLock; notify the handler only after leaving it. */
    private fun applyControl(event: Int, atNanos: Long = 0L): Boolean {
        val previous = control
        val plan = policy[event * 32 + previous].toInt()
        if (plan and APPLY == 0) return false
        if (event == LIFT) releasedAt = atNanos
        val next = plan and 31
        if (next != previous) control = next
        if (plan and SHORT != 0) publishTooShort()
        if (plan and DEADLINE != 0)
            mutableDeadline.value = CapturePolicy.sampleDeadline(startedAtNanos, next and TIMING == TIMING, mode == HELD)
        return true
    }

    fun cancel() {
        cancelled.set(true)
        mutableState.update { it.copy(complete = false, cancelled = true, awaitingRecorderCleanup = false) }
        controlWakeup?.invoke()
    }

    fun fail(message: String, cause: Throwable? = null) {
        mutableState.update {
            if (!it.permits(PUBLISH)) it
            else it.copy(complete = false, error = message, errorCause = cause, awaitingRecorderCleanup = false)
        }
    }

    /** Late binding notifications cannot revoke completed PCM; recorder cleanup still uses fail. */
    fun failIfRunning(message: String) {
        mutableState.update {
            if (!it.permits(ACTIVE)) it
            else it.copy(error = message)
        }
    }

    /** PCM/control admission ends before an owned temporary recorder finishes cleanup. */
    fun running(): Boolean = mutableState.value.permits(ACTIVE)

    /** The timeout still owns a request whose PCM is finished but cleanup is pending. */
    fun awaitingResult(): Boolean = mutableState.value.permits(TIMER)

    fun deferCompletionUntilRecorderCleanup() = synchronized(controlLock) { check(applyControl(OWN_RECORDER)) }

    /** Publish success only after the owning Service has successfully stopped and released input. */
    fun completeRecorderCleanup() {
        mutableState.update {
            if (!it.permits(CLEANUP)) it
            else it.copy(complete = true, awaitingRecorderCleanup = false)
        }
    }

    fun remainingTimeoutMillis(nowNanos: Long = System.nanoTime()): Long =
        silenceSampleRemainingMillis(deadlineNanos.value, nowNanos)

    /** Observed PCM without capture-clock proof is different from no PCM or a short hold. */
    fun captureTimingUnavailable(): Boolean = synchronized(controlLock) {
        control and TIMING == UNCLOCKED
    }

    fun timeoutFailureMessage(fallback: String): String = mutableState.value.error ?:
        if (captureTimingUnavailable()) SILENCE_SAMPLE_TIMING_UNAVAILABLE_MESSAGE else fallback

    /** Recheck the live deadline atomically with first-PCM admission; return time to re-arm, or zero if terminal. */
    fun failSamplingTimeout(fallback: String): Long = synchronized(controlLock) {
        if (!awaitingResult()) return@synchronized 0L
        val remaining = remainingTimeoutMillis()
        if (remaining > 0L) return@synchronized remaining
        val message = timeoutFailureMessage(fallback)
        mutableState.update {
            if (!it.permits(TIMER)) it
            else it.copy(error = message, awaitingRecorderCleanup = false)
        }
        0L
    }

    /** Capture the boundary here, before any delayed audio-handler callback. */
    fun finishHold(atNanos: Long = System.nanoTime()) {
        if (synchronized(controlLock) { running() && applyControl(LIFT, atNanos) }) controlWakeup?.invoke()
    }

    /** Reuse pointer-down audio for an ordinary tap without restarting capture. */
    fun useTimedSample() {
        if (synchronized(controlLock) { running() && applyControl(TAP) }) controlWakeup?.invoke()
    }

    internal fun setControlWakeup(wakeup: () -> Unit) {
        controlWakeup = wakeup
        if (mode != HELD) wakeup()
    }

    /** Audio-thread only, including the idle loop which owns that handler until terminal. */
    internal fun processPendingControl() {
        if (!running()) return
        applyTimedConversion()
        if (mode == RELEASED) finishHeldAudio()
    }

    /** Only capture-clock-proven audio may enter the calibration window. Ordinary recording is unaffected. */
    fun acceptCaptured(
        bytes: ByteArray, offset: Int, count: Int, rate: Int, channels: Int, format: PcmSampleFormat,
        captureStartedAtNanos: Long?, readEndedAtNanos: Long,
    ) {
        if (!running()) return
        require(rate > 0 && channels > 0)
        val frameBytes = Math.multiplyExact(channels, format.bytesPerSample)
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count && count % frameBytes == 0)
        val beforePress = CapturePolicy.samplePrefix(startedAtNanos, captureStartedAtNanos != null,
            captureStartedAtNanos ?: 0L, readEndedAtNanos, rate, count / frameBytes)
        val usableTiming = beforePress >= 0
        if (count > 0) synchronized(controlLock) {
            if (!running()) return
            applyControl(if (usableTiming) CLOCKED_READ else UNCLOCKED_READ)
        }
        if (!usableTiming) {
            processPendingControl()
            return
        }
        // This excludes queued pre-press PCM before the first 500ms is discarded.
        // A lagging native read position over-trims instead of admitting unproven audio.
        accept(bytes, offset + beforePress * frameBytes, count - beforePress * frameBytes,
            rate, channels, format, readEndedAtNanos)
    }

    /** Audio-thread only. Read-end is captured before visualization/FFT work. */
    fun accept(
        bytes: ByteArray, offset: Int, count: Int, rate: Int, channels: Int, format: PcmSampleFormat,
        readEndedAtNanos: Long = System.nanoTime(),
    ) {
        if (!running()) return
        require(rate > 0 && channels > 0)
        val frameBytes = Math.multiplyExact(channels, format.bytesPerSample)
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count && count % frameBytes == 0)
        if (sourceFormat != null && (sourceRate != rate || frameWidth != frameBytes || sourceFormat != format)) {
            fail("Audio input changed. Sample the room again.")
            return
        }
        applyTimedConversion()
        if (!running()) return

        val released = mode == RELEASED
        val plan = CapturePolicy.sampleWindow(window, PCM, rate, frameBytes, count, heldAudio,
            released, if (released) releasedAt else 0L, readEndedAtNanos)
        check(plan >= 0)
        if (plan and ADMIT != 0) {
            if (!synchronized(controlLock) { running() && applyControl(ADMIT_AUDIO) }) return
            initialize(rate, channels, format)
        }

        drainTail()
        analyze(bytes, offset + window[ANALYZE_FROM].toInt(), window[ANALYZE_BYTES].toInt())
        val copy = offset + window[COPY_FROM].toInt()
        val split = copy + window[COPY_BYTES].toInt()
        if (split != copy) bytes.copyInto(tail, window[COPY_TO].toInt(), copy, split)
        if (window[COPY_WRAP] != 0L) bytes.copyInto(tail, 0, split, split + window[COPY_WRAP].toInt())

        when {
            mode == RELEASED -> finishHeldAudio()
            plan and TIMEOUT != 0 -> fail("Sampling timed out. Try again.")
            plan and FINISH != 0 -> finishAnalyzing()
            plan and SHOW != 0 -> publish()
        }
    }

    private fun initialize(rate: Int, channels: Int, format: PcmSampleFormat) {
        sourceFormat = format
        sourceRate = rate
        frameWidth = channels * format.bytesPerSample
        if (heldAudio) tail = ByteArray(window[TAIL_BYTES].toInt())
        analyzer = SilenceGateStream(rate, channels, format, SilenceGateConfig(), object : SilenceGateOutput {
            override fun audio(bytes: ByteArray, offset: Int, count: Int, sourceFrame: Long) = Unit
            override fun gap() = Unit
        }) { spectrum, _ ->
            if (spectrum.invalidSamples) throw java.io.IOException("Invalid microphone samples. Sample the room again.")
            spectrum.accumulateGraphPeaks(peaks)
        }
    }

    private fun applyTimedConversion() {
        if (!heldAudio || mode != TIMED) return
        heldAudio = false
        val plan = controlPlan(TO_TAP)
        if (plan and LATE_TAP != 0) {
            fail("Sample the room again.")
            return
        }
        drainTail()
        tail = ByteArray(0)
        publish()
        if (plan and FINISH != 0) finishAnalyzing()
    }

    private fun controlPlan(event: Int): Int =
        CapturePolicy.sampleWindow(window, event, sourceRate, frameWidth, 0,
            heldAudio, false, 0, 0).also { check(it >= 0) }

    private fun drainTail() {
        analyze(tail, window[DRAIN_FROM].toInt(), window[DRAIN_BYTES].toInt())
        analyze(tail, 0, window[DRAIN_WRAP].toInt())
    }

    private fun analyze(bytes: ByteArray, offset: Int, count: Int) {
        if (count != 0) requireNotNull(analyzer).accept(bytes, offset, count)
    }

    private fun finishHeldAudio() {
        if (!running()) return
        // This tail never enters the analyzer on hold release.
        tail = ByteArray(0)
        if (controlPlan(RELEASE) and TOO_SHORT != 0) publishTooShort() else finishAnalyzing()
    }

    private fun publishTooShort() {
        val timingUnavailable = captureTimingUnavailable()
        mutableState.update {
            if (!it.permits(TIMER)) it
            else if (timingUnavailable) it.copy(complete = false, error = SILENCE_SAMPLE_TIMING_UNAVAILABLE_MESSAGE)
            else it.copy(complete = false, error = "Hold a little longer, then release.", tooShort = true)
        }
    }

    private fun finishAnalyzing() {
        requireNotNull(analyzer).finish()
        publish(complete = true)
    }

    private fun publish(complete: Boolean = false) {
        val rate = sourceRate
        val elapsed = window[ELAPSED]
        val progress = if (complete) 1f else Float.fromBits(window[PROGRESS].toInt())
        val awaitingCleanup = complete && control and DEFER != 0
        val observation = SilenceSampleState(progress, rate, peaks.toList(), complete && !awaitingCleanup,
            held = heldAudio, elapsedMillis = elapsed, awaitingRecorderCleanup = awaitingCleanup)
        mutableState.update { if (it.permits(PUBLISH)) observation else it }
    }

    private companion object {
        private val policy = CapturePolicy.sampleControls()
        const val TIMED = 0
        const val HELD = 1
        const val RELEASED = 2
        const val TIMING = 12
        const val UNCLOCKED = 4
        const val DEFER = 16
        const val APPLY = 32
        const val SHORT = 64
        const val DEADLINE = 128

        const val LIFT = 0
        const val TAP = 1
        const val UNCLOCKED_READ = 2
        const val CLOCKED_READ = 3
        const val ADMIT_AUDIO = 4
        const val OWN_RECORDER = 5

        const val ACTIVE = 1
        const val TIMER = 2
        const val PUBLISH = 4
        const val CLEANUP = 8

        // The native planner owns words 0..2. Android applies the following output spans.
        const val TAIL_BYTES = 3
        const val ANALYZE_FROM = 4
        const val ANALYZE_BYTES = 5
        const val DRAIN_FROM = 6
        const val DRAIN_BYTES = 7
        const val DRAIN_WRAP = 8
        const val COPY_FROM = 9
        const val COPY_TO = 10
        const val COPY_BYTES = 11
        const val COPY_WRAP = 12
        const val ELAPSED = 13
        const val PROGRESS = 14

        const val PCM = 0
        const val TO_TAP = 1
        const val RELEASE = 2
        const val ADMIT = 1
        const val SHOW = 2
        const val FINISH = 4
        const val TIMEOUT = 8
        const val TOO_SHORT = 16
        const val LATE_TAP = 32
    }
}

internal fun silenceSampleRemainingMillis(deadlineNanos: Long, nowNanos: Long): Long =
    CapturePolicy.sampleRemaining(deadlineNanos, nowNanos)

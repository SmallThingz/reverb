package app.smallthingz.reverb

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull

internal interface SilenceSampler {
    val request: SilenceSampleRequest
    fun start()
    fun close()
}

internal data class SilenceCalibrationResult(
    val points: List<SilencePoint>,
    val sampleRate: Int,
    val peaks: List<Float>,
)

internal class SilenceCalibrationTooLoud : IOException()
internal class SilenceCalibrationTooShort : IOException()
internal class SilenceCalibrationTimedOut : IOException()
/** A modeled, already-localized sampling condition, not a caught platform exception. */
internal class SilenceCalibrationUnavailable(message: String) : IOException(message)

private const val CALIBRATION = 0x53540100
internal fun calibrationPlan(event: Int, facts: Int) = LibraryRouter.route(CALIBRATION or event, facts)

private object CalibrationSamplePlan {
    private val terminal = calibrationPlan(4, 0)
    private val outcomes = calibrationPlan(5, 0)
    fun isTerminal(status: Int) = terminal and (1 shl status) != 0
    fun outcome(status: Int) = (outcomes ushr (status * 2)) and 3
}

private fun SilenceSampleState.status() = (if (complete) 1 else 0) or (if (cancelled) 2 else 0) or
    (if (error != null) 4 else 0) or (if (tooShort) 8 else 0)
private fun SilenceSampleState.isTerminal() = CalibrationSamplePlan.isTerminal(status())

/** Own the validated primitive peaks until the live draft admits the one actual fit. */
internal class CertifiedSilenceSample private constructor(
    private val peaks: FloatArray,
    private val sampleRate: Int,
    private val maximumHz: Int,
) {
    fun fit(clearance: Float) = SilenceCalibrationResult(
        points = fitSilenceCurve(peaks, maximumHz, clearance),
        sampleRate = sampleRate,
        peaks = peaks.toList(),
    )

    companion object {
        fun certify(sample: SilenceSampleState): CertifiedSilenceSample {
            require(sample.peaks.size == SILENCE_GRAPH_BINS)
            val peaks = sample.peaks.toFloatArray()
            val limits = LibraryRouter.calibrationSpectrum(peaks, sample.sampleRate,
                sample.status() or (if (sample.progress == 1f) 16 else 0))
            if (limits == -2) throw SilenceCalibrationTooLoud()
            require(limits >= 0)
            return CertifiedSilenceSample(peaks, sample.sampleRate, limits)
        }
    }
}

/** A review draft only. No preference writes or capture-intent changes belong to calibration. */
internal fun silenceCalibrationResult(sample: SilenceSampleState): SilenceCalibrationResult =
    CertifiedSilenceSample.certify(sample).fit(SILENCE_DEFAULT_CLEARANCE_DB)

internal suspend fun calibrateSilence(
    createSampler: () -> SilenceSampler,
    onProgress: (SilenceSampleState) -> Unit,
    samplingTimeoutMillis: Long? = null,
): SilenceCalibrationResult = withSilenceSample(createSampler, onProgress, samplingTimeoutMillis, ::silenceCalibrationResult)

internal suspend fun measureCalibration(
    createSampler: () -> SilenceSampler,
    onProgress: (SilenceSampleState) -> Unit,
): CertifiedSilenceSample = withSilenceSample(createSampler, onProgress, null, CertifiedSilenceSample.Companion::certify)

private suspend fun <T> withSilenceSample(
    createSampler: () -> SilenceSampler,
    onProgress: (SilenceSampleState) -> Unit,
    samplingTimeoutMillis: Long?,
    finish: (SilenceSampleState) -> T,
): T {
    require(samplingTimeoutMillis == null || samplingTimeoutMillis > 0L)
    val sampler = createSampler()
    var primaryFailure: Throwable? = null
    try {
        onProgress(sampler.request.state.value)
        sampler.start()
        // Follow the same request deadline as the Service, including held-to-tap conversion
        // while binding is pending. The small outer allowance covers terminal delivery/cleanup.
        val fixedDeadline = samplingTimeoutMillis?.let { System.nanoTime() + it * 1_000_000L }
        val request = sampler.request
        fun currentTimeoutRemainingMillis(): Long {
            // Sample time first so a completed PCM deadline extension cannot be paired
            // with a later clock reading and mistaken for an expired startup window.
            val now = System.nanoTime()
            val deadline = fixedDeadline ?: (request.deadlineNanos.value + 250_000_000L)
            return silenceSampleRemainingMillis(deadline, now)
        }
        fun timeoutOrTerminal(): SilenceSampleState {
            val terminal = request.state.value
            if (terminal.isTerminal()) return terminal
            if (request.captureTimingUnavailable()) throw SilenceCalibrationUnavailable(SILENCE_SAMPLE_TIMING_UNAVAILABLE_MESSAGE)
            throw SilenceCalibrationTimedOut()
        }
        var result: SilenceSampleState
        while (true) {
            val snapshot = request.state.value
            if (snapshot.isTerminal()) {
                onProgress(snapshot)
                result = snapshot
                break
            }
            val observedDeadline = request.deadlineNanos.value
            val remaining = silenceSampleRemainingMillis(
                fixedDeadline ?: (observedDeadline + 250_000_000L), System.nanoTime())
            if (remaining == 0L) {
                if (currentTimeoutRemainingMillis() > 0L) continue
                result = timeoutOrTerminal()
                break
            }
            val event = withTimeoutOrNull(remaining) {
                combine(request.state.onEach(onProgress), request.deadlineNanos) { sample, deadline -> sample to deadline }
                    .first { (sample, deadline) ->
                        sample.isTerminal() || deadline != observedDeadline
                    }
            }
            if (event == null) {
                if (currentTimeoutRemainingMillis() > 0L) continue
                result = timeoutOrTerminal()
                break
            }
            if (event.first.isTerminal()) {
                result = event.first
                break
            }
        }
        return when (CalibrationSamplePlan.outcome(result.status())) {
            1 -> throw CancellationException("Calibration cancelled")
            2 -> throw SilenceCalibrationTooShort()
            3 -> throw (result.errorCause ?: SilenceCalibrationUnavailable(checkNotNull(result.error)))
            else -> finish(result)
        }
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        try { sampler.close() }
        catch (cleanup: Throwable) {
            if (primaryFailure == null) throw cleanup
            if (cleanup !== primaryFailure) primaryFailure.addSuppressed(cleanup)
        }
    }
}

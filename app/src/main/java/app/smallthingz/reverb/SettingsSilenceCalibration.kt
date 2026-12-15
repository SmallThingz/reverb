package app.smallthingz.reverb

import android.content.Context
import android.view.View
import smallthingz.ui.runtime.getValue
import smallthingz.ui.runtime.mutableStateOf
import smallthingz.ui.runtime.setValue
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A bounded microphone sample owns a draft, never a preference write or capture intent. */
internal class SettingsSilenceCalibration(
    private val context: Context,
    private val scope: CoroutineScope,
    private val view: View,
    private val lifecycle: Lifecycle,
    private val readOwner: (SilenceGateConfig, SilenceCalibrationInput) -> Pair<Long, Int>?,
    private val onCalibrated: (SilenceGateConfig, SilenceCalibrationHistogram) -> Unit,
    private val onChanged: () -> Unit = {},
) {
    private var phase = 0
    val running get() = phase and 1 != 0
    val holding get() = phase and 2 != 0
    var progress by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var generation = 0L
    private var job: Job? = null
    private var activeRequest: SilenceSampleRequest? = null

    private fun acceptsInput(): Boolean = phase and 4 == 0 && scope.isActive &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        view.isAttachedToWindow && view.hasWindowFocus()

    fun beginHeld(config: SilenceGateConfig, input: SilenceCalibrationInput) = begin(config, input, held = true)

    fun beginTimed(config: SilenceGateConfig, input: SilenceCalibrationInput) = begin(config, input, held = false)

    private fun begin(config: SilenceGateConfig, input: SilenceCalibrationInput, held: Boolean) {
        val plan = calibrationPlan(0, phase or (if (acceptsInput()) 8 else 0) or
            (if (config.enabled) 16 else 0) or (if (held) 32 else 0))
        if (plan and 8 == 0) return
        val owner = readOwner(config, input) ?: return
        val request = ++generation
        phase = (phase and 4) or (plan and 3)
        progress = null
        error = null
        fun isCurrent(): Boolean = request == generation && acceptsInput() &&
            readOwner(config, input) == owner
        val startedJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = measureCalibration(
                    createSampler = {
                        if (!isCurrent()) throw CancellationException()
                        SilenceSampleOwner(context, expectedInput = input,
                            request = SilenceSampleRequest(held).also { activeRequest = it })
                    },
                    onProgress = {
                        if (!isCurrent()) throw CancellationException()
                        progress = if (holding) null else it.progress
                        onChanged()
                    },
                )
                // Both this live admission read and the draft callback execute on Main without
                // suspension. Undo, input changes and Back revoke ownership before recomposition.
                if (isCurrent()) {
                    val fitted = result.fit(config.clearanceDb)
                    onCalibrated(config.copy(points = fitted.points),
                        SilenceCalibrationHistogram(input, fitted.sampleRate, fitted.peaks))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isCurrent()) error = when (failure) {
                    is SilenceCalibrationTooLoud -> context.getString(R.string.silence_calibration_too_loud)
                    is SilenceCalibrationTooShort -> context.getString(R.string.silence_calibration_too_short)
                    is SilenceCalibrationTimedOut -> context.getString(R.string.silence_calibration_timeout)
                    is SilenceCalibrationUnavailable -> failure.message ?: context.getString(R.string.silence_sample_failed)
                    else -> actionableErrorMessage(context, context.getString(R.string.silence_sample_failed), failure)
                }
            } finally {
                if (request == generation) {
                    job = null
                    activeRequest = null
                    phase = calibrationPlan(2, phase)
                    progress = null
                    onChanged()
                }
            }
        }
        // A bind can reject synchronously; do not reinstall its already-finished job after cleanup.
        if (request == generation && running) job = startedJob
        onChanged()
    }

    /** A short press keeps its sample; release ends the same held request. */
    fun completeTap() = release(timed = true)
    fun finishHeld() = release(timed = false)

    private fun release(timed: Boolean) {
        if (phase and 3 != 3) return
        val plan = calibrationPlan(1, phase or (if (acceptsInput()) 8 else 0))
        if (plan and 8 == 0) return
        phase = plan and 7
        if (timed) {
            activeRequest?.useTimedSample()
            progress = activeRequest?.state?.value?.progress
        } else activeRequest?.finishHold()
        onChanged()
    }

    fun cancel(clearMeasurement: Boolean = false) {
        generation++
        activeRequest?.cancel()
        job?.cancel()
        job = null
        activeRequest = null
        phase = calibrationPlan(2, phase)
        progress = null
        if (clearMeasurement) error = null
        onChanged()
    }

    fun close() {
        phase = calibrationPlan(3, phase)
        cancel(clearMeasurement = true)
    }
}


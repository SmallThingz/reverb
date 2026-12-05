package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.VisualizationFft
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Small, allocation-light PCM analyser used only while the capture UI is visible.
 *
 * The recorder owns the microphone. This analyser taps the recorder's existing PCM
 * chunks, so enabling the visualizer never creates a second AudioRecord instance.
 */
internal class AudioVisualizationAnalyzer {
    // Native reads only the centered active range; stale padding is never consumed.
    private val leftGroups = FloatArray(FFT_SIZE)
    private val rightGroups = FloatArray(FFT_SIZE)
    private val waveformSums = FloatArray(OUTPUT_BINS)
    private val waveformCounts = IntArray(OUTPUT_BINS)

    // Two high-pass sections reject offset and rumble; a low-pass reduces mic hiss.
    // These are relative digital levels, independent of the handset's unknown acoustic gain.
    private class ListeningFilter {
        private var initialized = false
        private var low = 0f
        private var secondLow = 0f
        private var output = 0f

        fun reset() {
            initialized = false
        }

        fun sample(input: Float, highPassMix: Float, lowPassMix: Float): Float {
            if (!initialized) {
                low = input
                secondLow = 0f
                output = 0f
                initialized = true
            }
            low += highPassMix * (input - low)
            val high = input - low
            secondLow += highPassMix * (high - secondLow)
            output += lowPassMix * (high - secondLow - output)
            return output
        }
    }

    private val leftFilter = ListeningFilter()
    private val rightFilter = ListeningFilter()
    private var filterRate = 0
    private var highPassMix = 0f
    private var lowPassMix = 0f
    private var rightFilterActive = false
    private var smoothedActivity = 0f
    private var backgroundSeconds = 0.0
    private var candidateRms = 0f
    private var noiseFloor = INITIAL_NOISE_FLOOR

    fun reset() {
        waveformSums.fill(0f)
        waveformCounts.fill(0)
        smoothedActivity = 0f
        backgroundSeconds = 0.0
        candidateRms = 0f
        filterRate = 0
        noiseFloor = INITIAL_NOISE_FLOOR
    }

    fun analyze(
        array: ByteArray,
        offset: Int,
        count: Int,
        sampleFormat: PcmSampleFormat,
        channelCount: Int,
        sampleRate: Int,
        silenceSuppressed: Boolean = false,
        bufferSlot: ReverbService.BufferSlot? = null,
        captureCommandGeneration: Long = Long.MIN_VALUE,
        captureContinuityGeneration: Long = Long.MIN_VALUE,
    ): ReverbService.VisualizationFrame {
        val channels = channelCount.coerceAtLeast(1)
        val bytesPerFrame = (sampleFormat.bytesPerSample * channels).coerceAtLeast(1)
        val availableFrames = count / bytesPerFrame
        if (availableFrames <= 0) return ReverbService.VisualizationFrame.EMPTY

        waveformSums.fill(0f)
        waveformCounts.fill(0)

        // Capture reads are deliberately much larger than the FFT window. Use the whole read
        // for loudness/envelope so a short word or transient cannot land outside the final
        // ~10 ms FFT slice and make the blob look dead. Only the spectral FFT remains bounded.
        val rate = if (sampleRate > 0) sampleRate else 48_000
        // Keep resolution in physical Hz at high capture rates. Average groups in
        // the already low-passed tail into the same single, bounded transform.
        val groupSize = minOf(availableFrames, (rate / 48_000).coerceAtLeast(1))
        val spectralRate = rate / groupSize
        val fftFrameCount = minOf(availableFrames / groupSize, FFT_SIZE)
        val firstFftFrame = availableFrames - fftFrameCount * groupSize
        var fftIndex = (FFT_SIZE - fftFrameCount) / 2
        var groupRemaining = groupSize
        var groupLeft = 0f
        var groupRight = 0f
        var prefixLeftPower = 0.0
        var prefixRightPower = 0.0
        var sumSquares = 0.0
        var rightSumSquares = 0.0
        val stereo = channels == 2

        if (rate != filterRate) {
            filterRate = rate
            highPassMix = (1.0 - exp(-2 * PI * 220 / rate)).toFloat()
            lowPassMix = (1.0 - exp(-2 * PI * 4_000 / rate)).toFloat()
            leftFilter.reset()
            rightFilter.reset()
            rightFilterActive = false
        }
        rightFilterActive = rightFilterActive || stereo

        for (frameIndex in 0 until availableFrames) {
            val byteIndex = offset + frameIndex * bytesPerFrame
            val leftSample: Float
            var rightSample = 0f
            if (stereo) {
                leftSample = readSample(array, byteIndex, sampleFormat)
                rightSample = readSample(array, byteIndex + sampleFormat.bytesPerSample, sampleFormat)
            } else {
                // Preserve mono and the legacy fallback for unsupported channel counts.
                var monoSample = 0f
                for (channel in 0 until channels) {
                    monoSample += readSample(
                        array = array,
                        index = byteIndex + channel * sampleFormat.bytesPerSample,
                        sampleFormat = sampleFormat,
                    )
                }
                leftSample = (monoSample / channels).coerceIn(-1f, 1f)
            }
            val left = leftFilter.sample(leftSample, highPassMix, lowPassMix)
            val right = if (rightFilterActive) rightFilter.sample(rightSample, highPassMix, lowPassMix) else 0f
            if (frameIndex == firstFftFrame) {
                prefixLeftPower = sumSquares
                prefixRightPower = rightSumSquares
            }
            sumSquares += left * left
            rightSumSquares += right * right
            val envelope = max(kotlin.math.abs(left), kotlin.math.abs(right))
            val envelopeBin = (frameIndex * OUTPUT_BINS / availableFrames).coerceIn(0, OUTPUT_BINS - 1)
            waveformSums[envelopeBin] += envelope
            waveformCounts[envelopeBin]++
            if (frameIndex >= firstFftFrame) {
                groupLeft += left
                groupRight += right
                groupRemaining--
                if (groupRemaining == 0) {
                    leftGroups[fftIndex] = groupLeft
                    rightGroups[fftIndex] = groupRight
                    fftIndex++
                    groupRemaining = groupSize
                    groupLeft = 0f
                    groupRight = 0f
                }
            }
        }

        val rms = sqrt(max(sumSquares, rightSumSquares) / availableFrames).toFloat()
        val seconds = availableFrames.toDouble() / rate
        val activityGate = noiseFloor * ACTIVITY_NOISE_MULTIPLIER + ABSOLUTE_ACTIVITY_GATE
        // Human loudness is roughly logarithmic in acoustic amplitude. Drive the blob in
        // decibels above the adaptive room/device floor so a 10x PCM amplitude jump does not
        // become a 10x visual jump, while quiet speech still remains visible.
        val targetActivity = perceivedLoudnessLevel(
            signal = rms,
            reference = activityGate,
            dynamicRangeDb = ACTIVITY_DYNAMIC_RANGE_DB,
        )
        // An above-gate room bed needs independent evidence before moving the floor.
        // A Hann-windowed sinusoid concentrates its power in neighboring FFT bins.
        // Require dispersed energy AND a persistent, roughly stable full-read level.
        val stable = candidateRms > 0f && rms >= candidateRms * 0.75f && rms <= candidateRms * 1.33f
        if (!stable) backgroundSeconds = 0.0
        val rightDominant = rightSumSquares > sumSquares
        val tailPower = if (rightDominant) rightSumSquares - prefixRightPower else sumSquares - prefixLeftPower
        val tailRms = sqrt(tailPower / (availableFrames - firstFftFrame)).toFloat()
        val aboveGate = rms > activityGate
        // Below the gate the noise-floor update uses RMS alone and every output band is zero.
        val bins = FloatArray(OUTPUT_BINS)
        val diffuse = if (aboveGate) {
            val flags = (if (rightFilterActive) 1 else 0) or (if (rightDominant) 2 else 0) or
                (if (tailRms >= rms * 0.75f) 4 else 0) or (if (targetActivity > 0f) 8 else 0)
            VisualizationFft.spectrum256(leftGroups, rightGroups, waveformSums, waveformCounts,
                fftFrameCount, groupSize, spectralRate, flags, bins)
        } else false
        if (diffuse) {
            // One tail FFT is one observation even after a very long read.
            backgroundSeconds = minOf(0.12, backgroundSeconds + minOf(seconds, 0.02))
        } else {
            backgroundSeconds = maxOf(0.0, backgroundSeconds - 2 * seconds)
        }
        candidateRms = if (stable) candidateRms + (rms - candidateRms) *
            (1.0 - exp(-seconds / 0.1)).toFloat() else rms
        if (rms > 0f && (!aboveGate || backgroundSeconds >= 0.12)) {
            val mix = (1.0 - exp(-seconds / 0.5)).toFloat()
            val backgroundRms = if (aboveGate) minOf(rms, tailRms) else rms
            noiseFloor += (backgroundRms.coerceIn(INITIAL_NOISE_FLOOR, MAX_NOISE_FLOOR) - noiseFloor) * mix
        }
        val timeConstant = if (targetActivity > smoothedActivity) 0.003 else 0.045
        val response = (1.0 - exp(-seconds / timeConstant)).toFloat()
        smoothedActivity += (targetActivity - smoothedActivity) * response

        return ReverbService.VisualizationFrame(
            activity = smoothedActivity,
            bins = bins,
            silenceSuppressed = silenceSuppressed,
            bufferSlot = bufferSlot,
            captureCommandGeneration = captureCommandGeneration,
            captureContinuityGeneration = captureContinuityGeneration,
        )
    }

    internal fun perceivedLoudnessLevel(
        signal: Float,
        reference: Float,
        dynamicRangeDb: Float = ACTIVITY_DYNAMIC_RANGE_DB,
    ): Float {
        if (!signal.isFinite() || !reference.isFinite() || !dynamicRangeDb.isFinite() || dynamicRangeDb <= 0f) return 0f
        val safeReference = reference.coerceAtLeast(PERCEPTUAL_EPSILON)
        if (signal <= safeReference) return 0f
        val decibelsAboveFloor = (20.0 * ln((signal / safeReference).toDouble()) / LN_10).toFloat()
        return (decibelsAboveFloor / dynamicRangeDb).coerceIn(0f, 1f)
    }

    private fun readSample(
        array: ByteArray,
        index: Int,
        sampleFormat: PcmSampleFormat,
    ): Float = when (sampleFormat) {
        PcmSampleFormat.PCM_8 -> ((array[index].toInt() and 0xff) - 128) / 128f
        PcmSampleFormat.PCM_16 -> {
            val bits = if (NATIVE_LITTLE_ENDIAN) {
                (array[index].toInt() and 0xff) or (array[index + 1].toInt() shl 8)
            } else {
                (array[index + 1].toInt() and 0xff) or (array[index].toInt() shl 8)
            }
            bits.toShort() / 32768f
        }
        PcmSampleFormat.PCM_FLOAT -> {
            val bits = if (NATIVE_LITTLE_ENDIAN) {
                (array[index].toInt() and 0xff) or
                    ((array[index + 1].toInt() and 0xff) shl 8) or
                    ((array[index + 2].toInt() and 0xff) shl 16) or
                    (array[index + 3].toInt() shl 24)
            } else {
                (array[index + 3].toInt() and 0xff) or
                    ((array[index + 2].toInt() and 0xff) shl 8) or
                    ((array[index + 1].toInt() and 0xff) shl 16) or
                    (array[index].toInt() shl 24)
            }
            val sample = Float.fromBits(bits)
            if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
        }
    }

    companion object {
        // AudioBlobView renders eight radial bands; keep the analyzer one-to-one with the
        // renderer instead of producing sixteen bins only to max-pool adjacent pairs on main.
        const val OUTPUT_BINS = 8
        private const val FFT_SIZE = 256
        // Phone microphone capture can legitimately sit around 5e-4 RMS for normal room audio.
        // Reactivity is expressed in dB above that adaptive floor, matching perceived loudness
        // much better than linear PCM amplitude. Frequency deformation gets A-weighted as well.
        private const val ACTIVITY_NOISE_MULTIPLIER = 1.25f
        private const val ABSOLUTE_ACTIVITY_GATE = 0.00005f
        private const val ACTIVITY_DYNAMIC_RANGE_DB = 30f
        private const val PERCEPTUAL_EPSILON = 1e-7f
        private const val LN_10 = 2.302585092994046
        private const val INITIAL_NOISE_FLOOR = 0.00055f
        private const val MAX_NOISE_FLOOR = 0.02f
        private val NATIVE_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
    }
}

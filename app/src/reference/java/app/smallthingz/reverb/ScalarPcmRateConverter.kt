package app.smallthingz.reverb

import kotlin.math.abs
import kotlin.math.floor

// Pre-migration JVM oracle for host/reliability tests only.
/** A primitive SAM avoids boxing a frame index and sample value for every filter tap. */
internal fun interface PcmFrameSamples {
    fun sample(frame: Int, channel: Int): Float
}

/** Primitive Float fields avoid per-tap boxing and raw-bit packing on Android. */
internal class PcmStereoFrame {
    @JvmField var left = 0f
    @JvmField var right = 0f
}

internal fun interface PcmStereoFrames {
    fun sample(frame: Int, target: PcmStereoFrame)
}

/**
 * Bounded-support conversion over an already verified PCM window. Downsampling uses
 * a Blackman-windowed sinc at 90% of target Nyquist, with a transition band before
 * frequencies can alias. Constant endpoint extension preserves DC even for one frame.
 * Upsampling retains the existing linear interpolation.
 */
internal class PcmRateConverter(
    private val sourceFrames: Int,
    sourceStep: Double,
    private val readSample: PcmFrameSamples,
) {
    internal val radius = pcmResamplingRadius(sourceStep)
    private val cutoff = if (radius > 0) 0.9 / sourceStep else 1.0
    private var observations = 0

    init {
        require(sourceFrames > 0)
        checkPcmConversionNotInterrupted()
    }

    fun sample(position: Double, channel: Int): Float {
        if ((observations++ and 255) == 0) checkPcmConversionNotInterrupted()
        require(position.isFinite())
        val base = floor(position).toInt().coerceIn(0, sourceFrames - 1)
        val fraction = (position - base).coerceIn(0.0, 1.0)
        if (radius == 0) {
            val first = readSample.sample(base, channel)
            val second = readSample.sample(minOf(base + 1, sourceFrames - 1), channel)
            return first + (second - first) * fraction.toFloat()
        }
        // Worker-local scratch avoids per-grain coefficient arrays. Reentrant sample
        // accessors get their own scratch rather than overwriting the outer weights.
        val shared = checkNotNull(workspace.get())
        val current = if (shared.inUse) KernelWorkspace() else shared
        current.prepare(radius, cutoff, fraction)
        current.inUse = true
        return try {
            var sum = 0.0
            for (tap in 0 until current.count) {
                val frame = (base.toLong() + tap - radius).coerceIn(0L, sourceFrames - 1L).toInt()
                sum += readSample.sample(frame, channel) * current.weights[tap]
            }
            (sum / current.weightSum).toFloat()
        } finally { current.inUse = false }
    }

    /**
     * Only for pure stereo reads: channel access is interleaved, while each sum keeps
     * scalar tap order. The verified stream resolves its ring slot once per tap.
     * A mixed scalar/pair caller can reach the second cancellation checkpoint after
     * both sums; neither result is published before that checkpoint.
     */
    fun sampleStereo(position: Double, readStereo: PcmStereoFrames, output: FloatArray) {
        require(output.size >= 2)
        if ((observations++ and 255) == 0) checkPcmConversionNotInterrupted()
        require(position.isFinite())
        val base = floor(position).toInt().coerceIn(0, sourceFrames - 1)
        val fraction = (position - base).coerceIn(0.0, 1.0)
        // The holder belongs to this workspace, including the linear branch. A
        // nested accessor receives another workspace rather than overwriting it.
        val shared = checkNotNull(workspace.get())
        val current = if (shared.inUse) KernelWorkspace() else shared
        if (radius > 0) current.prepare(radius, cutoff, fraction)
        current.inUse = true
        val left: Float
        val right: Float
        try {
            val pair = current.stereoFrame
            if (radius == 0) {
                readStereo.sample(base, pair)
                val firstLeft = pair.left
                val firstRight = pair.right
                readStereo.sample(minOf(base + 1, sourceFrames - 1), pair)
                left = firstLeft + (pair.left - firstLeft) * fraction.toFloat()
                right = firstRight + (pair.right - firstRight) * fraction.toFloat()
            } else {
                var leftSum = 0.0
                var rightSum = 0.0
                for (tap in 0 until current.count) {
                    val frame = (base.toLong() + tap - radius).coerceIn(0L, sourceFrames - 1L).toInt()
                    readStereo.sample(frame, pair)
                    val weight = current.weights[tap]
                    leftSum += pair.left * weight
                    rightSum += pair.right * weight
                }
                left = (leftSum / current.weightSum).toFloat()
                right = (rightSum / current.weightSum).toFloat()
            }
        } finally { current.inUse = false }
        if ((observations++ and 255) == 0) checkPcmConversionNotInterrupted()
        output[0] = left
        output[1] = right
    }

    private class KernelWorkspace {
        val stereoFrame = PcmStereoFrame()
        var weights = DoubleArray(0)
        var count = 0
        var weightSum = 1.0
        var inUse = false
        private var previousCutoff = Double.NaN
        private var previousFraction = Double.NaN

        fun prepare(radius: Int, cutoff: Double, fraction: Double) {
            val needed = radius * 2 + 1
            if (count == needed && cutoff == previousCutoff && fraction == previousFraction) return
            if (weights.size < needed) weights = DoubleArray(needed)
            count = needed
            weightSum = 0.0
            for (tap in 0 until needed) {
                val value = kernel((tap - radius - fraction) * cutoff)
                weights[tap] = value
                weightSum += value
            }
            previousCutoff = cutoff
            previousFraction = fraction
        }
    }

    companion object {
        private val workspace = ThreadLocal.withInitial { KernelWorkspace() }
        private val table = pcmKernelTable

        private fun kernel(distance: Double): Double {
            val position = abs(distance) * TABLE_STEPS_PER_LOBE
            if (position >= PCM_KERNEL_LOBES * TABLE_STEPS_PER_LOBE) return 0.0
            val first = position.toInt()
            val fraction = position - first
            return table[first] + (table[first + 1] - table[first]) * fraction
        }
    }
}

package app.smallthingz.reverb

import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

internal const val PCM_KERNEL_LOBES = 32.0
internal const val PCM_MAX_FILTER_RADIUS = 4096

internal fun checkPcmConversionNotInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("PCM conversion cancelled")
    checkPcmConversionAdmission()
}

/** Validate in Double before converting or allocating from a supplied sample-rate ratio. */
internal fun pcmResamplingRadius(sourceStep: Double): Int {
    if (!sourceStep.isFinite() || sourceStep <= 0.0) throw IOException("Invalid PCM conversion ratio")
    val support = if (sourceStep > 1.0) ceil(PCM_KERNEL_LOBES * sourceStep / 0.9) else 0.0
    // Covers every app rate pair and 655350 Hz FLAC into the lowest 7350 Hz app rate.
    if (!support.isFinite() || support > PCM_MAX_FILTER_RADIUS) throw IOException("PCM conversion ratio is too large")
    return support.toInt()
}

internal const val TABLE_STEPS_PER_LOBE = 1024
// One process-wide 128 KiB table; no trigonometry or allocation in the tap loop.
internal val pcmKernelTable: FloatArray by lazy {
    FloatArray((PCM_KERNEL_LOBES * TABLE_STEPS_PER_LOBE).toInt() + 1) { index ->
        val x = index.toDouble() / TABLE_STEPS_PER_LOBE
        if (index == 0) 1f else {
            val window = 0.42 + 0.5 * cos(PI * x / PCM_KERNEL_LOBES) +
                0.08 * cos(2 * PI * x / PCM_KERNEL_LOBES)
            (sin(PI * x) / (PI * x) * window).toFloat()
        }
    }
}

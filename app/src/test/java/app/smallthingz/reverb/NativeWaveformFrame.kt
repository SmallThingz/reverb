package app.smallthingz.reverb

internal data class NativeWaveformFrame(
    val morphProgress: Float,
    val visibleCoarseFraction: Float,
    val visibleDetailFraction: Float,
    val wobblePhaseSeconds: Float,
)

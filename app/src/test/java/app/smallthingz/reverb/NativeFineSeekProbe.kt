package app.smallthingz.reverb

/** Host qualification probes. Android packages contain only the live puck JNI owner. */
@androidx.annotation.Keep
internal object NativeFineSeekProbe {
    external fun sampleHorizontal(width: Int, height: Int, logicalHeight: Int, density: Float,
        pull: Float, elapsedNanos: Long, out: FloatArray)
    external fun geometry(width: Int, height: Int, logicalHeight: Int, density: Float,
        startY: Float, deltaY: Float, out: FloatArray)
}

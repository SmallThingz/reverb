package app.smallthingz.reverb

/** One admitted puck interaction. The Rust controller batches frames and drains on release. */
internal interface NativeFineSeekGesture {
    fun commit(deltaSeconds: Float, toleranceSeconds: Float): Boolean
    fun shuttle(rate: Float, pendingSeconds: Float): Boolean
    fun finish(): Boolean
    fun cancel()
}

/** Seconds throughout. Own one instance per gesture and target. Discard it on revocation. */
internal class NativeFineSeekPosition {
    private var precise = 0.0
    private var applied = Double.NaN
    private var lower = Double.NaN
    private var upper = Double.NaN

    fun project(current: Double, deltaSeconds: Float, minimum: Double, maximum: Double): Double {
        val origin = if (applied == current && minimum == lower && maximum == upper) precise else current
        return (origin + deltaSeconds.toDouble()).coerceIn(minimum, maximum)
    }

    /** apply returns the authoritative quantized coordinate, or null for a refused revision. */
    fun advance(current: Double, deltaSeconds: Float, minimum: Double, maximum: Double,
                apply: (Double) -> Double?): Boolean {
        if (!deltaSeconds.isFinite()) return false
        val requested = project(current, deltaSeconds, minimum, maximum)
        val accepted = apply(requested) ?: return false
        if (!accepted.isFinite() || accepted !in minimum..maximum) return false
        precise = requested
        applied = accepted
        lower = minimum
        upper = maximum
        return true
    }
}

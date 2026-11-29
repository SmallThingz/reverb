package app.smallthingz.reverb.hostclockisolated

/** Explicitly instrumented by the clock tests; test methods themselves need not be instrumented. */
object ClockProbe {
    fun nanoTime(): Long = System.nanoTime()
}

package app.smallthingz.reverb

/** Real elapsed time for waits on host workers, independent of Robolectric's paused Android clock. */
internal class HostTestDeadline(timeoutMillis: Long) {
    private val started = now()
    private val timeoutNanos = timeoutMillis.also {
        require(it in 0L..Long.MAX_VALUE / 1_000_000L)
    } * 1_000_000L

    fun hasTimeLeft(): Boolean = now() - started < timeoutNanos

    private companion object {
        // Direct System.nanoTime calls in instrumented tests are redirected to the shadow clock.
        private val nativeClock = System::class.java.getMethod("nanoTime")
        fun now(): Long = nativeClock.invoke(null) as Long
    }
}

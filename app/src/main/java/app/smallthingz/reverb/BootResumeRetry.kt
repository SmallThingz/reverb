package app.smallthingz.reverb

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

internal enum class BootResumeFailure { TIMEOUT, MICROPHONE_PERMISSION, OVERLAY_PERMISSION, UNEXPECTED, AUDIO_INPUT, NO_WRITABLE_BUFFER }

/** One boot session. Timers and unlock callbacks enter through the same serial worker. */
internal class BootResumeRetry(
    private val elapsedMillis: () -> Long,
    private val enqueue: (() -> Unit) -> Unit,
    private val schedule: (delayMillis: Long, run: () -> Unit) -> Closeable,
    private val watchWindow: (changed: (screenTurnedOff: Boolean) -> Unit) -> Closeable,
    private val windowReady: () -> Boolean,
    private val allowed: () -> Boolean,
    private val durableIntentEnabled: () -> Boolean,
    private val launch: (deadline: Long, allowed: () -> Boolean, cancel: () -> Unit) -> Unit,
    private val report: (Exception) -> Unit,
    private val permissionFailure: () -> BootResumeFailure? = { null },
    private val attempting: (deadline: Long) -> Unit = {},
    private val ended: (BootResumeFailure?) -> Unit = {},
) : Closeable {
    // Read once per auto-start session; no callbacks or timers on disabled boots.
    private val plan = try {
        CapturePolicy.bootRetryPlan().also { check(it ushr 20 == 0x425) }
    } catch (missing: UnsatisfiedLinkError) {
        // Retire the automatic owner and preserve the manual reminder.
        throw IllegalStateException(missing)
    }
    private val closed = AtomicBoolean(false)
    @Volatile private var deadline = 0L
    private var windowWatch: Closeable? = null
    private var timer: Closeable? = null
    private var timerRevision = 0L
    private var launches = 0
    private var waitingForWindow = true

    fun start() {
        if (windowWatch != null) return
        try {
            if (retireIfNecessary()) return
            windowWatch = watchWindow { screenTurnedOff -> enqueue { windowChanged(screenTurnedOff) } }
            attempt()
        } catch (error: Exception) {
            end(BootResumeFailure.UNEXPECTED)
            report(error)
        }
    }

    private fun failure(): BootResumeFailure? = permissionFailure() ?:
        if (deadline.let { it != 0L && elapsedMillis() >= it }) BootResumeFailure.TIMEOUT else null

    private fun current(): Boolean = !closed.get() && allowed() && failure() == null

    private fun retireIfNecessary(): Boolean {
        if (closed.get()) return true
        if (!allowed()) {
            close()
            return true
        }
        val failure = failure() ?: return false
        end(failure)
        return true
    }

    // Rust supplies pairs of two-bit actions for [active, waiting]. Re-read
    // waiting after platform effects: a window callback may have reentered.
    private fun action(pair: Int) = (plan ushr (pair + if (waitingForWindow) 2 else 0)) and 3

    private fun windowChanged(screenTurnedOff: Boolean) {
        try {
            if (retireIfNecessary()) return
            when (action(if (screenTurnedOff || !windowReady()) 4 else 0)) {
                1 -> waitingForWindow = true
                2 -> attempt()
            }
        } catch (error: Exception) {
            end(BootResumeFailure.UNEXPECTED)
            report(error)
        }
    }

    private fun attempt() {
        retireTimer()
        try {
            if (retireIfNecessary()) return
            if (!durableIntentEnabled()) return close()
            waitingForWindow = !windowReady()
            val clock = action(if (deadline == 0L) 12 else 8)
            when (clock) {
                1 -> return
                2 -> deadline = CapturePolicy.bootDeadline(elapsedMillis())
            }
            val end = deadline
            if (retireIfNecessary()) return
            if (action(16) and 1 != 0) launch(end, { current() }, { close() })
            if (clock == 2 && current()) attempting(end)
            val revision = timerRevision
            timer = schedule(CapturePolicy.bootDelay(end, elapsedMillis(), launches)) {
                // Cancellation can race a timer whose callback has already reached the worker queue.
                if (timerRevision == revision) attempt()
            }
            if (action(16) and 2 != 0) launches++
        } catch (error: Exception) {
            end(BootResumeFailure.UNEXPECTED)
            report(error)
        }
    }

    override fun close() { end(null) }

    private fun end(failure: BootResumeFailure?) {
        if (!closed.compareAndSet(false, true)) return
        enqueue {
            retireTimer()
            try { windowWatch?.close() } catch (error: Exception) { report(error) }
            windowWatch = null
            ended(failure)
        }
    }

    private fun retireTimer() {
        timerRevision++
        timer?.close()
        timer = null
    }
}

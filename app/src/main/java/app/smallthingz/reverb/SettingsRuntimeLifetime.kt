package app.smallthingz.reverb

import java.util.concurrent.atomic.AtomicInteger

internal class SettingsRuntimeLifetime {
    private val inFlight = AtomicInteger(0)

    fun begin() {
        inFlight.incrementAndGet()
    }

    /** Returns true only when this completion released the last accepted runtime apply. */
    fun finish(): Boolean {
        while (true) {
            val current = inFlight.get()
            check(current > 0) { "Settings runtime lifetime underflow" }
            val next = current - 1
            if (inFlight.compareAndSet(current, next)) return next == 0
        }
    }

    fun isActive(): Boolean = inFlight.get() > 0
}

// Only the policy is cached. Never cache a service observation or a command generation.
private object CaptureLifetime {
    val table = CapturePolicy.lifetimeTable()
}

internal fun captureLifetimeAllows(
    decision: Int,
    intent: Boolean,
    blocked: Boolean,
    timeout: Boolean,
    persistenceFailed: Boolean,
    destroying: Boolean = false,
    foreground: Boolean = false,
    retryAvailable: Boolean = false,
): Boolean {
    var key = if (intent) 1 else 0
    if (blocked) key = key or 2
    if (timeout) key = key or 4
    if (persistenceFailed) key = key or 8
    if (destroying) key = key or 16
    if (foreground) key = key or 32
    if (retryAvailable) key = key or 64
    return CaptureLifetime.table[key].toInt() and decision != 0
}

internal const val KEEP_STICKY = 1
internal const val AUTO_START = 2
internal const val RETRY_FOREGROUND = 4

internal fun settingsRuntimeKeepaliveShouldBeSticky(
    listeningIntentEnabled: Boolean,
    foregroundStartBlocked: Boolean,
    foregroundServiceTimedOut: Boolean,
    persistenceFailureBlocked: Boolean,
): Boolean = captureLifetimeAllows(
    KEEP_STICKY, listeningIntentEnabled, foregroundStartBlocked, foregroundServiceTimedOut, persistenceFailureBlocked,
)

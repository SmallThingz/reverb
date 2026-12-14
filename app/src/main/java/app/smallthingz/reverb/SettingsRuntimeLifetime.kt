package app.smallthingz.reverb

import java.util.concurrent.atomic.AtomicInteger

internal const val SETTINGS_REFUSED = 0
internal const val SETTINGS_RETAIN = 1
internal const val SETTINGS_POST = 2

/**
 * Only admission and teardown share this monitor. The audio and rejection
 * workers may reach terminal before post() returns; neither waits for admission.
 */
internal class SettingsRuntimeLifetime {
    private val ledger = AtomicInteger()

    private fun step(event: Int): Int {
        while (true) {
            val current = ledger.get()
            val grant = CapturePolicy.settingsLifetime(current, event)
            check(grant >= 0) { "Settings runtime lifetime underflow" }
            if (ledger.compareAndSet(current, grant and -4)) return grant and 3
        }
    }

    fun begin(alreadyStarted: Boolean): Int = step(if (alreadyStarted) 2 else 1)

    fun cancelStart() { step(3) }
    fun finish(): Boolean = step(4) != 0
    @Synchronized fun closeAdmission() { step(5) }
    fun isActive(): Boolean = ledger.get() >= 8
}

/**
 * Writers hold listeningIntentLock. Publish block and retry budget together;
 * readers outside that lock only observe the block bit. The service owns the
 * word; only Rust's immutable policy is shared across instances.
 */
internal object CaptureLifetime {
    private val table = CapturePolicy.lifetimeTable().also {
        check(it.size == 168) { "Capture lifetime ABI: expected 168 bytes, got ${it.size}; rebuild Kotlin and Rust together" }
    }

    fun allows(key: Int, decision: Int) = table[key].toInt() and decision != 0

    const val BLOCKED = 4
    val initialPhase = 0
    fun retryAvailable(phase: Int) = phase and 3 == 1

    // ACTIVATE and ACCEPT_CONTROL straddle notification dismissal, which may
    // reenter. Stop runs only the latter; it must not clear a current block.
    fun activate(phase: Int) = table[128 + phase].toInt()
    fun resetForExplicitIntent(phase: Int) = table[136 + phase].toInt()
    fun startFailed(phase: Int, foregroundAtAttempt: Boolean) =
        table[(if (foregroundAtAttempt) 152 else 144) + phase].toInt()
    fun retryAccepted(phase: Int) = table[160 + phase].toInt()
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
    return CaptureLifetime.allows(key, decision)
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

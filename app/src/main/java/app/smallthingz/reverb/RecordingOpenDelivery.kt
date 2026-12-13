package app.smallthingz.reverb

/** Settle the failed row before deciding whether its original request can still navigate. */
internal inline fun finishInlinePlaybackFailure(
    retireFailedPlayer: () -> Boolean,
    navigationAllowed: () -> Boolean,
    openRecording: () -> Unit,
    reportUnavailable: () -> Unit,
) {
    val ownedFailedPlayer = retireFailedPlayer()
    if (ownedFailedPlayer && navigationAllowed()) {
        try {
            openRecording()
            return
        } catch (_: RuntimeException) {
            // Failure feedback must also survive a rejected Activity start.
        }
    }
    reportUnavailable()
}

/**
 * Verification can finish before a translucent Activity resumes or a share popup returns focus.
 * Hold that result for its foreground handoff, but never revive a retired request.
 * All methods and callbacks belong to the main thread.
 */
internal class RecordingOpenResultDelivery<T : Any>(
    private val navigationAllowed: () -> Boolean,
    private val deliver: (T?) -> Unit,
    private val reportUndeliveredFailure: () -> Unit,
    private val finish: () -> Unit,
    private val deliverFailure: ((Throwable?) -> Unit)? = null,
    private val reportUndeliveredFailureWithCause: ((Throwable?) -> Unit)? = null,
) {
    private enum class Event { VERIFIED, FAILED, FOREGROUND, RETIRE, SILENCE, ALLOWED }
    private var phase = 0
    private var result: T? = null
    private var failure: Throwable? = null

    fun complete(value: T?, failure: Throwable? = null) =
        advance(if (value == null) Event.FAILED else Event.VERIFIED, value, if (value == null) failure else null)

    fun foregroundChanged() = advance(Event.FOREGROUND)

    fun retire(reportUndeliveredFailure: Boolean = true) =
        advance(if (reportUndeliveredFailure) Event.RETIRE else Event.SILENCE)

    private fun advance(event: Event, value: T? = result, error: Throwable? = failure) {
        val next = LibraryRouter.route(0x4c530008, phase or (event.ordinal shl 8))
        phase = next and 255
        val effect = next ushr 8
        if (effect == 0) return
        if (effect == 1) {
            result = value
            failure = error
            if (navigationAllowed()) advance(Event.ALLOWED)
            return
        }
        result = null
        failure = null
        deliverTerminalResult(
            deliver = {
                when (effect) {
                    2 -> deliver(checkNotNull(value))
                    3 -> deliverVisibleTerminalOrFallback(
                        deliverVisible = {
                            if (deliverFailure != null) deliverFailure.invoke(error) else deliver(null)
                            true
                        },
                        fallback = { reportFailure(error) },
                    )
                    4 -> reportFailure(error)
                    5 -> Unit
                    else -> error("Unknown recording handoff")
                }
            },
            finish = finish,
        )
    }

    private fun reportFailure(error: Throwable?) {
        if (reportUndeliveredFailureWithCause != null) reportUndeliveredFailureWithCause.invoke(error)
        else reportUndeliveredFailure()
    }
}

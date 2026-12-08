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

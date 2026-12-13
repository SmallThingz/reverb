package app.smallthingz.reverb

// Frozen policy for the historical renderer and formatting tests.
internal fun shouldHandoffPendingDeletionsToBackground(
    hasPending: Boolean,
    committedInBackground: Boolean,
    foregroundCommitInFlight: Boolean,
): Boolean = hasPending && !committedInBackground && !foregroundCommitInFlight

package app.smallthingz.reverb

/** Released pose math for independent parity fixtures. */
internal fun incidentsPanelOpenProgress(
    settledProgress: Float,
    gestureActive: Boolean,
    gestureProgress: Float,
    commitCompleted: Boolean,
    surfaceVisible: Boolean,
    gestureStartOpenProgress: Float = 1f,
): Float = when {
    gestureActive -> gestureStartOpenProgress.coerceIn(0f, 1f) * predictiveBackOpenProgress(gestureProgress)
    commitCompleted && !surfaceVisible -> 0f
    else -> settledProgress.coerceIn(0f, 1f)
}

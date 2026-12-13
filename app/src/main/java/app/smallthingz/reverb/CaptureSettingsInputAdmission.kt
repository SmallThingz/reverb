package app.smallthingz.reverb

/** One-shot configuration retains its pause because resizing can change automatic handoff/fullness. */
internal fun captureSettingsMayResumeLoopingInput(
    retention: RetentionConfiguration,
    loopingEnabled: Boolean,
    oneShotEnabled: Boolean,
    frameBytes: Int,
    inputConfigurationChanged: Boolean,
    silenceGateChanged: Boolean,
    recordingLooping: Boolean,
    oneShotRetentionUnchanged: Boolean,
): Boolean = CapturePolicy.resumeLoop(
    retention.mode == RetentionMode.SIZE, retention.loopingSeconds, retention.loopingSizeBytes,
    retention.oneShotSeconds, retention.oneShotSizeBytes, frameBytes,
    loopingEnabled, oneShotEnabled, inputConfigurationChanged, silenceGateChanged,
    recordingLooping, oneShotRetentionUnchanged,
)

@JvmInline
internal value class CaptureSettingsPlan(private val flags: Int) {
    val invalidateSample: Boolean get() = flags and 1 != 0
    val restartLive: Boolean get() = flags and 2 != 0
    val holdInput: Boolean get() = flags and 4 != 0
}

internal fun captureSettingsPlan(
    previous: ReverbService.RecorderConfigurationSnapshot?,
    current: ReverbService.RecorderConfigurationSnapshot,
): CaptureSettingsPlan {
    val old = previous ?: current
    return CaptureSettingsPlan(CapturePolicy.settingsPlan(
        previous != null, old.sampleRate, old.sampleFormat.ordinal, old.sourceMode.ordinal,
        old.channelMode.ordinal, old.routeMode.ordinal,
        current.sampleRate, current.sampleFormat.ordinal, current.sourceMode.ordinal,
        current.channelMode.ordinal, current.routeMode.ordinal,
    ))
}

// A sample failure can reenter the service. Do not snapshot recorder state or
// durable authority before it, or elide the original live intent read.
internal inline fun CaptureSettingsPlan.applyInput(
    failSample: () -> Unit,
    listening: () -> Boolean,
    enabled: () -> Boolean,
): Boolean {
    if (invalidateSample) failSample()
    return listening() && enabled() && restartLive
}

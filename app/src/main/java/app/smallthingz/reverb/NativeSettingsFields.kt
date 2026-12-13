package app.smallthingz.reverb

/** A single options revision resolves the draft and populates all five native fields. */
internal class NativeSettingsAudioOptions(
    val routes: List<InputRouteMode>,
    val sources: List<AudioSourceMode> = AudioSourceMode.availableModes(),
    val rates: List<Int> = standardSampleRates(),
) {
    constructor(rate: Int, routes: List<InputRouteMode>, fallback: Int = 48_000,
        sources: List<AudioSourceMode> = AudioSourceMode.availableModes()) :
        this(routes, sources, CapturePolicy.settingsRates(rate, fallback).toList())

    /** Restore raw retention text verbatim. A saved route survives a temporarily missing device. */
    fun resolve(draft: SettingsUiDraft): SettingsUiDraft {
        val values = draft.snapshot
        return draft.copy(snapshot = values.copy(
            format = values.format ?: ExportFormat.WAV,
            codec = ExportCodec.PCM_16,
            route = values.route ?: InputRouteMode.AUTO,
            source = values.source?.takeIf { it in sources } ?: sources.first(),
            channelMode = values.channelMode ?: ChannelMode.entries.first(),
            sampleRate = rates.first(),
            silenceGate = encodeSilenceGate(decodeSilenceGate(values.silenceGate)),
        ))
    }
}

internal fun NativeSettingsAudioOptions.baseline(stored: NativeSettingsStoredConfiguration): SettingsDraftBaseline {
    val values = SettingsSnapshot(
        themeMode = stored.themeMode,
        retentionMode = stored.retention.mode,
        oneShotRetentionTime = stored.retention.oneShotSeconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        oneShotRetentionSizeBytes = stored.retention.oneShotSizeBytes,
        loopingRetentionTime = stored.retention.loopingSeconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt(),
        loopingRetentionSizeBytes = stored.retention.loopingSizeBytes,
        format = stored.format,
        codec = ExportCodec.PCM_16,
        sampleFormat = stored.sampleFormat,
        source = stored.source,
        channelMode = stored.channelMode,
        route = stored.route.takeIf { it in routes } ?: routes.first(),
        sampleRate = stored.sampleRate,
        exportDirectoryUri = stored.exportTreeUri?.toString(),
        flacCompression = stored.flacCompression,
        quickSaveEnabled = stored.quickSaveEnabled,
        quickSaveSeconds = stored.quickSaveSeconds,
        autoStartAfterRestart = stored.autoStartAfterRestart,
        silenceGate = encodeSilenceGate(stored.silence.config),
        silenceHistogram = stored.silenceHistogram,
    )
    // Resolution changes audio choices, not the four normalized retention strings.
    return SettingsDraftBaseline(resolve(SettingsUiDraft.normalized(values)), stored.silence.raw)
}

/** Use the mode mounted before the editor callbacks and the values observed after them. */
internal fun SettingsSnapshot.retentionReadout(mode: RetentionMode, oneShot: Boolean): String {
    if (sampleRate <= 0) return "0"
    val value = CapturePolicy.retentionReadout(mode == RetentionMode.TIME,
        if (oneShot) oneShotRetentionTime else loopingRetentionTime,
        if (oneShot) oneShotRetentionSizeBytes else loopingRetentionSizeBytes,
        sampleRate, channelMode?.channelCount ?: ChannelMode.MONO.channelCount, sampleFormat.bytesPerSample)
    return if (mode == RetentionMode.TIME) value.toString() else formatRetentionMinutesEstimate(value)
}

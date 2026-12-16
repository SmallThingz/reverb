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

    // A Settings rate revision is fully determined by its first positive choice.
    // Reuse its boxed options on edits that leave the device list and rate alone.
    fun forRate(requested: Int, observed: List<InputRouteMode>, fallback: Int = 48_000) =
        if (observed === routes && requested == rates.first()) this
        else NativeSettingsAudioOptions(requested, observed, fallback, sources)

    /** Keep raw retention text verbatim, including temporarily invalid edits. */
    fun resolve(draft: SettingsUiDraft) = draft.copy(snapshot = resolveAudio(draft.snapshot, false))

    internal fun resolveAudio(value: SettingsSnapshot, durable: Boolean): SettingsSnapshot {
        // Only stable choice codes cross JNI. The active device list remains an Android observation.
        val source = value.source
        val route = value.route
        val facts = (if (source != null && source in sources) source.sourceValue + 1 else 0) or
            (sources.first().sourceValue shl 4) or (((route?.storageCode?.toInt() ?: -1) + 1) shl 8) or
            (if (durable) 0x1000 or (routes.first().storageCode.toInt() shl 14) else 0) or
            (if (durable && route != null && route in routes) 0x2000 else 0) or
            ((value.format?.storageCode?.toInt() ?: 0) shl 16) or
            ((value.channelMode?.storageCode?.toInt() ?: 0) shl 20)
        val selected = LibraryRouter.route(0x53540011, facts)
        return value.copy(
            source = AudioSourceMode.fromStorageCode(selected and 15),
            route = checkNotNull(InputRouteMode.fromStorageCode(selected ushr 4 and 15)),
            format = checkNotNull(ExportFormat.fromStorageCode(selected ushr 8 and 15)),
            channelMode = checkNotNull(ChannelMode.fromStorageCode(selected ushr 12 and 15)),
            codec = checkNotNull(ExportCodec.fromStorageCode(selected ushr 16)),
            sampleRate = rates.first(),
            // Durable values have already been validated and encoded once below.
            silenceGate = if (durable) value.silenceGate else encodeSilenceGate(decodeSilenceGate(value.silenceGate)),
        )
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
        route = stored.route,
        sampleRate = stored.sampleRate,
        exportDirectoryUri = stored.exportTreeUri?.toString(),
        flacCompression = stored.flacCompression,
        quickSaveEnabled = stored.quickSaveEnabled,
        quickSaveSeconds = stored.quickSaveSeconds,
        autoStartAfterRestart = stored.autoStartAfterRestart,
        silenceGate = encodeSilenceGate(stored.silence.config),
        silenceHistogram = stored.silenceHistogram,
    )
    return SettingsDraftBaseline(SettingsUiDraft.normalized(resolveAudio(values, true)), stored.silence.raw)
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

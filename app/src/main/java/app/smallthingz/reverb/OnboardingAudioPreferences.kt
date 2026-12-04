package app.smallthingz.reverb

import android.content.Context

internal data class OnboardingAudioSelection(
    val outputCompressionEnabled: Boolean,
    val skipSilenceEnabled: Boolean,
    val flacCompression: Int? = null,
    val silenceConfig: SilenceGateConfig? = null,
    val silenceHistogram: String? = null,
    /** Exact measurement used to derive this draft's automatic fit. */
    val fittedHistogram: String? = null,
)

internal data class OnboardingAudioCommit(
    val outputFormat: ExportFormat,
    val silenceConfig: SilenceGateConfig,
    val flacCompression: Int = DEFAULT_FLAC_COMPRESSION,
    val silenceHistogram: String? = null,
)

/** Older drafts may contain hidden editor choices; only the two released switches survive. */
internal fun restoreOnboardingAudioSelection(
    configured: OnboardingAudioSelection,
    restored: OnboardingAudioSelection,
): OnboardingAudioSelection = configured.copy(
    outputCompressionEnabled = restored.outputCompressionEnabled,
    skipSilenceEnabled = restored.skipSilenceEnabled,
)

internal data class OnboardingSilenceConfiguration(
    val config: SilenceGateConfig,
    val valid: Boolean,
)

/** Invalid optional curves stay visible as an error; only explicit Finish may repair them. */
internal fun decodeOnboardingSilence(rawPreferences: Map<String, *>): OnboardingSilenceConfiguration {
    if (!rawPreferences.containsKey(PrefKey.SILENCE_GATE.name)) {
        return OnboardingSilenceConfiguration(SilenceGateConfig(), valid = true)
    }
    val encoded = rawPreferences[PrefKey.SILENCE_GATE.name] as? String
    val config = if (encoded == null) null else try {
        decodeSilenceGate(encoded)
    } catch (_: IllegalArgumentException) {
        null
    }
    return OnboardingSilenceConfiguration(config ?: SilenceGateConfig(), valid = config != null)
}

/** Untouched fields follow fresh durable state; Finish owns only the edited fields. */
internal fun resolveOnboardingAudioSelection(
    original: OnboardingAudioSelection,
    selected: OnboardingAudioSelection,
    currentFormat: ExportFormat,
    currentSilence: SilenceGateConfig,
    sampleFormat: PcmSampleFormat,
    currentCompression: Int = DEFAULT_FLAC_COMPRESSION,
    currentHistogram: String? = null,
    currentInput: SilenceCalibrationInput? = null,
): OnboardingAudioCommit? {
    val format = if (selected.outputCompressionEnabled == original.outputCompressionEnabled) {
        currentFormat
    } else if (selected.outputCompressionEnabled) {
        ExportFormat.FLAC
    } else {
        ExportFormat.WAV
    }
    if (format == ExportFormat.FLAC && sampleFormat != PcmSampleFormat.PCM_16) return null
    val silenceEnabled = if (selected.skipSilenceEnabled == original.skipSilenceEnabled) {
        currentSilence.enabled
    } else {
        selected.skipSilenceEnabled
    }
    val compression = selected.flacCompression?.takeIf { it != original.flacCompression }
        ?: currentCompression
    if (!validFlacCompression(compression)) return null

    val selectedCurve = selected.silenceConfig
    val curveChanged = selectedCurve != null && selectedCurve.points != original.silenceConfig?.points
    if (curveChanged && original.silenceConfig != null &&
        currentSilence.points != original.silenceConfig.points && currentSilence.points != selectedCurve?.points
    ) return null
    val editedFit = selectedCurve?.clearanceDb?.takeIf { it != original.silenceConfig?.clearanceDb }
    if (editedFit != null) {
        if (editedFit !in SILENCE_MIN_CLEARANCE_DB..SILENCE_MAX_CLEARANCE_DB) return null
        val originalFit = original.silenceConfig?.clearanceDb
        if (originalFit != null && currentSilence.clearanceDb != originalFit &&
            currentSilence.clearanceDb != editedFit) return null
    }
    val curve = currentSilence.copy(points = if (curveChanged) checkNotNull(selectedCurve).points else currentSilence.points,
        clearanceDb = editedFit ?: currentSilence.clearanceDb)
    val histogramChanged = selected.silenceHistogram != original.silenceHistogram
    val histogram = if (histogramChanged) selected.silenceHistogram else currentHistogram
    val measured = decodeSilenceCalibrationHistogram(histogram)
    if (selected.fittedHistogram != null) {
        if (selected.fittedHistogram != histogram || selected.fittedHistogram != selected.silenceHistogram) return null
        if (measured == null || currentInput != null && measured.input != currentInput) return null
        if (histogramChanged && currentHistogram != original.silenceHistogram && currentHistogram != histogram) return null
        if (selectedCurve == null || curve.points != selectedCurve.points || curve.clearanceDb != selectedCurve.clearanceDb) return null
    }
    if (histogramChanged && histogram != null && measured == null) return null
    if (histogramChanged && measured != null && currentInput != null && measured.input != currentInput) return null
    // A dormant manually edited curve does not claim a calibration measurement.
    if (silenceEnabled && curveChanged && currentInput != null &&
        decodeSilenceCalibrationHistogram(selected.silenceHistogram)?.input != currentInput
    ) return null
    return OnboardingAudioCommit(format, curve.copy(enabled = silenceEnabled), compression, histogram)
}

internal data class OnboardingConfiguration(
    val buffers: ConfiguredBufferAvailability,
    val audio: OnboardingAudioSelection,
    val compressionAvailable: Boolean,
    val silenceValid: Boolean,
    val input: SilenceCalibrationInput? = null,
)

internal fun getOnboardingConfiguration(context: Context): OnboardingConfiguration =
    withRetentionPersistenceLock {
        val silence = SilenceGatePreferences.readForOnboarding(context)
        val preferences = getRecorderPreferences(context)
        val input = readSilenceCalibrationInput(context)
        val audio = OnboardingAudioSelection(
            outputCompressionEnabled = getConfiguredOutputFormat(context) == ExportFormat.FLAC,
            skipSilenceEnabled = silence.config.enabled,
            flacCompression = getConfiguredFlacCompression(context),
            silenceConfig = silence.config,
            silenceHistogram = preferences.safeString(PrefKey.SILENCE_CALIBRATION_HISTOGRAM),
        )
        val compressionAvailable = input.sampleFormat == PcmSampleFormat.PCM_16
        OnboardingConfiguration(
            buffers = getConfiguredBufferAvailability(context),
            audio = audio,
            compressionAvailable = compressionAvailable,
            silenceValid = silence.valid,
            input = input,
        )
    }

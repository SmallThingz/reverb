package app.smallthingz.reverb

import android.content.Context

internal data class OnboardingAudioSelection(
    val outputCompressionEnabled: Boolean,
    val skipSilenceEnabled: Boolean,
    val flacCompression: Int? = null,
    val silenceConfig: SilenceGateConfig? = null,
    val silenceHistogram: String? = null,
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
    val curve = selected.silenceConfig
    val originalPoints = original.silenceConfig?.points
    val measured = decodeSilenceCalibrationHistogram(selected.silenceHistogram)
    fun bit(set: Boolean, mask: Int) = if (set) mask else 0
    val facts = bit(selected.outputCompressionEnabled != original.outputCompressionEnabled, 1) or
        bit(selected.skipSilenceEnabled != original.skipSilenceEnabled, 2) or
        bit(selected.flacCompression != null && selected.flacCompression != original.flacCompression, 4) or
        bit(curve != null && curve.points != originalPoints, 8) or
        bit(selected.silenceHistogram != original.silenceHistogram, 16) or
        bit(selected.outputCompressionEnabled, 32) or bit(currentFormat == ExportFormat.FLAC, 64) or
        bit(selected.skipSilenceEnabled, 128) or bit(currentSilence.enabled, 256) or
        bit(selected.flacCompression?.let(::validFlacCompression) == true, 512) or
        bit(validFlacCompression(currentCompression), 1024) or bit(originalPoints != null, 2048) or
        bit(currentSilence.points == originalPoints, 4096) or bit(currentSilence.points == curve?.points, 8192) or
        bit(sampleFormat == PcmSampleFormat.PCM_16, 16384) or bit(selected.silenceHistogram != null, 32768) or
        bit(measured != null, 65536) or bit(currentInput != null, 131072) or bit(measured?.input == currentInput, 262144)
    val merge = LibraryRouter.route(0x4f420000, facts)
    if (merge < 0) return null
    return OnboardingAudioCommit(
        if (merge and 32 != 0) ExportFormat.FLAC else ExportFormat.WAV,
        (if (merge and 8 != 0) checkNotNull(curve) else currentSilence).copy(enabled = merge and 64 != 0),
        if (merge and 4 != 0) checkNotNull(selected.flacCompression) else currentCompression,
        if (merge and 16 != 0) selected.silenceHistogram else currentHistogram,
    )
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

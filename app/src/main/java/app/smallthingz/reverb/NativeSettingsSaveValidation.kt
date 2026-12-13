package app.smallthingz.reverb

internal data class NativeSettingsRetentionErrors(
    val oneShotTime: Int? = null,
    val oneShotSize: Int? = null,
    val loopingTime: Int? = null,
    val loopingSize: Int? = null,
)
internal data class NativeSettingsSaveValidation(
    val draft: SettingsUiDraft? = null,
    val errors: NativeSettingsRetentionErrors = NativeSettingsRetentionErrors(),
    val feedback: Int? = null,
)

/** Localize the shared form decision. Only the host may query actual codec support. */
internal fun validateNativeSettingsSave(
    previous: SettingsSnapshot,
    draft: SettingsUiDraft,
    codecSupported: (ExportFormat, ExportCodec, Int, ChannelMode) -> Boolean = ::isCodecSupported,
): NativeSettingsSaveValidation {
    val value = draft.snapshot
    val format = requireNotNull(value.format)
    val channel = requireNotNull(value.channelMode)
    val size = value.retentionMode == RetentionMode.SIZE
    val first = if (size) value.oneShotRetentionTime else parseRetentionTimeSeconds(draft.oneShotTimeText) ?: -1
    val loop = if (size) value.loopingRetentionTime else parseRetentionTimeSeconds(draft.loopingTimeText) ?: -1
    fun invalid(raw: String) = size && (parseRetentionSizeMib(raw) ?: -1.0) < 0
    val flags = (if (size) 1 else 0) or
        (if (format == ExportFormat.FLAC && previous.format != format) 2 else 0) or
        (if (value.sampleFormat == PcmSampleFormat.PCM_16) 4 else 0) or
        (if (invalid(draft.oneShotSizeText)) 8 else 0) or (if (invalid(draft.loopingSizeText)) 16 else 0)
    val result = LibraryRouter.retentionForm(flags, value.sampleRate,
        channel.channelCount * value.sampleFormat.bytesPerSample, first, loop,
        value.oneShotRetentionSizeBytes, value.loopingRetentionSizeBytes)
    if (result and 16 != 0 && !codecSupported(format, ExportCodec.PCM_16, value.sampleRate, channel))
        return NativeSettingsSaveValidation()
    val timeError = R.string.retention_time_invalid
    val sizeError = R.string.custom_memory_size_invalid
    val required = R.string.buffer_required
    val errors = when (result and 15) {
        1 -> return NativeSettingsSaveValidation(feedback = R.string.flac_pcm_required)
        2 -> NativeSettingsRetentionErrors(oneShotTime = timeError)
        3 -> NativeSettingsRetentionErrors(loopingTime = timeError)
        4 -> NativeSettingsRetentionErrors(oneShotSize = sizeError)
        5 -> NativeSettingsRetentionErrors(loopingSize = sizeError)
        6 -> NativeSettingsRetentionErrors(oneShotTime = required, loopingTime = required)
        7 -> NativeSettingsRetentionErrors(oneShotSize = required, loopingSize = required)
        8 -> return NativeSettingsSaveValidation(draft = draft.copy(snapshot = value.copy(
            oneShotRetentionTime = first, loopingRetentionTime = loop)))
        else -> return NativeSettingsSaveValidation()
    }
    return NativeSettingsSaveValidation(errors = errors)
}

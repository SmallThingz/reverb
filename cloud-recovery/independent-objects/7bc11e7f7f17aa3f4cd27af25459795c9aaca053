package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SettingsSavePolicy

internal data class NativeSettingsRetentionErrors(
    val oneShotTime:Int?=null,
    val oneShotSize:Int?=null,
    val loopingTime:Int?=null,
    val loopingSize:Int?=null,
)
internal data class NativeSettingsSaveValidation(
    val draft:SettingsUiDraft?=null,
    val errors:NativeSettingsRetentionErrors=NativeSettingsRetentionErrors(),
    val feedback:Int?=null,
)

/** Released SettingsScreen780–875 in its original early-return order. No new validation policy. */
internal fun validateNativeSettingsSave(
    previous:SettingsSnapshot,
    draft:SettingsUiDraft,
    codecSupported:(ExportFormat,ExportCodec,Int,ChannelMode)->Boolean=::isCodecSupported,
):NativeSettingsSaveValidation {
    val value=draft.snapshot
    val format=requireNotNull(value.format)
    val channelMode=requireNotNull(value.channelMode)
    val sizeMode = value.retentionMode == RetentionMode.SIZE
    val input = object : SettingsSavePolicy.Input {
        override fun seconds(looping: Boolean): Int = if (sizeMode) {
            if (looping) value.loopingRetentionTime else value.oneShotRetentionTime
        } else {
            parseRetentionTimeSeconds(if (looping) draft.loopingTimeText else draft.oneShotTimeText) ?: -1
        }
        override fun visibleMib(looping: Boolean): Double =
            parseRetentionSizeMib(if (looping) draft.loopingSizeText else draft.oneShotSizeText) ?: Double.NaN
        override fun codecSupported(): Boolean =
            codecSupported(format, ExportCodec.PCM_16, value.sampleRate, channelMode)
    }
    val result = SettingsSavePolicy.validate(input, format != previous.format && format == ExportFormat.FLAC,
        value.sampleFormat == PcmSampleFormat.PCM_16, sizeMode, value.sampleRate,
        channelMode.channelCount.toLong() * value.sampleFormat.bytesPerSample,
        value.oneShotRetentionSizeBytes, value.loopingRetentionSizeBytes)
    val errors = when (result) {
        SettingsSavePolicy.SILENT -> return NativeSettingsSaveValidation()
        SettingsSavePolicy.FLAC_PCM -> return NativeSettingsSaveValidation(feedback = R.string.flac_pcm_required)
        SettingsSavePolicy.FIRST_TIME -> NativeSettingsRetentionErrors(oneShotTime = R.string.retention_time_invalid)
        SettingsSavePolicy.LOOP_TIME -> NativeSettingsRetentionErrors(loopingTime = R.string.retention_time_invalid)
        SettingsSavePolicy.FIRST_SIZE -> NativeSettingsRetentionErrors(oneShotSize = R.string.custom_memory_size_invalid)
        SettingsSavePolicy.LOOP_SIZE -> NativeSettingsRetentionErrors(loopingSize = R.string.custom_memory_size_invalid)
        SettingsSavePolicy.BOTH_TIME -> NativeSettingsRetentionErrors(
            oneShotTime = R.string.buffer_required, loopingTime = R.string.buffer_required)
        SettingsSavePolicy.BOTH_SIZE -> NativeSettingsRetentionErrors(
            oneShotSize = R.string.buffer_required, loopingSize = R.string.buffer_required)
        else -> {
            check(result >= 0)
            return NativeSettingsSaveValidation(draft = draft.copy(snapshot = value.copy(
                oneShotRetentionTime = (result ushr 32).toInt(), loopingRetentionTime = result.toInt())))
        }
    }
    return NativeSettingsSaveValidation(errors = errors)
}

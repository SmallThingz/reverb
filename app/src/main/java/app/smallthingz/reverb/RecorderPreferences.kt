@file:JvmName("RecorderPreferences")

package app.smallthingz.reverb

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import androidx.annotation.StringRes
import androidx.core.content.edit
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private object SupportedRates {
    val rates = Collections.unmodifiableList(CapturePolicy.standardRates().toList())
}

private val inputConfigCache = ConcurrentHashMap<InputConfigKey, Boolean>()

private data class InputConfigKey(
    val sampleRate: Int,
    val sourceMode: AudioSourceMode,
    val routeMode: InputRouteMode,
    val channelMode: ChannelMode,
    val sampleFormat: PcmSampleFormat,
)

internal val Enum<*>.legacyPrefValue: String get() = name.lowercase()

private inline fun <T> List<T>.entryByStorageCode(value: Int, code: (T) -> Byte): T? {
    for (index in indices) {
        val entry = this[index]
        if (code(entry).toInt() == value) return entry
    }
    return null
}

private fun <T : Enum<T>> Iterable<T>.entryByLegacyValue(value: String?, default: T): T =
    firstOrNull { it.legacyPrefValue == value } ?: default

enum class RetentionMode(val storageCode: Byte) {
    SIZE(0),
    TIME(1),
    ;

    companion object {
        fun fromStorageOrNull(value: Int): RetentionMode? =
            entries.entryByStorageCode(value, RetentionMode::storageCode)
    }
}

enum class ExportFormat(
    @param:StringRes @field:StringRes val labelRes: Int,
    val storageCode: Byte,
) {
    WAV(R.string.format_wav, 1),
    FLAC(R.string.format_flac, 2),
    ;

    val extension: String get() = when (this) { WAV -> "wav"; FLAC -> "flac" }
    val outputMimeType: String get() = when (this) { WAV -> "audio/wav"; FLAC -> "audio/flac" }

    companion object {
        fun fromStorageCode(value: Int): ExportFormat? =
            entries.entryByStorageCode(value, ExportFormat::storageCode)

        fun fromLegacyPrefValue(value: String?): ExportFormat = entries.entryByLegacyValue(value, WAV)
    }
}

enum class ExportCodec(val storageCode: Byte) {
    PCM_16(1),
    ;

    companion object {
        fun fromStorageCode(value: Int): ExportCodec? =
            entries.entryByStorageCode(value, ExportCodec::storageCode)

        fun fromLegacyPrefValue(value: String?): ExportCodec = entries.entryByLegacyValue(value, PCM_16)
    }
}

enum class PcmSampleFormat(
    @param:StringRes @field:StringRes val labelRes: Int,
    val bitsPerSample: Int,
    val bytesPerSample: Int,
    val audioEncoding: Int,
    val storageCode: Byte,
) {
    PCM_8(R.string.sample_format_pcm_8, 8, 1, AudioFormat.ENCODING_PCM_8BIT, 1),
    PCM_16(R.string.sample_format_pcm_16, 16, 2, AudioFormat.ENCODING_PCM_16BIT, 2),
    PCM_FLOAT(R.string.sample_format_float_32, 32, 4, AudioFormat.ENCODING_PCM_FLOAT, 3),
    ;

    companion object {
        fun fromStorageCode(value: Int): PcmSampleFormat? =
            entries.entryByStorageCode(value, PcmSampleFormat::storageCode)

        fun fromLegacyPrefValue(value: String?): PcmSampleFormat = entries.entryByLegacyValue(value, PCM_16)
    }
}

@SuppressLint("InlinedApi")
enum class AudioSourceMode(
    val storageCode: Byte,
    @param:StringRes @field:StringRes val labelRes: Int,
) {
    VOICE_RECOGNITION(MediaRecorder.AudioSource.VOICE_RECOGNITION.toByte(), R.string.audio_source_voice_recognition),
    VOICE_COMMUNICATION(MediaRecorder.AudioSource.VOICE_COMMUNICATION.toByte(), R.string.audio_source_voice_communication),
    VOICE_PERFORMANCE(MediaRecorder.AudioSource.VOICE_PERFORMANCE.toByte(), R.string.audio_source_voice_performance),
    CAMCORDER(MediaRecorder.AudioSource.CAMCORDER.toByte(), R.string.audio_source_camcorder),
    DEFAULT(MediaRecorder.AudioSource.DEFAULT.toByte(), R.string.audio_source_default),
    MIC(MediaRecorder.AudioSource.MIC.toByte(), R.string.audio_source_mic),
    UNPROCESSED(MediaRecorder.AudioSource.UNPROCESSED.toByte(), R.string.audio_source_unprocessed),
    VOICE_CALL(MediaRecorder.AudioSource.VOICE_CALL.toByte(), R.string.audio_source_voice_call),
    VOICE_UPLINK(MediaRecorder.AudioSource.VOICE_UPLINK.toByte(), R.string.audio_source_voice_uplink),
    VOICE_DOWNLINK(MediaRecorder.AudioSource.VOICE_DOWNLINK.toByte(), R.string.audio_source_voice_downlink),
    REMOTE_SUBMIX(MediaRecorder.AudioSource.REMOTE_SUBMIX.toByte(), R.string.audio_source_remote_submix),
    ;

    val sourceValue: Int get() = storageCode.toInt()

    companion object {
        private val preferredOrder = listOf(
            VOICE_RECOGNITION,
            VOICE_COMMUNICATION,
            VOICE_PERFORMANCE,
            CAMCORDER,
            DEFAULT,
            MIC,
            UNPROCESSED,
            VOICE_CALL,
            VOICE_UPLINK,
            VOICE_DOWNLINK,
            REMOTE_SUBMIX,
        )
        fun defaultMode(): AudioSourceMode = preferredOrder.first()

        fun fromStorageCode(value: Int): AudioSourceMode =
            entries.entryByStorageCode(value, AudioSourceMode::storageCode) ?: defaultMode()

        private val eligibleModes = Collections.unmodifiableList(preferredOrder.filter { mode ->
            !mode.requiresPrivilegedCapturePermission &&
                (mode != VOICE_PERFORMANCE || Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        })

        fun availableModes(): List<AudioSourceMode> = eligibleModes
    }

    private val requiresPrivilegedCapturePermission: Boolean
        get() = this == VOICE_CALL || this == VOICE_UPLINK || this == VOICE_DOWNLINK || this == REMOTE_SUBMIX
}

enum class InputRouteMode(
    @param:StringRes @field:StringRes val labelRes: Int,
    val storageCode: Byte,
) {
    AUTO(R.string.input_route_auto, 0),
    BUILTIN_MIC(R.string.input_route_builtin_mic, 1),
    ;

    companion object {
        fun fromStorageCode(value: Int): InputRouteMode? =
            entries.entryByStorageCode(value, InputRouteMode::storageCode)

        fun fromLegacyPrefValue(value: String?): InputRouteMode = entries.entryByLegacyValue(value, AUTO)
    }
}

enum class ChannelMode(
    @param:StringRes @field:StringRes val labelRes: Int,
    val channelCount: Int,
    val inputChannelMask: Int,
    val storageCode: Byte,
) {
    MONO(R.string.channel_mode_mono, 1, AudioFormat.CHANNEL_IN_MONO, 1),
    STEREO(R.string.channel_mode_stereo, 2, AudioFormat.CHANNEL_IN_STEREO, 2),
    ;

    companion object {
        fun fromStorageCode(value: Int): ChannelMode? =
            entries.entryByStorageCode(value, ChannelMode::storageCode)

        fun fromLegacyPrefValue(value: String?): ChannelMode = entries.entryByLegacyValue(value, MONO)
    }
}

enum class AppThemeMode(
    val storageCode: Byte,
) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2),
    ;

    companion object {
        fun fromStorageCode(value: Int): AppThemeMode? =
            entries.entryByStorageCode(value, AppThemeMode::storageCode)

        fun fromLegacyPrefValue(value: String?): AppThemeMode = entries.entryByLegacyValue(value, SYSTEM)
    }
}

internal inline fun <T> readByteBackedPreference(
    prefs: SharedPreferences,
    key: PrefKey,
    default: T,
    crossinline fromStorageCode: (Int) -> T?,
    crossinline fromLegacyPrefValue: (String?) -> T,
): T {
    val encoded = prefs.safeInt(key, Int.MIN_VALUE)
    if (encoded != Int.MIN_VALUE) return fromStorageCode(encoded) ?: default

    val legacy = prefs.safeString(key) ?: return default
    // A read may race a durable Settings save. Never write a sampled legacy value back:
    // it could overwrite the newer commit. Explicit saves persist canonical byte codes.
    return fromLegacyPrefValue(legacy)
}

fun getRecorderPreferences(context: Context): SharedPreferences =
    context.getSharedPreferences(context.packageName, Context.MODE_PRIVATE)

private fun rememberedRangeExportKeys(
    bufferSlot: ReverbService.BufferSlot,
): Pair<PrefKey, PrefKey> = when (bufferSlot) {
    ReverbService.BufferSlot.ONE_SHOT ->
        PrefKey.RANGE_EXPORT_ONE_SHOT_SELECTION_MILLIS to PrefKey.RANGE_EXPORT_ONE_SHOT_END_OFFSET_MILLIS
    ReverbService.BufferSlot.LOOPING ->
        PrefKey.RANGE_EXPORT_LOOPING_SELECTION_MILLIS to PrefKey.RANGE_EXPORT_LOOPING_END_OFFSET_MILLIS
}

internal fun getRememberedRangeExport(
    context: Context,
    bufferSlot: ReverbService.BufferSlot,
): RememberedRangeExport? {
    val (selectionKey, offsetKey) = rememberedRangeExportKeys(bufferSlot)
    val prefs = getRecorderPreferences(context)
    val selectionMillis = prefs.safeLong(selectionKey, -1L)
    val endOffsetMillis = prefs.safeLong(offsetKey, -1L)
    if (selectionMillis <= 0L || endOffsetMillis < 0L) return null
    return RememberedRangeExport(selectionMillis, endOffsetMillis)
}

internal fun rememberSuccessfulRangeExport(
    context: Context,
    bufferSlot: ReverbService.BufferSlot,
    availableSeconds: Double,
    startSeconds: Float,
    endSeconds: Float,
    actualSelectionMillis: Long? = null,
) {
    val remembered = rememberedRangeExportFromSavedRange(
        availableSeconds = availableSeconds,
        startSeconds = startSeconds,
        endSeconds = endSeconds,
        actualSelectionMillis = actualSelectionMillis,
    ) ?: return
    val (selectionKey, offsetKey) = rememberedRangeExportKeys(bufferSlot)
    // This is UI convenience state, not audio durability state. SaveResultReceiver runs on
    // the main thread, so commit() would put a synchronous filesystem write on export success.
    getRecorderPreferences(context).edit {
        putLong(selectionKey, remembered.selectionLengthMillis)
        putLong(offsetKey, remembered.endOffsetMillis)
    }
}

internal data class DurableCaptureIntentPreferences(
    val enabled: Boolean,
    val bufferSlot: ReverbService.BufferSlot?,
)

internal fun decodeDurableCaptureIntentPreferences(
    rawPreferences: Map<String, *>,
): DurableCaptureIntentPreferences {
    val enabled = when (val raw = rawPreferences[PrefKey.AUDIO_MEMORY_ENABLED.name]) {
        null -> {
            check(!rawPreferences.containsKey(PrefKey.AUDIO_MEMORY_ENABLED.name)) {
                "Null durable capture intent"
            }
            false
        }
        is Boolean -> raw
        else -> throw IllegalStateException(
            "Unreadable durable preference ${PrefKey.AUDIO_MEMORY_ENABLED.name}: ${raw::class.java.simpleName}",
        )
    }
    val bufferSlot = when (val raw = rawPreferences[PrefKey.CAPTURE_BUFFER_SLOT.name]) {
        null -> {
            check(!rawPreferences.containsKey(PrefKey.CAPTURE_BUFFER_SLOT.name)) {
                "Null durable capture buffer slot"
            }
            null
        }
        is Int -> ReverbService.BufferSlot.fromStorageCode(raw)
            ?: throw IllegalStateException("Unknown durable capture buffer slot code: $raw")
        is String -> ReverbService.BufferSlot.fromLegacyName(raw)
            ?: throw IllegalStateException("Unknown legacy durable capture buffer slot: $raw")
        else -> throw IllegalStateException(
            "Unreadable durable preference ${PrefKey.CAPTURE_BUFFER_SLOT.name}: ${raw::class.java.simpleName}",
        )
    }
    return DurableCaptureIntentPreferences(enabled = enabled, bufferSlot = bufferSlot)
}

// SharedPreferences publishes its process map before commit/rollback finishes. Readers must
// share the recorder transaction monitor to avoid consuming that temporary authority.
internal val captureIntentPreferenceLock = Any()

internal fun readDurableCaptureIntentPreferences(
    prefs: SharedPreferences,
): DurableCaptureIntentPreferences = synchronized(captureIntentPreferenceLock) {
    decodeDurableCaptureIntentPreferences(prefs.all)
}

internal fun readCaptureBufferSlotPreference(prefs: SharedPreferences): ReverbService.BufferSlot? {
    val encoded = prefs.safeInt(PrefKey.CAPTURE_BUFFER_SLOT, Int.MIN_VALUE)
    if (encoded != Int.MIN_VALUE) {
        return ReverbService.BufferSlot.fromStorageCode(encoded)
    }
    val legacy = prefs.safeString(PrefKey.CAPTURE_BUFFER_SLOT) ?: return null
    return ReverbService.BufferSlot.fromLegacyName(legacy)
}

fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}

fun getConfiguredThemeMode(context: Context): AppThemeMode = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.THEME_MODE,
    default = AppThemeMode.SYSTEM,
    fromStorageCode = AppThemeMode::fromStorageCode,
    fromLegacyPrefValue = AppThemeMode::fromLegacyPrefValue,
)

internal data class ConfiguredBufferAvailability(
    val oneShotEnabled: Boolean,
    val loopingEnabled: Boolean,
)

internal fun RetentionConfiguration.withEnabledBuffers(
    defaults: RetentionConfiguration, oneShot: Boolean, looping: Boolean, frame: Int,
): RetentionConfiguration {
    fun selected(enabled: Boolean, value: Long, fallback: Long) =
        CapturePolicy.enabledValue(mode == RetentionMode.SIZE, frame, enabled, value, fallback)
    return when (mode) {
        RetentionMode.TIME -> copy(oneShotSeconds = selected(oneShot, oneShotSeconds, defaults.oneShotSeconds),
            loopingSeconds = selected(looping, loopingSeconds, defaults.loopingSeconds))
        RetentionMode.SIZE -> copy(oneShotSizeBytes = selected(oneShot, oneShotSizeBytes, defaults.oneShotSizeBytes),
            loopingSizeBytes = selected(looping, loopingSizeBytes, defaults.loopingSizeBytes))
    }
}

internal fun configuredBufferAvailability(
    retention: RetentionConfiguration?,
    channelMode: ChannelMode,
    sampleFormat: PcmSampleFormat,
): ConfiguredBufferAvailability {
    if (retention == null) return ConfiguredBufferAvailability(false, false)
    val mask = CapturePolicy.availableBuffers(retention.mode == RetentionMode.SIZE,
        retention.loopingSeconds, retention.loopingSizeBytes, retention.oneShotSeconds, retention.oneShotSizeBytes,
        channelMode.channelCount * sampleFormat.bytesPerSample)
    return ConfiguredBufferAvailability(oneShotEnabled = mask and 1 != 0, loopingEnabled = mask and 2 != 0)
}

internal fun getConfiguredBufferAvailability(context: Context): ConfiguredBufferAvailability =
    configuredBufferAvailability(
        retention = retentionConfigurationForOperationalRead(context),
        channelMode = getConfiguredChannelMode(context),
        sampleFormat = getConfiguredPcmSampleFormat(context),
    )

fun isOnboardingPending(context: Context): Boolean =
    !getRecorderPreferences(context).safeBoolean(PrefKey.ONBOARDING_SHOWN, false)

private val ONBOARDING_TRANSACTION_PREFERENCE_KEYS = listOf(
    PrefKey.ONBOARDING_SHOWN,
    PrefKey.OUTPUT_FORMAT,
    PrefKey.FLAC_COMPRESSION_LEVEL,
    PrefKey.SILENCE_GATE,
    PrefKey.SILENCE_CALIBRATION_HISTOGRAM,
    PrefKey.RETENTION_MODE,
    PrefKey.ONE_SHOT_RETENTION_SECONDS,
    PrefKey.ONE_SHOT_AUDIO_MEMORY_SIZE,
    PrefKey.RETENTION_SECONDS,
    PrefKey.AUDIO_MEMORY_SIZE,
    PrefKey.RETENTION_CONFIG_DIGEST,
)

internal fun onboardingPreferenceRollbackSnapshot(
    rawPreferences: Map<String, *>,
): Map<PrefKey, DurablePreferenceValueSnapshot> =
    ONBOARDING_TRANSACTION_PREFERENCE_KEYS.associateWith { key ->
        durablePreferenceValueSnapshot(rawPreferences, key)
    }

/** Both transactions write the same retention fields on their original editor. */
internal fun SharedPreferences.Editor.putRetention(value: RetentionConfiguration): SharedPreferences.Editor =
    putInt(PrefKey.RETENTION_MODE, value.mode.storageCode.toInt())
        .putLong(PrefKey.ONE_SHOT_RETENTION_SECONDS, value.oneShotSeconds)
        .putLong(PrefKey.ONE_SHOT_AUDIO_MEMORY_SIZE, value.oneShotSizeBytes)
        .putLong(PrefKey.RETENTION_SECONDS, value.loopingSeconds)
        .putLong(PrefKey.AUDIO_MEMORY_SIZE, value.loopingSizeBytes)
        .putString(PrefKey.RETENTION_CONFIG_DIGEST, retentionConfigurationDigest(value))

@SuppressLint("UseKtx") // commit() Boolean is required by the retention transaction.
internal fun finishOnboarding(
    context: Context,
    oneShotEnabled: Boolean,
    loopingEnabled: Boolean,
    originalAudio: OnboardingAudioSelection,
    selectedAudio: OnboardingAudioSelection,
): Boolean {
    if (!oneShotEnabled && !loopingEnabled) return false
    return withRetentionPersistenceLock {
        if (!retentionMutationIsSafe(context)) return@withRetentionPersistenceLock false
        val current = retentionConfigurationForRead(context)
        val defaults = defaultRetentionConfiguration()
        val configuredChannelMode = getConfiguredChannelMode(context)
        val configuredSampleFormat = getConfiguredPcmSampleFormat(context)
        val updated = current.withEnabledBuffers(defaults, oneShotEnabled, loopingEnabled,
            configuredChannelMode.channelCount * configuredSampleFormat.bytesPerSample)
        SilenceGatePreferences.withOnboardingTransaction(context) { currentSilence ->
            val audio = resolveOnboardingAudioSelection(
                original = originalAudio,
                selected = selectedAudio,
                currentFormat = getConfiguredOutputFormat(context),
                currentSilence = currentSilence.config,
                sampleFormat = configuredSampleFormat,
                currentCompression = getConfiguredFlacCompression(context),
                currentHistogram = getRecorderPreferences(context).safeString(PrefKey.SILENCE_CALIBRATION_HISTOGRAM),
                currentInput = readSilenceCalibrationInput(context),
            ) ?: return@withOnboardingTransaction false
            if (!isCodecSupported(
                    audio.outputFormat,
                    getConfiguredOutputCodec(context),
                    getConfiguredSampleRate(context),
                    configuredChannelMode,
                )
            ) return@withOnboardingTransaction false
            val encodedSilence = encodeSilenceGate(audio.silenceConfig)
            val prefs = getRecorderPreferences(context)
            val rollbackPreferences = onboardingPreferenceRollbackSnapshot(prefs.all)
            persistRetentionTransaction(
                writeNewRecovery = { writeRetentionRecoveryConfiguration(context, updated) },
                commitNewPreferences = {
                    prefs.edit()
                        .putBoolean(PrefKey.ONBOARDING_SHOWN, true)
                        .putInt(PrefKey.OUTPUT_FORMAT, audio.outputFormat.storageCode.toInt())
                        .putInt(PrefKey.FLAC_COMPRESSION_LEVEL, audio.flacCompression)
                        .putString(PrefKey.SILENCE_GATE, encodedSilence)
                        .apply {
                            val histogram = audio.silenceHistogram
                            if (histogram == null) remove(PrefKey.SILENCE_CALIBRATION_HISTOGRAM)
                            else putString(PrefKey.SILENCE_CALIBRATION_HISTOGRAM, histogram)
                        }
                        .putRetention(updated)
                        .commit()
                },
                restoreRecovery = { writeRetentionRecoveryConfiguration(context, current) },
                restorePreferences = {
                    val editor = prefs.edit()
                    rollbackPreferences.forEach { (key, snapshot) ->
                        editor.restoreDurablePreferenceValue(key, snapshot)
                    }
                    editor.commit()
                },
            )
        }
    }
}

fun getConfiguredOutputFormat(context: Context): ExportFormat = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.OUTPUT_FORMAT,
    default = ExportFormat.WAV,
    fromStorageCode = ExportFormat::fromStorageCode,
    fromLegacyPrefValue = ExportFormat::fromLegacyPrefValue,
)

fun getConfiguredOutputCodec(context: Context): ExportCodec = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.OUTPUT_CODEC,
    default = ExportCodec.PCM_16,
    fromStorageCode = ExportCodec::fromStorageCode,
    fromLegacyPrefValue = ExportCodec::fromLegacyPrefValue,
)

fun getConfiguredPcmSampleFormat(context: Context): PcmSampleFormat = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.PCM_SAMPLE_FORMAT,
    default = PcmSampleFormat.PCM_16,
    fromStorageCode = PcmSampleFormat::fromStorageCode,
    fromLegacyPrefValue = PcmSampleFormat::fromLegacyPrefValue,
)

fun getConfiguredAudioSourceMode(context: Context): AudioSourceMode =
    AudioSourceMode.fromStorageCode(
        getRecorderPreferences(context).safeInt(PrefKey.AUDIO_SOURCE, AudioSourceMode.defaultMode().storageCode.toInt()),
    )

fun getConfiguredInputRouteMode(context: Context): InputRouteMode = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.INPUT_ROUTE,
    default = InputRouteMode.AUTO,
    fromStorageCode = InputRouteMode::fromStorageCode,
    fromLegacyPrefValue = InputRouteMode::fromLegacyPrefValue,
)

fun getConfiguredChannelMode(context: Context): ChannelMode = readByteBackedPreference(
    prefs = getRecorderPreferences(context),
    key = PrefKey.CHANNEL_MODE,
    default = DEFAULT_CHANNEL_MODE,
    fromStorageCode = ChannelMode::fromStorageCode,
    fromLegacyPrefValue = ChannelMode::fromLegacyPrefValue,
)

fun getConfiguredSampleRate(context: Context): Int {
    val prefs = getRecorderPreferences(context)
    if (prefs.contains(PrefKey.SAMPLE_RATE)) {
        val requested = prefs.safeInt(PrefKey.SAMPLE_RATE, 0)
        if (requested in SupportedRates.rates) return requested
    }
    return PREFERRED_DEFAULT_SAMPLE_RATE
}

fun getConfiguredMemorySizeBytes(
    context: Context,
    sampleRate: Int,
    channelMode: ChannelMode = getConfiguredChannelMode(context),
    sampleFormat: PcmSampleFormat = getConfiguredPcmSampleFormat(context),
): Long {
    val retention = retentionConfigurationForOperationalRead(context) ?: return 0L
    return when (retention.mode) {
        RetentionMode.SIZE -> CapturePolicy.retentionValue(true, 0L, retention.loopingSizeBytes,
            channelMode.channelCount * sampleFormat.bytesPerSample)
        RetentionMode.TIME -> bytesForRetentionSeconds(
            retention.loopingSeconds, sampleRate,
            channelMode.channelCount, sampleFormat,
        )
    }
}

fun bytesForRetentionSeconds(
    seconds: Long,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Long = CapturePolicy.convertRetention(true, seconds, sampleRate, channelCount, sampleFormat.bytesPerSample)

fun retentionSecondsForBytes(
    bytes: Long,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Long = CapturePolicy.convertRetention(false, bytes, sampleRate, channelCount, sampleFormat.bytesPerSample)

fun parseDurationInput(value: String): Int? {
    // Use the platform decimal parser for Unicode digits. Rust owns units, ranges and overflow.
    val parts = value.trim().split(':', limit = 4)
    fun unit(i: Int) = parts.getOrNull(i)?.toIntOrNull() ?: -1
    return CapturePolicy.durationSeconds(parts.size, unit(0), unit(1), unit(2)).takeIf { it >= 0 }
}

fun formatDurationInput(seconds: Int): String = smallthingz.ui.common.formatDurationInput(seconds)

fun formatDurationInput(seconds: Long): String = smallthingz.ui.common.formatDurationInput(seconds)

fun exportFileSizeLimitBytes(format: ExportFormat): Long = CapturePolicy.exportSize(format == ExportFormat.FLAC, 0)

fun exportPayloadLimitBytes(
    format: ExportFormat,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Long = CapturePolicy.exportSize(format == ExportFormat.FLAC, sampleFormat.storageCode.toInt())

fun exportFrameLimit(
    format: ExportFormat,
    codec: ExportCodec,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Long = CapturePolicy.exportFrames(format == ExportFormat.FLAC, codec == ExportCodec.PCM_16,
    sampleRate, channelCount, sampleFormat.storageCode.toInt())

fun exportDurationLimitExactSeconds(
    format: ExportFormat,
    codec: ExportCodec,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Double = if (sampleRate <= 0) 0.0 else
    exportFrameLimit(format, codec, sampleRate, channelCount, sampleFormat).toDouble() / sampleRate.toDouble()

fun resolveOperationalSampleRate(
    context: Context,
    requestedRate: Int,
    sourceMode: AudioSourceMode,
    routeMode: InputRouteMode,
    format: ExportFormat,
    codec: ExportCodec,
    channelMode: ChannelMode,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Int = CapturePolicy.resolveRate(requestedRate, format == ExportFormat.FLAC, codec == ExportCodec.PCM_16,
    channelMode.channelCount) { rate ->
    isInputConfigSupported(context, rate, sourceMode, routeMode, channelMode, sampleFormat)
}

fun supportedInputRouteModes(context: Context): List<InputRouteMode> = buildList {
    add(InputRouteMode.AUTO)
    if (findBuiltInMicrophone(context) != null) add(InputRouteMode.BUILTIN_MIC)
}

fun standardSampleRates(): List<Int> = SupportedRates.rates

fun sampleRateLabel(sampleRate: Int): String {
    if (sampleRate % 1000 == 0) return "${sampleRate / 1000} kHz"
    val fracDigits = (sampleRate % 1000).toString().padStart(3, '0').dropLastWhile { it == '0' }
    return "${sampleRate / 1000}.${fracDigits} kHz"
}

fun findBuiltInMicrophone(context: Context): AudioDeviceInfo? = runCatching {
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
}.getOrNull()

fun isInputConfigSupported(
    context: Context,
    sampleRate: Int,
    sourceMode: AudioSourceMode,
    routeMode: InputRouteMode,
    channelMode: ChannelMode,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
): Boolean {
    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
        return false
    }
    val key = InputConfigKey(
        sampleRate = sampleRate,
        sourceMode = sourceMode,
        routeMode = routeMode,
        channelMode = channelMode,
        sampleFormat = sampleFormat,
    )
    if (inputConfigCache[key] == true) return true
    val supported = run {
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            channelMode.inputChannelMask,
            sampleFormat.audioEncoding,
        )
        val bufferBytes = CapturePolicy.bufferBytes(minBuffer)
        if (bufferBytes == 0) {
            return@run false
        }

        val preferredDevice = if (routeMode == InputRouteMode.BUILTIN_MIC) findBuiltInMicrophone(context) else null
        if (routeMode == InputRouteMode.BUILTIN_MIC && preferredDevice == null) {
            return@run false
        }

        probeAudioInputConfiguration(
            acquire = {
                AudioRecord.Builder()
                    .setAudioSource(sourceMode.sourceValue)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(sampleFormat.audioEncoding)
                            .setChannelMask(channelMode.inputChannelMask)
                            .setSampleRate(sampleRate)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
            },
            release = { it.release() },
            onReleaseFailure = { error ->
                reportAudioInputReleaseFailure(context, "AudioRecord capability probe release", error)
            },
            probe = { configured ->
                val routeAccepted = preferredDevice == null || configured.setPreferredDevice(preferredDevice)
                routeAccepted && configured.state == AudioRecord.STATE_INITIALIZED
            },
        )
    }
    if (supported) inputConfigCache.putIfAbsent(key, true)
    return supported
}

fun isCodecSupported(
    format: ExportFormat,
    codec: ExportCodec,
    sampleRate: Int,
    channelMode: ChannelMode,
): Boolean = isExportConfigurationSupported(format, codec, sampleRate, channelMode.channelCount)

internal fun isExportConfigurationSupported(
    format: ExportFormat,
    codec: ExportCodec,
    sampleRate: Int,
    channelCount: Int,
): Boolean {
    return CapturePolicy.supports(format == ExportFormat.FLAC, codec == ExportCodec.PCM_16, sampleRate, channelCount)
}

fun orderSampleRatesByPreference(
    sampleRates: List<Int>,
    requestedRate: Int,
): List<Int> {
    if (sampleRates.isEmpty()) return emptyList()
    val rates = sampleRates.toIntArray()
    val count = CapturePolicy.order(rates, requestedRate)
    return List(count) { rates[it] }
}

internal fun captureIntentPersistenceRequired(
    authorityValid: Boolean,
    previousEnabled: Boolean,
    requestedEnabled: Boolean,
    previousStoredSlot: ReverbService.BufferSlot?,
    requestedSlot: ReverbService.BufferSlot,
): Boolean = CapturePolicy.intentWrites(authorityValid, previousEnabled, requestedEnabled, previousStoredSlot == requestedSlot)

internal fun getConfiguredFlacCompression(context: Context): Int =
    getRecorderPreferences(context).safeInt(PrefKey.FLAC_COMPRESSION_LEVEL, DEFAULT_FLAC_COMPRESSION)
        .takeIf(::validFlacCompression) ?: DEFAULT_FLAC_COMPRESSION

internal fun getConfiguredQuickSaveSeconds(context: Context): Int =
    getRecorderPreferences(context).safeInt(PrefKey.QUICK_SAVE_SECONDS, DEFAULT_QUICK_SAVE_SECONDS)
        .takeIf(::validQuickSaveSeconds) ?: DEFAULT_QUICK_SAVE_SECONDS


/** Missing legacy configuration keeps notification saving; malformed stored flags fail closed. */
internal fun getConfiguredQuickSaveEnabled(context: Context): Boolean {
    val prefs = getRecorderPreferences(context)
    return !prefs.contains(PrefKey.QUICK_SAVE_ENABLED) || prefs.safeBoolean(PrefKey.QUICK_SAVE_ENABLED, false)
}

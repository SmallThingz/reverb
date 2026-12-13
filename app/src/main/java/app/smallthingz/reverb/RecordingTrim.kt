package app.smallthingz.reverb

import android.content.Context
import android.util.Log
import java.io.IOException
import java.nio.channels.FileChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private const val TRIM_TAG = "RecordingTrim"

internal fun recordingHasStableTrimIdentity(recording: RecordingEntity): Boolean =
    recording.fileIdentity.isNotBlank()

internal fun recordingTrimFrameRounding(
    format: ExportFormat,
    displayName: String,
    sourceIsFlac: Boolean = false,
): RecordingFrameRounding = if (
    format == ExportFormat.FLAC || displayName.endsWith(".flac", ignoreCase = true) || sourceIsFlac
) RecordingFrameRounding.FLOOR else RecordingFrameRounding.NEAREST

// Discovery identifies containers by their bytes, so trim must use the same rule.
// A null layout delegates FLAC decoding to the conversion path, which validates it fully.
internal fun readWavTrimLayoutOrNull(source: FileChannel): WavPcmLayout? =
    if (channelHasFlac(source)) null else readWavPcmLayout(source)

internal fun recordingTrimFailureMessage(context: Context, failure: Throwable): String =
    if (failure is RecordingOutputCapacityException && failure.format == ExportFormat.WAV) {
        context.getString(R.string.trim_wav_limit,
            formatDurationInput(failure.maximumDurationMillis / 1000L))
    } else actionableErrorMessage(context, context.getString(R.string.trim_failed), failure)

internal suspend fun runCommittedInlineTrim(
    save: suspend () -> RecordingEntity,
    onTerminal: (Result<RecordingEntity>) -> Unit,
) = withContext(NonCancellable) {
    val result = try {
        Result.success(save())
    } catch (error: Exception) {
        Result.failure(error)
    }
    onTerminal(result)
}

internal suspend fun saveTrimmedRecordingCopy(
    context: Context,
    recording: RecordingEntity,
    startMillis: Int,
    endMillis: Int,
): RecordingEntity {
    val appContext = context.applicationContext
    var operation: RecordingOperationToken? = null
    try {
        operation = recordingMutations.tryBegin(recording.id)
            ?: throw IOException("Trim is already in progress for this recording")
        return withContext(Dispatchers.IO + NonCancellable) {
            val created = writeTrimmedRecordingCopy(appContext, recording, startMillis, endMillis)
            try {
                RecordingRepository.registerFromAcceptedOperation(appContext, created)
            } catch (error: Exception) {
                if (!catalogRegistrationFailureAllowsVerifiedSaveSuccess(error)) {
                    Log.w(TRIM_TAG, "Trim output changed before catalog registration", error)
                    throw error
                }
                reportUnexpectedRecordingOperationFailure(appContext, "Trim recording catalog", error)
                Log.w(TRIM_TAG, "Trim was saved but catalog registration failed", error)
                created
            }
        }
    } catch (error: Exception) {
        reportUnexpectedRecordingOperationFailure(appContext, "Trim recording", error)
        throw error
    } finally {
        operation?.let(recordingMutations::finish)
    }
}

internal fun trimmedRecordingBaseName(displayName: String): String {
    val base = displayName.substringBeforeLast('.', displayName).trim()
    return generatedRecordingDisplayName(
        base.ifBlank { FALLBACK_DISPLAY_NAME }, " trim", ".wav", reserveCollisionSuffix = true,
    ).removeSuffix(".wav")
}


internal inline fun <T> publishVerifiedTrimAfterSourceValidation(
    sourceStillCurrent: () -> Boolean,
    persistRecoveryMarker: () -> Boolean,
    targetId: String,
    publish: () -> T,
): T {
    if (!sourceStillCurrent()) {
        throw IOException("Recording changed while trim was being read")
    }
    requireVerifiedOutputRecoveryMarker(persistRecoveryMarker(), targetId)
    return publish()
}

private fun writeTrimmedRecordingCopy(
    context: Context,
    recording: RecordingEntity,
    startMillis: Int,
    endMillis: Int,
): RecordingEntity {
    val format = getConfiguredOutputFormat(context)
    if (recordingTrimFrameRounding(format, recording.displayName) == RecordingFrameRounding.FLOOR) {
        return writeConvertedRecordingCopy(context, recording, format, getConfiguredFlacCompression(context),
            startMillis.toLong(), endMillis.toLong(), " trim", useDisplayedEnd = true)
    }
    if (!recordingHasStableTrimIdentity(recording)) {
        throw IOException("Recording identity is unavailable for trim")
    }
    if (startMillis < 0 || endMillis <= startMillis) throw IOException("Invalid trim range")
    val trimmedWav = withRecordingWavChannelIdentityGuard(context, recording, RecordingReadCleanup.Propagate) { source, sourceStillCurrent ->
        val layout = readWavTrimLayoutOrNull(source) ?: return@withRecordingWavChannelIdentityGuard null
        // Preserve the WAV selector's empty-range failure before output admission.
        if (layout.frameCount == 0L) throw IllegalArgumentException(
            "Cannot coerce value to an empty range: maximum -1 is less than minimum 0.")
        val plan = layout.admitted(ExportFormat.WAV, WavReader.WAV_TRIM,
            startMillis.toLong(), endMillis.toLong(), limit = null)
        writeVerifiedRecordingFrameCopy(context, source, layout, false, plan,
            "${trimmedRecordingBaseName(recording.displayName)}.wav",
            recordingTimestampWithOffset(recording.startedAtMillis, plan.firstFrame * 1000L / layout.sampleRate),
            ExportFormat.WAV, 0, emptyAudioError = "Trim produced no audio") { output, fingerprint ->
            val stagingId = output.id
            val published = publishVerifiedTrimAfterSourceValidation(
                sourceStillCurrent, { putVerifiedExportStaging(context, output, fingerprint) }, output.id,
            ) { finalizeOutputTarget(context, output, fingerprint) }
            if (!removeVerifiedExportStaging(context, output.storageType, stagingId, fingerprint)) {
                Log.w(TRIM_TAG, "Unable to clear verified trim recovery marker: $stagingId")
            }
            published
        }
    }
    // Close the detection descriptor before conversion reacquires and revalidates the
    // selected recording. Conversion retains its own final source/publication checks.
    return trimmedWav ?: writeConvertedRecordingCopy(
        context, recording, format, getConfiguredFlacCompression(context),
        startMillis.toLong(), endMillis.toLong(), " trim", useDisplayedEnd = true,
    )
}

internal fun recordingTimestampWithOffset(
    startedAtMillis: Long,
    offsetMillis: Long,
): Long {
    require(startedAtMillis >= 0L) { "Recording timestamp must be non-negative" }
    require(offsetMillis >= 0L) { "Recording timestamp offset must be non-negative" }
    return if (startedAtMillis > Long.MAX_VALUE - offsetMillis) {
        Long.MAX_VALUE
    } else {
        startedAtMillis + offsetMillis
    }
}

package app.smallthingz.reverb

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Mechanical durable IO/runtime slice of released SettingsScreen. UI admission and raw-field
 * validation remain with the draft owner; accepted commit/rollback/runtime ordering stays intact.
 */
internal class NativeSettingsPersistence(
    private val context:Context,
    private val readService:()->ReverbService?,
) {
    private val resources get()=context.resources
    private val service get()=readService()

    /** Called inside SettingsDraftController.hydrate's existing readSettled barrier. */
    suspend fun readStoredConfiguration():NativeSettingsStoredConfiguration=withContext(Dispatchers.IO) {
        withRetentionPersistenceLock {
            val preferences = getRecorderPreferences(context)
            val rawPreferences = preferences.all
            val silence = decodeOnboardingSilence(rawPreferences)
            NativeSettingsStoredConfiguration(
                format = getConfiguredOutputFormat(context),
                themeMode = getConfiguredThemeMode(context),
                retention = retentionConfigurationForRead(context),
                sampleFormat = getConfiguredPcmSampleFormat(context),
                route = getConfiguredInputRouteMode(context),
                source = getConfiguredAudioSourceMode(context),
                channelMode = getConfiguredChannelMode(context),
                sampleRate = getConfiguredSampleRate(context),
                exportTreeUri = getConfiguredExportTreeUriForSettings(context),
                flacCompression = getConfiguredFlacCompression(context),
                quickSaveEnabled = getConfiguredQuickSaveEnabled(context),
                quickSaveSeconds = getConfiguredQuickSaveSeconds(context),
                autoStartAfterRestart = preferences.safeBoolean(PrefKey.AUTO_START_AFTER_RESTART, false),
                silence = SilenceGatePreferenceSnapshot(
                    rawPreferences[PrefKey.SILENCE_GATE.name] as? String,
                    silence.config,
                ),
                malformedSilence = if (silence.valid) null else
                    durablePreferenceValueSnapshot(rawPreferences, PrefKey.SILENCE_GATE),
                silenceHistogram = preferences.safeString(PrefKey.SILENCE_CALIBRATION_HISTOGRAM)
                    .takeIf { decodeSilenceCalibrationHistogram(it) != null },
            )
        }
    }

    /** Caller supplies the already validated submission; no editor normalization or UI save tail. */
    @SuppressLint("UseKtx")
    suspend fun persist(
        previous: SettingsSnapshot,
        submission: SettingsDraftController.Submission,
        malformedSilence: DurablePreferenceValueSnapshot?,
    ): NativeSettingsCommit? {
        val value = submission.snapshot
        val format = requireNotNull(value.format)
        val source = requireNotNull(value.source)
        val channelMode = requireNotNull(value.channelMode)
        val route = requireNotNull(value.route)
        val selectedExportTreeUri = value.exportDirectoryUri?.let(Uri::parse)
        val retentionConfiguration = RetentionConfiguration(value.retentionMode,
            value.oneShotRetentionTime.toLong(), value.oneShotRetentionSizeBytes,
            value.loopingRetentionTime.toLong(), value.loopingRetentionSizeBytes)
        var committedOutputFormat = format
        var committedAutoStart = value.autoStartAfterRestart
        val preferences = getRecorderPreferences(context)
        val invalidate = shouldInvalidateCachedOneShotFull(
            previous.retentionMode, value.retentionMode, previous.oneShotRetentionTime, value.oneShotRetentionTime,
            previous.oneShotRetentionSizeBytes, value.oneShotRetentionSizeBytes, previous.sampleRate, value.sampleRate,
            previous.channelMode, channelMode, previous.sampleFormat, value.sampleFormat)
        // Bind field ownership before entering the durable transaction.
        val fields = LibraryRouter.route(0x53540008,
            (if (malformedSilence != null) 1 else 0) or (if (value.silenceGate != previous.silenceGate) 2 else 0) or
            (if (value.autoStartAfterRestart != previous.autoStartAfterRestart) 4 else 0) or
            (if (value.autoStartAfterRestart) 8 else 0) or (if (invalidate) 16 else 0))
        val writeSilence = fields and 1 != 0
        val writeAutoStart = fields and 2 != 0
        val invalidateCachedOneShotFull = fields and 16 != 0
        val settingsEditor = preferences.edit().putRetention(retentionConfiguration)
            .putInt(PrefKey.OUTPUT_CODEC, ExportCodec.PCM_16.storageCode.toInt())
            .putInt(PrefKey.FLAC_COMPRESSION_LEVEL, value.flacCompression)
            .putBoolean(PrefKey.QUICK_SAVE_ENABLED, value.quickSaveEnabled)
            .putInt(PrefKey.QUICK_SAVE_SECONDS, value.quickSaveSeconds)
            .putString(PrefKey.SILENCE_CALIBRATION_HISTOGRAM.name, value.silenceHistogram)
            .putInt(PrefKey.PCM_SAMPLE_FORMAT, value.sampleFormat.storageCode.toInt())
            .putInt(PrefKey.AUDIO_SOURCE, source.storageCode.toInt())
            .putInt(PrefKey.CHANNEL_MODE, channelMode.storageCode.toInt())
            .putInt(PrefKey.INPUT_ROUTE, route.storageCode.toInt())
            .putInt(PrefKey.SAMPLE_RATE, value.sampleRate)
            .putInt(PrefKey.THEME_MODE, value.themeMode.storageCode.toInt())
        if (writeSilence) settingsEditor.putString(PrefKey.SILENCE_GATE, value.silenceGate)
        if (invalidateCachedOneShotFull) settingsEditor.putBoolean(PrefKey.QUICK_TILE_ONE_SHOT_FULL, false)
        if (selectedExportTreeUri != null) settingsEditor.putString(PrefKey.EXPORT_DIRECTORY_URI, selectedExportTreeUri.toString())
        else settingsEditor.remove(PrefKey.EXPORT_DIRECTORY_URI)
        val transactionService = service
        // Once the recovery/preferences transaction starts, a configuration change or Activity
        // disposal may cancel only the UI tail. A successful durable commit must still reach the
        // surviving recorder (or stopped tile fallback) before this section can terminate.
        val persisted = runDurableUiAttempt {
            processSettingsCommitBarrier.runAcceptedSave {
                var retentionPublication: RetentionRecoveryPublication? = null
                val committed = withContext(Dispatchers.IO) {
                withRetentionPersistenceLock {
                    val previousAutoStart = preferences.snapshotDurablePreferenceValue(PrefKey.AUTO_START_AFTER_RESTART)
                    committedAutoStart = if (writeAutoStart) value.autoStartAfterRestart
                        else previousAutoStart.value == true
                    if (writeAutoStart) settingsEditor.putBoolean(PrefKey.AUTO_START_AFTER_RESTART, committedAutoStart)
                    val settingsCommitted = withSilenceTransaction(submission.originalSilenceRaw, malformedSilence) {
                    // Roll back to the state that was actually durable when this transaction started,
                    // not to the UI's older edit snapshot. Another writer may have committed since
                    // Settings opened.
                    val retentionBaseline = readRetentionSettingsBaseline(context)
                    // The save still publishes recovery first. Only unchanged durable retention
                    // is eligible to carry that publication to the later recorder reload.
                    val recordPublication: ((RetentionRecoveryPublication) -> Unit)? =
                        if (retentionBaseline.matchingConfiguration == retentionConfiguration) {
                            { retentionPublication = it }
                        } else null
                    val oneShotFullRollback = if (invalidateCachedOneShotFull) {
                        RecordingQuickTileStateCache.snapshotOneShotFullPreferenceRollback(preferences)
                    } else {
                        null
                    }
                    val rollbackPreferences = settingsPreferenceRollbackSnapshot(
                        rawPreferences = preferences.all,
                        invalidateCachedOneShotFull = invalidateCachedOneShotFull,
                        coordinatedOneShotFullSnapshot = oneShotFullRollback?.rawValue,
                    ).let { if (writeAutoStart) it + (PrefKey.AUTO_START_AFTER_RESTART to previousAutoStart) else it }

                    // A replacement can sample SharedPreferences' attempted value during commit.
                    // Retain the authoritative pre-write theme even if this first save rolls back.
                    processCommittedTheme.initializeBaseline(getConfiguredThemeMode(context))

                    var transactionCommitted = false
                    var autoStartAttempted = false
                    var autoStartRestored = false
                    try {
                        transactionCommitted = persistRetentionTransaction(
                            // Recovery is the write-ahead side of the transaction. If the process dies before
                            // preferences commit, restart sees a mismatch and existing history fails closed.
                            writeNewRecovery = {
                                writeRetentionRecoveryConfiguration(context, retentionConfiguration, recordPublication)
                            },
                            commitNewPreferences = {
                                // An untouched control follows a newer durable output preference;
                                // an explicit selection owns its value in this atomic transaction.
                                commitSettingsForSelectedOutput(
                                    originalFormat = previous.format ?: ExportFormat.WAV,
                                    selectedFormat = format,
                                    readCurrentFormat = { getConfiguredOutputFormat(context) },
                                    codec = ExportCodec.PCM_16,
                                    sampleRate = value.sampleRate,
                                    channelMode = channelMode,
                                    sampleFormat = value.sampleFormat,
                                    commit = { output ->
                                        committedOutputFormat = output
                                        settingsEditor.putInt(PrefKey.OUTPUT_FORMAT, output.storageCode.toInt())
                                        // Recheck after recovery IO, immediately before the opt-in commit.
                                        // Untouched durable ON does not gate unrelated Settings changes.
                                        if (fields and 4 != 0 && !BootResumeActivity.overlayAvailable(context)) {
                                            throw IOException(context.getString(R.string.auto_start_permission_missing))
                                        }
                                        if (writeAutoStart) autoStartAttempted = true
                                        settingsEditor.commit()
                                    },
                                )
                            },
                            restoreRecovery = {
                                writeRetentionRecoveryConfiguration(context, retentionBaseline.rollbackConfiguration)
                            },
                            restorePreferences = {
                                val editor = preferences.edit()
                                rollbackPreferences.forEach { (key, snapshot) ->
                                    if ((key != PrefKey.SILENCE_GATE || writeSilence) &&
                                        (key != PrefKey.AUTO_START_AFTER_RESTART || autoStartAttempted)) {
                                        editor.restoreDurablePreferenceValue(key, snapshot)
                                    }
                                }
                                editor.commit().also { restored ->
                                    if (autoStartAttempted) autoStartRestored = restored &&
                                        durablePreferenceSnapshotIsExactlyRestorable(previousAutoStart)
                                }
                            },
                        )
                        transactionCommitted
                    } finally {
                        if (!transactionCommitted && autoStartAttempted && !autoStartRestored) {
                            AutoStartAfterRestart.policy.markUnavailable()
                        }
                        if (!transactionCommitted && oneShotFullRollback != null) {
                            RecordingQuickTileStateCache.reconcileOneShotFullAfterFailedSettings(
                                preferences = preferences,
                                token = oneShotFullRollback,
                            )
                        }
                    }
                    }
                    // Publish the exact durable value before releasing transaction ordering.
                    // Replacement Activities observe this independently of the old UI tail.
                    if (settingsCommitted) {
                        // Fresh admissions share this lock; queued retries retain the last committed
                        // token throughout an attempted write and proven rollback.
                        if (writeAutoStart || !AutoStartAfterRestart.policy.state.value.unavailable) {
                            AutoStartAfterRestart.policy.publishCommitted(committedAutoStart)
                        }
                        if (fields and 8 != 0) {
                            try { BootResumeNotification.dismissAutomaticStatus(context) }
                            catch (error: Exception) {
                                AppFeedbackCenter.post(actionableErrorMessage(context,
                                    resources.getString(R.string.settings_apply_failed), error), FeedbackTone.ERROR)
                            }
                        }
                        processCommittedTheme.publishCommitted(value.themeMode)
                        applyLaunchThemeMode(context, value.themeMode)
                    }
                    settingsCommitted
                }
                }
                if (committed) applyCommittedSettingsToRuntime(transactionService, retentionPublication)
                committed
            }
        }
        if(!persisted.succeeded) {
            AppFeedbackCenter.post(actionableErrorMessage(context, resources.getString(R.string.recorder_state_persist_failed), persisted.failure),FeedbackTone.ERROR)
            return null
        }
        return NativeSettingsCommit(committedOutputFormat, committedAutoStart)
    }

    private fun withSilenceTransaction(
        expectedRaw: String?,
        malformedSilence: DurablePreferenceValueSnapshot?,
        commit: () -> Boolean,
    ): Boolean {
        if (malformedSilence == null) return SilenceGatePreferences.withSettingsTransaction(context, expectedRaw, commit)
        // Use the tolerant transaction to retain the shared silence lock and revision publication.
        return SilenceGatePreferences.withOnboardingTransaction(context) {
            val current = getRecorderPreferences(context).snapshotDurablePreferenceValue(PrefKey.SILENCE_GATE)
            if (current != malformedSilence) throw IOException(context.getString(R.string.silence_settings_changed))
            commit()
        }
    }

    fun refreshStoppedQuickTileFallback() {
        RecordingQuickTileStateCache.markRuntimeUnavailable(context)
        RecordingQuickTiles.refreshCachedSnapshot(
            context = context,
            requestSystemRefresh = true,
        )
    }

    fun applyCommittedSettingsToRuntime(
        transactionService: ReverbService?,
        retentionPublication: RetentionRecoveryPublication? = null,
    ) {
        val currentService = service ?: transactionService
        if (currentService?.applyUpdatedPreferences(retentionPublication) == true) return
        val appContext = context.applicationContext
        if (getRecorderPreferences(appContext).safeBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false)) {
            runCatching {
                startCommittedSettingsRuntimeReload(appContext)
            }.onFailure {
                // Durable settings changed but no recorder accepted the reload. Replace stale
                // runtime tile state immediately with a fail-closed snapshot, then hydrate the
                // committed stopped settings on the tile IO worker.
                refreshStoppedQuickTileFallback()
                AppFeedbackCenter.post(
                    actionableErrorMessage(appContext, resources.getString(R.string.settings_apply_failed), it),
                    FeedbackTone.ERROR,
                )
            }
        } else {
            refreshStoppedQuickTileFallback()
        }
    }

}

internal data class NativeSettingsCommit(val format: ExportFormat, val autoStartAfterRestart: Boolean)

internal data class NativeSettingsStoredConfiguration(
    val format: ExportFormat,
    val themeMode: AppThemeMode,
    val retention: RetentionConfiguration,
    val sampleFormat: PcmSampleFormat,
    val route: InputRouteMode,
    val source: AudioSourceMode,
    val channelMode: ChannelMode,
    val sampleRate: Int,
    val exportTreeUri: Uri?,
    val flacCompression: Int,
    val quickSaveEnabled: Boolean,
    val quickSaveSeconds: Int,
    val silence: SilenceGatePreferenceSnapshot,
    val silenceHistogram: String?,
    val malformedSilence: DurablePreferenceValueSnapshot?,
    val autoStartAfterRestart: Boolean = false,
)


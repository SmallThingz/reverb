package app.smallthingz.reverb

import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class CatalogCorruptionRecoveryMode {
    FIRST_PAINT,
    REFRESH,
}

internal class CatalogFirstPaintUnavailableException : IOException(
    "Recording catalog was reset after corruption and requires storage reconciliation",
)

internal class RecordingCatalogIdentityChangedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal fun catalogRegistrationFailureAllowsVerifiedSaveSuccess(error: Throwable): Boolean =
    error !is CancellationException && error !is RecordingCatalogIdentityChangedException &&
        error !is FileCopyCleanupPendingException

internal inline fun <T> attemptRenameRecoveryPreservingPrimaryFailure(
    primaryFailure: Throwable,
    fallback: T,
    recover: () -> T,
): T = try {
    recover()
} catch (recoveryError: Throwable) {
    if (recoveryError !== primaryFailure) primaryFailure.addSuppressed(recoveryError)
    fallback
}

internal fun catalogRegistrationFailureAfterIdentityRecheck(
    error: Exception,
    stableIdentityAvailable: Boolean,
    currentIdentityMatches: Boolean,
    currentDisplayNameMatches: Boolean = true,
    copyCleanupPending: Boolean = false,
): Exception {
    if (error is CancellationException) return error
    if (recordingCatalogPostconditionIsCurrent(
            stableIdentityAvailable = stableIdentityAvailable,
            currentIdentityMatches = currentIdentityMatches,
            currentDisplayNameMatches = currentDisplayNameMatches,
        )
    ) {
        return if (copyCleanupPending && error !is FileCopyCleanupPendingException)
            FileCopyCleanupPendingException("Saved FILE publication recovery remains pending", error)
        else error
    }
    return RecordingCatalogIdentityChangedException(
        "Recording changed while catalog registration failed",
        error,
    )
}

internal suspend fun <T> recoverCatalogAfterCorruption(
    mode: CatalogCorruptionRecoveryMode,
    reset: () -> Unit,
    rebuild: suspend () -> T,
): T {
    reset()
    return when (mode) {
        CatalogCorruptionRecoveryMode.FIRST_PAINT -> throw CatalogFirstPaintUnavailableException()
        CatalogCorruptionRecoveryMode.REFRESH -> rebuild()
    }
}

internal class ConfiguredRecordingDirectoryUnavailableException(
    val directoryId: String,
) : IOException("Unable to read configured recording directory: $directoryId")

object RecordingRepository {
    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backgroundDeletes = RecordingBackgroundDeletionQueue(cleanupScope)

    private fun dao(context: Context): RecordingDao =
        RecordingDatabase.getInstance(context).recordingDao()

    private suspend fun awaitBackgroundDeletes() = backgroundDeletes.awaitIdle()

    suspend fun refresh(context: Context): List<RecordingEntity> = refresh(context, includeWaveforms = true)

    internal suspend fun refreshMetadata(context: Context): List<RecordingEntity> =
        refresh(context, includeWaveforms = false)

    private suspend fun refresh(context: Context, includeWaveforms: Boolean): List<RecordingEntity> {
        return withContext(Dispatchers.IO) {
            awaitBackgroundDeletes()
            mutex.withLock {
                try {
                    refreshLocked(context, includeWaveforms)
                } catch (corrupt: SQLiteDatabaseCorruptException) {
                    // The database error handler has already preserved the damaged DB and
                    // removed the active copy. Reopen once and rebuild solely from surviving
                    // storage; destructive operations never use this automatic retry path.
                    recoverCatalogAfterCorruption(
                        mode = CatalogCorruptionRecoveryMode.REFRESH,
                        reset = { RecordingDatabase.resetAfterCorruption() },
                        rebuild = { refreshLocked(context, includeWaveforms) },
                    )
                }
            }
        }
    }

    private suspend fun refreshLocked(context: Context, includeWaveforms: Boolean): List<RecordingEntity> {
        replayPendingDeletionsLocked(context)
        // Pin this refresh's selected destination before provider I/O. A concurrent Settings
        // change belongs to its next refresh, not a different failure classification mid-scan.
        val configuredTreeUri = getConfiguredExportTreeUri(context)
        val configuredDirectoryId = getOutputDirectoryId(context, configuredTreeUri)
        val observedWaveformRevisions = if (includeWaveforms) mutableMapOf<String, String>() else null
        val directoryReads = syncRecoverableDirectories(context, configuredTreeUri, observedWaveformRevisions)
        // A failed whole-directory read cannot grant individual missing probes authority to
        // forget that directory's known rows. Successful scopes already reconciled their rows.
        updateMissingStatesLocked(context, directoryReads.keys, observedWaveformRevisions)
        if (directoryReads[configuredDirectoryId] != true) {
            // Other successful imports are already durable. Surface the selected-folder failure
            // so Library keeps known rows and offers Retry instead of reporting a fresh empty scan.
            throw ConfiguredRecordingDirectoryUnavailableException(configuredDirectoryId)
        }
        val pending = pendingDeletionIds(context)
        // Retain the durable cache so a later successful observation can restore it.
        val visible = filterFileCopyCatalogRows(context, visibleCatalogRecordings(
            if (includeWaveforms) dao(context).listAll() else dao(context).listMetadata(),
            pending,
            pendingOutputCleanupIds(context),
        ))
        if (observedWaveformRevisions == null) return visible
        return visible.map { recording ->
            if ((recording.waveformData.isNotEmpty() || recording.waveformRevision.isNotEmpty()) &&
                observedWaveformRevisions[recording.id] != recording.waveformRevision
            ) {
                recording.copy(waveformData = "", waveformRevision = "")
            } else {
                recording
            }
        }
    }

    /**
     * Fast library snapshot for first paint. This intentionally does not touch
     * storage providers or scan directories; refresh() reconciles those in the
     * background after the sheet is already visible.
     */
    suspend fun listKnown(context: Context): List<RecordingEntity> = listKnown(context, includeWaveforms = true)

    internal suspend fun listKnownMetadata(context: Context): List<RecordingEntity> =
        listKnown(context, includeWaveforms = false)

    private suspend fun listKnown(context: Context, includeWaveforms: Boolean): List<RecordingEntity> {
        return withContext(Dispatchers.IO) {
            awaitBackgroundDeletes()
            mutex.withLock {
                try {
                    val pending = pendingDeletionIds(context)
                    filterFileCopyCatalogRows(context, visibleCatalogRecordings(
                        if (includeWaveforms) dao(context).listAll() else dao(context).listMetadata(),
                        pending,
                        pendingOutputCleanupIds(context),
                    ))
                } catch (corrupt: SQLiteDatabaseCorruptException) {
                    // The preservation handler froze and copied the corrupt database before
                    // removing its active files. First paint must not crash while waiting for
                    // refresh() to rebuild from authoritative storage.
                    recoverCatalogAfterCorruption<List<RecordingEntity>>(
                        mode = CatalogCorruptionRecoveryMode.FIRST_PAINT,
                        reset = { RecordingDatabase.resetAfterCorruption() },
                        rebuild = { error("FIRST_PAINT never rebuilds providers") },
                    )
                }
            }
        }
    }

    internal fun deleteInBackground(
        context: Context,
        recordings: List<RecordingEntity>,
    ): Deferred<RecordingDeletionBatchResult> {
        val appContext = context.applicationContext
        return backgroundDeletes.enqueue(
            recordings = recordings,
            deleteBatch = { targets -> deleteBatch(appContext, targets) },
            reportFailure = { result ->
                AppFeedbackCenter.post(
                    recordingDeletionBatchFailureMessage(appContext, recordings, result),
                    FeedbackTone.ERROR,
                )
            },
        )
    }

    suspend fun hasMovableKnownRecordings(
        context: Context,
        targetDirectoryId: String = getConfiguredOutputDirectoryId(context),
        mayStart: () -> Boolean = { true },
    ): Boolean {
        return withContext(Dispatchers.IO) {
            if (!mayStart()) return@withContext false
            awaitBackgroundDeletes()
            withMoveAvailabilityAdmission(mutex, mayStart) {
                replayPendingDeletionsLocked(context)
                val dao = dao(context)
                val pendingIds = pendingDeletionIds(context)
                val nowMillis = System.currentTimeMillis()
                val updates = mutableListOf<RecordingEntity>()
                val movable = scanForMovableRecording(
                    recordings = dao.listAll(),
                    targetDirectoryId = targetDirectoryId,
                    pendingDeletionIds = pendingIds,
                    pendingOutputCleanupIds = pendingOutputCleanupIds(context),
                    nowMillis = nowMillis,
                    mutationIsActive = recordingMutations::isActive,
                    assetState = { selectedRecordingAssetState(context, it) },
                    destructiveIdentityMatches = { recordingDestructiveIdentityMatches(context, it) },
                    collectUpdate = { updates += it },
                )
                dao.applyChanges(updates, emptyList())
                movable
            }
        }
    }

    suspend fun register(context: Context, recording: RecordingEntity): RecordingEntity =
        registerWithCopyOwner(context, recording, FileCopyCleanupOwner.RECONCILIATION)

    internal suspend fun registerFromAcceptedOperation(context: Context, recording: RecordingEntity): RecordingEntity =
        registerWithCopyOwner(context, recording, FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION)

    private suspend fun registerWithCopyOwner(
        context: Context,
        recording: RecordingEntity,
        owner: FileCopyCleanupOwner,
    ): RecordingEntity {
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (recording.fileIdentity.isBlank()) {
                    throw RecordingCatalogIdentityChangedException("Recording changed before catalog registration")
                }
                val dao = dao(context)
                var copyOwnershipUnresolved = recording.storageType == RecordingStorageType.FILE
                try {
                    val existing = dao.findById(recording.id)
                    val presentRecording = mergeObservedRecording(
                        existing = existing, observed = recording,
                        nowMillis = System.currentTimeMillis(),
                    )
                    val publication = if (presentRecording.storageType == RecordingStorageType.FILE)
                        FileCopyPublications.snapshot(context) else null
                    val copied = publication?.let { fileCopyPublicationForTarget(it, presentRecording) }
                    copyOwnershipUnresolved = copied != null
                    FileCopyPublications.catalogCommit(context, publication, listOfNotNull(copied)) {
                        val currentPostcondition = runCatching {
                            recordingCatalogPostconditionObservation(context, presentRecording)
                        }.getOrNull()
                        if (currentPostcondition?.identityMatches != true || !currentPostcondition.displayNameMatches) {
                            throw RecordingCatalogIdentityChangedException("Recording changed before catalog registration")
                        }
                        dao.upsert(presentRecording)
                    }
                    if (copied != null && !finishCopiedFileSourceLocked(context, copied, presentRecording, owner) &&
                        owner == FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION) {
                        val pending = FileCopyCleanupPendingException("Saved copy is cataloged; staging cleanup remains pending")
                        reportFileCopyRecoveryIncident(context, copied, pending)
                        throw pending
                    }
                    presentRecording
                } catch (error: Exception) {
                    if (error is CancellationException || error is RecordingCatalogIdentityChangedException) throw error
                    val retryPostcondition = runCatching {
                        recordingCatalogPostconditionObservation(context, recording)
                    }.getOrNull()
                    throw catalogRegistrationFailureAfterIdentityRecheck(
                        error = error,
                        stableIdentityAvailable = true,
                        currentDisplayNameMatches = retryPostcondition?.displayNameMatches == true,
                        currentIdentityMatches = retryPostcondition?.identityMatches == true,
                        copyCleanupPending = copyOwnershipUnresolved && owner == FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION,
                    )
                }
            }
        }
    }

    suspend fun cacheWaveform(
        context: Context,
        recording: RecordingEntity,
        waveformData: String,
        waveformRevision: String,
    ): Boolean {
        if (!isValidRecordingWaveformCache(recording, waveformData, waveformRevision)) return false
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!recordingContentIdentityMatches(context, recording)) return@withLock false
                dao(context).updateWaveformCache(
                    recording = recording,
                    waveformData = waveformData,
                    waveformRevision = waveformRevision,
                )
            }
        }
    }

    suspend fun delete(context: Context, recording: RecordingEntity): Boolean {
        return delete(context, recording, replayPending = true)
    }

    /** Exact fixture cleanup must never replay an unrelated deletion intent. */
    internal suspend fun deleteExactWithoutPendingReplay(context: Context, recording: RecordingEntity): Boolean =
        delete(context, recording, replayPending = false, requireEmptyPending = true)

    internal suspend fun deleteBatch(context: Context, recordings: List<RecordingEntity>): RecordingDeletionBatchResult =
        withContext(Dispatchers.IO) {
            val consent = mutableListOf<RecordingDeletionConsentTarget>()
            val consentIndices = mutableSetOf<Int>()
            val failures = mutableMapOf<Int, RecordingDeletionFailure>()
            val journalBatch = RecordingDeletionJournalBatch(
                onCleanupFailure = { error -> reportDeletionMetadataFailure(context, error, detached = false) },
            ) { entries ->
                writePendingDeletionEntries(context, pendingDeletionEntries(context) - entries)
            }
            val outcomes = runRecordingDeletionBatch(
                recordings = recordings.withIndex().toList(),
                replayPending = { mutex.withLock { replayPendingDeletionsLocked(context) } },
                delete = { (index, recording) ->
                    when (val attempt = deleteWithConsent(context, recording, journalBatch)) {
                        RecordingDeletionAttempt.Deleted -> true
                        is RecordingDeletionAttempt.Failed -> {
                            failures[index] = attempt.failure
                            false
                        }
                        is RecordingDeletionAttempt.NeedsConsent -> {
                            consent += attempt.target
                            consentIndices += index
                            false
                        }
                    }
                },
                onReplayFailure = { error ->
                    recordings.indices.forEach { index ->
                        failures[index] = RecordingDeletionFailure(RecordingDeletionFailureReason.JOURNAL_FAILED, error)
                    }
                },
            )
            mutex.withLock { journalBatch.flush() }
            RecordingDeletionConsent.enqueue(consent)
            journalBatch.result(outcomes).copy(consentIndices = consentIndices, failures = failures)
        }

    private suspend fun deleteWithConsent(
        context: Context,
        recording: RecordingEntity,
        journalBatch: RecordingDeletionJournalBatch? = null,
        consentFingerprint: PendingDeletionIntent? = null,
        allowConsent: Boolean = true,
    ): RecordingDeletionAttempt {
        var consent: RecordingDeletionConsentTarget? = null
        var failure = RecordingDeletionFailure(RecordingDeletionFailureReason.PROVIDER_REJECTED)
        val deleted = try {
            delete(context, recording, replayPending = false, journalBatch = journalBatch,
                onConsent = if (allowConsent) ({ consent = it }) else null,
                consentFingerprint = consentFingerprint, onFailure = { failure = it })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("RecordingRepository", "Recording deletion failed for ${recording.id}", error)
            failure = recordingDeletionFailureAfterException(failure, error)
            if (error is SQLiteDatabaseCorruptException) {
                RecordingIncidentStore.recordUnexpectedErrorInBackground(context, "Recording deletion", error)
            }
            false
        }
        return if (deleted) RecordingDeletionAttempt.Deleted
        else consent?.let { RecordingDeletionAttempt.NeedsConsent(it) } ?: RecordingDeletionAttempt.Failed(failure)
    }

    internal fun consentDeletionJournalBatch(context: Context): RecordingDeletionJournalBatch =
        RecordingDeletionJournalBatch(
            onCleanupFailure = { error -> reportDeletionMetadataFailure(context, error, detached = false) },
        ) { entries -> writePendingDeletionEntries(context, pendingDeletionEntries(context) - entries) }

    internal suspend fun flushConsentDeletionJournal(batch: RecordingDeletionJournalBatch) {
        mutex.withLock { batch.flush() }
    }

    /** Keep prompt preparation read-only. A retry must retain the original selection and proof. */
    internal suspend fun snapshotDeletionConsentTarget(
        context: Context,
        recording: RecordingEntity,
        original: RecordingDeletionConsentTarget? = null,
    ): RecordingDeletionConsentTarget? = withContext(Dispatchers.IO) {
        if (recording.storageType != RecordingStorageType.MEDIASTORE) return@withContext null
        val tracked = mutex.withLock {
            if (recordingMutations.isActive(recording.id)) return@withLock null
            dao(context).findById(recording.id)?.takeIf {
                sameRecordingActionTarget(recording, it) &&
                    (original == null || sameRecordingActionTarget(original.recording, it))
            }
        } ?: return@withContext null

        // The stable provider read checks identity around the payload. It can complete or stall
        // independently of catalog work because this advisory proof carries no delete authority.
        val target = if (original == null) {
            val fingerprint = createPendingDeletionIntent(context, tracked) ?: return@withContext null
            RecordingDeletionConsentTarget(tracked, fingerprint)
        } else {
            if (!recordingDeletionIdentityMatches(context, tracked)) return@withContext null
            revalidateConsentedDeletionIntent(tracked.id, original.fingerprint) {
                pendingDeletionMatchesCurrentAsset(context, tracked, original.fingerprint)
            } ?: return@withContext null
            original
        }

        mutex.withLock {
            val current = dao(context).findById(recording.id) ?: return@withLock null
            target.takeIf {
                !recordingMutations.isActive(recording.id) && sameRecordingActionTarget(tracked, current)
            }
        }
    }

    internal suspend fun prepareDeletionConsent(context: Context, target: RecordingDeletionConsentTarget,
        journalBatch: RecordingDeletionJournalBatch): RecordingDeletionAttempt =
        deleteWithConsent(context, target.recording, journalBatch,
            consentFingerprint = target.fingerprint, allowConsent = true)

    internal suspend fun deleteAfterConsent(context: Context, target: RecordingDeletionConsentTarget,
        journalBatch: RecordingDeletionJournalBatch): RecordingDeletionAttempt =
        deleteWithConsent(context, target.recording, journalBatch,
            consentFingerprint = target.fingerprint, allowConsent = false)

    private suspend fun delete(
        context: Context,
        recording: RecordingEntity,
        replayPending: Boolean,
        journalBatch: RecordingDeletionJournalBatch? = null,
        requireEmptyPending: Boolean = false,
        onConsent: ((RecordingDeletionConsentTarget) -> Unit)? = null,
        consentFingerprint: PendingDeletionIntent? = null,
        onFailure: ((RecordingDeletionFailure) -> Unit)? = null,
    ): Boolean {
        fun fail(reason: RecordingDeletionFailureReason, cause: Throwable? = null): Boolean {
            onFailure?.invoke(RecordingDeletionFailure(reason, cause))
            return false
        }
        val operation = recordingMutations.tryBegin(recording.id) ?: return fail(RecordingDeletionFailureReason.BUSY)
        try {
            return withContext(Dispatchers.IO) {
                mutex.withLock {
                    if (requireEmptyPending && pendingDeletionEntries(context).isNotEmpty()) return@withLock false
                    if (replayPending) replayPendingDeletionsLocked(context)
                    val dao = dao(context)
                    // A rebuilt catalog can temporarily omit a still-visible recording while its
                    // provider is unavailable. Missing metadata is not proof that audio was deleted.
                    val tracked = dao.findById(recording.id)
                    if (tracked == null) {
                        val missing = when (recording.storageType) {
                            RecordingStorageType.FILE -> confirmMissingFileRecordingDurable(File(recording.id))
                            RecordingStorageType.DOCUMENT,
                            RecordingStorageType.MEDIASTORE,
                            -> recordingAssetState(context, recording) == RecordingAssetState.MISSING
                        }
                        return@withLock if (missing) true else fail(RecordingDeletionFailureReason.CATALOG_UNAVAILABLE)
                    }
                    if (!sameRecordingActionTarget(recording, tracked)) return@withLock fail(RecordingDeletionFailureReason.IDENTITY_CHANGED)
                    if (tracked.storageType == RecordingStorageType.FILE &&
                        !recordingFileIdentityMatches(tracked)
                    ) {
                        return@withLock fail(RecordingDeletionFailureReason.IDENTITY_CHANGED)
                    }

                    var verificationFailure: Throwable? = null
                    var verification = RecordingDeletionProof.UNAVAILABLE
                    val intent = if (consentFingerprint != null) {
                        revalidateConsentedDeletionIntent(tracked.id, consentFingerprint) {
                            verification = pendingDeletionCurrentAssetProof(context, tracked, consentFingerprint) { verificationFailure = it }
                            verification == RecordingDeletionProof.MATCH
                        }
                    } else createPendingDeletionIntent(context, tracked) { verificationFailure = it }
                    if (intent == null) return@withLock fail(recordingDeletionProofFailureReason(verification), verificationFailure)
                    val admitted = recordingDeletionJournalStage({ onFailure?.invoke(it) }) {
                        journalBatch?.prepareForAddition {
                            val updated = pendingDeletionEntries(context).filterNotTo(mutableSetOf()) { raw ->
                                pendingDeletionSuppressedId(raw) == intent.id
                            }
                            updated += encodePendingDeletionIntent(intent)
                            try {
                                boundedDurableStringSet(updated, PrefKey.PENDING_RECORDING_DELETIONS.name)
                                true
                            } catch (_: IllegalStateException) {
                                false
                            }
                        }
                        putPendingDeletionLocked(context, intent)
                    }
                    if (!admitted) return@withLock fail(RecordingDeletionFailureReason.JOURNAL_FAILED)

                    var fileFailure: Throwable? = null
                    val deleted = when (tracked.storageType) {
                        RecordingStorageType.FILE -> when (deleteClaimedFile(intent,
                            restoreMove = { claim, target -> moveClaimForRecovery(context, claim, target) },
                            failureObserved = { fileFailure = it })) {
                            FileDeletionClaimResult.DELETED -> true
                            FileDeletionClaimResult.MISMATCH_PRESERVED -> {
                                recordingDeletionJournalStage({ onFailure?.invoke(it) }) {
                                    removePendingDeletionLocked(context, tracked.id)
                                }
                                fail(RecordingDeletionFailureReason.IDENTITY_CHANGED)
                            }
                            FileDeletionClaimResult.RETRY -> fail(RecordingDeletionFailureReason.STORAGE_UNAVAILABLE, fileFailure)
                        }
                        else -> {
                            verification = pendingDeletionCurrentAssetProof(context, tracked, intent) { verificationFailure = it }
                            if (verification != RecordingDeletionProof.MATCH) {
                                recordingDeletionJournalStage({ onFailure?.invoke(it) }) {
                                    removePendingDeletionLocked(context, tracked.id)
                                }
                                fail(recordingDeletionProofFailureReason(verification), verificationFailure)
                            } else {
                                var sender: android.content.IntentSender? = null
                                var needsConsent = false
                                var providerFailure: Throwable? = null
                                val completed = deleteVerifiedRecordingAsset(context, tracked,
                                    consentRequired = if (onConsent != null) ({ needsConsent = true; sender = it }) else null,
                                    deleteFailureObserved = { providerFailure = it })
                                if (!completed) fail(
                                    if (providerFailure is SecurityException) RecordingDeletionFailureReason.PERMISSION_REQUIRED
                                    else RecordingDeletionFailureReason.PROVIDER_REJECTED, providerFailure)
                                if (!completed && needsConsent) {
                                    // A waiting prompt has no journal/replay authority and must not
                                    // hide the surviving row. Retain the original content proof only
                                    // in memory for the fully revalidated, post-approval transaction.
                                    val stillSelected = recordingAssetState(context, tracked) == RecordingAssetState.PRESENT &&
                                        recordingDeletionIdentityMatches(context, tracked)
                                    val handedOff = handOffRecordingDeletionConsent(
                                        stillSelectedAsset = { stillSelected },
                                        retireUncommittedIntent = {
                                            recordingDeletionJournalStage({ onFailure?.invoke(it) }) {
                                                removePendingDeletionLocked(context, tracked.id)
                                            }
                                        },
                                        handOff = {
                                            // API29 may issue a URI-keyed action while probing. Keep
                                            // only the action from this active, original-proof retry;
                                            // queued batches regenerate it immediately before launch.
                                            onConsent?.invoke(RecordingDeletionConsentTarget(tracked, intent,
                                                sender.takeIf { consentFingerprint != null }))
                                        },
                                    )
                                    if (!handedOff) fail(if (stillSelected) RecordingDeletionFailureReason.JOURNAL_FAILED
                                        else RecordingDeletionFailureReason.IDENTITY_CHANGED)
                                }
                                completed
                            }
                        }
                    }
                    if (!deleted) return@withLock false

                    // Persist the destructive phase boundary before touching catalog metadata.
                    // If this commit fails, keep the existing planned intent and catalog row; the
                    // pending-id filter hides it and replay can finish cleanup once absence is known.
                    // This row describes the object the user selected, not any later object that
                    // may reuse the same path. Retiring metadata cannot delete replacement bytes;
                    // directory reconciliation will import a replacement as a fresh observation.
                    val deletedIntent = intent.copy(assetDeleted = true)
                    completeRecordingDeletionMetadata(
                        deletedEntry = encodePendingDeletionIntent(deletedIntent),
                        persistDeleted = { putPendingDeletionLocked(context, deletedIntent) },
                        retireCatalog = { dao.deleteById(tracked.id) },
                        retireJournal = { removePendingDeletionLocked(context, tracked.id) },
                        journalBatch = journalBatch,
                        onCleanupFailure = { error ->
                            reportDeletionMetadataFailure(context, error, detached = journalBatch == null)
                        },
                    )
                }
            }
        } finally {
            recordingMutations.finish(operation)
        }
    }

    private fun reportDeletionMetadataFailure(context: Context, error: Exception?, detached: Boolean) {
        Log.w("RecordingRepository", "Recording deleted; metadata cleanup remains pending", error)
        if (error is SQLiteDatabaseCorruptException) {
            RecordingIncidentStore.recordUnexpectedErrorInBackground(context,
                "Recording deletion catalog corruption", error)
        }
        if (detached) {
            AppFeedbackCenter.post(recordingDeletionFailureMessage(context, "",
                RecordingDeletionFailure(RecordingDeletionFailureReason.METADATA_CLEANUP, error)), FeedbackTone.ERROR)
        }
    }

    private suspend fun replayPendingDeletionsLocked(context: Context) {
        val rawEntries = pendingDeletionEntries(context)
        if (rawEntries.isEmpty()) return
        val dao = dao(context)
        val byId = dao.listAll().associateBy { it.id }
        for (raw in rawEntries) {
            val intent = decodePendingDeletionIntent(raw)
            if (intent == null) {
                // Malformed records never regain destructive authority. A torn FILE record may
                // still correspond to bytes already renamed into a hidden deletion claim, so
                // preserve unowned claims visibly before its suppression record can disappear.
                if (!preserveTornPendingDeletionClaims(context, raw, rawEntries)) continue
                writePendingDeletionEntries(context, pendingDeletionEntries(context) - raw)
                continue
            }
            if (!pendingDeletionTargetsHaveManagedFileAuthority(
                    intent,
                    managedRecordingFileDirectoryIds(context),
                )
            ) {
                // Keep the raw intent as suppression evidence, but never claim/read/delete an
                // arbitrary absolute path recovered from corrupt or legacy durable metadata.
                continue
            }
            val recording = byId[intent.id]
            val claim = deletionClaimFile(intent)
            if (claim != null) {
                val claimObservation = observeStoragePath(claim)
                when (claimedFileReplayAction(claimObservation)) {
                    ClaimedFileReplayAction.WAIT -> continue
                    ClaimedFileReplayAction.NO_CLAIM -> Unit
                    ClaimedFileReplayAction.REPLAY -> when (
                        val replayResult = replayClaimedFileDeletion(intent, claim,
                            restoreMove = { source, target -> moveClaimForRecovery(context, source, target) }) {
                            pendingDeletionMoveTargetMatchesCurrentAsset(context, intent)
                        }
                    ) {
                        FileDeletionClaimResult.RETRY -> continue
                        FileDeletionClaimResult.MISMATCH_PRESERVED -> {
                            // The claim was restored/preserved rather than physically deleted.
                            // Retire only the intent; keep catalog metadata until authoritative
                            // reconciliation observes the restored/replacement bytes.
                            if (!confirmFileDirectoryStateDurable(File(intent.id))) continue
                            removePendingDeletionLocked(context, intent.id)
                            continue
                        }
                        FileDeletionClaimResult.DELETED -> {
                            if (!claimedFileReplayRetiresCatalog(replayResult) ||
                                !confirmFileDirectoryStateDurable(File(intent.id))
                            ) {
                                continue
                            }
                            if (recording != null) dao.deleteById(intent.id)
                            removePendingDeletionLocked(context, intent.id)
                            continue
                        }
                    }
                }
            }
            if (intent.storageType == RecordingStorageType.FILE && intent.fileIdentity != null) {
                val source = File(intent.id)
                when (pendingDeletionReplayAction(intent, fileRecordingAssetState(source))) {
                    PendingDeletionReplayAction.WAIT -> continue
                    PendingDeletionReplayAction.ABANDON_INTENT -> {
                        // A persisted intent alone never authorizes a second physical delete
                        // after process loss. Only a claim file created before the crash may
                        // finish deletion above. A still-present source is preserved.
                        removePendingDeletionLocked(context, intent.id)
                        continue
                    }
                    PendingDeletionReplayAction.CLEAN_CATALOG -> {
                        if (!confirmMissingFileRecordingDurable(source)) continue
                        if (recording != null) dao.deleteById(intent.id)
                        removePendingDeletionLocked(context, intent.id)
                        continue
                    }
                }
            }
            if (recording == null) {
                removePendingDeletionLocked(context, intent.id)
                continue
            }
            when (pendingDeletionReplayAction(intent, recordingAssetState(context, recording))) {
                PendingDeletionReplayAction.WAIT -> continue
                PendingDeletionReplayAction.ABANDON_INTENT -> {
                    removePendingDeletionLocked(context, intent.id)
                    continue
                }
                PendingDeletionReplayAction.CLEAN_CATALOG -> {
                    // Physical deletion is never replayed. This only removes metadata after
                    // confirmed deletion or a positive observation that the asset is absent.
                    dao.deleteById(intent.id)
                    removePendingDeletionLocked(context, intent.id)
                }
            }
        }
    }

    private fun pendingDeletionEntries(context: Context): Set<String> =
        getRecorderPreferences(context).requireDurableStringSet(PrefKey.PENDING_RECORDING_DELETIONS)

    private fun pendingDeletionIds(context: Context): Set<String> =
        pendingDeletionEntries(context).mapNotNullTo(mutableSetOf(), ::pendingDeletionSuppressedId)

    private fun createPendingDeletionIntent(
        context: Context,
        recording: RecordingEntity,
        failureObserved: ((Throwable) -> Unit)? = null,
    ): PendingDeletionIntent? = runCatching {
        if (!recordingDeletionIdentityMatches(context, recording)) return@runCatching null
        val digest = sha256StableRecording(context, recording) ?: return@runCatching null
        if (digest.byteCount <= 0L) return@runCatching null
        val isFile = recording.storageType == RecordingStorageType.FILE
        PendingDeletionIntent(
            id = recording.id,
            byteCount = digest.byteCount,
            sha256Hex = digest.sha256.toHexString(),
            assetDeleted = false,
            storageType = RecordingStorageType.FILE.takeIf { isFile },
            claimToken = if (isFile) UUID.randomUUID().toString() else null,
            fileIdentity = recording.fileIdentity.takeIf { isFile && it.isNotBlank() },
        )
    }.onFailure { failureObserved?.invoke(it) }.getOrNull()

    private fun createMovePendingDeletionIntent(
        context: Context,
        source: RecordingEntity,
        target: RecordingEntity,
    ): PendingDeletionIntent? = runCatching {
        val intent = createPendingDeletionIntent(context, source) ?: return@runCatching null
        val targetIdentity = target.fileIdentity.takeIf { it.isNotBlank() } ?: return@runCatching null
        val targetDigest = sha256StableRecording(context, target) ?: return@runCatching null
        if (!pendingDeletionMatchesDigest(intent, targetDigest.byteCount, targetDigest.sha256.toHexString())) {
            return@runCatching null
        }
        intent.copy(
            storageType = source.storageType,
            moveTargetStorageType = target.storageType,
            moveTargetId = target.id,
            moveTargetIdentity = targetIdentity,
        )
    }.getOrNull()

    private fun pendingDeletionMoveTargetMatchesCurrentAsset(
        context: Context,
        intent: PendingDeletionIntent,
    ): Boolean = runCatching {
        val storageType = intent.moveTargetStorageType
            ?: return@runCatching !pendingDeletionHasAnyMoveTargetField(intent)
        if (storageType == RecordingStorageType.FILE) return@runCatching pendingFileDeletionMoveTargetIsCurrent(intent)
        val id = intent.moveTargetId?.takeIf { it.isNotBlank() } ?: return@runCatching false
        val identity = intent.moveTargetIdentity?.takeIf { it.isNotBlank() } ?: return@runCatching false
        val target = RecordingEntity(
            id = id,
            displayName = "",
            mimeType = "",
            startedAtMillis = 0L,
            durationMillis = 0L,
            sizeBytes = intent.byteCount,
            codecSummary = "",
            storageType = storageType,
            directoryId = "",
            fileIdentity = identity,
        )
        val digest = sha256StableRecording(context, target) ?: return@runCatching false
        pendingDeletionMatchesDigest(intent, digest.byteCount, digest.sha256.toHexString())
    }.getOrDefault(false)

    private fun pendingDeletionMatchesCurrentAsset(
        context: Context,
        recording: RecordingEntity,
        intent: PendingDeletionIntent,
        failureObserved: ((Throwable) -> Unit)? = null,
    ): Boolean = pendingDeletionCurrentAssetProof(context, recording, intent, failureObserved) == RecordingDeletionProof.MATCH

    private fun pendingDeletionCurrentAssetProof(
        context: Context,
        recording: RecordingEntity,
        intent: PendingDeletionIntent,
        failureObserved: ((Throwable) -> Unit)? = null,
    ): RecordingDeletionProof {
        val proof = observeRecordingDeletionProof(intent, failureObserved) {
            sha256StableRecording(context, recording)
        }
        if (recording.storageType == RecordingStorageType.FILE) return proof
        return diagnoseUnavailableDeletionProof(proof, recording.fileIdentity) {
            resolveProviderRecordingIdentity(context, recording.storageType, Uri.parse(recording.id), recording.fileIdentity)
        }
    }

    private fun putPendingDeletionLocked(context: Context, intent: PendingDeletionIntent): Boolean {
        val encoded = encodePendingDeletionIntent(intent).takeIf { it.isNotBlank() } ?: return false
        val current = pendingDeletionEntries(context)
        val updated = current.filterNotTo(mutableSetOf()) { raw ->
            pendingDeletionSuppressedId(raw) == intent.id
        }
        updated += encoded
        return getRecorderPreferences(context).commitDurableStringSetReplacement(
            key = PrefKey.PENDING_RECORDING_DELETIONS,
            previousEntries = current,
            updatedEntries = updated,
        )
    }

    private fun removePendingDeletionLocked(context: Context, id: String): Boolean {
        val current = pendingDeletionEntries(context)
        val updated = current.filterNotTo(mutableSetOf()) { raw ->
            pendingDeletionSuppressedId(raw) == id
        }
        return writePendingDeletionEntries(context, updated)
    }

    private fun writePendingDeletionEntries(context: Context, entries: Set<String>): Boolean {
        val current = pendingDeletionEntries(context)
        if (current == entries) return true
        return getRecorderPreferences(context).commitDurableStringSetReplacement(
            key = PrefKey.PENDING_RECORDING_DELETIONS,
            previousEntries = current,
            updatedEntries = entries,
        )
    }

    suspend fun rename(
        context: Context,
        recording: RecordingEntity,
        requestedBaseName: String,
        consentLifetime: Long = RecordingDeletionConsent.renameLifetime(),
    ): RecordingEntity? {
        val operation = recordingMutations.tryBegin(recording.id) ?: return null
        try {
            return withContext(Dispatchers.IO) {
                suspend fun attempt(consent: RecordingRenameConsentRequired? = null): RecordingEntity? = mutex.withLock {
                    if (consent != null) validateRenameConsentLocked(context, consent)
                    val dao = dao(context)
                    val tracked = dao.findById(recording.id) ?: return@withLock null
                    if (!sameRecordingActionTarget(recording, tracked)) {
                        throw IOException("Recording changed before rename")
                    }
                    if (!recordingContentIdentityMatches(context, tracked)) {
                        throw IOException("Recording changed before rename")
                    }
                    val renamed = (if (consent == null)
                        renameRecordingAsset(context, tracked, requestedBaseName, allowWriteConsent = true)
                    else renameRecordingAssetAfterConsent(context, tracked, consent)) ?: return@withLock null
                    if (renamed == tracked) return@withLock tracked
                    val copiedPhysicalResult = renamed.storageType == RecordingStorageType.FILE &&
                        !sameFileObjectAcrossRename(tracked.fileIdentity, renamed.fileIdentity)
                    var copied: FileCopyPublication? = null
                    var renamedPostconditionVerified = false
                    try {
                        val publication = if (renamed.storageType == RecordingStorageType.FILE)
                            FileCopyPublications.snapshot(context) else null
                        copied = publication?.let { fileCopyPublicationForTarget(it, renamed) }
                        // The storage-specific rename verified its result, but external writers are
                        // outside Reverb's mutation lock. Recheck the exact renamed object at the
                        // catalog boundary before carrying metadata/cache state into SQLite.
                        val stableRenamedIdentityAvailable = renamed.fileIdentity.isNotBlank()
                        val currentPostcondition = if (stableRenamedIdentityAvailable) {
                            recordingCatalogPostconditionObservation(context, renamed)
                        } else {
                            null
                        }
                        if (!recordingCatalogPostconditionIsCurrent(
                                stableIdentityAvailable = stableRenamedIdentityAvailable,
                                currentIdentityMatches = currentPostcondition?.identityMatches == true,
                                currentDisplayNameMatches = currentPostcondition?.displayNameMatches == true,
                            )
                        ) {
                            throw IOException("Recording changed before rename catalog commit")
                        }
                        renamedPostconditionVerified = true
                        FileCopyPublications.catalogCommit(context, publication, listOfNotNull(copied)) {
                            dao.applyChanges(
                                upserts = listOf(renamed),
                                deleteIds = if (renamed.id == tracked.id) emptyList() else listOf(tracked.id),
                            )
                        }
                    } catch (error: Exception) {
                        // A compatibility copy retained the original; reverse-copy rollback would
                        // create another output and incorrectly treat the copied inode as renamed.
                        if (copiedPhysicalResult) throw error
                        // Prefer restoring the original physical identity. If that is no longer
                        // possible (for example the old path was reused concurrently), never keep
                        // a stale catalog row that could now address unrelated bytes. A refresh can
                        // rediscover both the renamed recording and any replacement independently.
                        // A lost SAF postcondition gives no authority to overwrite a newer name.
                        val rolledBack = if (renamed.storageType == RecordingStorageType.DOCUMENT &&
                            !renamedPostconditionVerified
                        ) null else attemptRenameRecoveryPreservingPrimaryFailure(
                            primaryFailure = error,
                            fallback = null,
                        ) {
                            renameRecordingAsset(context, renamed, tracked.displayName)
                        }
                        if (rolledBack?.id != tracked.id) {
                            attemptRenameRecoveryPreservingPrimaryFailure(
                                primaryFailure = error,
                                fallback = Unit,
                            ) {
                                dao.deleteById(tracked.id)
                            }
                        }
                        throw error
                    }
                    if (copied != null && !finishCopiedFileSourceLocked(context, copied, renamed,
                            FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION)) {
                        val pending = FileCopyCleanupPendingException("Renamed copy saved; original cleanup remains pending")
                        reportFileCopyRecoveryIncident(context, copied, pending)
                        throw RecordingRenameStateUncertainException(pending.message.orEmpty(), pending)
                    }
                    renamed
                }
                try {
                    attempt()
                } catch (consent: RecordingRenameConsentRequired) {
                    // Retain the recording reservation, never the repository mutex, across consent.
                    RecordingDeletionConsent.rename(consent, consentLifetime) { attempt(consent) }
                }
            }
        } catch (error: Exception) {
            reportUnexpectedRecordingOperationFailure(context, "Rename recording", error)
            throw error
        } finally {
            recordingMutations.finish(operation)
        }
    }

    internal suspend fun validateRenameConsent(context: Context, consent: RecordingRenameConsentRequired) {
        withContext(Dispatchers.IO) { mutex.withLock { validateRenameConsentLocked(context, consent) } }
    }

    private suspend fun validateRenameConsentLocked(context: Context, consent: RecordingRenameConsentRequired) {
        val tracked = dao(context).findById(consent.recording.id)
            ?: throw IOException("Recording disappeared while requesting rename permission")
        if (!sameRecordingActionTarget(consent.recording, tracked) ||
            tracked.displayName != consent.recording.displayName ||
            !renameConsentObservationMatches(consent.before,
                readStableMediaStoreRenameObservation(context, Uri.parse(tracked.id)))) {
            throw IOException("Recording changed while requesting rename permission")
        }
    }

    suspend fun moveAllToDirectory(
        context: Context,
        targetTreeUri: Uri?,
    ): MoveResult {
        return withContext(Dispatchers.IO) {
            awaitBackgroundDeletes()
            mutex.withLock {
                replayPendingDeletionsLocked(context)
                val dao = dao(context)
                val current = dao.listAll()
                val pendingIds = pendingDeletionIds(context)
                if (current.isEmpty()) {
                    return@withLock MoveResult()
                }
                val suppressedOutputIds = pendingOutputCleanupIds(context)

                // The caller pins one destination before this IO transaction begins. Later
                // Settings saves must not retarget or split an already-submitted move batch.
                val targetDirectoryId = getOutputDirectoryId(context, targetTreeUri)
                val stateUpdates = mutableListOf<RecordingEntity>()
                val moveCandidates = mutableListOf<RecordingEntity>()
                var skipped = 0
                val nowMillis = System.currentTimeMillis()

                current.forEach { recording ->
                    if (!isRecordingEligibleForMove(recording.id, pendingIds, suppressedOutputIds)) {
                        skipped++
                        return@forEach
                    }
                    val present = when (selectedRecordingAssetState(context, recording)) {
                        RecordingAssetState.PRESENT -> markRecordingPresent(recording, nowMillis)
                        RecordingAssetState.MISSING -> {
                            val missing = markRecordingMissing(recording, nowMillis)
                            if (missing != recording) stateUpdates += missing
                            skipped++
                            return@forEach
                        }
                        RecordingAssetState.UNAVAILABLE -> {
                            skipped++
                            return@forEach
                        }
                    }
                    if (!recordingDestructiveIdentityMatches(context, present)) {
                        // A move is copy + delete. If source identity cannot be proven before
                        // copying, a later cleanup can never safely retire that source and
                        // repeated move attempts would accumulate duplicate targets.
                        skipped++
                        return@forEach
                    }

                    if (present.directoryId == targetDirectoryId) {
                        if (present != recording) stateUpdates += present
                        skipped++
                        return@forEach
                    }

                    moveCandidates += present
                }

                // Commit non-move reconciliation before copying. Moves themselves are
                // committed one at a time so peak duplicate disk usage is bounded by a
                // single recording rather than the entire library.
                dao.applyChanges(stateUpdates, emptyList())

                var moved = 0
                var failed = 0
                var cleanupFailed = 0
                moveCandidates.forEach { source ->
                    val operation = recordingMutations.tryBegin(source.id)
                    if (operation == null) {
                        skipped++
                        return@forEach
                    }
                    try {
                        // Equal bytes/name are not proof that an existing target belongs to this
                        // move. Without a durable source→target transaction marker, preserve any
                        // existing target and make a fresh verified copy before touching the source.
                        val target = copyRecordingToDirectory(
                            context = context,
                            recording = source,
                            targetTreeUri = targetTreeUri,
                        )
                        if (target == null) {
                            failed++
                            return@forEach
                        }
                        when (commitVerifiedMoveLocked(
                            context = context,
                            dao = dao,
                            source = source,
                            target = target,
                        )) {
                            VerifiedMoveCommitResult.MOVED -> moved++
                            VerifiedMoveCommitResult.SOURCE_CLEANUP_FAILED -> {
                                moved++
                                cleanupFailed++
                            }
                            VerifiedMoveCommitResult.TARGET_CHANGED -> failed++
                        }
                    } finally {
                        recordingMutations.finish(operation)
                    }
                }

                MoveResult(
                    moved = moved,
                    skipped = skipped,
                    failed = failed,
                    cleanupFailed = cleanupFailed,
                )
            }
        }
    }

    private suspend fun commitVerifiedMoveLocked(
        context: Context,
        dao: RecordingDao,
        source: RecordingEntity,
        target: RecordingEntity,
    ): VerifiedMoveCommitResult {
        // copyRecordingToDirectory() verified and pinned this target, but external writers are
        // outside Reverb's repository mutex. Recheck the exact target immediately before its
        // catalog commit; a replacement must never become the recoverable authority for deleting
        // the selected source.
        val stableTargetIdentityAvailable = target.fileIdentity.isNotBlank()
        val currentTargetPostcondition = if (stableTargetIdentityAvailable) {
            recordingCatalogPostconditionObservation(context, target)
        } else {
            null
        }
        val targetIdentityCurrent = recordingCatalogPostconditionIsCurrent(
            stableIdentityAvailable = stableTargetIdentityAvailable,
            currentIdentityMatches = currentTargetPostcondition?.identityMatches == true,
            currentDisplayNameMatches = currentTargetPostcondition?.displayNameMatches == true,
        )
        if (!targetIdentityCurrent) {
            Log.w("RecordingRepository", "Verified move target changed before catalog commit: ${target.id}")
            return verifiedMoveCommitResult(targetIdentityCurrent = false, sourceCleanupComplete = false)
        }

        // Once the exact verified target is cataloged, make it recoverable before touching the
        // source. Never delete that target merely because later source cleanup is uncertain: the
        // source path/URI may have disappeared or been reused for different bytes.
        val publication = if (target.storageType == RecordingStorageType.FILE)
            FileCopyPublications.snapshot(context) else null
        val copied = publication?.let { fileCopyPublicationForTarget(it, target) }
        FileCopyPublications.catalogCommit(context, publication, listOfNotNull(copied)) { dao.upsert(target) }
        if (copied != null) {
            val intermediate = finishCopiedMoveIntermediate(
                cleanup = { finishCopiedFileSourceLocked(context, copied, target, FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION) },
                targetStillCurrent = { recordingContentIdentityMatches(context, target) },
            )
            if (intermediate != VerifiedMoveCommitResult.MOVED) {
                reportFileCopyRecoveryIncident(context, copied,
                    FileCopyCleanupPendingException("Moved copy saved; intermediate staging cleanup remains pending"))
                return intermediate
            }
        }

        val cleanupResult = cleanupMovedSourceAfterVerifiedCopy(context, source, target)
        if (cleanupResult != VerifiedMoveCommitResult.MOVED) return cleanupResult

        // Physical source cleanup completed (or the source was already positively absent).
        // Metadata retirement is last; if it fails, a FILE cleanup journal can finish it
        // without ever targeting a reused original path.
        dao.deleteById(source.id)
        removePendingDeletionLocked(context, source.id)
        return verifiedMoveCommitResult(targetIdentityCurrent = true, sourceCleanupComplete = true)
    }

    private suspend fun syncRecoverableDirectories(
        context: Context,
        configuredTreeUri: Uri?,
        observedWaveformRevisions: MutableMap<String, String>?,
    ): Map<String, Boolean> {
        runCatching { recoverPendingFileCopyPublications(context) }
            .onFailure { Log.w("RecordingRepository", "Unable to recover FILE copy publications", it) }
        // Cleanup replay can hash/provider-query large failed outputs. Run it once for the whole
        // refresh, not once per default/persisted/legacy directory scan. Replay itself is best
        // effort: one cleanup failure must not make unrelated directories unavailable. Each scan
        // still reads the latest suppression IDs and therefore independently fails closed when
        // suppression state itself cannot be read.
        runCatching { retryPendingOutputCleanup(context) }
            .onFailure { error -> Log.w("RecordingRepository", "Unable to replay pending output cleanup", error) }
        val directoryReads = LinkedHashMap<String, Boolean>()
        val directoryUris = LinkedHashMap<String, Uri?>()
        directoryUris[getOutputDirectoryId(context, null)] = null
        configuredTreeUri?.let { uri ->
            directoryUris[getOutputDirectoryId(context, uri)] = uri
        }
        runCatching { context.contentResolver.persistedUriPermissions }
            .getOrDefault(emptyList())
            .asSequence()
            .filter { permission ->
                permission.isReadPermission && documentTreeIdIsValid(permission.uri.toString())
            }
            .forEach { permission ->
                directoryUris.putIfAbsent(permission.uri.toString(), permission.uri)
            }

        for ((directoryId, treeUri) in directoryUris) {
            directoryReads[directoryId] = syncObservedDirectory(
                context, directoryId, observedWaveformRevisions,
            ) { known ->
                listOutputDirectoryRecordings(context, treeUri, known)
            }
        }

        // Pre-MediaStore builds saved into app-specific external/internal storage. Keep
        // scanning it forever so upgrading never strands a recording in the old location.
        val legacyDirectoryId = getSavedRecordingsDirectory(context).absolutePath
        if (legacyDirectoryId !in directoryUris.keys) {
            directoryReads[legacyDirectoryId] = syncObservedDirectory(
                context, legacyDirectoryId, observedWaveformRevisions,
            ) { known ->
                listLegacyAppStorageRecordings(context, known)
            }
        }

        // Older builds used app-specific external storage, which Android removes on
        // uninstall. Snapshot migration admission once immediately before the batch. A Settings
        // change after this point cannot split the decision from the default target pinned below.
        val migrationTargetTreeUri = getConfiguredExportTreeUri(context)
        val migrationTargetDirectoryId = getOutputDirectoryId(context, migrationTargetTreeUri)
        if (shouldMigrateLegacyAppStorage(
                configuredTreeSelected = migrationTargetTreeUri != null,
                legacyDirectoryId = legacyDirectoryId,
                targetDirectoryId = migrationTargetDirectoryId,
            )
        ) {
            migrateLegacyAppStorageLocked(context, legacyDirectoryId)
        }
        return directoryReads
    }

    private suspend fun migrateLegacyAppStorageLocked(context: Context, legacyDirectoryId: String) {
        val dao = dao(context)
        val pendingIds = pendingDeletionIds(context)
        val suppressedOutputIds = pendingOutputCleanupIds(context)
        val legacy = dao.listByDirectory(legacyDirectoryId)

        for (source in legacy) {
            if (!isRecordingEligibleForMove(source.id, pendingIds, suppressedOutputIds)) continue
            if (selectedRecordingAssetState(context, source) != RecordingAssetState.PRESENT) continue
            if (!recordingDestructiveIdentityMatches(context, source)) continue
            val operation = recordingMutations.tryBegin(source.id) ?: continue
            try {
                // Do not infer interrupted-move ownership from equal bytes or metadata. A fresh
                // verified copy preserves intentionally duplicated recordings; only an explicit
                // future source→target transaction marker may authorize target reuse.
                // This migration was admitted only while the configured destination was the
                // default shared location. Keep that target pinned even if Settings changes later.
                val target = copyRecordingToDirectory(
                    context = context,
                    recording = source,
                    targetTreeUri = null,
                ) ?: continue

                when (commitVerifiedMoveLocked(
                    context = context,
                    dao = dao,
                    source = source,
                    target = target,
                )) {
                    VerifiedMoveCommitResult.MOVED -> Unit
                    VerifiedMoveCommitResult.SOURCE_CLEANUP_FAILED -> {
                        Log.w(
                            "RecordingRepository",
                            "Verified legacy target kept, but source cleanup was unsafe: ${source.id}",
                        )
                    }
                    VerifiedMoveCommitResult.TARGET_CHANGED -> {
                        Log.w(
                            "RecordingRepository",
                            "Legacy move target changed before move completion; source retained: ${source.id}",
                        )
                    }
                }
            } finally {
                recordingMutations.finish(operation)
            }
        }
    }

    private suspend fun syncObservedDirectory(
        context: Context,
        directoryId: String,
        observedWaveformRevisions: MutableMap<String, String>?,
        scan: (Map<String, RecordingEntity>) -> List<RecordingEntity>,
    ): Boolean = try {
        val dao = dao(context)
        val publication = if (directoryId in managedRecordingFileDirectoryIds(context)) {
            FileCopyPublications.snapshot(context)
        } else null
        val existing = dao.listByDirectory(directoryId)
        val existingById = HashMap<String, RecordingEntity>(existing.size)
        existing.associateByTo(existingById) { it.id }
        val scanned = scan(existingById)
        val copies = if (publication == null || publication.records.isEmpty()) emptyList()
            else scanned.mapNotNull { fileCopyPublicationForTarget(publication, it) }
        val hiddenSources = fileCopySourceIdsToHide(existingById, scanned, copies)
        val imported = if (hiddenSources.isEmpty()) scanned else scanned.filterNot { it.id in hiddenSources }
        val nowMillis = System.currentTimeMillis()
        val importedIds = HashSet<String>(imported.size)
        val updates = ArrayList<RecordingEntity>()
        // Publish proof only after this entire directory reconciliation succeeds.
        val directoryWaveformRevisions = observedWaveformRevisions?.let { mutableMapOf<String, String>() }
        imported.forEach { observed ->
            val merged = mergeObservedRecording(existingById[observed.id], observed, nowMillis)
            importedIds += merged.id
            if (existingById[merged.id] != merged) updates += merged
            if (observed.fileIdentity.isNotBlank()) {
                recordObservedWaveformRevision(merged, directoryWaveformRevisions)
            }
        }

        existing.asSequence()
            .filter { it.id !in importedIds && it.id !in hiddenSources }
            .forEach { recording ->
                // Never convert a scan gap into catalog deletion. Provider visibility,
                // removable storage, and persisted permissions can all recover later.
                val updated = reconcileRecordingAssetState(context, recording, nowMillis, directoryWaveformRevisions)
                if (updated != recording) updates += updated
            }

        if (publication != null) {
            FileCopyPublications.catalogCommit(context, publication, copies) {
                dao.applyChanges(updates, hiddenSources.toList())
            }
            copies.forEach { copy ->
                val target = imported.single { it.id == copy.targetId }
                if (!finishCopiedFileSourceLocked(context, copy, target, FileCopyCleanupOwner.RECONCILIATION)) {
                    reportFileCopyRecoveryIncident(context, copy,
                        FileCopyCleanupPendingException("Recovered copy is cataloged; original cleanup requires its accepted owner"))
                }
            }
        } else dao.applyChanges(updates, emptyList())
        if (directoryWaveformRevisions != null) observedWaveformRevisions.putAll(directoryWaveformRevisions)
        true
    } catch (error: Exception) {
        // A changed publication revision is an uncertain scan, never an empty directory.
        if (error is CancellationException) throw error
        Log.w("RecordingRepository", "Unable to reconcile recording directory $directoryId", error)
        false
    }

    private fun reconcileRecordingAssetState(
        context: Context,
        recording: RecordingEntity,
        nowMillis: Long,
        observedWaveformRevisions: MutableMap<String, String>?,
    ): RecordingEntity = when (selectedRecordingAssetState(context, recording)) {
        RecordingAssetState.PRESENT -> markRecordingPresent(recording, nowMillis).also {
            recordObservedWaveformRevision(it, observedWaveformRevisions)
        }
        RecordingAssetState.MISSING -> markRecordingMissing(recording, nowMillis)
        RecordingAssetState.UNAVAILABLE -> recording
    }

    private suspend fun updateMissingStatesLocked(
        context: Context,
        skipDirectoryIds: Set<String>,
        observedWaveformRevisions: MutableMap<String, String>?,
    ) {
        val dao = dao(context)
        val unreconciled = dao.listOutsideDirectories(skipDirectoryIds)
        val nowMillis = System.currentTimeMillis()
        val updates = mutableListOf<RecordingEntity>()
        unreconciled.forEach { recording ->
            val updated = reconcileRecordingAssetState(context, recording, nowMillis, observedWaveformRevisions)
            if (updated != recording) updates += updated
        }
        dao.applyChanges(updates, emptyList())
    }

    private fun recordObservedWaveformRevision(
        recording: RecordingEntity,
        observedWaveformRevisions: MutableMap<String, String>?,
    ) {
        if (observedWaveformRevisions == null) return
        if (recording.waveformData.isEmpty() && recording.waveformRevision.isEmpty()) return
        val revision = recordingWaveformRevision(recording)
        if (revision.isNotEmpty()) observedWaveformRevisions[recording.id] = revision
    }

    private fun finishCopiedFileSourceLocked(
        context: Context,
        receipt: FileCopyPublication,
        target: RecordingEntity,
        owner: FileCopyCleanupOwner,
    ): Boolean {
        val record = FileCopyPublications.snapshot(context).records.singleOrNull { it.token == receipt.token }
            ?: return true
        if (record.phase != FileCopyPhase.CATALOGED || record.targetIdentity != target.fileIdentity) return false
        val currentTarget = readCurrentVerifiedFileFingerprint(File(record.targetId)) ?: return false
        if (!record.matchesTarget(currentTarget)) return false
        val source = target.copy(id = record.sourceId, displayName = File(record.sourceId).name,
            fileIdentity = record.sourceIdentity)
        // Discovery can acknowledge a completed copy, but cannot invent a live deletion owner.
        if (owner == FileCopyCleanupOwner.RECONCILIATION &&
            storagePathState(File(record.sourceId)) != StoragePathState.MISSING) return false
        if (owner == FileCopyCleanupOwner.LIVE_ACCEPTED_OPERATION) {
            if (cleanupMovedSourceAfterVerifiedCopy(context, source, target) != VerifiedMoveCommitResult.MOVED) return false
        } else if (!confirmMissingFileRecordingDurable(File(record.sourceId))) return false
        for (raw in pendingDeletionEntries(context)) {
            if (pendingDeletionSuppressedId(raw) != record.sourceId) continue
            val intent = decodePendingDeletionIntent(raw) ?: return false
            val claim = deletionClaimFile(intent) ?: return false
            if (storagePathState(claim) != StoragePathState.MISSING) return false
        }
        if (record.purpose == FileCopyPurpose.STAGING &&
            !removeVerifiedExportStaging(context, RecordingStorageType.FILE, record.sourceId, record.sourceFingerprint())) {
            return false
        }
        if (!removePendingDeletionLocked(context, record.sourceId)) return false
        FileCopyPublications.replace(context, record, null)
        return true
    }

    private fun cleanupMovedSourceAfterVerifiedCopy(
        context: Context,
        source: RecordingEntity,
        target: RecordingEntity,
    ): VerifiedMoveCommitResult {
        fun failedCleanupResult(): VerifiedMoveCommitResult = verifiedMoveCommitResult(
            targetIdentityCurrent = recordingContentIdentityMatches(context, target),
            sourceCleanupComplete = false,
        )

        if (!recordingContentIdentityMatches(context, target)) {
            return VerifiedMoveCommitResult.TARGET_CHANGED
        }
        val state = recordingAssetState(context, source)
        val sameContent = state == RecordingAssetState.PRESENT && recordingsHaveSameContent(context, source, target)
        return when (moveSourceCleanupAction(state, sameContent)) {
            MoveSourceCleanupAction.COMPLETE -> {
                if (recordingContentIdentityMatches(context, target)) VerifiedMoveCommitResult.MOVED
                else VerifiedMoveCommitResult.TARGET_CHANGED
            }
            MoveSourceCleanupAction.KEEP_SOURCE -> failedCleanupResult()
            MoveSourceCleanupAction.DELETE_SOURCE -> {
                val intent = createMovePendingDeletionIntent(context, source, target)
                    ?: return failedCleanupResult()
                if (!putPendingDeletionLocked(context, intent)) return failedCleanupResult()
                if (source.storageType != RecordingStorageType.FILE) {
                    val sourceCurrent = pendingDeletionMatchesCurrentAsset(context, source, intent)
                    val targetCurrent = pendingDeletionMoveTargetMatchesCurrentAsset(context, intent)
                    if (!sourceCurrent || !targetCurrent) {
                        removePendingDeletionLocked(context, source.id)
                        return if (!targetCurrent) VerifiedMoveCommitResult.TARGET_CHANGED
                        else VerifiedMoveCommitResult.SOURCE_CLEANUP_FAILED
                    }
                    if (!deleteVerifiedRecordingAsset(context, source) {
                            pendingDeletionMatchesCurrentAsset(context, source, intent) &&
                                pendingDeletionMoveTargetMatchesCurrentAsset(context, intent)
                        }
                    ) return failedCleanupResult()
                    // Physical deletion is never replayed for provider assets. The phase marker
                    // lets restart cleanup retire metadata immediately when it can be persisted.
                    putPendingDeletionLocked(context, intent.copy(assetDeleted = true))
                    VerifiedMoveCommitResult.MOVED
                } else {
                    when (
                        deleteClaimedFile(intent,
                            restoreMove = { claim, target -> moveClaimForRecovery(context, claim, target) }) {
                            pendingDeletionMoveTargetMatchesCurrentAsset(context, intent)
                        }
                    ) {
                        FileDeletionClaimResult.DELETED -> {
                            // Best effort phase marker. The planned intent is still safe if this
                            // write fails because replay understands missing/reused paths.
                            putPendingDeletionLocked(context, intent.copy(assetDeleted = true))
                            VerifiedMoveCommitResult.MOVED
                        }
                        FileDeletionClaimResult.MISMATCH_PRESERVED -> {
                            removePendingDeletionLocked(context, source.id)
                            failedCleanupResult()
                        }
                        FileDeletionClaimResult.RETRY -> failedCleanupResult()
                    }
                }
            }
        }
    }

    data class MoveResult(
        val moved: Int = 0,
        val skipped: Int = 0,
        val failed: Int = 0,
        val cleanupFailed: Int = 0,
    ) {
        val hasFailures: Boolean
            get() = failed > 0 || cleanupFailed > 0
    }
}

internal fun scanForMovableRecording(
    recordings: List<RecordingEntity>,
    targetDirectoryId: String,
    pendingDeletionIds: Set<String>,
    nowMillis: Long,
    mutationIsActive: (String) -> Boolean,
    assetState: (RecordingEntity) -> RecordingAssetState,
    destructiveIdentityMatches: (RecordingEntity) -> Boolean,
    collectUpdate: (RecordingEntity) -> Unit,
    pendingOutputCleanupIds: Set<String> = emptySet(),
): Boolean {
    for (recording in recordings) {
        if (!isRecordingEligibleForMove(recording.id, pendingDeletionIds, pendingOutputCleanupIds)) continue
        if (mutationIsActive(recording.id)) continue
        if (recording.directoryId == targetDirectoryId) continue
        var movable = false
        val updated = when (assetState(recording)) {
            RecordingAssetState.PRESENT -> {
                val present = markRecordingPresent(recording, nowMillis)
                movable = destructiveIdentityMatches(present)
                present
            }
            RecordingAssetState.MISSING -> markRecordingMissing(recording, nowMillis)
            RecordingAssetState.UNAVAILABLE -> recording
        }
        if (updated != recording) collectUpdate(updated)
        // This is only availability; full reconciliation and actual Move retain their own checks.
        if (movable) return true
    }
    return false
}

internal fun recordingNeedsFallbackAssetProbe(
    directoryId: String,
    reconciledOrProtectedDirectoryIds: Set<String>,
): Boolean = directoryId !in reconciledOrProtectedDirectoryIds

internal fun shouldMigrateLegacyAppStorage(
    configuredTreeSelected: Boolean,
    legacyDirectoryId: String,
    targetDirectoryId: String,
): Boolean = !configuredTreeSelected && legacyDirectoryId != targetDirectoryId

internal enum class MoveSourceCleanupAction { DELETE_SOURCE, COMPLETE, KEEP_SOURCE }

internal fun moveSourceCleanupAction(
    assetState: RecordingAssetState,
    sameContentAsVerifiedTarget: Boolean,
): MoveSourceCleanupAction = when (assetState) {
    RecordingAssetState.MISSING -> MoveSourceCleanupAction.COMPLETE
    RecordingAssetState.UNAVAILABLE -> MoveSourceCleanupAction.KEEP_SOURCE
    RecordingAssetState.PRESENT -> if (sameContentAsVerifiedTarget) {
        MoveSourceCleanupAction.DELETE_SOURCE
    } else {
        MoveSourceCleanupAction.KEEP_SOURCE
    }
}

private const val PENDING_DELETION_V1_PREFIX = "v1|"
private const val PENDING_DELETION_V2_PREFIX = "v2|"
private const val PENDING_DELETION_V3_PREFIX = "v3|"
private const val PENDING_DELETION_V4_PREFIX = "v4|"
internal const val DELETION_CLAIM_PREFIX = ".reverb-delete-"
private const val DELETION_CLAIM_SUFFIX = ".pending"

internal data class PendingDeletionIntent(
    val id: String,
    val byteCount: Long,
    val sha256Hex: String,
    val assetDeleted: Boolean,
    val storageType: RecordingStorageType? = null,
    val claimToken: String? = null,
    val fileIdentity: String? = null,
    val moveTargetStorageType: RecordingStorageType? = null,
    val moveTargetId: String? = null,
    val moveTargetIdentity: String? = null,
)

internal enum class RecordingDeletionProof { MATCH, MISMATCH, IDENTITY_UNVERIFIED, UNAVAILABLE }

/** A stable read can prove different bytes; an unavailable read cannot. */
internal fun observeRecordingDeletionProof(
    original: PendingDeletionIntent,
    failureObserved: ((Throwable) -> Unit)? = null,
    readStableDigest: () -> CopyDigest?,
): RecordingDeletionProof = runCatching {
    val digest = readStableDigest() ?: return@runCatching RecordingDeletionProof.UNAVAILABLE
    if (pendingDeletionMatchesDigest(original, digest.byteCount, digest.sha256.toHexString())) {
        RecordingDeletionProof.MATCH
    } else RecordingDeletionProof.MISMATCH
}.onFailure { failureObserved?.invoke(it) }.getOrDefault(RecordingDeletionProof.UNAVAILABLE)

internal fun recordingDeletionProofFailureReason(proof: RecordingDeletionProof): RecordingDeletionFailureReason = when (proof) {
    RecordingDeletionProof.MISMATCH -> RecordingDeletionFailureReason.IDENTITY_CHANGED
    RecordingDeletionProof.IDENTITY_UNVERIFIED -> RecordingDeletionFailureReason.IDENTITY_UNVERIFIED
    else -> RecordingDeletionFailureReason.VERIFICATION_FAILED
}

/** Failure-only metadata diagnosis: this observation can never authorize a read or deletion. */
internal fun diagnoseUnavailableDeletionProof(
    proof: RecordingDeletionProof,
    originalIdentity: String,
    readCurrentIdentity: () -> String,
): RecordingDeletionProof {
    if (proof != RecordingDeletionProof.UNAVAILABLE) return proof
    val incompatible = runCatching {
        providerRecordingIdentitiesRejectCompatibility(originalIdentity, readCurrentIdentity())
    }.getOrDefault(false)
    return if (incompatible) RecordingDeletionProof.IDENTITY_UNVERIFIED else RecordingDeletionProof.UNAVAILABLE
}

/** Return only the original proof; a post-prompt read must never authorize replacement bytes. */
internal fun revalidateConsentedDeletionIntent(
    selectedId: String,
    original: PendingDeletionIntent,
    originalContentStillMatches: () -> Boolean,
): PendingDeletionIntent? = original.takeIf {
    it.id == selectedId && !it.assetDeleted && originalContentStillMatches()
}

internal fun encodePendingDeletionIntent(intent: PendingDeletionIntent): String {
    val id = encodePendingDeletionField(intent.id)
    if (pendingDeletionHasAnyMoveTargetField(intent)) {
        val sourceStorage = intent.storageType ?: return ""
        val targetStorage = intent.moveTargetStorageType ?: return ""
        val targetId = intent.moveTargetId?.takeIf { it.isNotBlank() } ?: return ""
        val targetIdentity = intent.moveTargetIdentity?.takeIf { it.isNotBlank() } ?: return ""
        if (sourceStorage == RecordingStorageType.FILE &&
            (intent.claimToken.isNullOrBlank() || intent.fileIdentity.isNullOrBlank())
        ) return ""
        if (sourceStorage != RecordingStorageType.FILE &&
            (!intent.claimToken.isNullOrBlank() || !intent.fileIdentity.isNullOrBlank())
        ) return ""
        return buildString {
            append(PENDING_DELETION_V4_PREFIX)
            append(id).append('|')
            append(intent.byteCount).append('|')
            append(intent.sha256Hex.lowercase()).append('|')
            append(if (intent.assetDeleted) '1' else '0').append('|')
            append(sourceStorage.storageCode.toInt()).append('|')
            append(intent.claimToken.orEmpty()).append('|')
            append(intent.fileIdentity?.let(::encodePendingDeletionField).orEmpty()).append('|')
            append(targetStorage.storageCode.toInt()).append('|')
            append(encodePendingDeletionField(targetId)).append('|')
            append(encodePendingDeletionField(targetIdentity))
        }
    }
    if (intent.storageType == null && intent.claimToken == null && intent.fileIdentity == null) {
        return buildString {
            append(PENDING_DELETION_V1_PREFIX)
            append(id).append('|')
            append(intent.byteCount).append('|')
            append(intent.sha256Hex.lowercase()).append('|')
            append(if (intent.assetDeleted) '1' else '0')
        }
    }
    val storage = intent.storageType ?: return ""
    val token = intent.claimToken.orEmpty()
    return buildString {
        append(PENDING_DELETION_V3_PREFIX)
        append(id).append('|')
        append(intent.byteCount).append('|')
        append(intent.sha256Hex.lowercase()).append('|')
        append(if (intent.assetDeleted) '1' else '0').append('|')
        append(storage.storageCode.toInt()).append('|')
        append(token).append('|')
        append(intent.fileIdentity?.let(::encodePendingDeletionField).orEmpty())
    }
}

private fun encodePendingDeletionField(value: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

private fun decodePendingDeletionField(value: String): String? =
    runCatching { String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8) }
        .getOrNull()?.takeIf { it.isNotBlank() }

internal fun pendingDeletionTargetsHaveManagedFileAuthority(
    intent: PendingDeletionIntent,
    managedDirectoryIds: Set<String>,
): Boolean {
    if (intent.storageType == RecordingStorageType.FILE &&
        !recordingFileStorageIdIsManaged(intent.id, managedDirectoryIds)
    ) {
        return false
    }
    if (intent.moveTargetStorageType == RecordingStorageType.FILE) {
        val targetId = intent.moveTargetId ?: return false
        if (!recordingFileStorageIdIsManaged(targetId, managedDirectoryIds)) return false
    }
    return true
}

internal fun pendingDeletionHasAnyMoveTargetField(intent: PendingDeletionIntent): Boolean =
    intent.moveTargetStorageType != null || intent.moveTargetId != null || intent.moveTargetIdentity != null


internal fun decodePendingDeletionIntent(raw: String): PendingDeletionIntent? {
    val parts = raw.split('|')
    val version = parts.firstOrNull() ?: return null
    val expectedSize = when (version) {
        "v1" -> 5
        "v2", "v3" -> 8
        "v4" -> 11
        else -> return null
    }
    if (parts.size != expectedSize) return null

    val base = decodePendingDeletionBase(parts) ?: return null
    if (version == "v1") return base

    val sourceStorage = decodePendingDeletionStorageType(version, parts[5]) ?: return null
    if (!recordingStorageIdIsValid(sourceStorage, base.id)) return null
    val claimToken: String?
    val sourceIdentity: String?
    if (sourceStorage == RecordingStorageType.FILE) {
        claimToken = parts[6].takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
            ?: return null
        sourceIdentity = decodePendingDeletionField(parts[7]) ?: return null
    } else {
        if (version != "v4" || parts[6].isNotBlank() || parts[7].isNotBlank()) return null
        claimToken = null
        sourceIdentity = null
    }

    val withSource = base.copy(
        storageType = sourceStorage,
        claimToken = claimToken,
        fileIdentity = sourceIdentity,
    )
    if (version != "v4") return withSource.takeIf { sourceStorage == RecordingStorageType.FILE }

    val targetStorage = RecordingStorageType.fromStorageCode(parts[8].toIntOrNull() ?: return null)
        ?: return null
    val targetId = decodePendingDeletionField(parts[9]) ?: return null
    if (!recordingStorageIdIsValid(targetStorage, targetId)) return null
    val targetIdentity = decodePendingDeletionField(parts[10]) ?: return null
    return withSource.copy(
        moveTargetStorageType = targetStorage,
        moveTargetId = targetId,
        moveTargetIdentity = targetIdentity,
    )
}

private fun decodePendingDeletionBase(parts: List<String>): PendingDeletionIntent? {
    val id = decodePendingDeletionField(parts[1]) ?: return null
    val byteCount = parts[2].toLongOrNull()?.takeIf { it > 0L } ?: return null
    val sha256 = parts[3].lowercase()
    if (sha256.length != 64 || sha256.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    val deleted = when (parts[4]) {
        "0" -> false
        "1" -> true
        else -> return null
    }
    return PendingDeletionIntent(id, byteCount, sha256, deleted)
}

private fun decodePendingDeletionStorageType(version: String, value: String): RecordingStorageType? =
    when (version) {
        "v2" -> RecordingStorageType.fromLegacyName(value)
        "v3", "v4" -> value.toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
        else -> null
    }

private fun isEncodedPendingDeletionEntry(raw: String): Boolean =
    raw.startsWith(PENDING_DELETION_V1_PREFIX) ||
    raw.startsWith(PENDING_DELETION_V2_PREFIX) ||
    raw.startsWith(PENDING_DELETION_V3_PREFIX) ||
    raw.startsWith(PENDING_DELETION_V4_PREFIX)

private fun looksLikeVersionedPendingDeletionEntry(raw: String): Boolean {
    if (!raw.startsWith('v')) return false
    val separator = raw.indexOf('|')
    if (separator <= 1) return false
    return raw.substring(1, separator).all(Char::isDigit)
}

internal fun pendingDeletionSuppressedId(raw: String): String? {
    if (!isEncodedPendingDeletionEntry(raw)) {
        return raw.takeIf { it.isNotBlank() && !looksLikeVersionedPendingDeletionEntry(it) }
    }
    // All recognized versions start with a three-character prefix and the encoded ID.
    // Suppression needs no digest/identity/token authority, including for torn records.
    val end = raw.indexOf('|', startIndex = PENDING_DELETION_V1_PREFIX.length)
        .let { if (it < 0) raw.length else it }
    return decodePendingDeletionField(raw.substring(PENDING_DELETION_V1_PREFIX.length, end))
}

internal fun tornPendingDeletionFileSourceId(raw: String): String? {
    if (decodePendingDeletionIntent(raw) != null) return null
    val parts = raw.split('|')
    if (parts.size < 6) return null
    val storageType = decodePendingDeletionStorageType(parts[0], parts[5])
    if (storageType != RecordingStorageType.FILE) return null
    val sourceId = decodePendingDeletionField(parts[1]) ?: return null
    val source = File(sourceId)
    return sourceId.takeIf { source.isAbsolute && source.parentFile != null }
}

private fun pendingDeletionOwnsClaimPath(rawEntries: Set<String>, claimPath: String): Boolean =
    rawEntries.any { raw ->
        decodePendingDeletionIntent(raw)?.let(::deletionClaimFile)?.absolutePath == claimPath
    }

internal fun tornPendingDeletionSourceHasManagedFileAuthority(
    sourceId: String,
    managedDirectoryIds: Set<String>,
): Boolean = recordingFileStorageIdIsManaged(sourceId, managedDirectoryIds)

private fun preserveTornPendingDeletionClaims(
    context: Context,
    raw: String,
    pendingDeletionSnapshot: Set<String>,
): Boolean {
    val sourceId = tornPendingDeletionFileSourceId(raw) ?: return true
    if (!tornPendingDeletionSourceHasManagedFileAuthority(
            sourceId,
            managedRecordingFileDirectoryIds(context),
        )
    ) {
        // Keep the torn record as suppression-only evidence, but never inspect or rename claim
        // files beneath an arbitrary absolute directory recovered from malformed metadata.
        return false
    }
    return preserveOrphanedDeletionClaims(sourceId,
        restoreMove = { claim, target -> moveClaimForRecovery(context, claim, target) }) { claim ->
        pendingDeletionOwnsClaimPath(pendingDeletionSnapshot, claim.absolutePath) ||
            pendingOutputCleanupOwnsClaimPath(context, claim.absolutePath)
    }
}

internal fun preserveOrphanedDeletionClaims(
    sourceId: String,
    restoreMove: (File, File) -> Unit = ::moveFileWithoutOverwrite,
    claimOwnedByValidJournal: (File) -> Boolean,
): Boolean {
    val source = File(sourceId)
    val parent = source.parentFile ?: return false
    val files = parent.listFiles() ?: return if (storagePathState(parent) == StoragePathState.MISSING) {
        confirmMissingFileRecordingDurable(parent)
    } else {
        false
    }
    for (claim in files) {
        if (!isDeletionClaimFileName(claim.name)) continue
        val observation = observeStoragePath(claim)
        when (observation.state) {
            StoragePathState.MISSING -> continue
            StoragePathState.UNAVAILABLE -> return false
            StoragePathState.PRESENT -> if (!observation.isRegularFile) return false
        }
        if (claimOwnedByValidJournal(claim)) continue
        if (!publishOrphanedDeletionClaim(source, claim, restoreMove)) return false
    }
    // A missing claim is safe evidence only after its parent directory is synced. This also
    // makes every claim -> visible-recovery rename above crash-stable before suppression drops.
    return confirmFileDirectoryStateDurable(source)
}

internal fun deletionClaimTokenFromFileName(name: String): String? {
    if (!name.startsWith(DELETION_CLAIM_PREFIX) || !name.endsWith(DELETION_CLAIM_SUFFIX)) return null
    val token = name.removePrefix(DELETION_CLAIM_PREFIX).removeSuffix(DELETION_CLAIM_SUFFIX)
    if (token.length != 36) return null
    val parsed = runCatching { UUID.fromString(token) }.getOrNull() ?: return null
    return token.takeIf { parsed.toString().equals(token, ignoreCase = true) }
}

internal fun isDeletionClaimFileName(name: String): Boolean =
    deletionClaimTokenFromFileName(name) != null

private fun publishOrphanedDeletionClaim(source: File, claim: File, restoreMove: (File, File) -> Unit): Boolean {
    val parent = source.parentFile ?: claim.parentFile ?: return false
    val extension = source.name.substringAfterLast('.', "").takeIf { it.isNotBlank() }
    val suffix = extension?.let { ".$it" }.orEmpty()
    val tokenLabel = deletionClaimTokenFromFileName(claim.name)?.take(8) ?: return false
    val base = "recovered-delete-journal-${System.currentTimeMillis()}-$tokenLabel"
    for (index in 0 until 10_000) {
        val candidateName = if (index == 0) "$base$suffix" else "$base-$index$suffix"
        val candidate = File(parent, candidateName)
        try {
            restoreMove(claim, candidate)
            return confirmFileDirectoryStateDurable(candidate)
        } catch (_: FileAlreadyExistsException) {
            continue
        } catch (error: IOException) {
            Log.w("RecordingRepository", "Unable to publish orphaned deletion claim: ${claim.absolutePath}", error)
            return false
        } catch (error: SecurityException) {
            Log.w("RecordingRepository", "Unable to publish orphaned deletion claim: ${claim.absolutePath}", error)
            return false
        }
    }
    return false
}

internal fun pendingDeletionMatchesDigest(
    intent: PendingDeletionIntent,
    byteCount: Long,
    sha256Hex: String,
): Boolean = intent.byteCount == byteCount && intent.sha256Hex.equals(sha256Hex, ignoreCase = true)

/** Destructive FILE target authority always rereads bytes, even with a warm revision cache. */
internal fun pendingFileDeletionMoveTargetIsCurrent(
    intent: PendingDeletionIntent,
    readFingerprint: (File) -> StableOutputFingerprint? = ::readStableFileOutputFingerprint,
): Boolean {
    if (intent.moveTargetStorageType != RecordingStorageType.FILE) return false
    val id = intent.moveTargetId?.takeIf { it.isNotBlank() } ?: return false
    val identity = intent.moveTargetIdentity?.takeIf { it.isNotBlank() } ?: return false
    val current = readFingerprint(File(id)) ?: return false
    return fileIdentityMatches(identity, current.fileKey.orEmpty()) &&
        pendingDeletionMatchesDigest(intent, current.digest.byteCount, current.digest.sha256.toHexString())
}

internal enum class FileDeletionClaimResult { DELETED, MISMATCH_PRESERVED, RETRY }

internal fun claimedFileReplayRetiresCatalog(result: FileDeletionClaimResult): Boolean =
    result == FileDeletionClaimResult.DELETED

internal enum class ClaimedFileReplayAction { REPLAY, NO_CLAIM, WAIT }

internal fun claimedFileReplayAction(observation: StoragePathObservation): ClaimedFileReplayAction =
    when (observation.state) {
        StoragePathState.MISSING -> ClaimedFileReplayAction.NO_CLAIM
        StoragePathState.UNAVAILABLE -> ClaimedFileReplayAction.WAIT
        StoragePathState.PRESENT -> if (observation.isRegularFile) {
            ClaimedFileReplayAction.REPLAY
        } else {
            ClaimedFileReplayAction.WAIT
        }
    }

internal fun deletionClaimFile(intent: PendingDeletionIntent): File? {
    if (intent.storageType != RecordingStorageType.FILE) return null
    val token = intent.claimToken ?: return null
    val source = File(intent.id)
    val parent = source.parentFile ?: return null
    return File(parent, "$DELETION_CLAIM_PREFIX$token$DELETION_CLAIM_SUFFIX")
}

internal fun deleteClaimedFile(
    intent: PendingDeletionIntent,
    restoreMove: (File, File) -> Unit = ::moveFileWithoutOverwrite,
    failureObserved: ((Throwable) -> Unit)? = null,
    moveTargetStillCurrent: (() -> Boolean)? = null,
): FileDeletionClaimResult {
    val source = File(intent.id)
    val claim = deletionClaimFile(intent) ?: return FileDeletionClaimResult.RETRY
    fun replayExistingClaim() = when (claimedFileReplayAction(observeStoragePath(claim))) {
        ClaimedFileReplayAction.REPLAY -> replayClaimedFileDeletion(
            intent = intent,
            claim = claim,
            restoreMove = restoreMove,
            failureObserved = failureObserved,
            moveTargetStillCurrent = moveTargetStillCurrent,
        )
        ClaimedFileReplayAction.NO_CLAIM,
        ClaimedFileReplayAction.WAIT,
        -> FileDeletionClaimResult.RETRY
    }
    try {
        Files.move(source.toPath(), claim.toPath())
        if (!confirmFileDirectoryStateDurable(source)) return FileDeletionClaimResult.RETRY
    } catch (_: NoSuchFileException) {
        return replayExistingClaim()
    } catch (_: FileAlreadyExistsException) {
        return replayExistingClaim()
    } catch (error: IOException) {
        failureObserved?.invoke(error)
        Log.w("RecordingRepository", "Unable to atomically claim recording for deletion: ${intent.id}", error)
        return FileDeletionClaimResult.RETRY
    } catch (error: SecurityException) {
        failureObserved?.invoke(error)
        Log.w("RecordingRepository", "Unable to atomically claim recording for deletion: ${intent.id}", error)
        return FileDeletionClaimResult.RETRY
    }
    return replayClaimedFileDeletion(
        intent = intent,
        claim = claim,
        restoreMove = restoreMove,
        failureObserved = failureObserved,
        moveTargetStillCurrent = moveTargetStillCurrent,
    )
}

internal fun deletionClaimIdentityHasPinnedDescriptorAuthority(identity: String): Boolean {
    val parts = identity.split(':')
    return parts.size == 6 && parts[0] == "stat" &&
        parts.drop(1).all { component -> component.toLongOrNull() != null }
}

internal fun readStableDeletionClaimFingerprint(
    file: File,
    expectedIdentity: String,
): StableOutputFingerprint? {
    if (!deletionClaimIdentityHasPinnedDescriptorAuthority(expectedIdentity)) return null
    return readStableFileOutputFingerprint(file)
}

internal fun replayClaimedFileDeletion(
    intent: PendingDeletionIntent,
    claim: File? = deletionClaimFile(intent),
    readClaimFingerprint: (File, String) -> StableOutputFingerprint? = ::readStableDeletionClaimFingerprint,
    identityBeforeDelete: (File) -> String = ::resolveFileIdentity,
    restoreMove: (File, File) -> Unit = ::moveFileWithoutOverwrite,
    restoreMismatchedClaim: Boolean = true,
    failureObserved: ((Throwable) -> Unit)? = null,
    moveTargetStillCurrent: (() -> Boolean)? = null,
): FileDeletionClaimResult {
    val resolvedClaim = claim ?: return FileDeletionClaimResult.RETRY
    val expectedIdentity = intent.fileIdentity ?: return FileDeletionClaimResult.RETRY
    fun preserveMismatch(): FileDeletionClaimResult {
        // A recovery copy may retire its existing claim, but target loss cannot recursively publish another copy.
        if (!restoreMismatchedClaim) return FileDeletionClaimResult.RETRY
        val preserved = restoreOrPublishMismatchedClaim(intent, resolvedClaim, restoreMove)
        return if (preserved) FileDeletionClaimResult.MISMATCH_PRESERVED else FileDeletionClaimResult.RETRY
    }
    if (!deletionClaimIdentityHasPinnedDescriptorAuthority(expectedIdentity)) {
        return preserveMismatch()
    }
    val verifiedClaim = readClaimFingerprint(resolvedClaim, expectedIdentity)
        ?: return FileDeletionClaimResult.RETRY
    val verifiedIdentity = verifiedClaim.fileKey ?: return FileDeletionClaimResult.RETRY
    if (!sameFileObjectAcrossRename(expectedIdentity, verifiedIdentity) ||
        !pendingDeletionMatchesDigest(
            intent,
            verifiedClaim.digest.byteCount,
            verifiedClaim.digest.sha256.toHexString(),
        )
    ) {
        return preserveMismatch()
    }
    if (pendingDeletionHasAnyMoveTargetField(intent)) {
        val targetStillCurrent = runCatching { moveTargetStillCurrent?.invoke() == true }.getOrDefault(false)
        if (!targetStillCurrent) {
            return preserveMismatch()
        }
    }
    val currentIdentity = runCatching { identityBeforeDelete(resolvedClaim) }.getOrDefault("")
    if (!fileIdentityMatches(verifiedIdentity, currentIdentity)) {
        return preserveMismatch()
    }
    return try {
        if (!Files.deleteIfExists(resolvedClaim.toPath())) return FileDeletionClaimResult.RETRY
        if (!confirmFileDirectoryStateDurable(resolvedClaim)) return FileDeletionClaimResult.RETRY
        FileDeletionClaimResult.DELETED
    } catch (error: IOException) {
        failureObserved?.invoke(error)
        Log.w("RecordingRepository", "Unable to delete claimed recording: ${resolvedClaim.absolutePath}", error)
        FileDeletionClaimResult.RETRY
    } catch (error: SecurityException) {
        failureObserved?.invoke(error)
        Log.w("RecordingRepository", "Unable to delete claimed recording: ${resolvedClaim.absolutePath}", error)
        FileDeletionClaimResult.RETRY
    }
}

private fun restoreOrPublishMismatchedClaim(
    intent: PendingDeletionIntent,
    claim: File,
    restoreMove: (File, File) -> Unit,
): Boolean {
    val original = File(intent.id)
    try {
        restoreMove(claim, original)
        return confirmFileDirectoryStateDurable(original)
    } catch (_: FileAlreadyExistsException) {
        // A new object now owns the original path. Preserve the claimed replacement under
        // a visible recovery name rather than overwriting either object.
    } catch (_: IOException) {
        // Fall through to a separate recovery filename.
    } catch (_: SecurityException) {
        // Fall through to a separate recovery filename.
    }

    val parent = original.parentFile ?: claim.parentFile ?: return false
    val extension = original.name.substringAfterLast('.', "").takeIf { it.isNotBlank() }
    val suffix = extension?.let { ".$it" }.orEmpty()
    val base = "recovered-delete-race-${System.currentTimeMillis()}-${intent.claimToken?.take(8).orEmpty()}"
    var index = 0
    while (index < 10_000) {
        val candidateName = if (index == 0) "$base$suffix" else "$base-$index$suffix"
        val candidate = File(parent, candidateName)
        try {
            restoreMove(claim, candidate)
            return confirmFileDirectoryStateDurable(candidate)
        } catch (_: FileAlreadyExistsException) {
            index++
        } catch (error: IOException) {
            Log.w("RecordingRepository", "Unable to publish mismatched deletion claim: ${claim.absolutePath}", error)
            return false
        } catch (error: SecurityException) {
            Log.w("RecordingRepository", "Unable to publish mismatched deletion claim: ${claim.absolutePath}", error)
            return false
        }
    }
    return false
}

internal enum class PendingDeletionReplayAction { WAIT, ABANDON_INTENT, CLEAN_CATALOG }

internal fun pendingDeletionReplayAction(
    intent: PendingDeletionIntent,
    assetState: RecordingAssetState,
): PendingDeletionReplayAction = when {
    assetState == RecordingAssetState.UNAVAILABLE -> PendingDeletionReplayAction.WAIT
    assetState == RecordingAssetState.PRESENT -> PendingDeletionReplayAction.ABANDON_INTENT
    intent.assetDeleted -> PendingDeletionReplayAction.CLEAN_CATALOG
    else -> PendingDeletionReplayAction.CLEAN_CATALOG
}

internal fun ByteArray.toHexString(): String {
    val digits = "0123456789abcdef"
    val encoded = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xff
        encoded[index * 2] = digits[value ushr 4]
        encoded[index * 2 + 1] = digits[value and 0x0f]
    }
    return String(encoded)
}

internal fun isRecordingEligibleForMove(
    id: String,
    pendingDeletionIds: Set<String>,
    pendingOutputCleanupIds: Set<String> = emptySet(),
): Boolean = id !in pendingDeletionIds && id !in pendingOutputCleanupIds

internal fun recordingCatalogIdentityIsCurrent(
    stableIdentityAvailable: Boolean,
    currentIdentityMatches: Boolean,
): Boolean = stableIdentityAvailable && currentIdentityMatches

internal fun recordingCatalogPostconditionIsCurrent(
    stableIdentityAvailable: Boolean,
    currentIdentityMatches: Boolean,
    currentDisplayNameMatches: Boolean,
): Boolean = recordingCatalogIdentityIsCurrent(stableIdentityAvailable, currentIdentityMatches) &&
    currentDisplayNameMatches

internal data class RecordingCatalogPostconditionObservation(
    val identityMatches: Boolean,
    val displayNameMatches: Boolean,
)

internal fun recordingCatalogPostconditionObservation(
    context: Context,
    recording: RecordingEntity,
): RecordingCatalogPostconditionObservation = when (recording.storageType) {
    RecordingStorageType.FILE -> RecordingCatalogPostconditionObservation(
        identityMatches = recordingFileIdentityMatches(recording),
        displayNameMatches = File(recording.id).name == recording.displayName,
    )
    RecordingStorageType.DOCUMENT,
    RecordingStorageType.MEDIASTORE,
    -> {
        val observed = resolveProviderCatalogObservation(
            context = context,
            storageType = recording.storageType,
            uri = Uri.parse(recording.id),
            preferredIdentity = recording.fileIdentity,
        )
        RecordingCatalogPostconditionObservation(
            identityMatches = observed != null &&
                providerRecordingIdentityMatches(recording.fileIdentity, observed.identity),
            displayNameMatches = observed?.displayName == recording.displayName,
        )
    }
}

internal enum class VerifiedMoveCommitResult { MOVED, SOURCE_CLEANUP_FAILED, TARGET_CHANGED }

internal fun verifiedMoveCommitResult(
    targetIdentityCurrent: Boolean,
    sourceCleanupComplete: Boolean,
): VerifiedMoveCommitResult = when {
    !targetIdentityCurrent -> VerifiedMoveCommitResult.TARGET_CHANGED
    !sourceCleanupComplete -> VerifiedMoveCommitResult.SOURCE_CLEANUP_FAILED
    else -> VerifiedMoveCommitResult.MOVED
}

internal inline fun finishCopiedMoveIntermediate(
    cleanup: () -> Boolean,
    targetStillCurrent: () -> Boolean,
): VerifiedMoveCommitResult = if (cleanup()) VerifiedMoveCommitResult.MOVED
else verifiedMoveCommitResult(targetIdentityCurrent = targetStillCurrent(), sourceCleanupComplete = false)

internal fun visibleCatalogRecordings(
    recordings: List<RecordingEntity>,
    pendingDeletionIds: Set<String> = emptySet(),
    pendingOutputCleanupIds: Set<String> = emptySet(),
): List<RecordingEntity> = recordings.filter { recording ->
    recording.id !in pendingDeletionIds && recording.id !in pendingOutputCleanupIds &&
        recording.missingSinceMillis == null
}

// Preserve existing opaque identity equality, but admit legacy birth normalization only
// when both unequal identities have the complete numeric stat shape.
internal fun recordingFileCatalogIdentityMatches(previous: String, current: String): Boolean =
    previous.isNotBlank() && current.isNotBlank() &&
        (previous == current ||
            (deletionClaimIdentityHasPinnedDescriptorAuthority(previous) &&
                deletionClaimIdentityHasPinnedDescriptorAuthority(current) &&
                fileIdentityMatches(previous, current)))

internal fun sameRecordingActionTarget(
    previous: RecordingEntity,
    current: RecordingEntity,
): Boolean {
    if (previous.id != current.id || previous.storageType != current.storageType) return false
    val previousIdentity = previous.fileIdentity
    val currentIdentity = current.fileIdentity
    if (previousIdentity.isNotBlank() || currentIdentity.isNotBlank()) {
        if (previousIdentity.isBlank() || currentIdentity.isBlank()) return false
        return when (previous.storageType) {
            RecordingStorageType.FILE -> recordingFileCatalogIdentityMatches(previousIdentity, currentIdentity)
            RecordingStorageType.DOCUMENT,
            RecordingStorageType.MEDIASTORE,
            -> providerRecordingIdentityMatches(previousIdentity, currentIdentity)
        }
    }
    // Legacy/provider rows without a stable identity may still be displayed, but never carry a
    // selection across a material metadata change that could indicate ID reuse.
    return previous.sizeBytes == current.sizeBytes &&
        previous.durationMillis == current.durationMillis &&
        previous.startedAtMillis == current.startedAtMillis
}

internal fun observedRecordingIsSameAsset(
    existing: RecordingEntity,
    observed: RecordingEntity,
): Boolean {
    if (existing.id != observed.id || existing.storageType != observed.storageType) return false
    val existingIdentity = existing.fileIdentity
    val observedIdentity = observed.fileIdentity
    return when (observed.storageType) {
        RecordingStorageType.FILE -> {
            // FILE reads/destructive actions independently pin and verify the inode. A blank
            // observation can therefore preserve a known identity across a transient stat failure.
            existingIdentity.isBlank() || observedIdentity.isBlank() ||
                recordingFileCatalogIdentityMatches(existingIdentity, observedIdentity)
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> when {
            existingIdentity.isBlank() -> true // One-time identity bootstrap / legacy row.
            observedIdentity.isBlank() -> false // Existing provider identity can no longer be proven.
            else -> providerRecordingIdentityMatches(existingIdentity, observedIdentity)
        }
    }
}

internal fun mergeObservedRecording(
    existing: RecordingEntity?,
    observed: RecordingEntity,
    nowMillis: Long,
): RecordingEntity {
    val sameAsset = existing?.let { observedRecordingIsSameAsset(it, observed) } ?: false
    val observedStorageType = observed.storageType
    val providerIdentityUnproven = existing != null &&
        existing.id == observed.id && existing.storageType == observed.storageType &&
        (observedStorageType == RecordingStorageType.DOCUMENT ||
            observedStorageType == RecordingStorageType.MEDIASTORE) &&
        existing.fileIdentity.isNotBlank() && observed.fileIdentity.isBlank()
    val metadataFallback = existing?.takeIf { sameAsset || providerIdentityUnproven }
    val waveformFallback = existing?.takeIf { current -> sameRecordingActionTarget(current, observed) }
    val merged = observed.copy(
        mimeType = observed.mimeType.takeIf { it.isNotBlank() } ?: metadataFallback?.mimeType.orEmpty(),
        durationMillis = observed.durationMillis.takeIf { it > 0L } ?: metadataFallback?.durationMillis ?: 0L,
        sizeBytes = observed.sizeBytes.takeIf { it > 0L } ?: metadataFallback?.sizeBytes ?: 0L,
        codecSummary = observed.codecSummary.takeIf { it.isNotBlank() } ?: metadataFallback?.codecSummary.orEmpty(),
        fileIdentity = when {
            observed.fileIdentity.isNotBlank() -> observed.fileIdentity
            sameAsset || providerIdentityUnproven -> metadataFallback?.fileIdentity.orEmpty()
            else -> ""
        },
        createdAtMillis = metadataFallback?.createdAtMillis ?: observed.createdAtMillis,
        lastSeenAtMillis = if (existing == null || existing.missingSinceMillis != null ||
            (!sameAsset && !providerIdentityUnproven)
        ) {
            nowMillis
        } else {
            existing.lastSeenAtMillis
        },
        missingSinceMillis = null,
    )
    val revision = recordingWaveformRevision(merged)
    val preserveWaveform = revision.isNotBlank() &&
        waveformFallback?.waveformRevision == revision &&
        isValidRecordingWaveformData(waveformFallback.waveformData)
    return merged.copy(
        waveformData = if (preserveWaveform) waveformFallback.waveformData else "",
        waveformRevision = if (preserveWaveform) revision else "",
    )
}

internal fun markRecordingPresent(
    recording: RecordingEntity,
    nowMillis: Long,
): RecordingEntity {
    return if (recording.missingSinceMillis == null) {
        recording
    } else {
        recording.copy(
            lastSeenAtMillis = nowMillis,
            missingSinceMillis = null,
        )
    }
}

internal fun markRecordingMissing(
    recording: RecordingEntity,
    nowMillis: Long,
): RecordingEntity {
    return if (recording.missingSinceMillis != null) {
        recording
    } else {
        recording.copy(missingSinceMillis = nowMillis)
    }
}

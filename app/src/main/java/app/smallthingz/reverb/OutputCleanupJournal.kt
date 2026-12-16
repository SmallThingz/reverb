package app.smallthingz.reverb

import app.smallthingz.reverb.OutputCleanupReplay.Step as Cleanup
import app.smallthingz.reverb.StorageReceipts.Effect as Receipt
import app.smallthingz.reverb.StorageReceipts.Query
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.core.net.toUri
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

private val outputCleanupJournalLock = Any()
private val verifiedExportStagingLock = Any()

internal data class PendingOutputCleanupRecord(
    val storageType: RecordingStorageType,
    val id: String,
    val byteCount: Long,
    val sha256Hex: String,
    val fileKey: String?,
    val providerIdentity: String? = null,
)

private data class PendingOutputCleanupEntry(
    val raw: String,
    val record: PendingOutputCleanupRecord,
)

internal data class StableOutputFingerprint(
    val digest: CopyDigest,
    val fileKey: String?,
    val providerIdentity: String?,
)

internal data class VerifiedExportStagingRecord(
    val storageType: RecordingStorageType,
    val id: String,
    val byteCount: Long,
    val sha256Hex: String,
    val fileKey: String?,
    val providerIdentity: String?,
    val finalDisplayName: String? = null,
    val jobId: String? = null,
)

internal data class VerifiedExportStagingRecovery(
    val fingerprint: StableOutputFingerprint,
    val finalDisplayName: String?,
    val legacyMarkers: Set<String> = emptySet(),
)

internal enum class OutputCleanupAssetState { PRESENT, MISSING, UNAVAILABLE }

internal fun providerOutputCleanupCompleted(observedState: OutputCleanupAssetState): Boolean =
    observedState == OutputCleanupAssetState.MISSING

internal inline fun providerDeleteAttemptCompleted(
    delete: () -> Unit,
    observeState: () -> OutputCleanupAssetState,
    onDeleteFailure: (Exception) -> Unit = {},
): Boolean {
    try {
        delete()
    } catch (error: Exception) {
        runCatching { onDeleteFailure(error) }
    }
    return providerOutputCleanupCompleted(observeState())
}

internal fun encodePendingOutputCleanupRecord(record: PendingOutputCleanupRecord) = with(record) {
    StorageReceipts.write(StorageReceipts.CLEANUP, 0, storageType.storageCode.toString(), id,
        byteCount.toString(), sha256Hex.lowercase(), fileKey, providerIdentity)
}

internal fun decodePendingOutputCleanupRecord(raw: String) =
    StorageReceipts.read(StorageReceipts.CLEANUP, raw) as PendingOutputCleanupRecord?

internal fun encodeVerifiedExportStagingRecord(record: VerifiedExportStagingRecord) = with(record) {
    StorageReceipts.write(StorageReceipts.STAGE, 0, storageType.storageCode.toString(), id,
        byteCount.toString(), sha256Hex.lowercase(), fileKey, providerIdentity, finalDisplayName, jobId)
}

internal fun decodeVerifiedExportStagingRecord(raw: String) =
    StorageReceipts.read(StorageReceipts.STAGE, raw) as VerifiedExportStagingRecord?

internal enum class PendingOutputCleanupMatch {
    EXACT,
    REPLACED,
    UNPROVEN,
}

internal fun classifyPendingOutputCleanup(
    record: PendingOutputCleanupRecord,
    byteCount: Long,
    sha256Hex: String,
    fileKey: String?,
    providerIdentity: String? = null,
): PendingOutputCleanupMatch = PendingOutputCleanupMatch.entries[StorageReceipts.matchProof(
    record.storageType.storageCode.toInt(),
    record.byteCount == byteCount && record.sha256Hex.equals(sha256Hex, ignoreCase = true), false,
    record.fileKey, record.providerIdentity, fileKey, providerIdentity,
)]

internal fun pendingOutputCleanupMatches(
    record: PendingOutputCleanupRecord,
    byteCount: Long,
    sha256Hex: String,
    fileKey: String?,
    providerIdentity: String? = null,
): Boolean = classifyPendingOutputCleanup(
    record, byteCount, sha256Hex, fileKey, providerIdentity,
) == PendingOutputCleanupMatch.EXACT

internal fun pendingFileOutputCleanupRequiresClaimReplay(record: PendingOutputCleanupRecord): Boolean =
    record.storageType == RecordingStorageType.FILE && !record.fileKey.isNullOrBlank()

internal fun pendingFileOutputCleanupHasDeleteAuthority(record: PendingOutputCleanupRecord): Boolean =
    record.storageType == RecordingStorageType.FILE &&
        record.fileKey?.let(::deletionClaimIdentityHasPinnedDescriptorAuthority) == true

// Only a suppression hint. Never grants deletion authority.
internal fun pendingOutputCleanupSuppressedId(raw: String) =
    StorageReceipts.read(StorageReceipts.SUPPRESSION, raw) as String?

internal fun pendingOutputCleanupIds(context: Context): Set<String> = synchronized(outputCleanupJournalLock) {
    pendingOutputCleanupEntriesLocked(context).mapNotNullTo(mutableSetOf(), ::pendingOutputCleanupSuppressedId)
}

private fun suppressionRecord(kind: Int, type: RecordingStorageType, id: String, digest: CopyDigest) =
    if (!StorageReceipts.admit(kind, type.storageCode.toInt(), digest.byteCount, id.isNotBlank(), false, false)) null
    else PendingOutputCleanupRecord(type, id, digest.byteCount, digest.sha256.toHexString(), null, null)

internal fun suppressionOnlyFileOutputRecord(id: String, digest: CopyDigest) =
    suppressionRecord(1, RecordingStorageType.FILE, id, digest)

internal fun suppressionOnlyProviderOutputRecord(storageType: RecordingStorageType, id: String, digest: CopyDigest) =
    suppressionRecord(2, storageType, id, digest)

// Deliberately omit object identity: suppress import without ever granting deletion authority.
internal fun suppressFileOutputWithoutDeletion(context: Context, id: String, digest: CopyDigest) =
    runOutputCleanupFailClosed {
        suppressionOnlyFileOutputRecord(id, digest)?.let { putPendingOutputCleanup(context, it) } != null
    }

internal fun suppressProviderOutputWithoutDeletion(
    context: Context, storageType: RecordingStorageType, id: String, digest: CopyDigest,
) = runOutputCleanupFailClosed {
    suppressionOnlyProviderOutputRecord(storageType, id, digest)?.let { putPendingOutputCleanup(context, it) } != null
}

/** Only a durable save's independently verified published output can retire its ambiguous-publication hiding. */
internal fun publishedMediaStoreSaveSuppressionEntries(
    entries: Set<String>,
    id: String,
    digest: CopyDigest,
): Set<String>? = publishedProviderSaveSuppressionEntries(entries, RecordingStorageType.MEDIASTORE, id, digest)

private fun publishedProviderSaveSuppressionEntries(
    entries: Set<String>,
    storageType: RecordingStorageType,
    id: String,
    digest: CopyDigest,
): Set<String>? {
    return StorageReceipts.select(Query.PUBLISHED, entries, id, storageType, digest = digest)?.retained
}

/** The durable save completion hook runs after catalog registration and the full output recheck. */
internal fun removePublishedMediaStoreSaveSuppression(
    context: Context,
    target: RecordingOutputTarget,
    fingerprint: StableOutputFingerprint,
): Boolean {
    if (target.storageType == RecordingStorageType.FILE) return true
    if (target.staging || !providerRecordingIdentityMatches(target.publishedIdentity, fingerprint.providerIdentity.orEmpty())) return false
    if (target.storageType == RecordingStorageType.DOCUMENT) {
        return removePublishedDocumentSaveSuppression(context, target, fingerprint)
    }
    return synchronized(outputCleanupJournalLock) {
        val current = pendingOutputCleanupEntriesLocked(context)
        val updated = publishedMediaStoreSaveSuppressionEntries(current, target.id, fingerprint.digest)
            ?: return@synchronized false
        writePendingOutputCleanupEntriesLocked(context, updated)
    }
}

private fun removePublishedDocumentSaveSuppression(
    context: Context,
    target: RecordingOutputTarget,
    fingerprint: StableOutputFingerprint,
): Boolean {
    val selected = pendingOutputCleanupRawEntries(context, target.id)
    if (selected.isEmpty()) return true
    val proof = readPublishedSaveCompletionProof(context, target, fingerprint, selected) ?: return false
    val current = target.copy(publishedIdentity = requireNotNull(proof.fingerprint.providerIdentity))
    return proof.retireSuppression(context, current)
}

internal class PublishedSaveCompletionProof(
    val fingerprint: StableOutputFingerprint,
    private val documentSuppression: Set<String>?,
) {
    fun retireSuppression(context: Context, target: RecordingOutputTarget): Boolean {
        val selected = documentSuppression ?: return removePublishedMediaStoreSaveSuppression(context, target, fingerprint)
        if (target.staging || !providerRecordingIdentityMatches(target.publishedIdentity, fingerprint.providerIdentity.orEmpty())) {
            return false
        }
        return synchronized(outputCleanupJournalLock) {
            val entries = pendingOutputCleanupEntriesLocked(context)
            if (pendingOutputCleanupRawEntriesForId(entries, target.id) != selected) return@synchronized false
            writePendingOutputCleanupEntriesLocked(context, entries - selected)
        }
    }
}

/** Snapshot the suppression record before the single fresh read used for terminal save proof. */
internal fun readPublishedSaveCompletionProof(
    context: Context,
    target: RecordingOutputTarget,
    expected: StableOutputFingerprint,
): PublishedSaveCompletionProof? = readPublishedSaveCompletionProof(context, target, expected,
    if (target.storageType == RecordingStorageType.DOCUMENT) pendingOutputCleanupRawEntries(context, target.id) else null)

private fun readPublishedSaveCompletionProof(
    context: Context,
    target: RecordingOutputTarget,
    expected: StableOutputFingerprint,
    documentSuppression: Set<String>?,
): PublishedSaveCompletionProof? {
    var current: StableOutputFingerprint? = null
    val accepted = StorageReceipts.effects(StorageReceipts.COMPLETION,
        target.storageType == RecordingStorageType.MEDIASTORE, documentSuppression != null,
        !documentSuppression.isNullOrEmpty()) { op ->
        when (Receipt.entries[op]) {
            Receipt.ELIGIBLE -> (publishedProviderSaveSuppressionEntries(requireNotNull(documentSuppression),
                target.storageType, target.id, expected.digest) != null).proof()
            Receipt.FRESH_PROOF -> {
                val read = readStableOutputFingerprint(context, target.storageType, target.id, expected.providerIdentity,
                    expectedByteCount = expected.digest.byteCount, allowNativeRevisionDrift = true) ?: return@effects 0
                current = read
                verifiedSaveOutputFingerprintMatches(target.storageType, expected, read).proof()
            }
            Receipt.RECEIPT -> providerRecordingIdentityMatches(expected.providerIdentity.orEmpty(),
                current?.providerIdentity.orEmpty()).proof()
            Receipt.AVAILABLE -> (!target.staging && target.uri?.toString() == target.id).proof()
            Receipt.SAME_TARGET -> providerRecordingIdentityMatches(target.publishedIdentity, expected.providerIdentity.orEmpty()).proof()
            Receipt.SAME_TREE -> documentRecordingBelongsToTree(target.id, target.directoryId).proof()
            Receipt.CATALOG -> {
                val identity = current?.providerIdentity ?: return@effects 0
                val metadata = resolveProviderCatalogObservation(context, target.storageType, requireNotNull(target.uri), identity)
                    ?: return@effects 0
                (metadata.displayName == target.displayName && providerRecordingIdentityMatches(identity, metadata.identity)).proof()
            }
            else -> error("Unexpected publication proof")
        }
    }
    return if (accepted == 1) PublishedSaveCompletionProof(requireNotNull(current), documentSuppression) else null
}

private fun stagingDigestMatches(record: VerifiedExportStagingRecord, fingerprint: StableOutputFingerprint): Boolean =
    record.byteCount == fingerprint.digest.byteCount &&
        record.sha256Hex.equals(fingerprint.digest.sha256.toHexString(), ignoreCase = true)

internal fun verifiedExportStagingRecordMatches(record: VerifiedExportStagingRecord, fingerprint: StableOutputFingerprint) =
    StorageReceipts.matchProof(record.storageType.storageCode.toInt(), stagingDigestMatches(record, fingerprint), false,
        record.fileKey, record.providerIdentity, fingerprint.fileKey, fingerprint.providerIdentity) == 0

internal fun verifiedProviderPublicationMatches(
    expected: StableOutputFingerprint,
    published: StableOutputFingerprint,
): Boolean = copyDigestMatches(expected.digest, published.digest) &&
    sameProviderObjectAcrossMutation(expected.providerIdentity, published.providerIdentity)

internal fun outputCleanupFingerprintForTarget(
    target: RecordingOutputTarget, verifiedFingerprint: StableOutputFingerprint,
): StableOutputFingerprint {
    val identity = target.publishedIdentity.takeIf { it.isNotBlank() } ?: return verifiedFingerprint
    return if (target.storageType == RecordingStorageType.FILE) StableOutputFingerprint(verifiedFingerprint.digest, identity, null)
    else StableOutputFingerprint(verifiedFingerprint.digest, null, identity)
}

private fun outputMatches(type: RecordingStorageType, expected: StableOutputFingerprint,
    actual: StableOutputFingerprint, publication: Boolean) =
    StorageReceipts.matchProof(type.storageCode.toInt(), copyDigestMatches(expected.digest, actual.digest), publication,
        expected.fileKey, expected.providerIdentity, actual.fileKey, actual.providerIdentity) == 0

internal fun stableOutputFingerprintMatches(
    storageType: RecordingStorageType, expected: StableOutputFingerprint, actual: StableOutputFingerprint,
) = outputMatches(storageType, expected, actual, false)

/** Revision upgrades require an independently verified full read. */
internal fun verifiedSaveOutputFingerprintMatches(
    storageType: RecordingStorageType, expected: StableOutputFingerprint, actual: StableOutputFingerprint,
) = outputMatches(storageType, expected, actual, true)

internal fun sameDocumentOutputObjectAndSize(before: String?, after: String?): Boolean {
    val first = before?.let(::parseDocumentNativeIdentity) ?: return false
    val second = after?.let(::parseDocumentNativeIdentity) ?: return false
    return first.id == second.id && first.device == second.device && first.inode == second.inode &&
        first.sizeBytes == second.sizeBytes
}

internal fun requireVerifiedOutputRecoveryMarker(
    persisted: Boolean,
    targetId: String = "",
) {
    if (persisted) return
    val suffix = targetId.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
    throw java.io.IOException("Verified output recovery marker could not be persisted$suffix")
}

internal fun putVerifiedExportStaging(
    context: Context,
    target: RecordingOutputTarget,
    fingerprint: StableOutputFingerprint,
    jobId: String? = null,
): Boolean {
    if (!StorageReceipts.admit(3, target.storageType.storageCode.toInt(), fingerprint.digest.byteCount,
            target.staging && isDirectChildRecordingName(target.displayName),
            !fingerprint.fileKey.isNullOrBlank(), !fingerprint.providerIdentity.isNullOrBlank())) return false
    val record = VerifiedExportStagingRecord(target.storageType, target.id, fingerprint.digest.byteCount,
        fingerprint.digest.sha256.toHexString(), fingerprint.fileKey, fingerprint.providerIdentity, target.displayName, jobId)
    return synchronized(verifiedExportStagingLock) {
        val current = verifiedExportStagingEntriesLocked(context)
        writeVerifiedExportStagingEntriesLocked(
            context,
            verifiedExportStagingEntriesAfterAppend(current, encodeVerifiedExportStagingRecord(record)),
        )
    }
}

internal fun verifiedExportStagingEntriesAfterAppend(
    entries: Set<String>,
    raw: String,
): Set<String> = entries + raw

internal fun verifiedExportStagingEntriesAfterFingerprintRemoval(
    entries: Set<String>,
    storageType: RecordingStorageType,
    id: String,
    expectedFingerprint: StableOutputFingerprint,
): Set<String> = checkNotNull(StorageReceipts.select(Query.REMOVE, entries, id, storageType, expectedFingerprint)).retained

internal fun removeVerifiedExportStaging(
    context: Context,
    storageType: RecordingStorageType,
    id: String,
    expectedFingerprint: StableOutputFingerprint,
): Boolean = synchronized(verifiedExportStagingLock) {
    val current = verifiedExportStagingEntriesLocked(context)
    val updated = verifiedExportStagingEntriesAfterFingerprintRemoval(
        entries = current,
        storageType = storageType,
        id = id,
        expectedFingerprint = expectedFingerprint,
    )
    if (updated.size == current.size) return@synchronized true
    writeVerifiedExportStagingEntriesLocked(context, updated)
}

internal fun verifiedExportStagingEntriesAfterJobCompletion(
    entries: Set<String>,
    jobId: String,
    storageType: RecordingStorageType,
    completedDigest: CopyDigest,
): Set<String>? {
    return StorageReceipts.select(Query.JOB, entries, jobId, storageType, digest = completedDigest)?.retained
}

/** The caller has just revalidated the exact durable published output. No source is deleted here. */
internal fun removeVerifiedExportStagingForJob(
    context: Context,
    jobId: String,
    storageType: RecordingStorageType,
    completedFingerprint: StableOutputFingerprint,
): Boolean = synchronized(verifiedExportStagingLock) {
    val current = verifiedExportStagingEntriesLocked(context)
    val updated = verifiedExportStagingEntriesAfterJobCompletion(current, jobId, storageType,
        completedFingerprint.digest) ?: return@synchronized false
    if (updated == current) return@synchronized true
    writeVerifiedExportStagingEntriesLocked(context, updated)
}

private fun writeVerifiedExportStagingEntriesLocked(context: Context, entries: Set<String>): Boolean {
    val preferences = getRecorderPreferences(context)
    val current = preferences.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)
    if (current == entries) return true
    return preferences.commitDurableStringSetReplacement(
        key = PrefKey.VERIFIED_EXPORT_STAGING,
        previousEntries = current,
        updatedEntries = entries,
    )
}

internal fun verifiedExportStagingRecovery(
    context: Context,
    storageType: RecordingStorageType,
    id: String,
): VerifiedExportStagingRecovery? {
    val rawEntries = synchronized(verifiedExportStagingLock) { verifiedExportStagingEntriesLocked(context) }
    val preferences = rawEntries.mapNotNull { raw ->
        decodeVerifiedExportStagingRecord(raw)?.takeIf { it.storageType == storageType && it.id == id }
    }.distinctBy { it.providerIdentity?.let(::parseDocumentNativeIdentity) != null }
    for (record in preferences) {
        val fingerprint = readStableOutputFingerprint(context, storageType, id, record.providerIdentity) ?: continue
        verifiedExportStagingRecoveryForFingerprint(rawEntries, storageType, id, fingerprint)?.let { return it }
    }
    return null
}

internal fun verifiedExportStagingRecoveryForFingerprint(
    entries: Set<String>,
    storageType: RecordingStorageType,
    id: String,
    fingerprint: StableOutputFingerprint,
): VerifiedExportStagingRecovery? {
    val proof = StorageReceipts.select(Query.RECOVER, entries, id, storageType, fingerprint) ?: return null
    return VerifiedExportStagingRecovery(fingerprint, proof.name, proof.retained)
}

/** Called only after listing has published a verified nonjob staging row. */
internal fun retireListedStagingMarkers(
    context: Context,
    id: String,
    fingerprint: StableOutputFingerprint,
    legacyMarkers: Set<String>,
): Boolean = synchronized(verifiedExportStagingLock) {
    val current = verifiedExportStagingEntriesLocked(context)
    val remaining = StorageReceipts.select(Query.RETIRE, current, id, RecordingStorageType.MEDIASTORE,
        fingerprint, legacy = legacyMarkers)?.retained ?: return@synchronized false
    writeVerifiedExportStagingEntriesLocked(context, remaining)
}

private fun verifiedExportStagingEntriesLocked(context: Context): Set<String> =
    getRecorderPreferences(context).requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)

internal inline fun runOutputCleanupFailClosed(block: () -> Boolean): Boolean =
    try {
        block()
    } catch (_: Exception) {
        false
    }

// WRITING and Library replay have different outer locks. Own this FILE ID
// from before snapshot/revalidation through retirement, never a monitor over I/O.
// Busy callers leave the durable owner intact; no completed IDs are retained.
private val activeFileCleanups = mutableSetOf<String>()

private fun acquireFileCleanupOwner(id: String): String? {
    val path = File(id).absolutePath
    return path.takeIf { synchronized(activeFileCleanups) { activeFileCleanups.add(path) } }
}

private fun releaseFileCleanupOwner(path: String) {
    synchronized(activeFileCleanups) { activeFileCleanups.remove(path) }
}

private inline fun withCleanupOwner(type: RecordingStorageType, id: String, block: () -> Boolean): Boolean {
    if (type != RecordingStorageType.FILE) return block()
    val path = acquireFileCleanupOwner(id) ?: return false
    try {
        return block()
    } finally {
        releaseFileCleanupOwner(path)
    }
}

internal fun suppressAndDeleteOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
): Boolean = runOutputCleanupFailClosed {
    if (target.storageType == RecordingStorageType.FILE &&
        !recordingFileStorageIdIsManaged(target.id, managedRecordingFileDirectoryIds(context))
    ) return@runOutputCleanupFailClosed false
    withCleanupOwner(target.storageType, target.id) {
        suppressOwnedTarget(context, target, expectedFingerprint)
    }
}

private fun suppressOwnedTarget(
    context: Context, target: RecordingOutputTarget, expectedFingerprint: StableOutputFingerprint,
): Boolean {
    val id = target.id
    val existingRawEntries = pendingOutputCleanupRawEntries(context, id)
    var exactEntry = pendingOutputCleanupRawMatchingFingerprint(
        entries = existingRawEntries,
        id = id,
        storageType = target.storageType,
        expectedFingerprint = expectedFingerprint,
    )?.let { raw -> PendingOutputCleanupEntry(raw, requireNotNull(decodePendingOutputCleanupRecord(raw))) }
    var current: StableOutputFingerprint? = null
    return OutputCleanupReplay.suppress(target.storageType == RecordingStorageType.FILE, exactEntry != null) { raw ->
        when (Cleanup.entries[raw]) {
            Cleanup.CLAIM -> snapshotClaimState(existingRawEntries).code()
            Cleanup.OBSERVE -> outputCleanupAssetState(context, target.storageType, id).ordinal
            Cleanup.CONFIRM_MISSING -> confirmMissingFileRecordingDurable(File(id)).proof()
            Cleanup.MATCH_EXPECTED -> {
                val read = readStableOutputFingerprint(context, target.storageType, id, expectedFingerprint.providerIdentity)
                    ?: return@suppress 0
                current = read
                stableOutputFingerprintMatches(target.storageType, expectedFingerprint, read).proof()
            }
            Cleanup.INSTALL -> {
                val read = requireNotNull(current)
                val record = PendingOutputCleanupRecord(target.storageType, id, read.digest.byteCount,
                    read.digest.sha256.toHexString(), read.fileKey, read.providerIdentity)
                val committed = putPendingOutputCleanup(context, record) ?: return@suppress 0
                exactEntry = PendingOutputCleanupEntry(committed, record)
                1
            }
            Cleanup.REVOKE_STAGING -> removeVerifiedExportStaging(context, target.storageType, id, expectedFingerprint).proof()
            Cleanup.DELETE -> deletePendingOutputAsset(context, requireNotNull(exactEntry).record).proof()
            // Never erase a newer concurrent suppression for a reused path or URI.
            Cleanup.RETIRE_SNAPSHOT -> removePendingOutputCleanupEntries(context, existingRawEntries).proof()
            Cleanup.RETIRE_EXACT -> removePendingOutputCleanupEntry(context, requireNotNull(exactEntry).raw).proof()
            else -> error("Unexpected suppression effect")
        }
    }
}

private fun Boolean.proof() = if (this) 1 else 0

internal fun copyDigestMatches(expected: CopyDigest, actual: CopyDigest): Boolean =
    expected.byteCount == actual.byteCount && expected.sha256.contentEquals(actual.sha256)

internal fun pendingOutputCleanupRecordMatchesFingerprint(
    record: PendingOutputCleanupRecord,
    storageType: RecordingStorageType,
    fingerprint: StableOutputFingerprint,
): Boolean = record.storageType == storageType && pendingOutputCleanupMatches(
    record = record,
    byteCount = fingerprint.digest.byteCount,
    sha256Hex = fingerprint.digest.sha256.toHexString(),
    fileKey = fingerprint.fileKey,
    providerIdentity = fingerprint.providerIdentity,
)

internal fun pendingOutputCleanupTargetHasManagedFileAuthority(
    record: PendingOutputCleanupRecord,
    managedDirectoryIds: Set<String>,
): Boolean = record.storageType != RecordingStorageType.FILE ||
    recordingFileStorageIdIsManaged(record.id, managedDirectoryIds)

internal fun retryPendingOutputCleanup(context: Context) {
    val snapshot = synchronized(outputCleanupJournalLock) { pendingOutputCleanupEntriesLocked(context) }
    if (snapshot.isEmpty()) return
    val rows = snapshot.iterator()
    var current: PendingOutputCleanupEntry? = null
    var ownedPath: String? = null

    fun finish(retired: Boolean) {
        val prior = current
        val path = ownedPath
        current = null
        ownedPath = null
        try {
            if (retired && prior != null) removePendingOutputCleanupEntry(context, prior.raw)
        } finally {
            if (path != null) releaseFileCleanupOwner(path)
        }
    }

    fun advance(retired: Boolean): Int {
        finish(retired)
        while (rows.hasNext()) {
            val raw = rows.next()
            // Malformed rows and absolute paths outside managed roots stay suppression-only.
            val record = decodePendingOutputCleanupRecord(raw) ?: continue
            if (!pendingOutputCleanupTargetHasManagedFileAuthority(record, managedRecordingFileDirectoryIds(context))) continue
            val file = record.storageType == RecordingStorageType.FILE
            if (file) {
                ownedPath = acquireFileCleanupOwner(record.id) ?: continue
                // A direct cancellation can retire this exact row after the snapshot.
                if (synchronized(outputCleanupJournalLock) { raw !in pendingOutputCleanupEntriesLocked(context) }) {
                    finish(false)
                    continue
                }
            }
            current = PendingOutputCleanupEntry(raw, record)
            return 4 or (if (file) 1 else 0) or (if (pendingFileOutputCleanupRequiresClaimReplay(record)) 2 else 0)
        }
        return 0
    }

    try {
        OutputCleanupReplay.journal { raw ->
            val op = Cleanup.entries[raw]
            if (op == Cleanup.ADVANCE || op == Cleanup.ADVANCE_RETIRING) {
                return@journal advance(op == Cleanup.ADVANCE_RETIRING)
            }
            val record = requireNotNull(current).record
            when (op) {
                Cleanup.CLAIM -> outputCleanupClaimState(record).code()
                Cleanup.OBSERVE -> outputCleanupAssetState(context, record.storageType, record.id).ordinal
                Cleanup.VERIFY -> readStableOutputFingerprint(
                    context, record.storageType, record.id, record.providerIdentity, forPendingCleanupDeletion = true,
                )?.let {
                    classifyPendingOutputCleanup(record, it.digest.byteCount, it.digest.sha256.toHexString(),
                        it.fileKey, it.providerIdentity).ordinal
                } ?: PendingOutputCleanupMatch.UNPROVEN.ordinal
                Cleanup.CONFIRM_MISSING -> confirmMissingFileRecordingDurable(File(record.id)).proof()
                Cleanup.CONFIRM_PARENT -> confirmFileDirectoryStateDurable(File(record.id)).proof()
                Cleanup.DELETE -> deletePendingOutputAsset(context, record).proof()
                else -> error("Unexpected cleanup replay effect")
            }
        }
    } finally {
        // JNI never advances on a thrown platform effect. No unproved row
        // is removed by finally, including a FILE whose result was ambiguous.
        finish(false)
    }
}

private fun pendingOutputCleanupEntriesLocked(context: Context): Set<String> =
    getRecorderPreferences(context).requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP)

internal fun pendingOutputCleanupRawEntriesForId(
    entries: Set<String>,
    id: String,
): Set<String> = checkNotNull(StorageReceipts.select(Query.ID, entries, id)).retained

private fun pendingOutputCleanupRawEntries(context: Context, id: String): Set<String> =
    synchronized(outputCleanupJournalLock) {
        pendingOutputCleanupRawEntriesForId(pendingOutputCleanupEntriesLocked(context), id)
    }

internal fun pendingOutputCleanupRawMatchingFingerprint(
    entries: Collection<String>,
    id: String,
    storageType: RecordingStorageType,
    expectedFingerprint: StableOutputFingerprint,
): String? = StorageReceipts.select(Query.FIRST, entries, id, storageType, expectedFingerprint)?.retained?.firstOrNull()

internal fun pendingOutputCleanupEntriesAfterAppend(
    entries: Set<String>,
    raw: String,
): Set<String> = entries + raw

// Return the very bytes committed under the lock, not a re-encoding after publication.
private fun putPendingOutputCleanup(context: Context, record: PendingOutputCleanupRecord): String? =
    synchronized(outputCleanupJournalLock) {
        val current = pendingOutputCleanupEntriesLocked(context)
        val raw = encodePendingOutputCleanupRecord(record)
        val committed = getRecorderPreferences(context).commitDurableStringSetReplacement(
            key = PrefKey.PENDING_OUTPUT_CLEANUP,
            previousEntries = current,
            updatedEntries = pendingOutputCleanupEntriesAfterAppend(current, raw),
        )
        if (committed) raw else null
    }

// Cleanup replay snapshots journal entries before doing slow filesystem/provider work. A newer
// failure may replace the same target ID while that work is in flight, so terminal cleanup may
// remove only the exact raw entry it started from, never "whatever currently owns this ID".
internal fun pendingOutputCleanupEntriesAfterExactRemovals(
    entries: Set<String>,
    expectedRaws: Set<String>,
): Set<String> = if (expectedRaws.none { it in entries }) entries else entries - expectedRaws

private fun removePendingOutputCleanupEntries(
    context: Context,
    expectedRaws: Set<String>,
): Boolean = synchronized(outputCleanupJournalLock) {
    if (expectedRaws.isEmpty()) return@synchronized true
    val current = pendingOutputCleanupEntriesLocked(context)
    val updated = pendingOutputCleanupEntriesAfterExactRemovals(current, expectedRaws)
    if (updated.size == current.size) return@synchronized true
    writePendingOutputCleanupEntriesLocked(context, updated)
}

private fun removePendingOutputCleanupEntry(context: Context, expectedRaw: String): Boolean =
    removePendingOutputCleanupEntries(context, setOf(expectedRaw))

private fun writePendingOutputCleanupEntriesLocked(context: Context, entries: Set<String>): Boolean {
    val preferences = getRecorderPreferences(context)
    val current = preferences.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP)
    if (current == entries) return true
    return preferences.commitDurableStringSetReplacement(
        key = PrefKey.PENDING_OUTPUT_CLEANUP,
        previousEntries = current,
        updatedEntries = entries,
    )
}

internal fun readStableOutputFingerprint(
    context: Context,
    storageType: RecordingStorageType,
    id: String,
    preferredIdentity: String? = null,
    reuseVerifiedProviderRevision: Boolean = false,
    requiredProviderObject: ProviderPayloadRevision? = null,
    expectedByteCount: Long? = null,
    allowNativeRevisionDrift: Boolean = false,
    forPendingCleanupDeletion: Boolean = false,
    onFailure: (Throwable) -> Unit = {},
): StableOutputFingerprint? = runCatching {
    require(expectedByteCount == null || !reuseVerifiedProviderRevision)
    when (storageType) {
        RecordingStorageType.FILE -> readStableFileOutputFingerprint(File(id), expectedByteCount)
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val verified = verifyProviderOutputRead(context, storageType, id.toUri(), preferredIdentity,
                reuseVerifiedProviderRevision = reuseVerifiedProviderRevision,
                requiredProviderObject = requiredProviderObject,
                // Ordinary publication uses fresh content proof. Generic/destructive reads
                // and required-object cleanup keep the strict native revision guard.
                allowNativeRevisionDrift = allowNativeRevisionDrift || reuseVerifiedProviderRevision,
                forPendingCleanupDeletion = forPendingCleanupDeletion,
            ) { source, retryByteCount ->
                val exactByteCount = retryByteCount ?: expectedByteCount
                if (exactByteCount == null) sha256(source) else sha256Exact(source, exactByteCount)
            }
            // The descriptor must also close successfully before the proof can be reused.
            VerifiedProviderDigestCache.remember(storageType, id, verified.fingerprint, verified.reusableRevision)
            verified.fingerprint
        }
    }
}.onFailure(onFailure).getOrNull()

internal data class ProviderOutputVerification(
    val fingerprint: StableOutputFingerprint,
    val reusableRevision: ProviderPayloadRevision?,
)

/** Unstable optional native metadata prevents cache reuse. Known object changes still invalidate the proof. */
internal fun verifyProviderOutputRead(
    context: Context,
    storageType: RecordingStorageType,
    uri: Uri,
    preferredIdentity: String?,
    reuseVerifiedProviderRevision: Boolean = false,
    requiredProviderObject: ProviderPayloadRevision? = null,
    allowNativeRevisionDrift: Boolean = false,
    forPendingCleanupDeletion: Boolean = false,
    checkActive: () -> Unit = {},
    readDigest: (InputStream, Long?) -> CopyDigest,
): ProviderOutputVerification {
    checkActive()
    fun currentIdentity(preferred: String?): String =
        if (forPendingCleanupDeletion && storageType == RecordingStorageType.MEDIASTORE) {
            readMediaStoreRowIdentity(context, uri, destructive = true)
        } else {
            resolveProviderRecordingIdentity(context, storageType, uri, preferred)
        }
    val before = currentIdentity(preferredIdentity)
        .takeIf { it.isNotBlank() } ?: throw IOException("Unable to identify exported provider object")
    val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IOException("Unable to reopen exported recording")
    val input = openChildOrCloseOwner(descriptor) { ParcelFileDescriptor.AutoCloseInputStream(it) }
    return input.use { source ->
        val allowDocumentRevisionDrift = storageType == RecordingStorageType.DOCUMENT &&
            allowNativeRevisionDrift && requiredProviderObject == null
        fun identityMatches(observed: String): Boolean = providerRecordingIdentityMatches(before, observed) ||
            (allowDocumentRevisionDrift && sameDocumentOutputObjectAndSize(before, observed))
        fun descriptorMatches(identity: String, native: ProviderPayloadRevision?): Boolean {
            val document = if (allowDocumentRevisionDrift) parseDocumentNativeIdentity(identity) else null
            return if (document == null) providerDescriptorMatchesIdentity(identity, source.fd)
            else native != null && document.device == native.device && document.inode == native.inode &&
                document.sizeBytes == native.sizeBytes
        }

        val afterOpen = currentIdentity(before)
        if (!identityMatches(afterOpen)) {
            throw IOException("Exported provider object changed while opening verification")
        }
        val nativeBefore = nativeProviderPayloadRevision(source.fd)
        if (!descriptorMatches(afterOpen, nativeBefore)) {
            throw IOException("Exported provider object changed while opening verification")
        }
        if (requiredProviderObject != null && !providerPayloadObjectMatches(requiredProviderObject, nativeBefore)) {
            throw providerDescriptorChange(requiredProviderObject, nativeBefore, "before verification")
        }
        fun finish(digest: CopyDigest, phase: String, completedPayloadRead: Boolean = true): ProviderOutputVerification {
            val afterRead = currentIdentity(before)
            if (!identityMatches(afterRead)) {
                throw IOException("Exported provider object changed $phase")
            }
            val nativeAfter = nativeProviderPayloadRevision(source.fd)
            if (!descriptorMatches(afterRead, nativeAfter)) {
                throw IOException("Exported provider object changed $phase")
            }
            // Opening geometry corroborated the bytes we read. A different positive
            // closing length on that same object disproves this completed payload.
            if (completedPayloadRead && nativeBefore != null && nativeAfter != null &&
                nativeBefore.device == nativeAfter.device && nativeBefore.inode == nativeAfter.inode &&
                nativeBefore.sizeBytes == digest.byteCount && nativeAfter.sizeBytes > 0L &&
                nativeAfter.sizeBytes != digest.byteCount
            ) throw providerDescriptorChange(nativeBefore, nativeAfter, phase)
            if (nativeBefore != null && nativeBefore != nativeAfter &&
                (!allowNativeRevisionDrift || requiredProviderObject != null)
            ) throw providerDescriptorChange(nativeBefore, nativeAfter, phase)
            val providerRevisionStayedExact = providerReadRemainsStable(before, afterOpen, afterRead)
            val reusableRevision = nativeBefore.takeIf { it == nativeAfter && providerRevisionStayedExact }
            val identity = if (providerRevisionStayedExact) before else afterRead
            return ProviderOutputVerification(StableOutputFingerprint(digest, fileKey = null, providerIdentity = identity),
                reusableRevision)
        }

        // An old manifest's ambiguous revision must earn its tagged identity with a fresh payload read.
        val upgradingLegacyProof = reuseVerifiedProviderRevision && storageType == RecordingStorageType.MEDIASTORE &&
            preferredIdentity != null && preferredIdentity != before && isLegacyMediaStoreRevisionUpgrade(preferredIdentity, before)
        val cached = if (reuseVerifiedProviderRevision && !upgradingLegacyProof) {
            VerifiedProviderDigestCache.read(storageType, uri.toString(), before, nativeBefore)
        } else null
        if (cached == null) return@use finish(readDigest(source, null), "while verifying")
        val cachedProof = finish(cached, "while checking cached verification", completedPayloadRead = false)
        if (cachedProof.reusableRevision != null) return@use cachedProof

        // The open descriptor has not consumed any bytes. If a cache hit lost its native
        // proof, verify its full contents from byte zero on that same descriptor.
        val digest = readDigest(source, cached.byteCount)
        if (!copyDigestMatches(cached, digest)) {
            throw IOException("Exported provider payload changed during re-verification")
        }
        finish(digest, "during re-verification").copy(reusableRevision = null)
    }
}

private fun providerDescriptorChange(
    before: ProviderPayloadRevision,
    after: ProviderPayloadRevision?,
    phase: String,
): IOException {
    val detail = if (after == null) "native stat unavailable" else buildList {
        if (before.device != after.device) add("device")
        if (before.inode != after.inode) add("inode")
        if (before.sizeBytes != after.sizeBytes) add("size")
        if (before.changedSeconds != after.changedSeconds || before.changedNanos != after.changedNanos) add("ctime")
    }.joinToString(", ")
    return IOException("Exported provider descriptor changed $phase ($detail)")
}

internal fun readStableFileOutputFingerprint(file: File): StableOutputFingerprint? =
    readStableFileOutputFingerprint(file, expectedByteCount = null)

private fun readStableFileOutputFingerprint(file: File, expectedByteCount: Long?): StableOutputFingerprint? = runCatching {
    val beforeObservation = observeStoragePath(file)
    if (beforeObservation.state != StoragePathState.PRESENT || !beforeObservation.isRegularFile) {
        return@runCatching null
    }
    val beforeIdentity = resolveFileIdentity(file).takeIf { it.isNotBlank() } ?: return@runCatching null
    val fingerprint = FileInputStream(file).use { input ->
        val openedIdentity = resolveFileDescriptorIdentity(input.fd)
            .takeIf { it.isNotBlank() } ?: return@runCatching null
        if (!fileDescriptorIdentityMatches(beforeIdentity, openedIdentity)) return@runCatching null
        val digest = if (expectedByteCount == null) sha256(input) else sha256Exact(input, expectedByteCount)
        val closedIdentity = resolveFileDescriptorIdentity(input.fd)
        if (openedIdentity != closedIdentity) return@runCatching null
        val afterObservation = observeStoragePath(file)
        if (afterObservation.state != StoragePathState.PRESENT || !afterObservation.isRegularFile) {
            return@runCatching null
        }
        val afterIdentity = resolveFileIdentity(file).takeIf { it.isNotBlank() } ?: return@runCatching null
        if (!fileIdentityMatches(beforeIdentity, afterIdentity) ||
            !fileDescriptorIdentityMatches(afterIdentity, closedIdentity)
        ) return@runCatching null
        StableOutputFingerprint(digest, fileKey = beforeIdentity, providerIdentity = null)
    }
    VerifiedFileDigestCache.remember(file, fingerprint)
    fingerprint
}.getOrNull()

internal fun outputCleanupAssetState(
    context: Context,
    storageType: RecordingStorageType,
    id: String,
): OutputCleanupAssetState = when (storageType) {
    RecordingStorageType.FILE -> observeStoragePath(File(id)).let { observation ->
        when (observation.state) {
            StoragePathState.MISSING -> OutputCleanupAssetState.MISSING
            StoragePathState.UNAVAILABLE -> OutputCleanupAssetState.UNAVAILABLE
            StoragePathState.PRESENT -> if (observation.isRegularFile) {
                OutputCleanupAssetState.PRESENT
            } else {
                OutputCleanupAssetState.UNAVAILABLE
            }
        }
    }
    RecordingStorageType.DOCUMENT -> queryOutputCleanupAssetState(
        context = context,
        id = id,
        projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
    )
    RecordingStorageType.MEDIASTORE -> queryOutputCleanupAssetState(
        context = context,
        id = id,
        projection = arrayOf(MediaStore.MediaColumns._ID),
    )
}

private fun queryOutputCleanupAssetState(
    context: Context,
    id: String,
    projection: Array<String>,
): OutputCleanupAssetState = when (queryUriAssetState(context, id.toUri(), projection, id)) {
    RecordingAssetState.PRESENT -> OutputCleanupAssetState.PRESENT
    RecordingAssetState.MISSING -> OutputCleanupAssetState.MISSING
    RecordingAssetState.UNAVAILABLE -> OutputCleanupAssetState.UNAVAILABLE
}

private fun deletePendingOutputAsset(
    context: Context,
    record: PendingOutputCleanupRecord,
): Boolean = when (record.storageType) {
    RecordingStorageType.FILE -> deletePendingFileOutput(context, record)
    RecordingStorageType.DOCUMENT -> {
        deleteVerifiedDocumentAndConfirm(context, record.id) {
            pendingProviderOutputCleanupStillMatches(context, record)
        }
    }
    RecordingStorageType.MEDIASTORE -> {
        if (!pendingProviderOutputCleanupStillMatches(context, record)) return false
        providerDeleteAttemptCompleted(
            delete = { context.contentResolver.delete(record.id.toUri(), null, null); Unit },
            observeState = { outputCleanupAssetState(context, record.storageType, record.id) },
            onDeleteFailure = { error ->
                Log.w("OutputCleanupJournal", "MediaStore cleanup delete result was uncertain for ${record.id}", error)
            },
        )
    }
}

private fun pendingProviderOutputCleanupStillMatches(
    context: Context,
    record: PendingOutputCleanupRecord,
): Boolean {
    if (record.storageType == RecordingStorageType.FILE || record.providerIdentity.isNullOrBlank()) return false
    val fingerprint = readStableOutputFingerprint(context, record.storageType, record.id, record.providerIdentity,
        forPendingCleanupDeletion = true) ?: return false
    return pendingOutputCleanupMatches(
        record,
        fingerprint.digest.byteCount,
        fingerprint.digest.sha256.toHexString(),
        fingerprint.fileKey,
        fingerprint.providerIdentity,
    )
}

private fun deletePendingFileOutput(context: Context, record: PendingOutputCleanupRecord): Boolean {
    val intent = pendingOutputCleanupFileIntent(record) ?: return false
    val identity = requireNotNull(intent.fileIdentity)
    val claimState = outputCleanupClaimState(record)
    val restoreMove: (File, File) -> Unit = { claim, target -> moveClaimForRecovery(context, claim, target) }
    val source = File(record.id)
    return OutputCleanupReplay.settleFile(pendingFileOutputCleanupHasDeleteAuthority(record), claimState.code()) { op ->
        when (Cleanup.entries[op]) {
            Cleanup.CLAIM_FRESH -> deleteClaimedFile(intent, restoreMove = restoreMove).ordinal
            Cleanup.REPLAY_CLAIM -> {
                val replay = claimState as OutputCleanupClaimState.REPLAY
                replayClaimedFileDeletion(replay.intent, replay.file, restoreMove = restoreMove).ordinal
            }
            Cleanup.CONFIRM_PARENT -> confirmFileDirectoryStateDurable(source).proof()
            Cleanup.SOURCE_STATE -> observeStoragePath(source).let {
                if (it.state == StoragePathState.PRESENT && !it.isRegularFile) 3 else it.state.ordinal
            }
            Cleanup.SOURCE_CHANGED -> (!fileIdentityMatches(identity, resolveFileIdentity(source))).proof()
            else -> error("Unexpected file claim effect")
        }
    }
}

private fun OutputCleanupClaimState.code(): Int = when (this) {
    OutputCleanupClaimState.NONE -> 0
    OutputCleanupClaimState.WAIT -> 1
    is OutputCleanupClaimState.REPLAY -> 2
}

internal fun pendingOutputCleanupFileIntent(
    record: PendingOutputCleanupRecord,
    claimToken: String = outputCleanupClaimToken(record),
): PendingDeletionIntent? {
    if (record.storageType != RecordingStorageType.FILE) return null
    val identity = record.fileKey?.takeIf { it.isNotBlank() } ?: return null
    return PendingDeletionIntent(
        id = record.id,
        byteCount = record.byteCount,
        sha256Hex = record.sha256Hex,
        assetDeleted = false,
        storageType = RecordingStorageType.FILE,
        claimToken = claimToken,
        fileIdentity = identity,
    )
}

private sealed interface OutputCleanupClaimState {
    data object NONE : OutputCleanupClaimState
    data object WAIT : OutputCleanupClaimState
    data class REPLAY(val intent: PendingDeletionIntent, val file: File) : OutputCleanupClaimState
}

private fun snapshotClaimState(entries: Set<String>): OutputCleanupClaimState {
    for (raw in entries) {
        val record = decodePendingOutputCleanupRecord(raw) ?: return OutputCleanupClaimState.WAIT
        if (record.storageType != RecordingStorageType.FILE) return OutputCleanupClaimState.WAIT
        if (!pendingFileOutputCleanupRequiresClaimReplay(record)) continue
        val state = outputCleanupClaimState(record)
        if (state != OutputCleanupClaimState.NONE) return state
    }
    return OutputCleanupClaimState.NONE
}

private fun outputCleanupClaimState(record: PendingOutputCleanupRecord): OutputCleanupClaimState {
    var replay: OutputCleanupClaimState.REPLAY? = null
    for (token in outputCleanupClaimTokens(record)) {
        val intent = pendingOutputCleanupFileIntent(record, token) ?: return OutputCleanupClaimState.WAIT
        val claim = deletionClaimFile(intent) ?: return OutputCleanupClaimState.WAIT
        when (claimedFileReplayAction(observeStoragePath(claim))) {
            ClaimedFileReplayAction.NO_CLAIM -> Unit
            ClaimedFileReplayAction.WAIT -> return OutputCleanupClaimState.WAIT
            ClaimedFileReplayAction.REPLAY -> {
                if (replay != null) return OutputCleanupClaimState.WAIT
                replay = OutputCleanupClaimState.REPLAY(intent, claim)
            }
        }
    }
    return replay ?: OutputCleanupClaimState.NONE
}

internal fun outputCleanupClaimTokens(record: PendingOutputCleanupRecord): List<String> =
    listOf(
        outputCleanupClaimToken(record, record.storageType.storageCode.toInt().toString()),
        outputCleanupClaimToken(record, record.storageType.name),
    ).distinct()

internal fun pendingOutputCleanupOwnsClaimPath(context: Context, claimPath: String): Boolean =
    synchronized(outputCleanupJournalLock) {
        pendingOutputCleanupEntriesLocked(context).any { raw ->
            val record = decodePendingOutputCleanupRecord(raw) ?: return@any false
            if (record.storageType != RecordingStorageType.FILE) return@any false
            outputCleanupClaimTokens(record).any { token ->
                pendingOutputCleanupFileIntent(record, token)?.let(::deletionClaimFile)
                    ?.absolutePath == claimPath
            }
        }
    }

private fun outputCleanupClaimToken(record: PendingOutputCleanupRecord): String =
    outputCleanupClaimToken(record, record.storageType.storageCode.toInt().toString())

private fun outputCleanupClaimToken(record: PendingOutputCleanupRecord, storageIdentity: String): String {
    val seed = buildString {
        append(storageIdentity).append('|')
        append(record.id).append('|')
        append(record.byteCount).append('|')
        append(record.sha256Hex).append('|')
        append(record.fileKey.orEmpty())
    }.toByteArray(StandardCharsets.UTF_8)
    return UUID.nameUUIDFromBytes(seed).toString()
}

package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.openChildOrCloseOwner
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
import java.util.Base64
import java.util.UUID

private const val OUTPUT_CLEANUP_RECORD_VERSION_V1 = "v1"
private const val OUTPUT_CLEANUP_RECORD_VERSION_V2 = "v2"
private const val OUTPUT_CLEANUP_RECORD_VERSION = "v3"
private const val VERIFIED_EXPORT_STAGING_VERSION_V1 = "v1"
private const val VERIFIED_EXPORT_STAGING_VERSION_V2 = "v2"
private const val VERIFIED_EXPORT_STAGING_VERSION = "v3"
private const val VERIFIED_EXPORT_STAGING_JOB_VERSION = "v4"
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

private fun encodeCleanupRecord(
    version: String,
    storageType: RecordingStorageType,
    id: String,
    byteCount: Long,
    sha256Hex: String,
    fileKey: String?,
    providerIdentity: String?,
): String = buildString {
    append(version).append('|')
    append(storageType.storageCode.toInt()).append('|')
    append(encodeCleanupField(id)).append('|')
    append(byteCount).append('|')
    append(sha256Hex.lowercase()).append('|')
    append(encodeCleanupField(fileKey.orEmpty())).append('|')
    append(encodeCleanupField(providerIdentity.orEmpty()))
}

internal fun encodePendingOutputCleanupRecord(record: PendingOutputCleanupRecord): String =
    encodeCleanupRecord(
        OUTPUT_CLEANUP_RECORD_VERSION,
        record.storageType,
        record.id,
        record.byteCount,
        record.sha256Hex,
        record.fileKey,
        record.providerIdentity,
    )

private data class DecodedCleanupRecord(
    val storageType: RecordingStorageType,
    val id: String,
    val byteCount: Long,
    val sha256Hex: String,
    val fileKey: String?,
    val providerIdentity: String?,
)

private fun decodeCleanupRecordFields(
    parts: List<String>,
    storageType: RecordingStorageType,
    allowZeroBytes: Boolean,
): DecodedCleanupRecord? {
    val id = decodeCleanupField(parts[2])?.takeIf { it.isNotBlank() } ?: return null
    if (!recordingStorageIdIsValid(storageType, id)) return null
    val byteCount = parts[3].toLongOrNull()?.takeIf { if (allowZeroBytes) it >= 0L else it > 0L } ?: return null
    val sha256Hex = parts[4].lowercase()
    if (sha256Hex.length != 64 || sha256Hex.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    return DecodedCleanupRecord(
        storageType = storageType,
        id = id,
        byteCount = byteCount,
        sha256Hex = sha256Hex,
        fileKey = decodeCleanupField(parts[5])?.takeIf { it.isNotBlank() },
        providerIdentity = parts.getOrNull(6)?.let(::decodeCleanupField)?.takeIf { it.isNotBlank() },
    )
}

internal fun decodePendingOutputCleanupRecord(raw: String): PendingOutputCleanupRecord? {
    val parts = raw.split('|')
    val version = parts.firstOrNull()
    val expectedSize = when (version) {
        OUTPUT_CLEANUP_RECORD_VERSION_V1 -> 6
        OUTPUT_CLEANUP_RECORD_VERSION_V2, OUTPUT_CLEANUP_RECORD_VERSION -> 7
        else -> return null
    }
    if (parts.size != expectedSize) return null
    val storageType = when (version) {
        OUTPUT_CLEANUP_RECORD_VERSION_V1, OUTPUT_CLEANUP_RECORD_VERSION_V2 ->
            RecordingStorageType.fromLegacyName(parts[1])
        OUTPUT_CLEANUP_RECORD_VERSION ->
            parts[1].toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
        else -> null
    } ?: return null
    val fields = decodeCleanupRecordFields(parts, storageType, allowZeroBytes = true) ?: return null
    return PendingOutputCleanupRecord(
        fields.storageType,
        fields.id,
        fields.byteCount,
        fields.sha256Hex,
        fields.fileKey,
        fields.providerIdentity,
    )
}

internal fun encodeVerifiedExportStagingRecord(record: VerifiedExportStagingRecord): String =
    encodeCleanupRecord(
        if (record.jobId != null) VERIFIED_EXPORT_STAGING_JOB_VERSION
        else if (record.finalDisplayName == null) VERIFIED_EXPORT_STAGING_VERSION_V2 else VERIFIED_EXPORT_STAGING_VERSION,
        record.storageType,
        record.id,
        record.byteCount,
        record.sha256Hex,
        record.fileKey,
        record.providerIdentity,
    ) + record.finalDisplayName?.let { "|" + encodeCleanupField(it) }.orEmpty() +
        record.jobId?.let { "|" + encodeCleanupField(it) }.orEmpty()

internal fun decodeVerifiedExportStagingRecord(raw: String): VerifiedExportStagingRecord? {
    val parts = raw.split('|')
    val version = parts.firstOrNull()
    val expectedSize = when (version) {
        VERIFIED_EXPORT_STAGING_VERSION_V1, VERIFIED_EXPORT_STAGING_VERSION_V2 -> 7
        VERIFIED_EXPORT_STAGING_VERSION -> 8
        VERIFIED_EXPORT_STAGING_JOB_VERSION -> 9
        else -> return null
    }
    if (parts.size != expectedSize) return null
    val storageType = when (parts[0]) {
        VERIFIED_EXPORT_STAGING_VERSION_V1 -> RecordingStorageType.fromLegacyName(parts[1])
        VERIFIED_EXPORT_STAGING_VERSION_V2, VERIFIED_EXPORT_STAGING_VERSION, VERIFIED_EXPORT_STAGING_JOB_VERSION ->
            parts[1].toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
        else -> null
    } ?: return null
    val finalDisplayName = if (version == VERIFIED_EXPORT_STAGING_VERSION || version == VERIFIED_EXPORT_STAGING_JOB_VERSION) {
        decodeRecordingBasename(parts[7]) ?: return null
    } else null
    val fields = decodeCleanupRecordFields(parts, storageType, allowZeroBytes = false) ?: return null
    val jobId = if (version == VERIFIED_EXPORT_STAGING_JOB_VERSION) {
        val decoded = decodeCleanupField(parts[8]) ?: return null
        if (runCatching { java.util.UUID.fromString(decoded).toString() }.getOrNull() != decoded) return null
        decoded
    } else null
    return VerifiedExportStagingRecord(
        fields.storageType,
        fields.id,
        fields.byteCount,
        fields.sha256Hex,
        fields.fileKey,
        fields.providerIdentity,
        finalDisplayName,
        jobId,
    )
}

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
): PendingOutputCleanupMatch {
    if (record.byteCount != byteCount || !record.sha256Hex.equals(sha256Hex, ignoreCase = true)) {
        return PendingOutputCleanupMatch.REPLACED
    }
    return when (record.storageType) {
        RecordingStorageType.FILE -> {
            val expected = record.fileKey ?: return PendingOutputCleanupMatch.UNPROVEN
            val current = fileKey ?: return PendingOutputCleanupMatch.UNPROVEN
            if (fileIdentityMatches(expected, current)) PendingOutputCleanupMatch.EXACT
            else PendingOutputCleanupMatch.REPLACED
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val expected = record.providerIdentity ?: return PendingOutputCleanupMatch.UNPROVEN
            val current = providerIdentity ?: return PendingOutputCleanupMatch.UNPROVEN
            // Matching bytes across different revision sources cannot authorize deletion
            // or establish replacement. A verified different digest was handled above.
            if (record.storageType == RecordingStorageType.MEDIASTORE &&
                mediaStoreRevisionSourceChanged(expected, current)
            ) return PendingOutputCleanupMatch.UNPROVEN
            if (providerRecordingIdentityMatches(expected, current)) PendingOutputCleanupMatch.EXACT
            else PendingOutputCleanupMatch.REPLACED
        }
    }
}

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

internal fun pendingOutputCleanupSuppressedId(raw: String): String? {
    decodePendingOutputCleanupRecord(raw)?.let { return it.id }
    val parts = raw.split('|')
    if (parts.size < 3) return null
    if (parts[0] != OUTPUT_CLEANUP_RECORD_VERSION_V1 &&
        parts[0] != OUTPUT_CLEANUP_RECORD_VERSION_V2 &&
        parts[0] != OUTPUT_CLEANUP_RECORD_VERSION
    ) {
        return null
    }
    // Suppression needs only the target ID, not deletion authority. Recover it even when
    // another field was torn/corrupted so uncertain output never becomes visible merely
    // because the cleanup journal can no longer authorize a physical delete.
    return decodeCleanupField(parts[2])?.takeIf { it.isNotBlank() }
}

internal fun pendingOutputCleanupIds(context: Context): Set<String> = synchronized(outputCleanupJournalLock) {
    pendingOutputCleanupEntriesLocked(context).mapNotNullTo(mutableSetOf(), ::pendingOutputCleanupSuppressedId)
}

internal fun suppressionOnlyFileOutputRecord(
    id: String,
    digest: CopyDigest,
): PendingOutputCleanupRecord? {
    if (id.isBlank() || digest.byteCount < 0L) return null
    return PendingOutputCleanupRecord(
        storageType = RecordingStorageType.FILE,
        id = id,
        byteCount = digest.byteCount,
        sha256Hex = digest.sha256.toHexString(),
        fileKey = null,
        providerIdentity = null,
    )
}

internal fun suppressFileOutputWithoutDeletion(
    context: Context,
    id: String,
    digest: CopyDigest,
): Boolean = runOutputCleanupFailClosed {
    val record = suppressionOnlyFileOutputRecord(id, digest)
        ?: return@runOutputCleanupFailClosed false
    // The current bytes are enough to keep this failed publication hidden, but the
    // unexpected object identity was never verified and therefore gains no delete authority.
    putPendingOutputCleanup(context, record)
}

internal fun suppressionOnlyProviderOutputRecord(
    storageType: RecordingStorageType,
    id: String,
    digest: CopyDigest,
): PendingOutputCleanupRecord? {
    if (storageType == RecordingStorageType.FILE || id.isBlank() || digest.byteCount <= 0L) return null
    return PendingOutputCleanupRecord(
        storageType = storageType,
        id = id,
        byteCount = digest.byteCount,
        sha256Hex = digest.sha256.toHexString(),
        fileKey = null,
        providerIdentity = null,
    )
}

internal fun suppressProviderOutputWithoutDeletion(
    context: Context,
    storageType: RecordingStorageType,
    id: String,
    digest: CopyDigest,
): Boolean = runOutputCleanupFailClosed {
    val record = suppressionOnlyProviderOutputRecord(storageType, id, digest) ?: return@runOutputCleanupFailClosed false
    // Deliberately omit provider identity. The cleanup replay classifier therefore remains
    // UNPROVEN while these exact bytes occupy the URI: enough to suppress Library import,
    // never enough to authorize physical deletion of an uncertain provider object.
    putPendingOutputCleanup(context, record)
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
    val selected = pendingOutputCleanupRawEntriesForId(entries, id)
    if (selected.isEmpty()) return entries
    val hash = digest.sha256.toHexString()
    for (raw in selected) {
        val record = decodePendingOutputCleanupRecord(raw) ?: return null
        if (record.storageType != storageType || record.byteCount != digest.byteCount ||
            !record.sha256Hex.equals(hash, ignoreCase = true) || record.fileKey != null || record.providerIdentity != null
        ) return null
    }
    return entries - selected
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
    if (documentSuppression != null &&
        publishedProviderSaveSuppressionEntries(documentSuppression, target.storageType, target.id, expected.digest) == null
    ) return null

    val current = readStableOutputFingerprint(context, target.storageType, target.id, expected.providerIdentity,
        expectedByteCount = expected.digest.byteCount, allowNativeRevisionDrift = true)
    if (current == null || !verifiedSaveOutputFingerprintMatches(target.storageType, expected, current)) return null
    val upgradingMediaStore = target.storageType == RecordingStorageType.MEDIASTORE &&
        !providerRecordingIdentityMatches(expected.providerIdentity.orEmpty(), current.providerIdentity.orEmpty())
    if (upgradingMediaStore || !documentSuppression.isNullOrEmpty()) {
        val uri = target.uri ?: return null
        if (target.staging || uri.toString() != target.id) return null
        if (upgradingMediaStore) {
            if (!providerRecordingIdentityMatches(target.publishedIdentity, expected.providerIdentity.orEmpty())) return null
        } else if (!documentRecordingBelongsToTree(target.id, target.directoryId)) return null
        val identity = current.providerIdentity ?: return null
        val metadata = resolveProviderCatalogObservation(context, target.storageType, uri, identity)
        if (metadata == null || metadata.displayName != target.displayName ||
            !providerRecordingIdentityMatches(identity, metadata.identity)
        ) return null
    }
    return PublishedSaveCompletionProof(current, documentSuppression)
}

private fun stagingDigestMatches(record: VerifiedExportStagingRecord, fingerprint: StableOutputFingerprint): Boolean =
    record.byteCount == fingerprint.digest.byteCount &&
        record.sha256Hex.equals(fingerprint.digest.sha256.toHexString(), ignoreCase = true)

internal fun verifiedExportStagingRecordMatches(
    record: VerifiedExportStagingRecord,
    fingerprint: StableOutputFingerprint,
): Boolean {
    if (!stagingDigestMatches(record, fingerprint)) return false
    return when (record.storageType) {
        RecordingStorageType.FILE -> {
            val expected = record.fileKey ?: return false
            fingerprint.fileKey?.let { fileIdentityMatches(expected, it) } == true
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val expected = record.providerIdentity ?: return false
            fingerprint.providerIdentity?.let { providerRecordingIdentityMatches(expected, it) } == true
        }
    }
}

internal fun verifiedProviderPublicationMatches(
    expected: StableOutputFingerprint,
    published: StableOutputFingerprint,
): Boolean = copyDigestMatches(expected.digest, published.digest) &&
    sameProviderObjectAcrossMutation(expected.providerIdentity, published.providerIdentity)

internal fun outputCleanupFingerprintForTarget(
    target: RecordingOutputTarget,
    verifiedFingerprint: StableOutputFingerprint,
): StableOutputFingerprint {
    val publishedIdentity = target.publishedIdentity.takeIf { it.isNotBlank() }
        ?: return verifiedFingerprint
    return when (target.storageType) {
        RecordingStorageType.FILE -> verifiedFingerprint.copy(
            fileKey = publishedIdentity,
            providerIdentity = null,
        )
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> verifiedFingerprint.copy(
            fileKey = null,
            providerIdentity = publishedIdentity,
        )
    }
}

internal fun stableOutputFingerprintMatches(
    storageType: RecordingStorageType,
    expected: StableOutputFingerprint,
    actual: StableOutputFingerprint,
): Boolean {
    if (!copyDigestMatches(expected.digest, actual.digest)) return false
    return when (storageType) {
        RecordingStorageType.FILE -> {
            val expectedIdentity = expected.fileKey ?: return false
            actual.fileKey?.let { fileIdentityMatches(expectedIdentity, it) } == true
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val expectedIdentity = expected.providerIdentity ?: return false
            actual.providerIdentity?.let { providerRecordingIdentityMatches(expectedIdentity, it) } == true
        }
    }
}

/** Legacy MediaStore rebinding is available only to callers supplying a fresh complete payload read. */
internal fun verifiedSaveOutputFingerprintMatches(
    storageType: RecordingStorageType,
    expected: StableOutputFingerprint,
    actual: StableOutputFingerprint,
): Boolean {
    if (stableOutputFingerprintMatches(storageType, expected, actual)) return true
    if (!copyDigestMatches(expected.digest, actual.digest)) return false
    return when (storageType) {
        RecordingStorageType.FILE -> false
        RecordingStorageType.DOCUMENT -> sameDocumentOutputObjectAndSize(expected.providerIdentity, actual.providerIdentity)
        RecordingStorageType.MEDIASTORE -> isLegacyMediaStoreRevisionUpgrade(
            expected.providerIdentity.orEmpty(), actual.providerIdentity.orEmpty(),
        )
    }
}

private fun sameDocumentOutputObjectAndSize(before: String?, after: String?): Boolean {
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
    if (!target.staging || fingerprint.digest.byteCount <= 0L || !isDirectChildRecordingName(target.displayName)) return false
    when (target.storageType) {
        RecordingStorageType.FILE -> if (fingerprint.fileKey.isNullOrBlank()) return false
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> if (fingerprint.providerIdentity.isNullOrBlank()) return false
    }
    val record = VerifiedExportStagingRecord(
        storageType = target.storageType,
        id = target.id,
        byteCount = fingerprint.digest.byteCount,
        sha256Hex = fingerprint.digest.sha256.toHexString(),
        fileKey = fingerprint.fileKey,
        providerIdentity = fingerprint.providerIdentity,
        finalDisplayName = target.displayName,
        jobId = jobId,
    )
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
): Set<String> = entries.filterNotTo(mutableSetOf()) { raw ->
    decodeVerifiedExportStagingRecord(raw)?.let { record ->
        record.storageType == storageType &&
            record.id == id &&
            verifiedExportStagingRecordMatches(record, expectedFingerprint)
    } == true
}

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
    if (runCatching { java.util.UUID.fromString(jobId).toString() }.getOrNull() != jobId ||
        completedDigest.byteCount <= 0L || completedDigest.sha256.size != 32) return null
    val expectedHash = completedDigest.sha256.toHexString()
    val remaining = LinkedHashSet<String>()
    for (raw in entries) {
        val record = decodeVerifiedExportStagingRecord(raw)
        if (record == null) {
            val parts = raw.split('|')
            val recoveredJob = if (parts.firstOrNull() == VERIFIED_EXPORT_STAGING_JOB_VERSION)
                parts.getOrNull(8)?.let(::decodeCleanupField)?.let { candidate ->
                    runCatching { java.util.UUID.fromString(candidate).toString() }.getOrNull()
                } else null
            if (recoveredJob == jobId) return null
            remaining += raw
        } else if (record.jobId != jobId) {
            remaining += raw
        } else if (record.storageType != storageType || record.byteCount != completedDigest.byteCount ||
            record.sha256Hex != expectedHash) {
            return null
        }
    }
    return remaining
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

// Only accept marker bytes that a supported writer could have produced. In particular,
// a malformed optional field must not gain authority by decoding to an absent field.
private fun canonicalLegacyStagingMarker(raw: String, record: VerifiedExportStagingRecord, currentIdentity: String): Boolean {
    val numericIdentity = currentIdentity.substringBeforeLast(':')
    val legacyNameIdentity = "provider:MEDIASTORE:" + numericIdentity.substringAfter(':').substringAfter(':')
    if (record.providerIdentity != numericIdentity && record.providerIdentity != legacyNameIdentity) return false
    val encoded = encodeVerifiedExportStagingRecord(record)
    if (raw == encoded) return true
    if (record.finalDisplayName != null || record.jobId != null) return false
    val oldPrefix = "$VERIFIED_EXPORT_STAGING_VERSION_V1|${record.storageType.name}|"
    return raw == oldPrefix + encoded.substringAfter('|').substringAfter('|')
}

internal fun verifiedExportStagingRecoveryForFingerprint(
    entries: Set<String>,
    storageType: RecordingStorageType,
    id: String,
    fingerprint: StableOutputFingerprint,
): VerifiedExportStagingRecovery? {
    var legacyMarkers: MutableSet<String>? = null
    var found = false
    var finalName: String? = null
    var conflictingNames = false
    for (raw in entries) {
        val record = decodeVerifiedExportStagingRecord(raw) ?: continue
        if (record.storageType != storageType || record.id != id) continue
        if (!verifiedExportStagingRecordMatches(record, fingerprint)) {
            val stored = record.providerIdentity ?: continue
            val current = fingerprint.providerIdentity ?: continue
            if (storageType != RecordingStorageType.MEDIASTORE ||
                !isLegacyMediaStoreRevisionUpgrade(stored, current) ||
                !stagingDigestMatches(record, fingerprint) || !canonicalLegacyStagingMarker(raw, record, current)
            ) continue
            if (legacyMarkers == null) legacyMarkers = mutableSetOf()
            legacyMarkers.add(raw)
        }
        // Durable jobs own their rename/recovery transaction, including its publication receipt.
        if (record.jobId != null) return null
        found = true
        val name = record.finalDisplayName ?: continue
        if (finalName == null) finalName = name
        else if (finalName != name) conflictingNames = true
    }
    if (!found || (legacyMarkers != null && conflictingNames)) return null
    // Conflicting names cannot grant naming authority. Legacy records still prove their
    // fingerprint, but only an unambiguous new record can resolve a compact staging name.
    return VerifiedExportStagingRecovery(fingerprint, if (conflictingNames) null else finalName, legacyMarkers.orEmpty())
}

/** Called only after listing has published a verified nonjob staging row. */
internal fun retireListedStagingMarkers(
    context: Context,
    id: String,
    fingerprint: StableOutputFingerprint,
    legacyMarkers: Set<String>,
): Boolean = synchronized(verifiedExportStagingLock) {
    val current = verifiedExportStagingEntriesLocked(context)
    val remaining = current.filterNotTo(mutableSetOf()) { raw ->
        val record = decodeVerifiedExportStagingRecord(raw)
        record != null && record.jobId == null && record.id == id &&
            record.storageType == RecordingStorageType.MEDIASTORE &&
            (raw in legacyMarkers || verifiedExportStagingRecordMatches(record, fingerprint))
    }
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

internal fun suppressAndDeleteOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
): Boolean = runOutputCleanupFailClosed {
    val id = target.id
    val existingRawEntries = pendingOutputCleanupRawEntries(context, id)
    var exactEntry = pendingOutputCleanupRawMatchingFingerprint(
        entries = existingRawEntries,
        id = id,
        storageType = target.storageType,
        expectedFingerprint = expectedFingerprint,
    )?.let { raw -> PendingOutputCleanupEntry(raw, requireNotNull(decodePendingOutputCleanupRecord(raw))) }
    when (outputCleanupAssetState(context, target.storageType, id)) {
        OutputCleanupAssetState.MISSING -> {
            if (target.storageType == RecordingStorageType.FILE &&
                !confirmMissingFileRecordingDurable(File(id))
            ) {
                return false
            }
            // Positive absence needs no destructive authority. Revoke any recovery/suppression
            // metadata only after that absence is proven durable.
            if (!removeVerifiedExportStaging(context, target.storageType, id, expectedFingerprint)) return false
            // Positive durable absence invalidates only the same-ID cleanup entries observed at
            // the start of this operation. A newer concurrent failure may already have appended
            // a fresh record for a newly reused path/URI, and must remain suppressed.
            if (!removePendingOutputCleanupEntries(context, existingRawEntries)) return false
            return true
        }
        OutputCleanupAssetState.UNAVAILABLE -> return false
        OutputCleanupAssetState.PRESENT -> Unit
    }

    val current = readStableOutputFingerprint(context, target.storageType, id, expectedFingerprint.providerIdentity)
        ?: return false
    if (!stableOutputFingerprintMatches(target.storageType, expectedFingerprint, current)) return false

    if (exactEntry == null) {
        val newRecord = PendingOutputCleanupRecord(
            storageType = target.storageType,
            id = id,
            byteCount = current.digest.byteCount,
            sha256Hex = current.digest.sha256.toHexString(),
            fileKey = current.fileKey,
            providerIdentity = current.providerIdentity,
        )
        // Install this exact authority alongside any older same-ID records. Replacing them here
        // lets a stale producer erase a newer failure record; replay removes obsolete records
        // independently once current content/identity proves they are stale.
        if (!putPendingOutputCleanup(context, newRecord)) return false
        exactEntry = PendingOutputCleanupEntry(encodePendingOutputCleanupRecord(newRecord), newRecord)
    }
    val entry = requireNotNull(exactEntry)
    val record = entry.record
    // The cleanup journal now owns the exact verified object. Recovery authority may be revoked;
    // if that commit fails, leave both records in place and keep the bytes.
    if (!removeVerifiedExportStaging(context, target.storageType, id, expectedFingerprint)) return false

    val cleaned = deletePendingOutputAsset(context, record)
    cleaned && removePendingOutputCleanupEntry(context, entry.raw)
}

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
    val rawEntries = synchronized(outputCleanupJournalLock) { pendingOutputCleanupEntriesLocked(context) }
    for (raw in rawEntries) {
        val record = decodePendingOutputCleanupRecord(raw)
        if (record == null) {
            // Malformed cleanup metadata has no destructive authority, but discarding it can
            // expose a cancelled/failed final-name output. Keep it suppression-only.
            continue
        }
        if (!pendingOutputCleanupTargetHasManagedFileAuthority(
                record,
                managedRecordingFileDirectoryIds(context),
            )
        ) {
            // A structurally valid absolute path is still not deletion authority. Corrupt or
            // legacy journal data outside Reverb's managed roots remains suppression-only.
            continue
        }
        if (pendingFileOutputCleanupRequiresClaimReplay(record)) {
            when (outputCleanupClaimState(record)) {
                OutputCleanupClaimState.WAIT -> continue
                OutputCleanupClaimState.NONE -> Unit
                is OutputCleanupClaimState.REPLAY -> {
                    if (deletePendingOutputAsset(context, record)) {
                        removePendingOutputCleanupEntry(context, raw)
                    }
                    continue
                }
            }
        }
        when (outputCleanupAssetState(context, record.storageType, record.id)) {
            OutputCleanupAssetState.MISSING -> {
                if (record.storageType == RecordingStorageType.FILE &&
                    !confirmMissingFileRecordingDurable(File(record.id))
                ) {
                    continue
                }
                removePendingOutputCleanupEntry(context, raw)
                continue
            }
            OutputCleanupAssetState.UNAVAILABLE -> continue
            OutputCleanupAssetState.PRESENT -> Unit
        }
        val fingerprint = readStableOutputFingerprint(context, record.storageType, record.id, record.providerIdentity,
            forPendingCleanupDeletion = true) ?: continue
        when (classifyPendingOutputCleanup(
            record,
            fingerprint.digest.byteCount,
            fingerprint.digest.sha256.toHexString(),
            fingerprint.fileKey,
            fingerprint.providerIdentity,
        )) {
            PendingOutputCleanupMatch.UNPROVEN -> {
                // Legacy provider cleanup records have content fingerprints but no stable
                // object identity. Keep them suppressed, but never delete on that evidence.
                continue
            }
            PendingOutputCleanupMatch.REPLACED -> {
                // A different object/content now owns the path or URI. Abandon the stale
                // cleanup intent so replacement data is neither deleted nor kept hidden.
                if (record.storageType == RecordingStorageType.FILE &&
                    !confirmFileDirectoryStateDurable(File(record.id))
                ) {
                    continue
                }
                removePendingOutputCleanupEntry(context, raw)
                continue
            }
            PendingOutputCleanupMatch.EXACT -> Unit
        }
        if (deletePendingOutputAsset(context, record)) {
            removePendingOutputCleanupEntry(context, raw)
        }
    }
}

private fun pendingOutputCleanupEntriesLocked(context: Context): Set<String> =
    getRecorderPreferences(context).requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP)

internal fun pendingOutputCleanupRawEntriesForId(
    entries: Set<String>,
    id: String,
): Set<String> = entries.filterTo(mutableSetOf()) { raw ->
    pendingOutputCleanupSuppressedId(raw) == id
}

private fun pendingOutputCleanupRawEntries(context: Context, id: String): Set<String> =
    synchronized(outputCleanupJournalLock) {
        pendingOutputCleanupRawEntriesForId(pendingOutputCleanupEntriesLocked(context), id)
    }

internal fun pendingOutputCleanupRawMatchingFingerprint(
    entries: Collection<String>,
    id: String,
    storageType: RecordingStorageType,
    expectedFingerprint: StableOutputFingerprint,
): String? = entries.firstOrNull { raw ->
    decodePendingOutputCleanupRecord(raw)?.let { record ->
        record.id == id && pendingOutputCleanupRecordMatchesFingerprint(
            record, storageType, expectedFingerprint,
        )
    } == true
}

internal fun pendingOutputCleanupEntriesAfterAppend(
    entries: Set<String>,
    raw: String,
): Set<String> = entries + raw

private fun putPendingOutputCleanup(context: Context, record: PendingOutputCleanupRecord): Boolean =
    synchronized(outputCleanupJournalLock) {
        val current = pendingOutputCleanupEntriesLocked(context)
        val raw = encodePendingOutputCleanupRecord(record)
        getRecorderPreferences(context).commitDurableStringSetReplacement(
            key = PrefKey.PENDING_OUTPUT_CLEANUP,
            previousEntries = current,
            updatedEntries = pendingOutputCleanupEntriesAfterAppend(current, raw),
        )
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
    if (!pendingFileOutputCleanupHasDeleteAuthority(record)) {
        // Legacy/NIO FILE identities can still own an older hidden claim, so recover that claim
        // back to visible/preserved bytes. They may not create a new claim or physically delete:
        // equal bytes plus a path-scoped legacy identity are suppression evidence only.
        if (claimState is OutputCleanupClaimState.REPLAY) {
            replayClaimedFileDeletion(claimState.intent, claimState.file, restoreMove = restoreMove)
        }
        return false
    }
    val result = when (claimState) {
        OutputCleanupClaimState.WAIT -> return false
        OutputCleanupClaimState.NONE -> deleteClaimedFile(intent, restoreMove = restoreMove)
        is OutputCleanupClaimState.REPLAY -> replayClaimedFileDeletion(claimState.intent, claimState.file, restoreMove = restoreMove)
    }
    return when (result) {
        FileDeletionClaimResult.RETRY -> false
        FileDeletionClaimResult.MISMATCH_PRESERVED ->
            confirmFileDirectoryStateDurable(File(record.id))
        FileDeletionClaimResult.DELETED -> {
            val source = File(record.id)
            if (!confirmFileDirectoryStateDurable(source)) return false
            val sourceObservation = observeStoragePath(source)
            when (sourceObservation.state) {
                StoragePathState.MISSING -> true
                StoragePathState.UNAVAILABLE -> false
                StoragePathState.PRESENT -> !sourceObservation.isRegularFile ||
                    !fileIdentityMatches(identity, resolveFileIdentity(source))
            }
        }
    }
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

private fun encodeCleanupField(value: String): String = Base64.getUrlEncoder().withoutPadding()
    .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

private fun decodeCleanupField(value: String): String? = runCatching {
    String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)
}.getOrNull()

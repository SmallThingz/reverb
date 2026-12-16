package app.smallthingz.reverb

import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

/**
 * Android primitives for the persisted storage receipts. The Rust owner chooses the
 * envelope, field authority, exact columns and version. Preserve the platform's legacy
 * decoder behaviour (lossy UTF-8 for opaque tokens, strict for basenames and FILE copy).
 */
internal object StorageReceipts {
    init { System.loadLibrary("reverb_file_move") }
    const val CLEANUP = 1
    const val STAGE = 2
    const val DELETION = 3
    const val COPY = 4
    const val SUPPRESSION = 5
    const val JOB_HINT = 6
    const val DELETION_HINT = 7
    const val TORN_FILE = 8

    enum class Effect {
        CLAIM_STATE, REPLAY, PARENT, FILE_STATE, PROVIDER_STATE, CONFIRM_MISSING,
        PINNED, FINGERPRINT, SAME_OBJECT, MATCH_DIGEST, TARGET_CURRENT, RECHECK, DELETE, RESTORE,
        TRY_CLAIM, RESERVE_STATE, REGULAR, OBSERVE, OBSERVE_VERIFIED,
        AVAILABLE, ELIGIBLE, FRESH_PROOF, RECEIPT, SAME_TARGET, SAME_TREE, CATALOG,
    }
    const val REPLAY = 1
    const val VERIFY_CLAIM = 2
    const val CLAIM = 3
    const val RECOVER_NAME = 4
    const val COMPLETION = 5
    const val PRESERVE_MOVED = 6
    const val RECOVER_COPY = 10
    const val CLAIM_TOKEN = 10
    external fun effects(operation: Int, first: Boolean, second: Boolean, third: Boolean,
        callback: java.util.function.IntUnaryOperator): Int
    external fun matchProof(storage: Int, digest: Boolean, publication: Boolean, expectedFile: String?,
        expectedProvider: String?, currentFile: String?, currentProvider: String?): Int
    external fun admit(operation: Int, storage: Int, bytes: Long, valid: Boolean, file: Boolean, provider: Boolean): Boolean
    private fun platformProof(storage: Int, publication: Boolean, before: String, after: String): Boolean {
        if (storage == 1) return fileIdentityMatches(before, after)
        return providerRecordingIdentityMatches(before, after) ||
            (publication && storage == 2 && sameDocumentOutputObjectAndSize(before, after))
    }

    private fun recover(load: () -> VerifiedExportStagingRecovery?) = load()
    private fun fullName(proof: VerifiedExportStagingRecovery) = proof.finalDisplayName
    private fun consistent(proof: VerifiedExportStagingRecovery, name: String) =
        proof.legacyMarkers.isEmpty() || proof.finalDisplayName == null || name == proof.finalDisplayName
    private fun stageResult(kind: Int, session: String, name: String, proof: VerifiedExportStagingRecovery?) =
        StagingOutputRecovery(StagingOutputMetadata(StagingOutputKind.entries[kind - 1], session, name),
            proof?.fingerprint, proof?.legacyMarkers.orEmpty())
    fun digest(name: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(Charsets.UTF_8)).toHexString()

    const val NAME = 9
    external fun component(name: String, session: String, token: String): Int
    external fun read(kind: Int, raw: String, supplied: String? = null,
        load: (() -> VerifiedExportStagingRecovery?)? = null): Any?

    enum class Query { ID, PUBLISHED, FIRST, REMOVE, JOB, RECOVER, RETIRE, COPY_TOKEN }

    fun hasFileCopyToken(entries: Set<String>, token: String): Boolean =
        entries.isNotEmpty() && checkNotNull(select(Query.COPY_TOKEN, entries, token)).retained.isNotEmpty()

    // Each cursor is confined to one native call. Only a fully completed scan
    // exposes its retained preimages to the existing durable commit barrier.
    class Selection(entries: Collection<String>, val legacy: Set<String>?) {
        val rows = entries.iterator()
        val retained = linkedSetOf<String>()
        var name: String? = null
    }

    fun select(query: Query, entries: Collection<String>, key: String, storage: RecordingStorageType? = null,
        fingerprint: StableOutputFingerprint? = null, digest: CopyDigest? = fingerprint?.digest,
        legacy: Set<String>? = null) = Selection(entries, legacy).takeIf {
        scan(query.ordinal, it, key, storage?.storageCode?.toInt() ?: 0, digest?.byteCount ?: -1L,
            digest?.sha256?.toHexString(), fingerprint?.fileKey, fingerprint?.providerIdentity)
    }

    private external fun scan(query: Int, cursor: Selection, key: String, storage: Int, bytes: Long,
        hash: String?, file: String?, provider: String?): Boolean
    private fun next(cursor: Selection): String? =
        if (cursor.rows.hasNext()) requireNotNull(cursor.rows.next()) else null
    private fun retain(cursor: Selection, raw: String) { cursor.retained.add(raw) }
    private fun listed(cursor: Selection, raw: String) = cursor.legacy?.contains(raw) == true
    private fun resolve(cursor: Selection, name: String) { cursor.name = name }

    // Only accept marker bytes that a supported writer could have produced. In particular,
    // a malformed optional field must not gain authority by decoding to an absent field.
    private fun canonicalLegacyStagingMarker(raw: String, record: VerifiedExportStagingRecord, currentIdentity: String): Boolean {
        val numericIdentity = currentIdentity.substringBeforeLast(':')
        val legacyNameIdentity = "provider:MEDIASTORE:" + numericIdentity.substringAfter(':').substringAfter(':')
        if (record.providerIdentity != numericIdentity && record.providerIdentity != legacyNameIdentity) return false
        val encoded = encodeVerifiedExportStagingRecord(record)
        if (raw == encoded) return true
        if (record.finalDisplayName != null || record.jobId != null) return false
        val oldPrefix = "v1|${record.storageType.name}|"
        return raw == oldPrefix + encoded.substringAfter('|').substringAfter('|')
    }

    private external fun layout(kind: Int, source: Int, present: Int, filled: Int): Int
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    // Bit i refers to the original column, not its position after omissions.
    fun write(kind: Int, source: Int, vararg fields: String?): String {
        var present = 0
        var filled = 0
        fields.forEachIndexed { i, value ->
            if (value != null) {
                present = present or (1 shl i)
                if (kind == DELETION && value.isNotBlank()) filled = filled or (1 shl i)
            }
        }
        val plan = layout(kind, source, present, filled)
        if (plan == 0) return ""
        return buildString(256) {
            append('v').append(plan ushr 24)
            fields.forEachIndexed { i, value ->
                if (plan and (1 shl i) != 0) {
                    append('|')
                    if (!value.isNullOrEmpty()) append(if (plan and (4096 shl i) != 0)
                        encoder.encodeToString(value.toByteArray(Charsets.UTF_8)) else value)
                }
            }
        }
    }

    private fun text(s: String, start: Int, end: Int, op: Int): String? {
        val value = s.substring(start, end)
        return try {
            when (op) {
                0 -> value
                1 -> value.lowercase()
                2 -> String(decoder.decode(value), Charsets.UTF_8).takeIf { it.isNotBlank() }
                3 -> Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoder.decode(value))).toString()
                4 -> UUID.fromString(value).toString()
                5 -> UUID.fromString(String(decoder.decode(value), Charsets.UTF_8)).toString()
                6 -> value.toLongOrNull()?.toString()
                7 -> File(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(decoder.decode(value))).toString()).takeIf { it.isAbsolute }?.path
                8 -> value.takeIf { it.all(Char::isDigit) }
                else -> error("Unknown receipt text operation")
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private fun validId(code: Int, id: String) =
        recordingStorageIdIsValid(RecordingStorageType.entries[code - 1], id)

    private fun sameFile(created: String, verified: String) = sameFileObjectAcrossRename(created, verified)

    private fun output(staging: Boolean, code: Int, bytes: Long, id: String, hash: String, file: String?,
        provider: String?, name: String?, job: String?): Any {
        val storage = RecordingStorageType.entries[code - 1]
        return if (staging) VerifiedExportStagingRecord(storage, id, bytes, hash, file, provider, name, job)
        else PendingOutputCleanupRecord(storage, id, bytes, hash, file, provider)
    }

    private fun deletion(source: Int, target: Int, deleted: Boolean, bytes: Long, id: String, hash: String,
        token: String?, key: String?, targetId: String?, proof: String?) =
        PendingDeletionIntent(id, bytes, hash, deleted, RecordingStorageType.entries.getOrNull(source - 1),
            token, key, RecordingStorageType.entries.getOrNull(target - 1), targetId, proof)

    private fun copy(purpose: Int, phase: Int, bytes: Long, token: String, source: String, name: String,
        target: String, key: String, hash: String, created: String, verified: String) =
        FileCopyPublication(token, FileCopyPurpose.entries[purpose - 1], source, name, target, key, bytes,
            hash, FileCopyPhase.entries[phase - 1], created, verified)
}

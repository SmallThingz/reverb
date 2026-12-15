package app.smallthingz.reverb

import android.provider.MediaStore
import java.net.URI

private const val DOCUMENT_PATH = 1
private const val MEDIA_PATH = 2

// Keep the platform's exact URI envelope and spelling rules. The Rust owner
// sees only the already parsed raw path and never opens a provider or file.
private fun storageContentUri(id: String): URI? = runCatching {
    URI(id).takeIf { uri ->
        uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
            uri.rawAuthority == uri.authority && uri.rawQuery == null && uri.rawFragment == null
    }
}.getOrNull()

// The old platform parsers returned a negative receipt on temporary allocation
// failure. Do not catch native linkage or initialization failures here.
private inline fun <T> storageAllocationOr(fallback: T, block: () -> T): T = try {
    block()
} catch (_: OutOfMemoryError) {
    fallback
}

private fun storagePath(uri: URI, tree: URI? = null, mode: Int = DOCUMENT_PATH): Int =
    storageAllocationOr(0) {
        CapturePolicy.recordingStoragePath(uri.rawPath.orEmpty(), tree?.let { it.rawPath.orEmpty() }, mode)
    }

internal fun documentTreeIdIsValid(id: String): Boolean =
    storageContentUri(id)?.let { storagePath(it) == 1 } ?: false

/** Normalize external URI spelling once; durable journals still require the canonical form. */
internal fun canonicalDocumentTreeId(id: String): String? = storageAllocationOr(null) {
    val uri = storageContentUri(id) ?: return@storageAllocationOr null
    val raw = uri.rawPath.orEmpty()
    val canonical = CapturePolicy.canonicalStorageTreePath(raw) ?: return@storageAllocationOr null
    if (canonical == raw) id else "content://${uri.authority}$canonical"
}

internal fun documentRecordingIdIsValid(id: String): Boolean =
    storageContentUri(id)?.let { storagePath(it) == 2 } ?: false

// Rust admitted precisely /tree/<canonical>/document/<canonical>. Keep the
// validated authority and escaped tree bytes; never decode or normalize a journal ID.
internal fun documentRecordingTreeId(id: String): String? = storageAllocationOr(null) {
    if (documentRecordingIdIsValid(id)) id.substringBeforeLast("/document/") else null
}

internal fun documentRecordingBelongsToTree(recordingId: String, treeId: String): Boolean {
    val recording = storageContentUri(recordingId) ?: return false
    val tree = storageContentUri(treeId) ?: return false
    return recording.authority == tree.authority &&
        storagePath(recording, tree) == 2
}

internal fun mediaStoreRecordingIdIsValid(id: String): Boolean = storageAllocationOr(false) {
    val uri = storageContentUri(id) ?: return@storageAllocationOr false
    // java.net.URI lazily decodes path escapes; that temporary work can also fail.
    uri.authority == MediaStore.AUTHORITY && uri.rawPath == uri.path &&
        storagePath(uri, mode = MEDIA_PATH) == 1
}

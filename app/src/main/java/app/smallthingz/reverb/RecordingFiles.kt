package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.RecordingReadCleanup
import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.closeRejectedOwnerOrThrow
import app.smallthingz.nativecomponents.reverb.openChildOrCloseOwner
import app.smallthingz.nativecomponents.reverb.withOwnedResource
import app.smallthingz.nativecomponents.reverb.NoReplaceFileMove
import app.smallthingz.nativecomponents.reverb.NoReplaceFileMove.NoReplaceMoveUnsupported
import android.database.Cursor
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.app.RecoverableSecurityException
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.channels.FileChannel
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.UUID

private val TAG = "RecordingFiles"
private const val ILLEGAL_FILENAME_CHARS = "\\/*?\"<>|"

internal fun hasIllegalRecordingNameCharacters(name: String): Boolean =
    name.any { it in ILLEGAL_FILENAME_CHARS }

private val SUPPORTED_RECORDING_EXTENSIONS = ExportFormat.entries.map { it.extension }
private const val FILE_COPY_BUFFER_BYTES = 128 * 1024
private const val VERIFIED_FILE_IDENTITY_QUERY = "reverb_identity"
private const val STAGING_OUTPUT_PREFIX = "reverb-partial-"
private const val STAGING_SESSION_SEPARATOR = "__"
private const val MAX_RECORDING_COMPONENT_UTF8_BYTES = 255
private const val MAX_COLLISION_SUFFIX_UTF8_BYTES = 13 // " (2147483647)"
private const val STAGING_NAME_DIGEST_PREFIX = "~"
private val OUTPUT_STAGING_SESSION_ID = UUID.randomUUID().toString()

internal enum class StagingOutputKind(
    val storageCode: Byte,
    private val legacyWireName: String,
) {
    EXPORT(1, "export"), // Legacy pre-verification-marker staging.
    EXPORT_TRACKED(2, "export-v2"),
    COPY(3, "copy"),
    ;

    companion object {
        fun fromWireValue(value: String): StagingOutputKind? {
            val code = value.toIntOrNull()
            if (code != null) return entries.firstOrNull { it.storageCode.toInt() == code }
            return entries.firstOrNull { it.legacyWireName == value }
        }
    }
}

internal data class StagingOutputMetadata(
    val kind: StagingOutputKind,
    val sessionId: String,
    val finalDisplayName: String,
)
internal const val MEDIA_STORE_DIRECTORY_ID = "mediastore:external:Music/Reverb"
private val MEDIA_STORE_RELATIVE_PATH = "${Environment.DIRECTORY_MUSIC}/${APP_STORAGE_FOLDER_NAME}/"

internal fun mediaStoreRelativePathIsManaged(
    value: String?,
    managedRelativePath: String = MEDIA_STORE_RELATIVE_PATH,
): Boolean = value == managedRelativePath


enum class RecordingStorageType(val storageCode: Byte) {
    FILE(1),
    DOCUMENT(2),
    MEDIASTORE(3),
    ;

    companion object {
        fun fromStorageCode(value: Int): RecordingStorageType? =
            entries.firstOrNull { it.storageCode.toInt() == value }

        fun fromLegacyName(value: String?): RecordingStorageType? = entries.firstOrNull { it.name == value }
    }
}

internal fun recordingStorageIdIsValid(
    storageType: RecordingStorageType,
    id: String,
): Boolean {
    if (id.isBlank()) return false
    return when (storageType) {
        RecordingStorageType.FILE -> File(id).let { file -> file.isAbsolute && file.parentFile != null }
        RecordingStorageType.DOCUMENT -> documentRecordingIdIsValid(id)
        RecordingStorageType.MEDIASTORE -> mediaStoreRecordingIdIsValid(id)
    }
}

private data class DocumentStorageScope(
    val authority: String,
    val treeId: String,
    val documentId: String?,
)

private const val ANDROID_URI_UNRESERVED = "_-!.~'()*"
private val HEX_DIGITS = "0123456789ABCDEF"

private fun androidUriEncodeComponent(value: String): String = buildString {
    var current = 0
    while (current < value.length) {
        val allowedStart = current
        while (current < value.length) {
            val char = value[current]
            val allowed = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char in ANDROID_URI_UNRESERVED
            if (!allowed) break
            current++
        }
        if (current > allowedStart) append(value, allowedStart, current)
        if (current == value.length) break

        val encodedStart = current
        while (current < value.length) {
            val char = value[current]
            val allowed = char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                char in ANDROID_URI_UNRESERVED
            if (allowed) break
            current++
        }
        value.substring(encodedStart, current).toByteArray(StandardCharsets.UTF_8).forEach { byte ->
            val unsigned = byte.toInt() and 0xff
            append('%')
            append(HEX_DIGITS[unsigned ushr 4])
            append(HEX_DIGITS[unsigned and 0x0f])
        }
    }
}

private fun documentStorageSegmentIsCanonical(raw: String): Boolean {
    if (raw.isBlank()) return false
    return runCatching {
        val decoded = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        raw == androidUriEncodeComponent(decoded)
    }.getOrDefault(false)
}

private fun parseDocumentStorageScope(id: String): DocumentStorageScope? = runCatching {
    val uri = URI(id)
    if (uri.scheme != "content" || uri.authority.isNullOrBlank() ||
        uri.rawAuthority != uri.authority || uri.rawQuery != null || uri.rawFragment != null
    ) {
        return@runCatching null
    }
    val segments = uri.rawPath.orEmpty().split('/')
    when {
        segments.size == 3 && segments[0].isEmpty() &&
            segments[1] == "tree" && documentStorageSegmentIsCanonical(segments[2]) ->
            DocumentStorageScope(requireNotNull(uri.authority), segments[2], null)
        segments.size == 5 && segments[0].isEmpty() &&
            segments[1] == "tree" && documentStorageSegmentIsCanonical(segments[2]) &&
            segments[3] == "document" && documentStorageSegmentIsCanonical(segments[4]) ->
            DocumentStorageScope(requireNotNull(uri.authority), segments[2], segments[4])
        else -> null
    }
}.getOrNull()

internal fun documentTreeIdIsValid(id: String): Boolean {
    val tree = parseDocumentStorageScope(id) ?: return false
    return tree.documentId == null
}

/** Normalize external URI spelling once; durable journals still require the canonical form. */
internal fun canonicalDocumentTreeId(id: String): String? = runCatching {
    val uri = URI(id)
    if (uri.scheme != "content" || uri.authority.isNullOrBlank() ||
        uri.rawAuthority != uri.authority || uri.rawQuery != null || uri.rawFragment != null
    ) return@runCatching null
    val segments = uri.rawPath.orEmpty().split('/')
    if (segments.size != 3 || segments[0].isNotEmpty() || segments[1] != "tree") return@runCatching null
    val raw = segments[2]
    val bytes = ByteArrayOutputStream(raw.length)
    var offset = 0
    while (offset < raw.length) {
        if (raw[offset] == '%') {
            bytes.write(raw.substring(offset + 1, offset + 3).toInt(16))
            offset += 3
        } else {
            val end = raw.indexOf('%', offset).takeIf { it >= 0 } ?: raw.length
            bytes.write(raw.substring(offset, end).toByteArray(StandardCharsets.UTF_8))
            offset = end
        }
    }
    // Reject malformed UTF-8 instead of silently retargeting it to a replacement glyph.
    val decoded = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
    if (decoded.isBlank() || decoded.any { it == '\u0000' }) return@runCatching null
    val normalized = "content://${uri.authority}/tree/${androidUriEncodeComponent(decoded)}"
    normalized.takeIf(::documentTreeIdIsValid)
}.getOrNull()

internal fun documentRecordingIdIsValid(id: String): Boolean =
    parseDocumentStorageScope(id)?.documentId != null

internal fun documentRecordingBelongsToTree(
    recordingId: String,
    treeId: String,
): Boolean {
    val recording = parseDocumentStorageScope(recordingId) ?: return false
    val tree = parseDocumentStorageScope(treeId) ?: return false
    return recording.documentId != null && tree.documentId == null &&
        recording.authority == tree.authority && recording.treeId == tree.treeId
}

internal fun mediaStoreRecordingIdIsValid(id: String): Boolean = runCatching {
    val uri = URI(id)
    val segments = uri.rawPath.orEmpty().split('/')
    val rowIdText = segments.getOrNull(4).orEmpty()
    val rowId = rowIdText.toLongOrNull()
    uri.scheme == "content" &&
        uri.authority == MediaStore.AUTHORITY &&
        uri.rawAuthority == uri.authority &&
        uri.rawQuery == null &&
        uri.rawFragment == null &&
        uri.rawPath == uri.path &&
        segments.size == 5 &&
        segments[0].isEmpty() &&
        segments[1].isNotBlank() &&
        segments[2] == "audio" &&
        segments[3] == "media" &&
        rowId != null &&
        rowId.toString() == rowIdText
}.getOrDefault(false)

internal fun managedRecordingFileDirectoryIds(context: Context): Set<String> = setOf(
    getSavedRecordingsDirectory(context.applicationContext).absolutePath,
    getSharedMusicRecordingsDirectory().absolutePath,
)

internal fun recordingFileStorageIdIsManaged(
    id: String,
    managedDirectoryIds: Set<String>,
): Boolean {
    if (!recordingStorageIdIsValid(RecordingStorageType.FILE, id)) return false
    val parent = File(id).parentFile?.absolutePath ?: return false
    return parent in managedDirectoryIds
}

internal fun recordingFileStorageIdIsManaged(context: Context, id: String): Boolean =
    recordingFileStorageIdIsManaged(id, managedRecordingFileDirectoryIds(context))

internal enum class RecordingAssetState {
    PRESENT,
    MISSING,
    UNAVAILABLE,
}

data class RecordingOutputTarget(
    val id: String,
    val displayName: String,
    val mimeType: String,
    val storageType: RecordingStorageType,
    val directoryId: String,
    val startedAtMillis: Long,
    val file: File? = null,
    val uri: Uri? = null,
    val staging: Boolean,
    val stagingDisplayName: String = "",
    val stagingIdentity: String = "",
    val publishedIdentity: String = "",
) {
    // Only the live creator can carry descriptor evidence into its first writable open.
    internal var stagingDescriptorProof: ProviderPayloadRevision? = null
        private set

    internal fun withStagingDescriptorProof(proof: ProviderPayloadRevision?): RecordingOutputTarget = apply {
        stagingDescriptorProof = proof
    }
}

/** Legacy app-private location used by older Reverb builds; always scanned for recovery. */
fun getSavedRecordingsDirectory(context: Context): File {
    val baseDir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        ?: File(context.filesDir, "recordings")
    return File(baseDir, APP_STORAGE_FOLDER_NAME)
}

@Suppress("DEPRECATION")
internal fun getSharedMusicRecordingsDirectory(): File =
    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), APP_STORAGE_FOLDER_NAME)

internal fun usesMediaStoreDefaultStorage(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt >= Build.VERSION_CODES.Q

internal fun requiresLegacyPublicStoragePermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
    sdkInt < Build.VERSION_CODES.Q

internal fun configuredExportTreePreferenceIsUsable(raw: String?): Boolean =
    raw == null || documentTreeIdIsValid(raw)

internal fun configuredExportTreePreferenceId(preferences: android.content.SharedPreferences): String? {
    val raw = requireDurablePreference(
        present = preferences.contains(PrefKey.EXPORT_DIRECTORY_URI),
        absent = null,
        label = PrefKey.EXPORT_DIRECTORY_URI.name,
    ) {
        preferences.getString(PrefKey.EXPORT_DIRECTORY_URI, null)
            ?: throw IllegalStateException("Unreadable durable export tree authority: null string")
    } ?: return null
    return canonicalDocumentTreeId(raw)
        ?: throw IllegalStateException("Unreadable durable export tree authority")
}

fun getConfiguredExportTreeUri(context: Context): Uri? =
    configuredExportTreePreferenceId(getRecorderPreferences(context))?.toUri()

internal fun getConfiguredExportTreeUriForSettings(context: Context): Uri? {
    val raw = getRecorderPreferences(context).safeString(PrefKey.EXPORT_DIRECTORY_URI) ?: return null
    return canonicalDocumentTreeId(raw)?.toUri()
}

internal inline fun commitConfiguredExportTreeUriChange(
    updatedValue: String?,
    write: (String?) -> Boolean,
    restoreInMemory: () -> Unit,
): Boolean = commitDurablePreferenceOrRestoreInMemory(
    commit = { write(updatedValue) },
    restoreInMemory = restoreInMemory,
)

fun setConfiguredExportTreeUri(
    context: Context,
    treeUri: Uri?,
): Boolean {
    val updatedValue = treeUri?.let { canonicalDocumentTreeId(it.toString()) ?: return false }
    if (!configuredExportTreePreferenceIsUsable(updatedValue)) return false
    val preferences = getRecorderPreferences(context)
    val previousValue = preferences.snapshotDurablePreferenceValue(PrefKey.EXPORT_DIRECTORY_URI)
    return commitConfiguredExportTreeUriChange(
        updatedValue = updatedValue,
        write = { value ->
            val editor = preferences.edit()
            if (value != null) editor.putString(PrefKey.EXPORT_DIRECTORY_URI, value)
            else editor.remove(PrefKey.EXPORT_DIRECTORY_URI)
            editor.commit()
        },
        restoreInMemory = {
            preferences.edit()
                .restoreDurablePreferenceValue(PrefKey.EXPORT_DIRECTORY_URI, previousValue)
                .commit()
        },
    )
}

fun getConfiguredOutputDirectoryId(context: Context): String {
    return getOutputDirectoryId(context, getConfiguredExportTreeUri(context))
}

fun getOutputDirectoryId(
    context: Context,
    treeUri: Uri?,
): String {
    if (treeUri != null) {
        return requireNotNull(canonicalDocumentTreeId(treeUri.toString())) {
            "Output directory is not a valid document tree"
        }
    }
    return if (usesMediaStoreDefaultStorage()) {
        MEDIA_STORE_DIRECTORY_ID
    } else {
        getSharedMusicRecordingsDirectory().absolutePath
    }
}

fun describeConfiguredOutputDirectory(context: Context): String {
    return describeOutputDirectory(context, getConfiguredExportTreeUri(context))
}

fun describeOutputDirectory(
    context: Context,
    treeUri: Uri?,
): String {
    if (treeUri == null) {
        return "${Environment.DIRECTORY_MUSIC}/${APP_STORAGE_FOLDER_NAME}"
    }
    val documentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    return documentId
        ?.substringAfterLast(':')
        ?.trimEnd('/')
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
        ?: treeUri.toString()
}

internal fun encodeVerifiedFileProviderIdentity(identity: String): String {
    require(identity.isNotBlank()) { "Recording identity is required" }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(identity.toByteArray(Charsets.UTF_8))
}

internal fun decodeVerifiedFileProviderIdentity(encoded: String): String? = runCatching {
    String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
}.getOrNull()?.takeIf { it.isNotBlank() }

internal fun verifiedFileProviderIdentity(uri: Uri): String? {
    val encoded = uri.getQueryParameter(VERIFIED_FILE_IDENTITY_QUERY)
        ?.takeIf { it.isNotBlank() } ?: return null
    return decodeVerifiedFileProviderIdentity(encoded)
}

internal fun buildVerifiedFileProviderUri(
    context: Context,
    file: File,
    expectedIdentity: String,
): Uri {
    require(expectedIdentity.isNotBlank()) { "Recording identity is required" }
    return FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        .buildUpon()
        .appendQueryParameter(
            VERIFIED_FILE_IDENTITY_QUERY,
            encodeVerifiedFileProviderIdentity(expectedIdentity),
        )
        .build()
}

fun buildRecordingUri(
    context: Context,
    recording: RecordingEntity,
): Uri {
    return when (recording.storageType) {
        RecordingStorageType.FILE -> {
            check(recordingFileIdentityMatches(recording)) { "Recording changed on disk: ${recording.id}" }
            buildVerifiedFileProviderUri(context, File(recording.id), recording.fileIdentity)
        }

        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            check(recording.fileIdentity.isNotBlank()) {
                "Recording identity is unavailable; refresh the Library before sharing"
            }
            buildVerifiedProviderUri(context, recording)
        }
    }
}

fun buildShareRecordingsIntent(
    context: Context,
    recordings: Collection<RecordingEntity>,
): Intent {
    require(recordings.isNotEmpty()) { "At least one recording is required" }

    val recordingList = recordings.toList()
    val uris = recordingList.map { buildRecordingUri(context, it) }
    val mimeTypes = recordingList
        .map { it.mimeType.ifBlank { FALLBACK_MIME_TYPE_AUDIO } }
        .distinct()
    val mimeType = mimeTypes.singleOrNull() ?: FALLBACK_MIME_TYPE_AUDIO
    val action = if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE

    return Intent(action).apply {
        type = mimeType
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (uris.size == 1) {
            putExtra(Intent.EXTRA_STREAM, uris.single())
        } else {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }

        clipData = ClipData.newUri(
            context.contentResolver,
            recordingList.first().displayName,
            uris.first(),
        ).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
    }
}

fun formatRecordingStartTimestamp(context: Context, startedAtMillis: Long): String {
    val date = java.util.Date(startedAtMillis)
    val timeFormat = android.text.format.DateFormat.getTimeFormat(context)
    return timeFormat.format(date)
}

private data class RecordingMediaMetadata(
    val durationMillis: Long,
    val codecSummary: String,
)

private data class RetrievedMediaMetadata(
    val durationMillis: Long?,
    val bitrate: Int?,
    val sampleRate: Int?,
)

private fun inspectRecordingMedia(
    context: Context,
    descriptor: FileDescriptor,
    displayName: String,
    fallbackDurationMillis: Long,
): RecordingMediaMetadata {
    val cleanup = optionalRecordingProbeCleanup(context, "Recording metadata retriever cleanup")
    val retriever = MediaMetadataRetriever()
    val metadata = try {
        cleanup.use(
            owner = retriever,
            release = { it.release() },
        ) { configured ->
            configured.setDataSource(descriptor)
            RetrievedMediaMetadata(
                durationMillis = configured.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
                bitrate = configured.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull(),
                sampleRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    configured.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull()
                } else null,
            )
        }
    } catch (error: Exception) {
        Log.w(TAG, "Unable to inspect recording metadata for $displayName", error)
        null
    }

    val duration = metadata?.durationMillis?.takeIf { it > 0L }
        ?: fallbackDurationMillis.takeIf { it > 0L }
        ?: 0L
    return RecordingMediaMetadata(
        durationMillis = duration,
        codecSummary = resolveRecordingCodecInfo(
            extension = displayName.substringAfterLast('.', ""),
            bitrate = metadata?.bitrate,
            sampleRate = metadata?.sampleRate,
        ),
    )
}

private fun resolveRecordingCodecInfo(
    extension: String,
    bitrate: Int?,
    sampleRate: Int?,
): String {
    val ext = extension.uppercase()
    return buildString {
        append(ext)
        sampleRate?.takeIf { it > 0 }?.let {
            append(CODEC_SUMMARY_SEPARATOR)
            append(sampleRateLabel(it))
        }
        bitrate?.takeIf { it > 0 }?.let {
            append(CODEC_SUMMARY_SEPARATOR)
            append(it / 1000)
            append(" kbps")
        }
    }
}

private fun describeFileRecordingLocation(
    context: Context,
    file: File,
): String {
    val normalizedPath = file.absolutePath.replace('\\', '/')
    val appStoragePath = getSavedRecordingsDirectory(context).absolutePath.replace('\\', '/').trimEnd('/')
    if (normalizedPath == appStoragePath || normalizedPath.startsWith("$appStoragePath/")) {
        val relativePath = normalizedPath.removePrefix(appStoragePath).trimStart('/')
        return appendRelativePath(
            "${context.getString(R.string.app_storage_label)}/${APP_STORAGE_FOLDER_NAME}",
            relativePath.replace('\\', '/').trim('/'),
        )
    }
    return normalizedPath
}

private fun describeDocumentRecordingLocation(
    context: Context,
    recording: RecordingEntity,
): String {
    val documentUri = recording.id.toUri()
    val directoryUri = recording.directoryId.takeIf { it.isNotBlank() }?.let(Uri::parse)

    describeDocumentIdPath(context, runCatching {
        DocumentsContract.getDocumentId(documentUri)
    }.onFailure { Log.w(TAG, "getDocumentId failed for $documentUri", it) }.getOrNull())?.let {
        return it
    }
    describeDocumentIdPath(context, directoryUri?.let { treeUri ->
        runCatching { DocumentsContract.getTreeDocumentId(treeUri) }
            .onFailure { error -> Log.w(TAG, "getTreeDocumentId failed for $treeUri", error) }.getOrNull()
    })?.let {
        val normalizedBasePath = it.trimEnd('/')
        return if (normalizedBasePath == recording.displayName ||
            normalizedBasePath.endsWith("/${recording.displayName}")
        ) {
            normalizedBasePath
        } else {
            "$normalizedBasePath/${recording.displayName}"
        }
    }
    return Uri.decode(documentUri.toString())
}

private fun describeDocumentIdPath(
    context: Context,
    documentId: String?,
): String? {
    val decodedDocumentId = documentId?.let(Uri::decode)?.takeIf { it.isNotBlank() } ?: return null
    val separatorIndex = decodedDocumentId.indexOf(':')
    if (separatorIndex <= 0) {
        return decodedDocumentId
    }

    val volumeId = decodedDocumentId.substring(0, separatorIndex)
    val relativePath = decodedDocumentId.substring(separatorIndex + 1).trim('/')
    describeAppStorageRelativePath(context, relativePath)?.let { return it }

    val rootLabel = when {
        volumeId.equals("primary", ignoreCase = true) -> context.getString(R.string.volume_internal_shared_storage)
        volumeId.equals("home", ignoreCase = true) -> context.getString(R.string.volume_documents)
        else -> context.getString(R.string.volume_storage_template, volumeId)
    }
    return appendRelativePath(rootLabel, relativePath)
}

private fun describeAppStorageRelativePath(
    context: Context,
    relativePath: String,
): String? {
    val normalizedPath = relativePath.replace('\\', '/').trim('/')
    val appStorageRelativeRoot = "Android/data/${context.packageName}/files/" +
        "${Environment.DIRECTORY_MUSIC}/${APP_STORAGE_FOLDER_NAME}"
    if (normalizedPath == appStorageRelativeRoot || normalizedPath.startsWith("$appStorageRelativeRoot/")) {
        val tail = normalizedPath.removePrefix(appStorageRelativeRoot).trimStart('/')
        return appendRelativePath(
            "${context.getString(R.string.app_storage_label)}/${APP_STORAGE_FOLDER_NAME}",
            tail.replace('\\', '/').trim('/'),
        )
    }
    return null
}

private fun appendRelativePath(
    basePath: String,
    relativePath: String,
): String {
    val normalizedRelativePath = relativePath.trim('/')
    return if (normalizedRelativePath.isEmpty()) {
        basePath
    } else {
        "$basePath/$normalizedRelativePath"
    }
}

fun buildCodecSummary(
    context: Context,
    format: ExportFormat,
    sampleRate: Int,
    channelCount: Int,
    sampleFormat: PcmSampleFormat = PcmSampleFormat.PCM_16,
    flacCompression: Int? = null,
): String {
    val channelLabel = if (channelCount >= 2) {
        context.getString(R.string.channel_mode_stereo)
    } else {
        context.getString(R.string.channel_mode_mono)
    }
    return buildString {
        append(context.getString(sampleFormat.labelRes))
        append(CODEC_SUMMARY_SEPARATOR)
        append(context.getString(format.labelRes))
        append(CODEC_SUMMARY_SEPARATOR)
        append(sampleRateLabel(sampleRate))
        append(CODEC_SUMMARY_SEPARATOR)
        append(channelLabel)
        if (format == ExportFormat.FLAC && flacCompression?.let(::validFlacCompression) == true) {
            append(CODEC_SUMMARY_SEPARATOR)
            append(context.getString(R.string.flac_level_short, flacCompression))
        }
    }
}

fun describeRecordingLocation(
    context: Context,
    recording: RecordingEntity,
): String {
    return when (recording.storageType) {
        RecordingStorageType.FILE -> describeFileRecordingLocation(context, File(recording.id))
        RecordingStorageType.DOCUMENT -> describeDocumentRecordingLocation(context, recording)
        RecordingStorageType.MEDIASTORE -> "${Environment.DIRECTORY_MUSIC}/${APP_STORAGE_FOLDER_NAME}/${recording.displayName}"
    }
}


fun resolveRecordingStartTimeMillis(file: File): Long {
    parseRecordingStartTimeMillis(file.nameWithoutExtension)?.let { return it }
    return file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
}

fun resolveRecordingStartTimeMillis(
    displayName: String,
    fallbackMillis: Long,
): Long {
    parseRecordingStartTimeMillis(displayName.substringBeforeLast('.', displayName))?.let { return it }
    return fallbackMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
}

fun recordingEndTimestampMillis(startedAtMillis: Long, durationSeconds: Double): Long {
    if (!durationSeconds.isFinite() || durationSeconds <= 0.0) return startedAtMillis
    val durationMillis = (durationSeconds * 1000.0).toLong().coerceAtLeast(0L)
    return if (startedAtMillis > Long.MAX_VALUE - durationMillis) Long.MAX_VALUE
    else startedAtMillis + durationMillis
}

fun createOutputTarget(
    context: Context,
    requestedName: String?,
    startedAtMillis: Long,
    format: ExportFormat,
    codec: ExportCodec,
    defaultNameTimestampMillis: Long = startedAtMillis,
): RecordingOutputTarget {
    val baseName = sanitizeBaseName(
        if (requestedName.isNullOrBlank()) defaultNameTimestampMillis.toString() else requestedName.trim(),
    )
    val displayName = "$baseName.${format.extension}"
    val mimeType = format.outputMimeType
    return createOutputTarget(
        context,
        displayName,
        mimeType,
        startedAtMillis,
        stagingKind = StagingOutputKind.EXPORT_TRACKED,
    )
}

internal fun createOutputTarget(
    context: Context,
    requestedDisplayName: String,
    mimeType: String,
    startedAtMillis: Long,
    stagingKind: StagingOutputKind = StagingOutputKind.COPY,
): RecordingOutputTarget = createOutputTargetInDirectory(
    context = context,
    targetTreeUri = getConfiguredExportTreeUri(context),
    requestedDisplayName = requestedDisplayName,
    mimeType = mimeType,
    startedAtMillis = startedAtMillis,
    stagingKind = stagingKind,
)

internal fun createOutputTargetInDirectory(
    context: Context,
    targetTreeUri: Uri?,
    requestedDisplayName: String,
    mimeType: String,
    startedAtMillis: Long,
    stagingKind: StagingOutputKind = StagingOutputKind.COPY,
    beforeCreate: (String) -> Unit = {},
): RecordingOutputTarget {
    val canonicalTree = targetTreeUri?.let {
        canonicalDocumentTreeId(it.toString())?.toUri()
            ?: throw IOException("Output destination is not a valid document tree")
    }
    return if (canonicalTree == null) {
        if (usesMediaStoreDefaultStorage()) {
            createMediaStoreOutputTarget(context, requestedDisplayName, mimeType, startedAtMillis, stagingKind, beforeCreate)
        } else {
            createLocalOutputTarget(
                context, requestedDisplayName, mimeType, startedAtMillis,
                storageDir = getSharedMusicRecordingsDirectory(),
                stagingKind = stagingKind,
                beforeCreate = beforeCreate,
            )
        }
    } else {
        createDocumentOutputTarget(
            context, canonicalTree, requestedDisplayName, mimeType, startedAtMillis, stagingKind, beforeCreate,
        )
    }
}

internal fun emptyMediaStoreRecoveryIdentityMatches(target: RecordingOutputTarget, currentIdentity: String): Boolean =
    target.staging && target.storageType == RecordingStorageType.MEDIASTORE &&
        target.stagingIdentity.isNotBlank() && providerRecordingIdentityMatches(target.stagingIdentity, currentIdentity)

/** MediaStore can persist a newly inserted pending row before creating its empty backing file. */
internal fun recoverEmptyMediaStoreOutputFingerprint(
    context: Context,
    target: RecordingOutputTarget,
): StableOutputFingerprint? {
    if (!target.staging || target.storageType != RecordingStorageType.MEDIASTORE || target.stagingIdentity.isBlank()) return null
    fun requireCreationRevision() {
        val current = resolveProviderRecordingIdentity(context, target.storageType, requireNotNull(target.uri))
        if (!emptyMediaStoreRecoveryIdentityMatches(target, current)) {
            throw IOException("Interrupted empty MediaStore row changed; staging is preserved")
        }
    }
    requireWritableStagingTargetStillEmpty(context, target)
    requireCreationRevision()
    val admittedObject = openWritableParcelFileDescriptor(context, target).use { descriptor ->
        // The ordinary writer's guard allows its own metadata revisions. Recovery admission
        // additionally requires the exact durable creation revision on both sides of open.
        requireCreationRevision()
        val before = nativeProviderPayloadRevision(descriptor.fileDescriptor)
            ?.takeIf { it.sizeBytes == 0L } ?: throw IOException("Interrupted empty output descriptor is unproven")
        descriptor.fileDescriptor.sync()
        if (nativeProviderPayloadRevision(descriptor.fileDescriptor) != before) {
            throw IOException("Interrupted empty output changed during recovery barrier")
        }
        requireCreationRevision()
        before
    }
    // Closing a MediaStore write descriptor may legitimately advance its row generation.
    // Retain exact pending/name/size checks and bind the new full read to the admitted inode.
    requireWritableStagingTargetStillEmpty(context, target)
    return readStableOutputFingerprint(context, target.storageType, target.id,
        target.stagingIdentity, requiredProviderObject = admittedObject)
        ?.takeIf { it.digest.byteCount == 0L }
        ?: throw IOException("Recovered empty output identity is unavailable; staging is preserved")
}

fun openWritableParcelFileDescriptor(
    context: Context,
    target: RecordingOutputTarget,
): ParcelFileDescriptor {
    requireWritableStagingTargetStillEmpty(context, target)
    val descriptor = when (target.storageType) {
        RecordingStorageType.FILE -> ParcelFileDescriptor.open(
            requireNotNull(target.file),
            // The target was atomically created as an empty staging file. Never use CREATE or
            // TRUNCATE here: if the path was replaced after creation, opening it must not mutate
            // replacement bytes before identity/size verification below.
            ParcelFileDescriptor.MODE_READ_WRITE,
        )
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> context.contentResolver.openFileDescriptor(requireNotNull(target.uri), "rw")
            ?: throw IOException("Unable to open output document: ${target.id}")
    }
    try {
        if (descriptor.statSize != 0L) {
            throw IOException("Output staging descriptor is no longer empty: ${target.id}")
        }
        requireWritableStagingTargetStillEmpty(context, target, descriptor.fileDescriptor)
        if (!providerDescriptorMatchesIdentity(target.stagingIdentity, descriptor.fileDescriptor)) {
            throw IOException("Output descriptor does not match its created provider object: ${target.id}")
        }
        if (target.storageType == RecordingStorageType.FILE &&
            !stagingFileDescriptorMatchesCreation(
                expectedIdentity = target.stagingIdentity,
                currentPathIdentity = resolveFileIdentity(requireNotNull(target.file)),
                descriptorIdentity = resolveFileDescriptorIdentity(descriptor.fileDescriptor),
                descriptorSize = descriptor.statSize,
            )
        ) {
            throw IOException("Output staging file changed before write: ${target.id}")
        }
        return descriptor
    } catch (error: Throwable) {
        throw requireNotNull(closePreservingPrimaryFailure(error) { descriptor.close() })
    }
}

fun resolveOutputTargetSize(
    context: Context,
    target: RecordingOutputTarget,
): Long {
    return when (target.storageType) {
        RecordingStorageType.FILE -> target.file?.length() ?: 0L
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val uri = requireNotNull(target.uri)
            val reportedSize = if (target.storageType == RecordingStorageType.DOCUMENT) {
                runCatching { DocumentFile.fromSingleUri(context, uri)?.length() ?: 0L }
                    .onFailure { Log.w(TAG, "Document size query failed for $uri", it) }
                    .getOrDefault(0L)
            } else {
                queryContentSize(context, uri)
            }
            if (reportedSize > 0L) reportedSize else {
                runCatching {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                        descriptor.statSize.coerceAtLeast(0L)
                    } ?: 0L
                }.onFailure { Log.w(TAG, "Unable to resolve output size for $uri", it) }
                    .getOrDefault(0L)
            }
        }
    }
}

@Throws(IOException::class)
internal fun finalizeOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
    publicationProgress: (Long, Long) -> Unit = { _, _ -> },
    beforePublish: (RecordingOutputTarget) -> Unit = {},
): RecordingOutputTarget {
    require(target.staging) { "Output finalization requires a staging target" }
    return when (target.storageType) {
        RecordingStorageType.MEDIASTORE -> finalizeMediaStoreOutputTarget(context, target, expectedFingerprint, beforePublish)
        RecordingStorageType.FILE -> finalizeFileOutputTarget(context, target, expectedFingerprint, beforePublish, publicationProgress)
        RecordingStorageType.DOCUMENT -> finalizeDocumentOutputTarget(context, target, expectedFingerprint, beforePublish)
    }
}

/** Creation recovery probes only the exact staging basename journaled before creation. */
internal fun durableSaveCreationAttemptIsAbsent(context: Context, directoryId: String, name: String): Boolean =
    durableSaveCreationAttemptIsAbsent(name) {
        when {
            directoryId == MEDIA_STORE_DIRECTORY_ID -> !mediaStoreNameExists(context, name)
            canonicalDocumentTreeId(directoryId) == directoryId -> {
                val entries = queryDocumentTreeEntries(context, directoryId.toUri())
                if (entries.any { it.name.isNullOrBlank() }) throw IOException("Output tree membership is uncertain")
                entries.none { it.name == name }
            }
            directoryId == getSharedMusicRecordingsDirectory().absolutePath -> {
                val directory = File(directoryId)
                if (resolveDirectoryIdentity(directory).isBlank()) throw IOException("Save output directory unavailable")
                confirmMissingFileRecordingDurable(File(directory, name))
            }
            else -> throw IOException("Save output destination is not managed")
        }
    }

internal fun durableSaveCreationAttemptIsAbsent(name: String, probeAbsence: () -> Boolean): Boolean {
    if (!isStagingOutputName(name) || !isDirectChildBasename(name)) throw IOException("Invalid save creation attempt")
    return probeAbsence()
}

internal fun recoverDurableSavePublication(
    context: Context,
    target: RecordingOutputTarget,
    expected: StableOutputFingerprint,
): RecordingOutputTarget? {
    when (target.storageType) {
        RecordingStorageType.FILE -> {
            val source = requireNotNull(target.file)
            recoverCopiedFileTarget(context, target, expected)?.let { return it }
            if (storagePathState(source) == StoragePathState.MISSING) {
                val destination = File(source.parentFile, target.displayName)
                val observed = readStableFileOutputFingerprint(destination)
                    ?: throw IOException("Published save output is unavailable")
                if (!verifiedFilePublishMatches(expected, observed)) throw IOException("Published save output changed")
                forceRecordingDirectoryDurable(requireNotNull(source.parentFile))
                return target.copy(id = destination.absolutePath, file = destination, staging = false,
                    publishedIdentity = requireNotNull(observed.fileKey))
            }
        }
        RecordingStorageType.MEDIASTORE -> {
            var unavailableReason = "observation unavailable"
            val observed = readStableMediaStorePublicationObservation(context, requireNotNull(target.uri)) {
                unavailableReason = it
            }
            if (mediaStorePublicationMatchesExpected(target.displayName, expected, observed)) {
                return target.copy(staging = false, publishedIdentity = requireNotNull(observed?.fingerprint?.providerIdentity))
            }
            if (observed?.pending != true) throw IOException("Save publication is uncertain: " +
                mediaStorePublicationMismatch(target.displayName, expected, observed, unavailableReason))
        }
        RecordingStorageType.DOCUMENT -> {
            val observed = readStableDocumentPublicationObservation(context, target.directoryId.toUri(),
                requireNotNull(target.uri), target.displayName, expected.providerIdentity, allowNativeRevisionDrift = true)
            if (documentPublicationMatchesExpected(target.displayName, expected, observed?.state)) {
                return target.copy(id = requireNotNull(observed).uri.toString(), uri = observed.uri, staging = false,
                    publishedIdentity = requireNotNull(observed.state.fingerprint.providerIdentity))
            }
            // A copy-like or unobservable rename must never manufacture another visible copy.
            throw IOException("Document save publication needs recovery; the original and any result are preserved")
        }
    }
    // A still-current staging object permits another publication attempt. Anything else pauses.
    requireCurrentOutputFingerprint(context, target, expected)
    return null
}

@Throws(IOException::class)
private fun requireCurrentOutputFingerprint(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
) {
    var observationFailure: Throwable? = null
    val current = readStableOutputFingerprint(
        context, target.storageType, target.id, expectedFingerprint.providerIdentity,
        reuseVerifiedProviderRevision = true,
        onFailure = { observationFailure = it },
    ) ?: throw (observationFailure as? IOException
        ?: IOException("Unable to bind output staging to a stable object", observationFailure))
    if (!verifiedSaveOutputFingerprintMatches(target.storageType, expectedFingerprint, current)) {
        throw IOException("Output staging changed after verification")
    }
}

internal data class MediaStorePublicationObservation(
    val displayName: String,
    val pending: Boolean?,
    val fingerprint: StableOutputFingerprint,
)

internal fun mediaStorePublicationMatchesExpected(
    finalDisplayName: String,
    expectedFingerprint: StableOutputFingerprint,
    observation: MediaStorePublicationObservation?,
): Boolean {
    val current = observation ?: return false
    return current.pending == false &&
        current.displayName == finalDisplayName &&
        verifiedProviderPublicationMatches(expectedFingerprint, current.fingerprint)
}

private data class MediaStorePublicationMetadata(
    val displayName: String,
    val pending: Boolean?,
)

internal fun mediaStorePublicationMismatch(
    finalDisplayName: String,
    expected: StableOutputFingerprint,
    observed: MediaStorePublicationObservation?,
    unavailableReason: String = "observation unavailable",
): String = when {
    observed == null -> unavailableReason
    observed.pending == null -> "pending state unavailable"
    observed.pending -> "row still pending"
    observed.displayName != finalDisplayName -> "final name mismatch"
    !copyDigestMatches(expected.digest, observed.fingerprint.digest) -> "payload digest mismatch"
    !sameProviderObjectAcrossMutation(expected.providerIdentity, observed.fingerprint.providerIdentity) -> "provider object mismatch"
    else -> "publication matched"
}

private fun queryMediaStorePublicationMetadata(
    context: Context,
    uri: Uri,
): MediaStorePublicationMetadata? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING),
        null,
        null,
        null,
    )?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getString(0)?.takeIf { it.isNotBlank() } ?: return@use null
        val pending = if (cursor.isNull(1)) null else cursor.getInt(1) != 0
        MediaStorePublicationMetadata(name, pending)
    }
}.getOrNull()

private fun readStableMediaStorePublicationObservation(
    context: Context,
    uri: Uri,
    onUnstable: (String) -> Unit = {},
): MediaStorePublicationObservation? {
    // Clearing IS_PENDING can trigger provider metadata scanning. Retry only observation,
    // never update/create. Every accepted attempt still reads the entire payload and proves
    // provider identity and the published name/state. Native metadata only controls cache reuse.
    repeat(3) {
        val before = queryMediaStorePublicationMetadata(context, uri)
        if (before == null) { onUnstable("metadata before payload unavailable"); return@repeat }
        val fingerprint = readStableOutputFingerprint(context, RecordingStorageType.MEDIASTORE, uri.toString(),
            allowNativeRevisionDrift = true)
        if (fingerprint == null) { onUnstable("payload identity/content observation unstable or unavailable"); return@repeat }
        val after = queryMediaStorePublicationMetadata(context, uri)
        if (after == null) { onUnstable("metadata after payload unavailable"); return@repeat }
        if (before != after) { onUnstable("publication metadata changed during read"); return@repeat }
        return MediaStorePublicationObservation(after.displayName, after.pending, fingerprint)
    }
    return null
}

@Throws(IOException::class)
private fun finalizeMediaStoreOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
    beforePublish: (RecordingOutputTarget) -> Unit,
): RecordingOutputTarget {
    val uri = requireNotNull(target.uri)
    requireCurrentOutputFingerprint(context, target, expectedFingerprint)
    val finalName = findAvailableDisplayName(target.displayName) { candidate ->
        mediaStoreNameExists(context, candidate)
    }
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
        put(MediaStore.MediaColumns.IS_PENDING, 0)
    }
    beforePublish(target.copy(displayName = finalName))
    val updateFailure = try {
        if (context.contentResolver.update(uri, values, null, null) > 0) null
        else IOException("Unable to publish MediaStore recording: $uri")
    } catch (error: Exception) {
        IOException("MediaStore publication result is uncertain: $uri", error)
    }

    // A positive provider status is not the publication postcondition. The row can still be
    // pending, renamed, replaced, or otherwise externally changed before Reverb adopts it.
    // Re-observe one stable metadata/content snapshot on every path and require the exact final
    // name plus positively non-pending state before granting publication authority.
    var unavailableReason = "observation unavailable"
    val publication = readStableMediaStorePublicationObservation(context, uri) { unavailableReason = it }
    if (!mediaStorePublicationMatchesExpected(finalName, expectedFingerprint, publication)) {
        // If the row is positively visible already, keep the uncertain result out of the Library
        // without granting delete authority. Pending/unknown rows keep their verified staging
        // recovery marker so later recovery can classify them safely.
        if (publication?.pending == false) {
            val suppressed = suppressProviderOutputWithoutDeletion(
                context = context,
                storageType = RecordingStorageType.MEDIASTORE,
                id = uri.toString(),
                digest = expectedFingerprint.digest,
            )
            if (suppressed) {
                if (!removeVerifiedExportStaging(context, target.storageType, target.id, expectedFingerprint)) {
                    Log.w(TAG, "Unable to revoke recovery for ambiguous MediaStore publish " + target.id)
                }
            } else {
                Log.w(TAG, "Unable to durably suppress ambiguous MediaStore publish $uri")
            }
        }
        val verificationFailure = IOException("Unable to verify MediaStore publication postcondition (" +
            mediaStorePublicationMismatch(finalName, expectedFingerprint, publication, unavailableReason) + "): $uri")
        if (updateFailure != null) {
            updateFailure.addSuppressed(verificationFailure)
            throw updateFailure
        }
        throw verificationFailure
    }

    val published = requireNotNull(publication).fingerprint
    val publishedIdentity = published.providerIdentity
        ?.takeIf { it.isNotBlank() }
        ?: throw IOException("Published MediaStore recording has no stable identity")
    return target.copy(
        displayName = publication.displayName,
        staging = false,
        publishedIdentity = publishedIdentity,
    )

}

@Throws(IOException::class)
private fun finalizeFileOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
    beforePublish: (RecordingOutputTarget) -> Unit,
    publicationProgress: (Long, Long) -> Unit,
): RecordingOutputTarget = FileCopyPublications.withSource(requireNotNull(target.file)) {
    val source = requireNotNull(target.file)
    recoverCopiedFileTarget(context, target, expectedFingerprint)?.let { recovered ->
        beforePublish(recovered)
        return@withSource recovered
    }
    val current = readCurrentVerifiedFileFingerprint(source)
        ?: throw IOException("Unable to bind output staging to a stable file")
    if (!stableOutputFingerprintMatches(RecordingStorageType.FILE, expectedFingerprint, current)) {
        throw IOException("Output staging file changed after verification")
    }
    val published = publishStagedFile(
        source = source,
        finalDisplayName = target.displayName,
        expectedFingerprint = expectedFingerprint,
        beforeMove = { destination -> beforePublish(target.copy(displayName = destination.name)) },
        copyOnUnsupported = { destination ->
            val copy = copyFileForPublication(ContextFileCopyPublicationStore(context), DefaultFileCopyPublicationIo,
                source, destination, target.displayName, expectedFingerprint, FileCopyPurpose.STAGING, publicationProgress)
            PublishedStagedFile(File(copy.targetId), copy.targetIdentity)
        },
        onUnexpectedPublishedFile = { unexpected, digest ->
            suppressFileOutputWithoutDeletion(
                context = context,
                id = unexpected.absolutePath,
                digest = digest,
            )
        },
        onUnprotectedUnexpectedPublish = { unexpected ->
            RecordingIncidentStore.recordUnexpectedErrorInBackground(
                context,
                "Unprotected ambiguous recording publication",
                IllegalStateException("Unable to durably hide unexpected published file ${unexpected.name}"),
            )
        },
    )
    val destination = published.file
    if (target.directoryId == getSharedMusicRecordingsDirectory().absolutePath) {
        MediaScannerConnection.scanFile(context, arrayOf(destination.absolutePath), arrayOf(target.mimeType), null)
    }
    target.copy(
        id = destination.absolutePath,
        displayName = destination.name,
        file = destination,
        staging = false,
        publishedIdentity = published.identity,
    )
}

internal data class PublishedStagedFile(
    val file: File,
    val identity: String,
)

@Throws(IOException::class)
internal fun publishStagedFile(
    source: File,
    finalDisplayName: String,
    expectedFingerprint: StableOutputFingerprint? = null,
    onUnexpectedPublishedFile: ((File, CopyDigest) -> Boolean)? = null,
    onUnprotectedUnexpectedPublish: ((File) -> Unit)? = null,
    moveFile: (File, File) -> Unit = NoReplaceFileMove::moveFileWithoutOverwrite,
    copyOnUnsupported: ((File) -> PublishedStagedFile)? = null,
    recoveryMove: (File, File) -> Unit = NoReplaceFileMove::moveFileWithoutOverwrite,
    readFingerprint: (File) -> StableOutputFingerprint? = ::readStableFileOutputFingerprint,
    beforeMove: (File) -> Unit = {},
): PublishedStagedFile {
    if (!isDiscoverableFileRecordingName(finalDisplayName)) {
        throw IOException("Output publication requires a discoverable recording basename")
    }
    val parent = source.parentFile ?: throw IOException("Output staging file has no parent")
    if (expectedFingerprint != null && expectedFingerprint.fileKey.isNullOrBlank()) {
        throw IOException("Verified file output has no stable object identity")
    }
    while (true) {
        val finalName = findAvailableFileDisplayName(finalDisplayName) { candidate ->
            // A dangling symlink still owns its directory entry. Following it would select
            // the same occupied name again after every FileAlreadyExistsException retry.
            when (observeStoragePath(File(parent, candidate)).state) {
                StoragePathState.PRESENT -> true
                StoragePathState.MISSING -> false
                StoragePathState.UNAVAILABLE -> throw IOException("Unable to inspect output name: $candidate")
            }
        }
        val destination = File(parent, finalName)
        beforeMove(destination)
        try {
            // Only a definite unsupported primitive may take the journaled exclusive-copy path.
            // An uncertain rename error must retain the existing ambiguous-publication guard.
            try {
                moveFile(source, destination)
            } catch (unsupported: NoReplaceMoveUnsupported) {
                return copyOnUnsupported?.invoke(destination) ?: throw unsupported
            }
            val publishedIdentity = if (expectedFingerprint != null) {
                val published = readFingerprint(destination)
                if (published == null || !verifiedFilePublishMatches(expectedFingerprint, published)) {
                    val suppressionDigest = published?.digest ?: runCatching {
                        FileInputStream(destination).use(::sha256)
                    }.getOrNull()
                    val cleanupSuppressed = suppressionDigest != null && onUnexpectedPublishedFile != null &&
                        runCatching { onUnexpectedPublishedFile(destination, suppressionDigest) }.getOrDefault(false)
                    val hiddenStateDurable = preserveUnexpectedPublishedFile(
                        source = source,
                        moved = destination,
                        finalDisplayName = finalDisplayName,
                        moveFile = recoveryMove,
                    )
                    if (!cleanupSuppressed && !hiddenStateDurable) {
                        Log.e(
                            TAG,
                            "Unexpected published file could not be durably suppressed or hidden: $destination",
                        )
                        onUnprotectedUnexpectedPublish?.invoke(destination)
                    }
                    throw IOException("Published file was not the verified staging object")
                }
                published.fileKey?.takeIf { it.isNotBlank() }
                    ?: throw IOException("Published file has no stable identity")
            } else {
                ""
            }
            forceRecordingDirectoryDurable(parent)
            return PublishedStagedFile(destination, publishedIdentity)
        } catch (_: FileAlreadyExistsException) {
            continue
        } catch (error: IOException) {
            if (expectedFingerprint != null) {
                protectAmbiguousPublishedFile(
                    source = source,
                    destination = destination,
                    finalDisplayName = finalDisplayName,
                    expectedFingerprint = expectedFingerprint,
                    onUnexpectedPublishedFile = onUnexpectedPublishedFile,
                    onUnprotectedUnexpectedPublish = onUnprotectedUnexpectedPublish,
                    readFingerprint = readFingerprint,
                    recoveryMove = recoveryMove,
                )
            }
            throw error
        }
    }
}

private fun protectAmbiguousPublishedFile(
    source: File,
    destination: File,
    finalDisplayName: String,
    expectedFingerprint: StableOutputFingerprint,
    onUnexpectedPublishedFile: ((File, CopyDigest) -> Boolean)?,
    onUnprotectedUnexpectedPublish: ((File) -> Unit)?,
    readFingerprint: (File) -> StableOutputFingerprint?,
    recoveryMove: (File, File) -> Unit,
) {
    val expectedIdentity = expectedFingerprint.fileKey?.takeIf { it.isNotBlank() } ?: return
    val published = readFingerprint(destination) ?: return
    val publishedIdentity = published.fileKey?.takeIf { it.isNotBlank() } ?: return
    if (!sameFileObjectAcrossRename(expectedIdentity, publishedIdentity)) return

    // A move may become visible before surfacing an I/O failure. Once the exact staging
    // object is proven at the final path, suppress it before rollback so a failed directory
    // durability barrier cannot expose a failed publication as a normal Library recording.
    val suppressed = onUnexpectedPublishedFile != null &&
        runCatching { onUnexpectedPublishedFile(destination, published.digest) }.getOrDefault(false)
    val hiddenStateDurable = preserveUnexpectedPublishedFile(
        source = source,
        moved = destination,
        finalDisplayName = finalDisplayName,
        moveFile = recoveryMove,
    )
    if (!suppressed && !hiddenStateDurable) {
        Log.e(TAG, "Ambiguous published file could not be durably suppressed or hidden: $destination")
        onUnprotectedUnexpectedPublish?.invoke(destination)
    }
}

internal fun verifiedFilePublishMatches(
    expected: StableOutputFingerprint,
    published: StableOutputFingerprint,
): Boolean {
    val expectedIdentity = expected.fileKey ?: return false
    val publishedIdentity = published.fileKey ?: return false
    return copyDigestMatches(expected.digest, published.digest) &&
        sameFileObjectAcrossRename(expectedIdentity, publishedIdentity)
}

private fun preserveUnexpectedPublishedFile(
    source: File,
    moved: File,
    finalDisplayName: String,
    moveFile: (File, File) -> Unit,
): Boolean {
    val parent = moved.parentFile ?: return false
    try {
        moveFile(moved, source)
        return runCatching {
            forceRecordingDirectoryDurable(parent)
            true
        }.getOrDefault(false)
    } catch (_: FileAlreadyExistsException) {
        // A new object owns the original staging path. Keep the moved object hidden too.
    } catch (_: IOException) {
        // Fall through to a hidden COPY staging name.
    } catch (_: SecurityException) {
        // Fall through to a hidden COPY staging name.
    }

    for (index in 0 until 10_000) {
        val token = "publish-race-${UUID.randomUUID()}-$index"
        val hidden = File(parent, stagingOutputName(finalDisplayName, token, kind = StagingOutputKind.COPY))
        try {
            moveFile(moved, hidden)
            return runCatching {
                forceRecordingDirectoryDurable(parent)
                true
            }.getOrDefault(false)
        } catch (_: FileAlreadyExistsException) {
            continue
        } catch (_: Exception) {
            return false
        }
    }
    return false
}

internal data class DocumentPublicationObservation(
    val displayName: String,
    val sourceUriUnchanged: Boolean,
    val oldSourceState: RecordingAssetState,
    val fingerprint: StableOutputFingerprint,
)

internal fun documentPublicationMatchesExpected(
    finalDisplayName: String,
    expectedFingerprint: StableOutputFingerprint,
    observation: DocumentPublicationObservation?,
): Boolean {
    val current = observation ?: return false
    if (current.displayName != finalDisplayName) return false
    return documentRenameTransitionIsSafe(
        sourceUriUnchanged = current.sourceUriUnchanged,
        oldUriStateAfterRename = current.oldSourceState,
        beforeIdentity = expectedFingerprint.providerIdentity.orEmpty(),
        afterIdentity = current.fingerprint.providerIdentity.orEmpty(),
        beforeDigest = expectedFingerprint.digest,
        afterDigest = current.fingerprint.digest,
    )
}

private fun documentSourceState(
    context: Context,
    treeUri: Uri,
    sourceUri: Uri,
    publishedUri: Uri,
): RecordingAssetState {
    if (sourceUri == publishedUri) return RecordingAssetState.PRESENT
    val direct = queryUriAssetState(
        context = context,
        uri = sourceUri,
        projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
        logId = sourceUri.toString(),
    )
    if (direct != RecordingAssetState.UNAVAILABLE) return direct

    // A legitimate rename can invalidate the old document ID. Path-backed providers then
    // throw FileNotFoundException (and ContentResolver may return null), not an empty cursor.
    // Do not turn arbitrary query/permission failure into absence. Prove the handoff using a
    // complete listing of the original tree which still contains the verified published URI.
    return runCatching {
        if (!documentRecordingBelongsToTree(sourceUri.toString(), treeUri.toString()) ||
            !documentRecordingBelongsToTree(publishedUri.toString(), treeUri.toString())
        ) return@runCatching RecordingAssetState.UNAVAILABLE
        val entries = queryDocumentTreeEntries(context, treeUri)
        documentRetirementStateFromCompleteListing(
            sourceListed = entries.any { it.uri == sourceUri },
            publishedFileListed = entries.any { it.uri == publishedUri && it.isFile },
        )
    }.onFailure { error ->
        Log.w(TAG, "Unable to confirm retired document in its original tree $sourceUri", error)
    }.getOrDefault(RecordingAssetState.UNAVAILABLE)
}

internal fun documentRetirementStateFromCompleteListing(
    sourceListed: Boolean,
    publishedFileListed: Boolean,
): RecordingAssetState = when {
    sourceListed -> RecordingAssetState.PRESENT
    publishedFileListed -> RecordingAssetState.MISSING
    else -> RecordingAssetState.UNAVAILABLE
}

private data class ObservedDocumentPublication(
    val uri: Uri,
    val state: DocumentPublicationObservation,
)

private fun readStableDocumentPublicationObservation(
    context: Context,
    treeUri: Uri,
    sourceUri: Uri,
    finalDisplayName: String,
    preferredIdentity: String? = null,
    allowNativeRevisionDrift: Boolean = false,
): ObservedDocumentPublication? {
    fun candidate(): DocumentTreeEntry? = queryDocumentTreeEntries(context, treeUri)
        .singleOrNull { entry -> entry.isFile && entry.name == finalDisplayName }

    val before = candidate() ?: return null
    val fingerprint = readStableOutputFingerprint(
        context,
        RecordingStorageType.DOCUMENT,
        before.uri.toString(),
        preferredIdentity,
        allowNativeRevisionDrift = allowNativeRevisionDrift,
    ) ?: return null
    val after = candidate() ?: return null
    if (before.uri != after.uri) return null
    val sourceUriUnchanged = after.uri == sourceUri
    val oldSourceState = documentSourceState(context, treeUri, sourceUri, after.uri)
    return ObservedDocumentPublication(
        uri = after.uri,
        state = DocumentPublicationObservation(
            displayName = finalDisplayName,
            sourceUriUnchanged = sourceUriUnchanged,
            oldSourceState = oldSourceState,
            fingerprint = fingerprint,
        ),
    )
}

private fun suppressUnsafeDocumentPublication(
    context: Context,
    target: RecordingOutputTarget,
    sourceUri: Uri,
    publishedUri: Uri,
    expectedFingerprint: StableOutputFingerprint,
    publishedDigest: CopyDigest,
): Boolean {
    val sourceUriUnchanged = publishedUri == sourceUri
    val returnedSuppressed = suppressProviderOutputWithoutDeletion(
        context = context,
        storageType = RecordingStorageType.DOCUMENT,
        id = publishedUri.toString(),
        digest = publishedDigest,
    )
    val sourceSuppressed = sourceUriUnchanged || suppressProviderOutputWithoutDeletion(
        context = context,
        storageType = RecordingStorageType.DOCUMENT,
        id = sourceUri.toString(),
        digest = expectedFingerprint.digest,
    )
    if (!returnedSuppressed || !sourceSuppressed) {
        Log.w(TAG, "Unable to durably suppress unsafe document publish $sourceUri -> $publishedUri")
    }
    val recoveryRevoked = runCatching {
        removeVerifiedExportStaging(context, target.storageType, target.id, expectedFingerprint)
    }.getOrDefault(false)
    if (!recoveryRevoked) {
        Log.w(TAG, "Unable to revoke recovery for unsafe document publish ${target.id}")
    }
    return returnedSuppressed && sourceSuppressed && recoveryRevoked
}

@Throws(IOException::class)
private fun finalizeDocumentOutputTarget(
    context: Context,
    target: RecordingOutputTarget,
    expectedFingerprint: StableOutputFingerprint,
    beforePublish: (RecordingOutputTarget) -> Unit,
): RecordingOutputTarget {
    val sourceUri = requireNotNull(target.uri)
    requireCurrentOutputFingerprint(context, target, expectedFingerprint)
    val treeUri = target.directoryId.toUri()
    val finalName = findAvailableDocumentDisplayName(
        context = context,
        treeUri = treeUri,
        requestedDisplayName = target.displayName,
        excludedUri = sourceUri,
    )
    if (!documentSupportsRename(context, sourceUri)) {
        throw IOException("Output provider cannot safely publish verified staging without rename support")
    }
    beforePublish(target.copy(displayName = finalName))
    var renameFailure: IOException? = null
    val directRenamedUri = try {
        DocumentsContract.renameDocument(context.contentResolver, sourceUri, finalName)
            ?: run {
                renameFailure = IOException("Output provider failed to atomically publish recording")
                null
            }
    } catch (error: Exception) {
        renameFailure = IOException("Document publication result is uncertain", error)
        null
    }
    var recoveredPublication: ObservedDocumentPublication? = null
    val treeScopedDirectRenamedUri = directRenamedUri?.takeIf { returned ->
        documentRecordingBelongsToTree(returned.toString(), target.directoryId)
    }
    if (directRenamedUri != null && treeScopedDirectRenamedUri == null) {
        renameFailure = IOException("Document publication returned URI outside configured tree: $directRenamedUri")
    }
    val renamedUri = treeScopedDirectRenamedUri ?: run {
        val failure = requireNotNull(renameFailure)
        val observed = runCatching {
            readStableDocumentPublicationObservation(context, treeUri, sourceUri, finalName,
                expectedFingerprint.providerIdentity, allowNativeRevisionDrift = true)
        }.onFailure { error ->
            Log.w(TAG, "Unable to resolve ambiguous document publication $sourceUri", error)
        }.getOrNull()
        if (!documentPublicationMatchesExpected(finalName, expectedFingerprint, observed?.state)) {
            // Only suppress a discovered visible candidate when it still contains the exact
            // verified bytes. A same-name different recording must remain untouched.
            if (observed != null &&
                copyDigestMatches(expectedFingerprint.digest, observed.state.fingerprint.digest)
            ) {
                suppressUnsafeDocumentPublication(
                    context = context,
                    target = target,
                    sourceUri = sourceUri,
                    publishedUri = observed.uri,
                    expectedFingerprint = expectedFingerprint,
                    publishedDigest = observed.state.fingerprint.digest,
                )
            }
            throw failure
        }
        recoveredPublication = observed
        requireNotNull(observed).uri
    }
    val published = recoveredPublication?.state?.fingerprint
        ?: readStableOutputFingerprint(
            context, RecordingStorageType.DOCUMENT, renamedUri.toString(), expectedFingerprint.providerIdentity,
            allowNativeRevisionDrift = true,
        )
    if (published == null) {
        // renameDocument() already returned a publication URI. If later provider reads lose
        // identity/content proof, keep that visible candidate out of Library without deriving
        // deletion authority from the failed observation.
        suppressUnsafeDocumentPublication(
            context = context,
            target = target,
            sourceUri = sourceUri,
            publishedUri = renamedUri,
            expectedFingerprint = expectedFingerprint,
            publishedDigest = expectedFingerprint.digest,
        )
        throw IOException("Unable to verify published document recording")
    }
    val sourceUriUnchanged = recoveredPublication?.state?.sourceUriUnchanged ?: (renamedUri == sourceUri)
    val oldState = recoveredPublication?.state?.oldSourceState
        ?: documentSourceState(context, treeUri, sourceUri, renamedUri)
    if (!documentRenameTransitionIsSafe(
            sourceUriUnchanged = sourceUriUnchanged,
            oldUriStateAfterRename = oldState,
            beforeIdentity = expectedFingerprint.providerIdentity.orEmpty(),
            afterIdentity = published.providerIdentity.orEmpty(),
            beforeDigest = expectedFingerprint.digest,
            afterDigest = published.digest,
        )
    ) {
        // The provider has already crossed its rename boundary. Do not trust the returned URI
        // enough to delete it, but do keep an unsafe/copy-like result out of Reverb's Library.
        // Suppress the original staging URI too when it survived so recovery cannot repeatedly
        // invoke the same broken rename and manufacture more final-name copies.
        suppressUnsafeDocumentPublication(
            context = context,
            target = target,
            sourceUri = sourceUri,
            publishedUri = renamedUri,
            expectedFingerprint = expectedFingerprint,
            publishedDigest = published.digest,
        )
        throw IOException("Published document no longer matches verified staging rename")
    }
    val publishedIdentity = published.providerIdentity
        ?.takeIf { it.isNotBlank() }
        ?: throw IOException("Published document recording has no stable identity")
    val metadata = resolveProviderCatalogObservation(context, RecordingStorageType.DOCUMENT, renamedUri, publishedIdentity)
    if (!documentPublishedNameIsVerified(publishedIdentity, metadata)) {
        // A provider can return success without doing the rename. Never report a hidden
        // staging entry as saved, and never synthesize a name when its query failed. A benign
        // provider-selected final name is allowed, but it must belong to these verified bytes.
        if (metadata == null || !isStagingOutputName(metadata.displayName)) {
            suppressUnsafeDocumentPublication(
                context, target, sourceUri, renamedUri, expectedFingerprint, published.digest,
            )
        }
        throw IOException("Output provider did not publish a verified final recording name")
    }
    val actualName = requireNotNull(metadata).displayName
    return target.copy(
        id = renamedUri.toString(),
        displayName = actualName,
        uri = renamedUri,
        staging = false,
        publishedIdentity = publishedIdentity,
    )
}

internal fun documentPublishedNameIsVerified(
    publishedIdentity: String,
    metadata: ProviderCatalogObservation?,
): Boolean = metadata != null && metadata.displayName.isNotBlank() &&
    !isStagingOutputName(metadata.displayName) &&
    providerRecordingIdentityMatches(publishedIdentity, metadata.identity)

private fun documentSupportsRename(context: Context, uri: Uri): Boolean = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
        null,
        null,
        null,
    )?.use { cursor ->
        cursor.moveToFirst() &&
            (cursor.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
    } == true
}.onFailure { Log.w(TAG, "Unable to inspect document publish capabilities for $uri", it) }
    .getOrDefault(false)


internal inline fun recordingIdentityForPublishedTarget(
    target: RecordingOutputTarget,
    resolveIdentity: () -> String,
): String = target.publishedIdentity.takeIf { it.isNotBlank() } ?: resolveIdentity()

fun buildRecordingEntity(
    context: Context,
    target: RecordingOutputTarget,
    durationMillis: Long,
    codecSummary: String,
    knownSizeBytes: Long? = null,
    knownIdentity: String? = null,
): RecordingEntity {
    val sizeBytes = knownSizeBytes?.takeIf { it > 0L } ?: resolveOutputTargetSize(context, target)
    // Keep the identity already proved by verification or publication through later I/O.
    val identity = knownIdentity ?: recordingIdentityForPublishedTarget(target) {
        when (target.storageType) {
            RecordingStorageType.FILE -> target.file?.let(::resolveFileIdentity).orEmpty()
            RecordingStorageType.DOCUMENT,
            RecordingStorageType.MEDIASTORE,
            -> target.uri?.let { resolveProviderRecordingIdentity(context, target.storageType, it) }.orEmpty()
        }
    }
    return RecordingEntity(
        id = target.id,
        displayName = target.displayName,
        mimeType = target.mimeType,
        startedAtMillis = target.startedAtMillis,
        durationMillis = durationMillis,
        sizeBytes = sizeBytes,
        codecSummary = codecSummary,
        storageType = target.storageType,
        directoryId = target.directoryId,
        fileIdentity = identity,
    )
}

internal fun providerRecordingIdentity(
    storageType: RecordingStorageType,
    id: String,
    sizeBytes: Long,
    revisionToken: Long,
): String {
    if (storageType == RecordingStorageType.FILE || id.isBlank() || sizeBytes < 0L) return ""
    if (revisionToken <= 0L) return ""
    val encodedId = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(id.toByteArray(Charsets.UTF_8))
    return "provider:${storageType.storageCode.toInt()}:$encodedId:$sizeBytes:$revisionToken"
}

internal fun listedProviderRecordingIdentity(
    storageType: RecordingStorageType,
    id: String,
    sizeKnown: Boolean,
    sizeBytes: Long,
    revisionToken: Long,
): String = if (sizeKnown) {
    providerRecordingIdentity(storageType, id, sizeBytes, revisionToken)
} else {
    ""
}

internal fun documentProviderIdentityFromMetadata(
    id: String,
    sizeKnown: Boolean,
    sizeBytes: Long,
    modifiedKnown: Boolean,
    modifiedMillis: Long,
): String {
    if (!sizeKnown || !modifiedKnown) return ""
    return providerRecordingIdentity(
        storageType = RecordingStorageType.DOCUMENT,
        id = id,
        sizeBytes = sizeBytes,
        revisionToken = modifiedMillis,
    )
}

internal fun mediaStoreProviderIdentityFromMetadata(
    id: String,
    sizeKnown: Boolean,
    sizeBytes: Long,
    modifiedKnown: Boolean,
    modifiedSeconds: Long,
    generationKnown: Boolean,
    generationModified: Long,
): String {
    if (!sizeKnown) return ""
    val revision = generationModified.takeIf { generationKnown && it > 0L }
        ?: modifiedSeconds.takeIf { modifiedKnown && it > 0L }?.let { seconds ->
            if (seconds > Long.MAX_VALUE / 1000L) Long.MAX_VALUE else seconds * 1000L
        }
        ?: return ""
    return providerRecordingIdentity(
        storageType = RecordingStorageType.MEDIASTORE,
        id = id,
        sizeBytes = sizeBytes,
        revisionToken = revision,
    )
}

// The legacy encoder converted positive seconds to milliseconds, saturating on overflow.
private fun couldBeLegacyMediaStoreDate(token: Long): Boolean =
    token > 0L && (token % 1000L == 0L || token == Long.MAX_VALUE)

private fun String.withMediaStoreRevisionProvenance(useGeneration: Boolean, generation: Long): String = when {
    !useGeneration || isEmpty() -> this
    generation <= 0L -> "$this:date"
    couldBeLegacyMediaStoreDate(generation) -> "$this:generation"
    else -> this
}

private fun Cursor.optionalLong(index: Int): Long? =
    if (index < 0 || isNull(index)) null else getLong(index)

private fun Cursor.mediaStoreRowIdentity(
    context: Context,
    uri: Uri,
    projection: Array<String>,
    useGeneration: Boolean,
    allowDescriptorSize: Boolean = true,
    publishedName: String? = null,
    cancellationSignal: CancellationSignal? = null,
): String {
    val reportedSize = optionalLong(getColumnIndex(MediaStore.MediaColumns.SIZE))
    val modified = optionalLong(getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED))
    val generationIndex = if (useGeneration) getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED) else -1
    val generation = optionalLong(generationIndex)
    val size = if (reportedSize == null && allowDescriptorSize && generation != null && generation > 0L) {
        val path = getString(getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH))
        if (moveToNext()) return ""
        try {
            stableMediaStoreDescriptorSize(context, uri, projection, generation, path, publishedName, cancellationSignal)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    } else reportedSize
    return mediaStoreProviderIdentityFromMetadata(uri.toString(), size != null, size ?: 0L,
        modified != null, modified ?: 0L, generation != null, generation ?: 0L)
        .withMediaStoreRevisionProvenance(useGeneration, generation ?: 0L)
}

private fun stableMediaStoreDescriptorSize(
    context: Context,
    uri: Uri,
    projection: Array<String>,
    generation: Long,
    path: String,
    expectedName: String?,
    cancellationSignal: CancellationSignal?,
    observeEmptyStaging: ((ProviderPayloadRevision) -> Unit)? = null,
    openedDescriptor: FileDescriptor? = null,
): Long? {
    val resolver = context.contentResolver
    fun observe(descriptor: FileDescriptor): Long? {
        val stagingProof = if (observeEmptyStaging != null) nativeProviderPayloadRevision(descriptor) ?: return null else null
        val size = stagingProof?.sizeBytes ?: regularDescriptorSize(descriptor) ?: return null
        if (stagingProof != null && size != 0L) return null
        // Bind descriptor geometry to the same managed row revision across the open.
        return resolver.query(uri, projection, null, null, null, cancellationSignal)?.use after@{ row ->
            if (!row.moveToFirst() ||
                row.optionalLong(row.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)) != generation ||
                row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)) != path
            ) return@after null
            if (expectedName != null &&
                (row.getString(row.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) != expectedName ||
                    row.optionalLong(row.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)) != (if (stagingProof != null) 1L else 0L))
            ) return@after null
            val reported = row.optionalLong(row.getColumnIndex(MediaStore.MediaColumns.SIZE))
            size.takeIf { (reported == null || reported == size) && !row.moveToNext() &&
                regularDescriptorSize(descriptor) == size }?.also {
                if (stagingProof != null) observeEmptyStaging?.invoke(stagingProof)
            }
        }
    }
    return if (openedDescriptor != null) observe(openedDescriptor) else
        resolver.openFileDescriptor(uri, "r", cancellationSignal)?.use { observe(it.fileDescriptor) }
}

internal data class ProviderCatalogObservation(
    val displayName: String,
    val identity: String,
)

internal fun resolveProviderCatalogObservation(
    context: Context,
    storageType: RecordingStorageType,
    uri: Uri,
    preferredIdentity: String? = null,
): ProviderCatalogObservation? = when (storageType) {
    RecordingStorageType.FILE -> null
    RecordingStorageType.DOCUMENT -> readDocumentCatalogObservation(
        context, uri, preferNative = preferredIdentity?.let(::parseDocumentNativeIdentity) != null,
    )
    RecordingStorageType.MEDIASTORE -> runCatching {
        val useGeneration = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val projection = if (useGeneration) {
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.GENERATION_MODIFIED,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.IS_PENDING,
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.IS_PENDING,
            )
        }
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) ?: return@use null
            val relativePathIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val pendingIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)
            if (cursor.isNull(relativePathIndex) ||
                !mediaStoreRelativePathIsManaged(cursor.getString(relativePathIndex)) ||
                !mediaStoreCatalogObservationIsPublished(
                    pendingKnown = !cursor.isNull(pendingIndex),
                    pending = if (cursor.isNull(pendingIndex)) false else cursor.getInt(pendingIndex) != 0,
                )
            ) {
                return@use null
            }
            ProviderCatalogObservation(name, cursor.mediaStoreRowIdentity(context, uri, projection, useGeneration, publishedName = name))
        }
    }.getOrNull()
}

internal fun resolveProviderRecordingIdentity(
    context: Context,
    storageType: RecordingStorageType,
    uri: Uri,
    preferredIdentity: String? = null,
    cancellationSignal: CancellationSignal? = null,
): String = when (storageType) {
    RecordingStorageType.FILE -> ""
    RecordingStorageType.DOCUMENT -> readDocumentCatalogObservation(
        context, uri, preferNative = preferredIdentity?.let(::parseDocumentNativeIdentity) != null,
        cancellationSignal = cancellationSignal,
    )?.identity.orEmpty()
    RecordingStorageType.MEDIASTORE -> readMediaStoreRowIdentity(context, uri, cancellationSignal)
}

internal fun readMediaStoreRowIdentity(
    context: Context,
    uri: Uri,
    cancellationSignal: CancellationSignal? = null,
    destructive: Boolean = false,
): String = runCatching {
    val useGeneration = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val projection = if (useGeneration) {
        arrayOf(
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.GENERATION_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
    } else {
        arrayOf(
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
        )
    }
    context.contentResolver.query(uri, projection, null, null, null, cancellationSignal)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use ""
        val relativePathIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
        if (cursor.isNull(relativePathIndex) ||
            !mediaStoreRelativePathIsManaged(cursor.getString(relativePathIndex))
        ) {
            return@use ""
        }
        cursor.mediaStoreRowIdentity(context, uri, projection, useGeneration,
            allowDescriptorSize = !destructive, cancellationSignal = cancellationSignal)
    } ?: ""
}.getOrDefault("")

private data class ProviderRecordingIdentity(
    val storageType: RecordingStorageType,
    val encodedId: String,
    val sizeBytes: Long,
    val revisionToken: Long,
    val revisionTag: String?,
)

private fun parseProviderRecordingIdentity(value: String): ProviderRecordingIdentity? {
    val parts = value.split(':')
    if (parts.size !in 5..6 || parts[0] != "provider") return null
    val tag = parts.getOrNull(5)
    if (tag != null && tag != "date" && tag != "generation") return null
    val storageType = parts[1].toIntOrNull()?.let(RecordingStorageType::fromStorageCode)
        ?: RecordingStorageType.fromLegacyName(parts[1])
        ?: return null
    if (storageType == RecordingStorageType.FILE || parts[2].isBlank()) return null
    val sizeBytes = parts[3].toLongOrNull()?.takeIf { it >= 0L } ?: return null
    val revisionToken = parts[4].toLongOrNull()?.takeIf { it > 0L } ?: return null
    if (tag != null && storageType != RecordingStorageType.MEDIASTORE) return null
    if (tag == "generation" && !couldBeLegacyMediaStoreDate(revisionToken)) return null
    return ProviderRecordingIdentity(storageType, parts[2], sizeBytes, revisionToken, tag)
}

private fun ProviderRecordingIdentity.mediaStoreRevisionSource(): String? =
    revisionTag ?: if (couldBeLegacyMediaStoreDate(revisionToken)) null else "generation"

internal fun mediaStoreRevisionSourceChanged(stored: String, current: String): Boolean {
    val before = parseProviderRecordingIdentity(stored) ?: return false
    val after = parseProviderRecordingIdentity(current) ?: return false
    return before.storageType == RecordingStorageType.MEDIASTORE && after.storageType == before.storageType &&
        before.mediaStoreRevisionSource() != after.mediaStoreRevisionSource()
}

/** A wire-format upgrade candidate. The caller must independently verify the saved payload digest. */
internal fun isLegacyMediaStoreRevisionUpgrade(stored: String, current: String): Boolean {
    val before = parseProviderRecordingIdentity(stored) ?: return false
    val after = parseProviderRecordingIdentity(current) ?: return false
    return before.storageType == RecordingStorageType.MEDIASTORE && before.revisionTag == null &&
        after.revisionTag != null && couldBeLegacyMediaStoreDate(before.revisionToken) &&
        before == after.copy(revisionTag = null)
}

internal fun providerRecordingIdentityMatches(stored: String, current: String): Boolean {
    val storedNative = parseDocumentNativeIdentity(stored)
    val currentNative = parseDocumentNativeIdentity(current)
    if (storedNative != null || currentNative != null) return storedNative != null && storedNative == currentNative
    val storedIdentity = parseProviderRecordingIdentity(stored) ?: return false
    val currentIdentity = parseProviderRecordingIdentity(current) ?: return false
    return storedIdentity == currentIdentity
}

internal fun providerRecordingIdentitiesRejectCompatibility(stored: String, current: String): Boolean {
    fun valid(value: String): Boolean {
        if (parseDocumentNativeIdentity(value) != null) return true
        val parsed = parseProviderRecordingIdentity(value) ?: return false
        return runCatching {
            val decoded = Base64.getUrlDecoder().decode(parsed.encodedId)
            decoded.isNotEmpty() && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded) == parsed.encodedId
        }.getOrDefault(false)
    }
    return valid(stored) && valid(current) && !providerRecordingIdentityMatches(stored, current)
}

internal fun sameProviderObjectAcrossMutation(before: String?, after: String?): Boolean {
    val beforeNative = before?.let(::parseDocumentNativeIdentity)
    val afterNative = after?.let(::parseDocumentNativeIdentity)
    if (beforeNative != null || afterNative != null) {
        return beforeNative != null && afterNative != null && beforeNative.id == afterNative.id &&
            beforeNative.device == afterNative.device && beforeNative.inode == afterNative.inode
    }
    val beforeIdentity = before?.let(::parseProviderRecordingIdentity) ?: return false
    val afterIdentity = after?.let(::parseProviderRecordingIdentity) ?: return false
    return beforeIdentity.storageType == afterIdentity.storageType &&
        beforeIdentity.encodedId == afterIdentity.encodedId
}

private fun providerRecordingIdentityStorageId(identity: ProviderRecordingIdentity): String? =
    runCatching {
        String(Base64.getUrlDecoder().decode(identity.encodedId), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.isNotBlank() }

internal fun documentProviderIdentitiesShareTree(before: String, after: String): Boolean {
    fun documentId(value: String): String? {
        parseDocumentNativeIdentity(value)?.let { return it.id }
        val identity = parseProviderRecordingIdentity(value) ?: return null
        if (identity.storageType != RecordingStorageType.DOCUMENT) return null
        return providerRecordingIdentityStorageId(identity)
    }
    val beforeId = documentId(before) ?: return false
    val afterId = documentId(after) ?: return false
    val beforeScope = parseDocumentStorageScope(beforeId) ?: return false
    val afterScope = parseDocumentStorageScope(afterId) ?: return false
    return beforeScope.documentId != null && afterScope.documentId != null &&
        beforeScope.authority == afterScope.authority && beforeScope.treeId == afterScope.treeId
}

internal fun recordingContentIdentityMatches(
    context: Context,
    recording: RecordingEntity,
    cancellationSignal: CancellationSignal? = null,
): Boolean {
    return when (val storageType = recording.storageType) {
        RecordingStorageType.FILE -> recordingFileIdentityMatches(recording)
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            if (recording.fileIdentity.isBlank()) return true
            val current = resolveProviderRecordingIdentity(context, storageType, recording.id.toUri(),
                recording.fileIdentity, cancellationSignal)
            cancellationSignal?.throwIfCanceled()
            providerRecordingIdentityMatches(recording.fileIdentity, current)
        }
    }
}

internal fun recordingDestructiveIdentityMatches(context: Context, recording: RecordingEntity): Boolean {
    if (recording.fileIdentity.isBlank()) return false
    if (recording.storageType == RecordingStorageType.MEDIASTORE) {
        val current = readMediaStoreRowIdentity(context, recording.id.toUri(), destructive = true)
        return providerRecordingIdentityMatches(recording.fileIdentity, current)
    }
    return recordingContentIdentityMatches(context, recording)
}

internal fun recordingDeletionIdentityMatches(context: Context, recording: RecordingEntity): Boolean =
    recordingDestructiveIdentityMatches(context, recording)

internal fun providerDeletionCompleted(observedState: RecordingAssetState): Boolean =
    observedState == RecordingAssetState.MISSING

private enum class PathIdentityKind { FILE, DIRECTORY }

private fun resolvePathIdentity(path: File, kind: PathIdentityKind): String {
    fun readExpectedAttributes(): BasicFileAttributes? = runCatching {
        Files.readAttributes(
            path.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
    }.getOrNull()?.takeIf { attributes ->
        when (kind) {
            PathIdentityKind.FILE -> attributes.isRegularFile
            PathIdentityKind.DIRECTORY -> attributes.isDirectory
        }
    }

    fun birthNanos(attributes: BasicFileAttributes): Long = attributes.creationTime().let { time ->
        runCatching { time.to(TimeUnit.NANOSECONDS) }.getOrDefault(0L)
    }

    val attributes = readExpectedAttributes() ?: return ""
    val statIdentity = runCatching {
        val stat = Os.lstat(path.absolutePath)
        val expectedType = when (kind) {
            PathIdentityKind.FILE -> OsConstants.S_ISREG(stat.st_mode)
            PathIdentityKind.DIRECTORY -> OsConstants.S_ISDIR(stat.st_mode)
        }
        if (!expectedType || stat.st_ino == 0L) return@runCatching ""

        val confirmed = readExpectedAttributes() ?: return@runCatching ""
        val initialKey = attributes.fileKey()?.toString().orEmpty()
        val confirmedKey = confirmed.fileKey()?.toString().orEmpty()
        if (initialKey.isNotBlank() && confirmedKey.isNotBlank() && initialKey != confirmedKey) {
            return@runCatching ""
        }
        val confirmedStat = Os.lstat(path.absolutePath)
        if (stat.st_dev != confirmedStat.st_dev || stat.st_ino != confirmedStat.st_ino ||
            stat.st_mode != confirmedStat.st_mode ||
            (kind == PathIdentityKind.FILE &&
                (stat.st_ctim.tv_sec != confirmedStat.st_ctim.tv_sec ||
                    stat.st_ctim.tv_nsec != confirmedStat.st_ctim.tv_nsec))
        ) {
            return@runCatching ""
        }
        // Directory contents change during our own creates/copies/renames. Their ctime is
        // not directory-object identity; file revision checks must remain stricter.
        if (kind == PathIdentityKind.DIRECTORY) return@runCatching "dirstat:${stat.st_dev}:${stat.st_ino}"
        // Android's BasicFileAttributes.creationTime() is permitted to return mtime.
        // It therefore cannot certify immutable birth across our own writes or directory
        // changes. lstat exposes no birth timestamp: represent it as unknown, while keeping
        // device/inode and the complete ctime revision authoritative and re-observed above.
        buildStatFileIdentity(
            stat.st_dev, stat.st_ino, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec, 0L,
        )
    }.getOrDefault("")
    if (statIdentity.isNotBlank()) return statIdentity

    // Android/JVM environments without a usable lstat inode fall back to NIO. Re-sample the
    // entry so a path swap cannot inherit the identity from the first observation.
    val fallback = readExpectedAttributes() ?: return ""
    val fallbackBirthNanos = birthNanos(fallback)
    return runCatching {
        val key = fallback.fileKey()?.toString()?.takeIf { it.isNotBlank() } ?: return@runCatching ""
        val encodedKey = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(key.toByteArray(Charsets.UTF_8))
        "nio:$encodedKey:$fallbackBirthNanos"
    }.getOrDefault("")
}

internal fun resolveFileIdentity(file: File): String =
    resolvePathIdentity(file, PathIdentityKind.FILE)

internal fun resolveDirectoryIdentity(directory: File): String =
    resolvePathIdentity(directory, PathIdentityKind.DIRECTORY)

internal fun resolveFileDescriptorIdentity(descriptor: FileDescriptor): String = runCatching {
    val stat = Os.fstat(descriptor)
    if (stat.st_ino == 0L) "" else "statfd:${stat.st_dev}:${stat.st_ino}:${stat.st_ctim.tv_sec}:${stat.st_ctim.tv_nsec}"
}.getOrDefault("")

internal fun resolveFileDescriptorModifiedTimeMillis(descriptor: FileDescriptor): Long = runCatching {
    val stat = Os.fstat(descriptor)
    Math.addExact(
        Math.multiplyExact(stat.st_mtim.tv_sec, 1_000L),
        stat.st_mtim.tv_nsec / 1_000_000L,
    )
}.getOrDefault(0L)

private fun buildStatFileIdentity(
    dev: Long,
    ino: Long,
    ctimeSeconds: Long,
    ctimeNanos: Long,
    birthNanos: Long,
): String = "stat:$dev:$ino:$ctimeSeconds:$ctimeNanos:$birthNanos"

internal fun fileIdentityMatches(storedIdentity: String, currentIdentity: String): Boolean {
    if (storedIdentity.isBlank() || currentIdentity.isBlank()) return false
    if (storedIdentity == currentIdentity) return true
    val stored = storedIdentity.split(':')
    val current = currentIdentity.split(':')
    // Older Android identities included the optional NIO creation-time fallback. Accept
    // migration to unknown birth only for the exact same device/inode/ctime revision;
    // never make an old deletion/recovery claim valid after any actual file mutation.
    return stored.size == 6 && current.size == 6 && stored[0] == "stat" && current[0] == "stat" &&
        stored[1] == current[1] && stored[2] == current[2] &&
        stored[3] == current[3] && stored[4] == current[4] &&
        stored[5].toLongOrNull() != null && current[5].toLongOrNull() != null &&
        (stored[5] == "0" || current[5] == "0")
}

internal fun sameFileObjectAcrossRename(before: String, after: String): Boolean {
    if (before.isBlank() || after.isBlank()) return false
    val beforeParts = before.split(':')
    val afterParts = after.split(':')
    return when {
        beforeParts.size == 6 && afterParts.size == 6 && beforeParts[0] == "stat" && afterParts[0] == "stat" -> {
            val sameBase = beforeParts[1] == afterParts[1] && beforeParts[2] == afterParts[2]
            val beforeBirth = beforeParts[5].toLongOrNull() ?: 0L
            val afterBirth = afterParts[5].toLongOrNull() ?: 0L
            sameBase && (beforeBirth == 0L || afterBirth == 0L || beforeBirth == afterBirth)
        }
        beforeParts.size == 3 && afterParts.size == 3 && beforeParts[0] == "nio" && afterParts[0] == "nio" ->
            beforeParts[1] == afterParts[1] && beforeParts[2] == afterParts[2]
        else -> false
    }
}

internal fun fileDescriptorIdentityMatches(storedIdentity: String, descriptorIdentity: String): Boolean {
    val stored = storedIdentity.split(':')
    val descriptor = descriptorIdentity.split(':')
    return stored.size == 6 && descriptor.size == 5 &&
        stored[0] == "stat" && descriptor[0] == "statfd" &&
        stored[1] == descriptor[1] && stored[2] == descriptor[2] &&
        stored[3] == descriptor[3] && stored[4] == descriptor[4]
}

internal fun scannedFileRecordingIdentityRemainsCurrent(
    beforePathIdentity: String,
    openedDescriptorIdentity: String,
    afterReadDescriptorIdentity: String,
    afterPathIdentity: String,
): Boolean {
    if (beforePathIdentity.isBlank()) {
        // Identity-less rows remain non-authoritative, but the bytes/metadata sampled from the
        // pinned descriptor still have to belong to one stable descriptor revision. If path
        // identity becomes available by the end of the scan, bind that path to the same revision.
        if (openedDescriptorIdentity.isBlank() != afterReadDescriptorIdentity.isBlank()) return false
        if (openedDescriptorIdentity.isNotBlank() && openedDescriptorIdentity != afterReadDescriptorIdentity) {
            return false
        }
        if (afterPathIdentity.isNotBlank()) {
            return afterReadDescriptorIdentity.isNotBlank() &&
                fileDescriptorIdentityMatches(afterPathIdentity, afterReadDescriptorIdentity)
        }
        return true
    }
    return afterPathIdentity.isNotBlank() &&
        fileDescriptorIdentityMatches(beforePathIdentity, openedDescriptorIdentity) &&
        openedDescriptorIdentity == afterReadDescriptorIdentity &&
        fileIdentityMatches(beforePathIdentity, afterPathIdentity) &&
        fileDescriptorIdentityMatches(afterPathIdentity, afterReadDescriptorIdentity)
}

internal fun recordingFileIdentityMatches(recording: RecordingEntity): Boolean {
    if (recording.storageType != RecordingStorageType.FILE) return true
    return fileIdentityMatches(recording.fileIdentity, resolveFileIdentity(File(recording.id)))
}

internal fun fileRecordingAssetState(file: File): RecordingAssetState {
    val observation = observeStoragePath(file)
    return when (observation.state) {
        StoragePathState.MISSING -> RecordingAssetState.MISSING
        StoragePathState.UNAVAILABLE -> RecordingAssetState.UNAVAILABLE
        StoragePathState.PRESENT -> if (observation.isRegularFile) {
            RecordingAssetState.PRESENT
        } else {
            RecordingAssetState.MISSING
        }
    }
}

internal fun recordingAssetState(
    context: Context,
    recording: RecordingEntity,
): RecordingAssetState {
    return when (recording.storageType) {
        RecordingStorageType.FILE -> fileRecordingAssetState(File(recording.id))

        RecordingStorageType.DOCUMENT -> {
            val uri = runCatching { recording.id.toUri() }.getOrNull()
                ?: return RecordingAssetState.MISSING
            queryUriAssetState(
                context = context,
                uri = uri,
                projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                logId = recording.id,
            )
        }

        RecordingStorageType.MEDIASTORE -> {
            val uri = runCatching { recording.id.toUri() }.getOrNull()
                ?: return RecordingAssetState.MISSING
            queryUriAssetState(
                context = context,
                uri = uri,
                projection = arrayOf(MediaStore.MediaColumns._ID),
                logId = recording.id,
            )
        }

    }
}

internal fun selectedRecordingAssetState(
    rawState: RecordingAssetState,
    storageType: RecordingStorageType,
    storedIdentity: String,
    currentIdentity: String,
): RecordingAssetState {
    if (rawState != RecordingAssetState.PRESENT || storedIdentity.isBlank()) return rawState
    if (currentIdentity.isBlank()) return RecordingAssetState.UNAVAILABLE
    val matches = when (storageType) {
        RecordingStorageType.FILE -> fileIdentityMatches(storedIdentity, currentIdentity)
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> providerRecordingIdentityMatches(storedIdentity, currentIdentity)
    }
    return if (matches) RecordingAssetState.PRESENT else RecordingAssetState.MISSING
}

internal fun selectedRecordingAssetState(
    context: Context,
    recording: RecordingEntity,
): RecordingAssetState {
    val rawState = recordingAssetState(context, recording)
    if (rawState != RecordingAssetState.PRESENT || recording.fileIdentity.isBlank()) return rawState
    val currentIdentity = when (val storageType = recording.storageType) {
        RecordingStorageType.FILE -> resolveFileIdentity(File(recording.id))
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> resolveProviderRecordingIdentity(context, storageType, recording.id.toUri(), recording.fileIdentity)
    }
    return selectedRecordingAssetState(
        rawState = rawState,
        storageType = recording.storageType,
        storedIdentity = recording.fileIdentity,
        currentIdentity = currentIdentity,
    )
}

internal fun deleteVerifiedRecordingAsset(
    context: Context,
    recording: RecordingEntity,
    consentRequired: ((IntentSender?) -> Unit)? = null,
    deleteFailureObserved: ((Throwable) -> Unit)? = null,
    sourceRetirementStillAllowed: () -> Boolean = { true },
): Boolean {
    // Callers must have content-fingerprinted this exact provider asset immediately before
    // reaching this function. A concrete provider identity, when available, must still match.
    if (recording.storageType != RecordingStorageType.MEDIASTORE &&
        !recordingDeletionIdentityMatches(context, recording)
    ) return false
    when (recordingAssetState(context, recording)) {
        RecordingAssetState.MISSING,
        RecordingAssetState.UNAVAILABLE,
        -> return false
        RecordingAssetState.PRESENT -> Unit
    }
    return when (recording.storageType) {
        RecordingStorageType.FILE -> {
            // FILE deletion must go through RecordingRepository's journaled rename-to-claim
            // transaction. A raw path delete cannot close the check-to-delete reuse race.
            false
        }

        RecordingStorageType.DOCUMENT -> {
            deleteVerifiedDocumentAndConfirm(context, recording.id, deleteFailureObserved) {
                recordingDeletionIdentityMatches(context, recording) && sourceRetirementStillAllowed()
            }
        }
        RecordingStorageType.MEDIASTORE -> {
            // Presence only proves that the URI exists. Recheck the selected revision after
            // that query and any move-target verification, immediately before requesting delete.
            if (!sourceRetirementStillAllowed() || !recordingDeletionIdentityMatches(context, recording)) return false
            val deleteFailure = runCatching {
                context.contentResolver.delete(recording.id.toUri(), null, null)
            }.exceptionOrNull()
            val observedState = recordingAssetState(context, recording)
            deleteFailure?.let {
                deleteFailureObserved?.invoke(it)
                Log.w(TAG, "MediaStore delete result was uncertain; observed $observedState for ${recording.id}", it)
            }
            if (consentRequired != null && observedState == RecordingAssetState.PRESENT &&
                deleteFailure is SecurityException && recordingDeletionIdentityMatches(context, recording)
            ) {
                when {
                    // API30 requests share a platform PendingIntent identity. Creating one here
                    // per row cancels earlier rows; only the active batch may create its request.
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> consentRequired(null)
                    Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && deleteFailure is RecoverableSecurityException ->
                        consentRequired(deleteFailure.userAction.actionIntent.intentSender)
                }
            }
            providerDeletionCompleted(observedState)
        }
    }
}

internal fun deleteVerifiedDocumentAndConfirm(
    context: Context,
    id: String,
    deleteFailureObserved: ((Throwable) -> Unit)? = null,
    beforeDelete: () -> Boolean,
): Boolean {
    val scope = parseDocumentStorageScope(id)?.takeIf { it.documentId != null } ?: return false
    val uri = id.toUri()
    val tree = "content://${scope.authority}/tree/${scope.treeId}".toUri()
    // Membership is evidence for this attempt only. An arbitrary descendant missing from the
    // root listing, or an old journal after process loss, does not prove physical absence.
    val wasDirectChild = runCatching {
        queryDocumentTreeEntries(context, tree).any { it.uri == uri && it.isFile }
    }.getOrDefault(false)
    // Directory inspection can do slow provider I/O. Recheck source and any move destination
    // after it, at the destructive boundary, rather than retaining an earlier authorization.
    if (!beforeDelete()) return false
    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
        .onFailure {
            deleteFailureObserved?.invoke(it)
            Log.w(TAG, "Document deletion result is uncertain for $id", it)
        }
    val direct = queryUriAssetState(
        context, uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), id,
    )
    if (direct != RecordingAssetState.UNAVAILABLE) return providerDeletionCompleted(direct)
    if (!wasDirectChild) return false
    return runCatching {
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val rootPresent = context.contentResolver.query(
            rootUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null,
        )?.use { cursor ->
            requireCompleteDocumentListing(
                cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR),
            )
            val present = cursor.moveToFirst() && cursor.getString(0) == DocumentsContract.getTreeDocumentId(tree) &&
                cursor.getString(1) == DocumentsContract.Document.MIME_TYPE_DIR && !cursor.moveToNext()
            requireCompleteDocumentListing(
                cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
                cursor.extras.getString(DocumentsContract.EXTRA_ERROR),
            )
            present
        } == true
        // Path-backed providers invalidate deleted IDs by throwing/returning null. A complete
        // listing of the still-available original parent supplies the missing postcondition.
        rootPresent && queryDocumentTreeEntries(context, tree).none { it.uri == uri }
    }.getOrDefault(false)
}

internal fun recordingRenameDisplayName(
    currentDisplayName: String,
    requestedBaseName: String,
    storageType: RecordingStorageType,
): String? {
    val extension = currentDisplayName.substringAfterLast('.', "")
    var sanitized = sanitizeBaseName(requestedBaseName)
    if (sanitized.isBlank()) return null
    if (extension.isNotBlank()) {
        if (sanitized.endsWith(".$extension", ignoreCase = true)) {
            sanitized = sanitized.dropLast(extension.length + 1)
        }
        sanitized = "$sanitized.$extension"
    }
    return if (storageType == RecordingStorageType.FILE) normalizeFileRecordingDisplayName(sanitized) else sanitized
}

fun renameRecordingAsset(
    context: Context,
    recording: RecordingEntity,
    requestedBaseName: String,
    allowWriteConsent: Boolean = false,
): RecordingEntity? {
    if (recording.fileIdentity.isBlank() ||
        (recording.storageType != RecordingStorageType.DOCUMENT &&
            !recordingDestructiveIdentityMatches(context, recording))
    ) return null
    val sanitized = recordingRenameDisplayName(recording.displayName, requestedBaseName, recording.storageType)
        ?: return null
    if (sanitized == recording.displayName && recording.storageType != RecordingStorageType.DOCUMENT) return recording
    return when (recording.storageType) {
        RecordingStorageType.FILE -> renameFileRecording(context, recording, sanitized)
        RecordingStorageType.DOCUMENT -> renameDocumentRecording(context, recording, sanitized)
        RecordingStorageType.MEDIASTORE -> renameMediaStoreRecording(context, recording, sanitized, allowWriteConsent, null)
    }
}

internal fun renameRecordingAssetAfterConsent(
    context: Context,
    recording: RecordingEntity,
    consent: RecordingRenameConsentRequired,
): RecordingEntity? {
    if (recording.storageType != RecordingStorageType.MEDIASTORE ||
        !sameRecordingActionTarget(consent.recording, recording) ||
        !recordingDestructiveIdentityMatches(context, recording)) {
        throw IOException("Recording changed before approved rename")
    }
    return renameMediaStoreRecording(context, recording, consent.displayName, false, consent)
}

fun copyRecordingToDirectory(
    context: Context,
    recording: RecordingEntity,
    targetTreeUri: Uri?,
): RecordingEntity? {
    var target: RecordingOutputTarget? = null
    return try {
        val resolvedTarget = createOutputTargetInDirectory(
            context = context,
            targetTreeUri = targetTreeUri,
            requestedDisplayName = recording.displayName,
            mimeType = recording.mimeType,
            startedAtMillis = recording.startedAtMillis,
        ).also { target = it }
        val sourceSize = when (recording.storageType) {
            RecordingStorageType.FILE -> runCatching { Files.size(File(recording.id).toPath()) }
                .getOrNull()
                ?.takeIf { it > 0L }
            // Document-provider size metadata may lag behind the stream contents.
            // The destination is verified against the bytes actually copied below.
            RecordingStorageType.DOCUMENT,
            RecordingStorageType.MEDIASTORE,
            -> null
        }
        val input = openRecordingInputStream(context, recording)
            ?: throw IOException("Unable to open source recording: ${recording.storageType}")
        lateinit var sourceDigest: CopyDigest
        input.use { source ->
            val output = openChildOrCloseOwner(
                openWritableParcelFileDescriptor(context, resolvedTarget),
            ) { descriptor ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
            }
            output.use { ownedOutput ->
                sourceDigest = copyWithSha256(source, ownedOutput)
                ownedOutput.fd.sync()
            }
        }
        val copiedBytes = sourceDigest.byteCount
        if (copiedBytes <= 0L) {
            throw IOException("Recording source was empty")
        }
        if (sourceSize != null && copiedBytes != sourceSize) {
            throw IOException("Recording copy was incomplete: expected=$sourceSize copied=$copiedBytes")
        }
        val targetFingerprint = readStableOutputFingerprint(
            context,
            resolvedTarget.storageType,
            resolvedTarget.id,
            resolvedTarget.stagingIdentity,
            reuseVerifiedProviderRevision = false,
            expectedByteCount = copiedBytes,
            allowNativeRevisionDrift = true,
        ) ?: throw IOException("Unable to bind copied recording to a stable output object")
        if (!stagingFingerprintMatchesCreatedObject(resolvedTarget, targetFingerprint)) {
            throw IOException("Copied recording no longer matches the created staging object")
        }
        if (!copyDigestMatches(sourceDigest, targetFingerprint.digest)) {
            throw IOException("Recording copy content verification failed")
        }
        // A verified copy may become the only retained version at any later point.
        // Keep it across publication failure even if this source recheck succeeds.
        val sourceAfterCopy = runCatching {
            sha256StableRecording(context, recording)
        }.onFailure {
            // The verified target may now be the only surviving copy. Do not turn source
            // disappearance/provider failure into target cleanup.
            Log.w(TAG, "Unable to recheck source after verified copy ${recording.id}", it)
        }.getOrNull()
        if (completedCopySourcePreservationRequired(sourceDigest, sourceAfterCopy)) {
            // The verified staging target may now be the only surviving version of the bytes
            // selected by the user. Keep it if any later step fails. A proven content change
            // aborts the move; an unavailable recheck may still safely publish the verified copy.
            if (sourceAfterCopy != null) {
                throw IOException("Recording source changed during copy")
            }
        }
        val finalizedTarget = finalizeOutputTarget(context, resolvedTarget, targetFingerprint)
        target = finalizedTarget

        // The finalizer already verified and pinned the published object. Only legacy/non-staging
        // callers may need a fresh lookup; never re-resolve a verified move target after publish.
        val copiedIdentity = recordingIdentityForPublishedTarget(finalizedTarget) {
            when (finalizedTarget.storageType) {
                RecordingStorageType.FILE -> finalizedTarget.file?.let(::resolveFileIdentity).orEmpty()
                RecordingStorageType.DOCUMENT,
                RecordingStorageType.MEDIASTORE,
                -> finalizedTarget.uri?.let { uri ->
                    resolveProviderRecordingIdentity(context, finalizedTarget.storageType, uri)
                }.orEmpty()
            }
        }
        rebindRecordingWaveformCache(
            source = recording,
            target = recording.copy(
                id = finalizedTarget.id,
                displayName = finalizedTarget.displayName,
                sizeBytes = targetFingerprint.digest.byteCount,
                storageType = finalizedTarget.storageType,
                directoryId = finalizedTarget.directoryId,
                fileIdentity = copiedIdentity,
                missingSinceMillis = null,
            ),
        )
    } catch (e: Exception) {
        Log.w(TAG, "exportToTarget failed for ${target?.displayName ?: recording.displayName}", e)
        // Unverified staging has no cleanup authority; verified staging may be the
        // only surviving copy. Neither can be deleted safely on this failure path.
        null
    }
}

internal data class CopyDigest(
    val byteCount: Long,
    val sha256: ByteArray,
)

internal fun completedCopySourcePreservationRequired(
    copiedDigest: CopyDigest,
    sourceAfterCopy: CopyDigest?,
): Boolean = sourceAfterCopy == null || !copyDigestMatches(copiedDigest, sourceAfterCopy)

private fun transferWithSha256(
    input: InputStream,
    output: OutputStream?,
    bufferSize: Int,
): CopyDigest {
    require(bufferSize > 0) { "Buffer must be positive" }
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(bufferSize)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) {
            val value = input.read()
            if (value < 0) break
            output?.write(value)
            digest.update(value.toByte())
            total++
            continue
        }
        output?.write(buffer, 0, count)
        digest.update(buffer, 0, count)
        total += count.toLong()
    }
    return CopyDigest(total, digest.digest())
}

internal fun copyWithSha256(
    input: InputStream,
    output: OutputStream,
    bufferSize: Int = FILE_COPY_BUFFER_BYTES,
): CopyDigest = transferWithSha256(input, output, bufferSize)

internal fun sha256(
    input: InputStream,
    bufferSize: Int = FILE_COPY_BUFFER_BYTES,
): CopyDigest = transferWithSha256(input, null, bufferSize)

internal fun sha256Exact(input: InputStream, expectedByteCount: Long): CopyDigest {
    require(expectedByteCount >= 0L)
    val digest = MessageDigest.getInstance("SHA-256")
    val source = DigestInputStream(input, digest)
    if (!source.discardFully(expectedByteCount, ByteArray(FILE_COPY_BUFFER_BYTES))) {
        throw IOException("Recording copy ended before $expectedByteCount bytes")
    }
    if (source.read() >= 0) throw IOException("Recording copy exceeds $expectedByteCount bytes")
    return CopyDigest(expectedByteCount, digest.digest())
}

internal fun providerReadHandoffMatchesExpected(
    expectedIdentity: String,
    beforeOpenIdentity: String,
    afterOpenIdentity: String,
): Boolean = expectedIdentity.isNotBlank() &&
    providerRecordingIdentityMatches(expectedIdentity, beforeOpenIdentity) &&
    providerRecordingIdentityMatches(expectedIdentity, afterOpenIdentity)

internal fun providerReadRemainsStable(
    beforeOpenIdentity: String,
    afterOpenIdentity: String,
    afterReadIdentity: String,
): Boolean = beforeOpenIdentity.isNotBlank() &&
    providerRecordingIdentityMatches(beforeOpenIdentity, afterOpenIdentity) &&
    providerRecordingIdentityMatches(beforeOpenIdentity, afterReadIdentity)

internal fun scannedProviderRecordingIdentityRemainsCurrent(
    beforeOpenIdentity: String,
    afterOpenIdentity: String,
    afterReadIdentity: String,
): Boolean {
    if (beforeOpenIdentity.isBlank()) {
        // Identity-less rows remain non-authoritative, but any identity that becomes available
        // after descriptor acquisition must stay bound to one provider revision through the read.
        if (afterOpenIdentity.isBlank() != afterReadIdentity.isBlank()) return false
        return afterOpenIdentity.isBlank() ||
            providerRecordingIdentityMatches(afterOpenIdentity, afterReadIdentity)
    }
    return providerReadRemainsStable(beforeOpenIdentity, afterOpenIdentity, afterReadIdentity)
}

internal fun stagingFingerprintMatchesCreatedObject(
    target: RecordingOutputTarget,
    fingerprint: StableOutputFingerprint,
): Boolean {
    if (!target.staging) return false
    return when (target.storageType) {
        RecordingStorageType.FILE -> sameFileObjectAcrossRename(
            target.stagingIdentity,
            fingerprint.fileKey.orEmpty(),
        )
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> target.stagingIdentity.isBlank() || sameProviderObjectAcrossMutation(
            target.stagingIdentity,
            fingerprint.providerIdentity,
        )
    }
}

private fun openVerifiedProviderInputStream(
    context: Context,
    recording: RecordingEntity,
): InputStream? {
    val expectedIdentity = recording.fileIdentity.takeIf { it.isNotBlank() } ?: return null
    val uri = recording.id.toUri()
    val before = resolveProviderRecordingIdentity(context, recording.storageType, uri, expectedIdentity)
    if (!providerRecordingIdentityMatches(expectedIdentity, before)) return null

    val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
    val input = openChildOrCloseOwner(descriptor) { opened ->
        ParcelFileDescriptor.AutoCloseInputStream(opened)
    }
    val after = resolveProviderRecordingIdentity(context, recording.storageType, uri, expectedIdentity)
    if (!providerReadHandoffMatchesExpected(expectedIdentity, before, after) ||
        !providerDescriptorMatchesIdentity(expectedIdentity, input.fd)
    ) {
        closeRejectedOwnerOrThrow { input.close() }
        return null
    }
    return input
}

internal fun openRecordingInputStream(context: Context, recording: RecordingEntity): InputStream? =
    when (recording.storageType) {
        RecordingStorageType.FILE -> openVerifiedFileInputStream(recording, RecordingReadCleanup.Propagate)
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> openVerifiedProviderInputStream(context, recording)
    }

internal fun openVerifiedFileInputStream(
    recording: RecordingEntity,
    cleanup: RecordingReadCleanup,
): FileInputStream? {
    if (recording.storageType != RecordingStorageType.FILE || recording.fileIdentity.isBlank()) return null
    val file = File(recording.id)
    val beforeObservation = observeStoragePath(file)
    if (beforeObservation.state != StoragePathState.PRESENT || !beforeObservation.isRegularFile) return null
    val beforeIdentity = resolveFileIdentity(file)
    if (!fileIdentityMatches(recording.fileIdentity, beforeIdentity)) return null
    val stream = try {
        FileInputStream(file)
    } catch (_: Exception) {
        return null
    }
    val openedIdentity = resolveFileDescriptorIdentity(stream.fd)
    val afterObservation = observeStoragePath(file)
    val afterIdentity = if (afterObservation.state == StoragePathState.PRESENT && afterObservation.isRegularFile) {
        resolveFileIdentity(file)
    } else {
        ""
    }
    if (!verifiedFileReadHandoffMatchesExpected(
            expectedIdentity = recording.fileIdentity,
            beforePathIdentity = beforeIdentity,
            descriptorIdentity = openedIdentity,
            afterPathIdentity = afterIdentity,
        )
    ) {
        cleanup.close { stream.close() }
        return null
    }
    return stream
}

internal fun verifiedFileReadHandoffMatchesExpected(
    expectedIdentity: String,
    beforePathIdentity: String,
    descriptorIdentity: String,
    afterPathIdentity: String,
): Boolean = fileIdentityMatches(expectedIdentity, beforePathIdentity) &&
    fileDescriptorIdentityMatches(expectedIdentity, descriptorIdentity) &&
    fileIdentityMatches(expectedIdentity, afterPathIdentity) &&
    fileDescriptorIdentityMatches(afterPathIdentity, descriptorIdentity)

internal fun sha256StableRecording(
    context: Context,
    recording: RecordingEntity,
): CopyDigest? {
    if (recording.storageType == RecordingStorageType.FILE) {
        VerifiedFileDigestCache.current(File(recording.id))?.let { verified ->
            if (fileIdentityMatches(recording.fileIdentity, verified.fileKey.orEmpty())) return verified.digest
        }
    }
    val digest = openRecordingInputStream(context, recording)?.use(::sha256) ?: return null
    if (!recordingContentIdentityMatches(context, recording)) return null
    if (recording.storageType == RecordingStorageType.FILE) {
        VerifiedFileDigestCache.remember(File(recording.id),
            StableOutputFingerprint(digest, fileKey = recording.fileIdentity, providerIdentity = null))
    }
    return digest
}

internal fun recordingsHaveSameContent(
    context: Context,
    first: RecordingEntity,
    second: RecordingEntity,
): Boolean {
    if (first.sizeBytes > 0L && second.sizeBytes > 0L && first.sizeBytes != second.sizeBytes) return false
    return runCatching {
        val firstDigest = sha256StableRecording(context, first) ?: return@runCatching false
        val secondDigest = sha256StableRecording(context, second) ?: return@runCatching false
        firstDigest.byteCount == secondDigest.byteCount &&
            firstDigest.sha256.contentEquals(secondDigest.sha256)
    }.onFailure { Log.w(TAG, "Unable to compare recordings ${first.id} and ${second.id}", it) }
        .getOrDefault(false)
}

@Throws(IOException::class)
internal fun verifyWavOutputStreamAndDigest(
    input: InputStream,
    expectedFileBytes: Long,
    expectedPrefix: ByteArray,
    payloadOffsetBytes: Long,
    payloadBytes: Long,
    expectedPayloadSha256: ByteArray,
    bufferSize: Int = FILE_COPY_BUFFER_BYTES,
    checkCancelled: () -> Unit = {},
): CopyDigest {
    require(expectedFileBytes > 0L)
    require(payloadOffsetBytes == expectedPrefix.size.toLong())
    require(payloadBytes >= 0L)
    require(bufferSize > 0)
    val paddingBytes = expectedFileBytes - payloadOffsetBytes - payloadBytes
    require(paddingBytes in 0L..1L)

    // Verification is cancellable only when its pre-publication caller supplies an owner.
    // The outer target reader retains descriptor cleanup; this adapter owns no resource.
    val source = object : InputStream() {
        override fun read(): Int {
            checkCancelled()
            val value = input.read()
            checkCancelled()
            return value
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            checkCancelled()
            val read = input.read(bytes, offset, count)
            checkCancelled()
            return read
        }
    }
    val observedPrefix = ByteArray(expectedPrefix.size)
    if (!source.readFully(observedPrefix) || !observedPrefix.contentEquals(expectedPrefix)) {
        throw IOException("Export header verification failed")
    }

    val fullDigest = MessageDigest.getInstance("SHA-256")
    fullDigest.update(observedPrefix)
    val payloadDigest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(bufferSize)
    var remaining = payloadBytes
    while (remaining > 0L) {
        val requested = minOf(buffer.size.toLong(), remaining).toInt()
        val count = source.read(buffer, 0, requested)
        if (count < 0) throw IOException("Unexpected EOF verifying recording payload")
        if (count == 0) {
            val value = source.read()
            if (value < 0) throw IOException("Unexpected EOF verifying recording payload")
            val byte = value.toByte()
            payloadDigest.update(byte)
            fullDigest.update(byte)
            remaining--
            continue
        }
        payloadDigest.update(buffer, 0, count)
        fullDigest.update(buffer, 0, count)
        remaining -= count.toLong()
    }
    if (!payloadDigest.digest().contentEquals(expectedPayloadSha256)) {
        throw IOException("Export payload verification failed")
    }
    if (paddingBytes == 1L) {
        val padding = source.read()
        if (padding != 0) throw IOException("Invalid WAV padding byte")
        fullDigest.update(0.toByte())
    }
    if (source.read() >= 0) throw IOException("Export contains unexpected trailing bytes")
    checkCancelled()
    return CopyDigest(expectedFileBytes, fullDigest.digest())
}

@Throws(IOException::class)
internal fun verifyWavOutputTargetAndDigest(
    context: Context,
    target: RecordingOutputTarget,
    expectedFileBytes: Long,
    expectedPrefix: ByteArray,
    payloadOffsetBytes: Long,
    payloadBytes: Long,
    expectedPayloadSha256: ByteArray,
    checkCancelled: () -> Unit = {},
): StableOutputFingerprint {
    checkCancelled()
    var providerRevision: ProviderPayloadRevision? = null
    val fingerprint = when (target.storageType) {
        RecordingStorageType.FILE -> {
            val file = requireNotNull(target.file)
            FileInputStream(file).use { source ->
                val openedIdentity = resolveFileDescriptorIdentity(source.fd)
                    .takeIf { it.isNotBlank() }
                    ?: throw IOException("Unable to identify exported recording")
                val digest = verifyWavOutputStreamAndDigest(
                    input = source,
                    expectedFileBytes = expectedFileBytes,
                    expectedPrefix = expectedPrefix,
                    payloadOffsetBytes = payloadOffsetBytes,
                    payloadBytes = payloadBytes,
                    expectedPayloadSha256 = expectedPayloadSha256,
                    checkCancelled = checkCancelled,
                )
                val closedIdentity = resolveFileDescriptorIdentity(source.fd)
                if (openedIdentity != closedIdentity) {
                    throw IOException("Exported recording changed while verifying")
                }
                val pathIdentity = resolveFileIdentity(file).takeIf { it.isNotBlank() }
                    ?: throw IOException("Unable to identify exported recording path")
                if (!fileDescriptorIdentityMatches(pathIdentity, closedIdentity)) {
                    throw IOException("Export staging path changed while verifying")
                }
                StableOutputFingerprint(digest, fileKey = pathIdentity, providerIdentity = null)
            }
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> {
            val verified = verifyProviderOutputRead(context, target.storageType, requireNotNull(target.uri),
                target.stagingIdentity, allowNativeRevisionDrift = true, checkActive = checkCancelled,
            ) { source, _ ->
                verifyWavOutputStreamAndDigest(
                    input = source,
                    expectedFileBytes = expectedFileBytes,
                    expectedPrefix = expectedPrefix,
                    payloadOffsetBytes = payloadOffsetBytes,
                    payloadBytes = payloadBytes,
                    expectedPayloadSha256 = expectedPayloadSha256,
                    checkCancelled = checkCancelled,
                )
            }
            providerRevision = verified.reusableRevision
            verified.fingerprint
        }
    }
    checkCancelled()
    if (!stagingFingerprintMatchesCreatedObject(target, fingerprint)) {
        throw IOException("Verified output no longer matches the created staging object")
    }
    if (target.storageType == RecordingStorageType.FILE) {
        VerifiedFileDigestCache.remember(requireNotNull(target.file), fingerprint)
    } else {
        // Full content verification and the owned descriptor's close have succeeded.
        // Only pre-publication rechecks may reuse this exact native revision.
        VerifiedProviderDigestCache.remember(target.storageType, target.id, fingerprint, providerRevision)
    }
    return fingerprint
}

internal fun listOutputDirectoryRecordings(
    context: Context,
    treeUri: Uri?,
    knownRecordings: Map<String, RecordingEntity> = emptyMap(),
): List<RecordingEntity> {
    val canonicalTree = treeUri?.let {
        canonicalDocumentTreeId(it.toString())?.toUri()
            ?: throw IOException("Output destination is not a valid document tree")
    }
    val suppressedIds = pendingOutputCleanupIds(context)
    if (canonicalTree == null) {
        return if (usesMediaStoreDefaultStorage()) {
            listMediaStoreRecordings(context, knownRecordings, suppressedIds)
        } else {
            listFileDirectoryRecordings(
                context,
                getSharedMusicRecordingsDirectory(),
                knownRecordings,
                suppressedIds,
            )
        }
    }
    return listDocumentTreeRecordings(context, canonicalTree, knownRecordings, suppressedIds)
}

internal fun listLegacyAppStorageRecordings(
    context: Context,
    knownRecordings: Map<String, RecordingEntity> = emptyMap(),
): List<RecordingEntity> {
    return listFileDirectoryRecordings(
        context,
        getSavedRecordingsDirectory(context),
        knownRecordings,
        pendingOutputCleanupIds(context),
    )
}

internal fun readRecoverableStagingFile(file: File): RecoverableStagingWav? {
    val beforeObservation = observeStoragePath(file)
    if (beforeObservation.state != StoragePathState.PRESENT || !beforeObservation.isRegularFile) return null
    val beforeIdentity = resolveFileIdentity(file).takeIf { it.isNotBlank() } ?: return null
    return FileInputStream(file).use { input ->
        val openedIdentity = resolveFileDescriptorIdentity(input.fd).takeIf { it.isNotBlank() } ?: return@use null
        if (!fileDescriptorIdentityMatches(beforeIdentity, openedIdentity)) return@use null
        val observation = readRecoverableStagingWav(input) ?: return@use null
        val afterReadIdentity = resolveFileDescriptorIdentity(input.fd)
        if (openedIdentity != afterReadIdentity) return@use null
        val afterObservation = observeStoragePath(file)
        if (afterObservation.state != StoragePathState.PRESENT || !afterObservation.isRegularFile) return@use null
        val afterIdentity = resolveFileIdentity(file).takeIf { it.isNotBlank() } ?: return@use null
        if (!fileIdentityMatches(beforeIdentity, afterIdentity) ||
            !fileDescriptorIdentityMatches(afterIdentity, afterReadIdentity)
        ) {
            return@use null
        }
        observation
    }
}

// Failed publication can change suppression; only success requires relisting.
private enum class StagedRecoveryOutcome { NONE, ATTEMPTED, PUBLISHED }

private fun recoverStagedFileOutputs(
    context: Context,
    directory: File,
    files: Array<File>,
    suppressedIds: Set<String>,
): StagedRecoveryOutcome {
    var outcome = StagedRecoveryOutcome.NONE
    files.forEach { file ->
        if (file.absolutePath in suppressedIds) return@forEach
        if (FileCopyPublications.sourceIsActive(file.absolutePath)) return@forEach
        val name = file.name
        if (!isStagingOutputName(name)) return@forEach
        val pathObservation = observeStoragePath(file)
        if (pathObservation.state != StoragePathState.PRESENT || !pathObservation.isRegularFile) return@forEach
        val recovery = resolveStagingOutputRecovery(name) {
            verifiedExportStagingRecovery(context, RecordingStorageType.FILE, file.absolutePath)
        } ?: return@forEach
        val metadata = recovery.metadata
        val trackedFingerprint = recovery.fingerprint
        if (!shouldRecoverStagingOutput(metadata, verifiedTrackedExport = trackedFingerprint != null)) return@forEach
        if (metadata.finalDisplayName.endsWith(".flac", ignoreCase = true)) {
            if (trackedFingerprint == null) return@forEach
            val target = RecordingOutputTarget(file.absolutePath, metadata.finalDisplayName, "audio/flac",
                RecordingStorageType.FILE, directory.absolutePath,
                resolveRecordingStartTimeMillis(metadata.finalDisplayName, file.lastModified()), file = file, staging = true)
            if (outcome == StagedRecoveryOutcome.NONE) outcome = StagedRecoveryOutcome.ATTEMPTED
            val recovered = runCatching { finalizeOutputTarget(context, target, trackedFingerprint) }
                .onFailure { Log.w(TAG, "Unable to recover verified FLAC staging ${target.id}", it) }.isSuccess
            if (recovered) removeVerifiedExportStaging(context, target.storageType, target.id, trackedFingerprint)
            if (recovered) outcome = StagedRecoveryOutcome.PUBLISHED
            return@forEach
        }
        if (!metadata.finalDisplayName.endsWith(".${ExportFormat.WAV.extension}", ignoreCase = true)) return@forEach
        val observation = runCatching { readRecoverableStagingFile(file) }
            .onFailure { Log.w(TAG, "Unable to inspect staging recording $file", it) }
            .getOrNull() ?: return@forEach
        val target = RecordingOutputTarget(
            id = file.absolutePath,
            displayName = metadata.finalDisplayName,
            mimeType = guessMimeType(metadata.finalDisplayName),
            storageType = RecordingStorageType.FILE,
            directoryId = directory.absolutePath,
            startedAtMillis = resolveRecordingStartTimeMillis(metadata.finalDisplayName, file.lastModified()),
            file = file,
            staging = true,
        )
        val publishFingerprint = trackedFingerprint ?: readStableFileOutputFingerprint(file) ?: return@forEach
        if (!copyDigestMatches(observation.digest, publishFingerprint.digest)) return@forEach
        if (outcome == StagedRecoveryOutcome.NONE) outcome = StagedRecoveryOutcome.ATTEMPTED
        val recovered = runCatching { finalizeOutputTarget(context, target, publishFingerprint) }
            .onFailure { Log.w(TAG, "Unable to publish recovered staging recording $file", it) }
            .isSuccess
        if (recovered) removeVerifiedExportStaging(context, target.storageType, target.id, publishFingerprint)
        if (recovered) outcome = StagedRecoveryOutcome.PUBLISHED
    }
    return outcome
}

private data class DocumentTreeEntry(
    val uri: Uri,
    val name: String?,
    val mimeType: String?,
    val sizeBytes: Long,
    val sizeKnown: Boolean,
    val modifiedMillis: Long,
    val isFile: Boolean,
)

internal fun requireCompleteDocumentListing(loading: Boolean, error: String?) {
    if (loading || error != null) {
        throw IOException("Document provider returned an incomplete listing")
    }
}

private fun queryDocumentTreeEntries(context: Context, treeUri: Uri): List<DocumentTreeEntry> {
    val treeDocumentId = try {
        DocumentsContract.getTreeDocumentId(treeUri)
    } catch (error: RuntimeException) {
        throw IOException("Unable to resolve document tree $treeUri", error)
    }
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
    )
    val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
        ?: throw IOException("Document tree query returned no cursor: $treeUri")
    return cursor.use { rows ->
        requireCompleteDocumentListing(
            rows.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
            rows.extras.getString(DocumentsContract.EXTRA_ERROR),
        )
        val idIndex = rows.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameIndex = rows.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeIndex = rows.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
        val sizeIndex = rows.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
        val modifiedIndex = rows.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val seenIds = HashSet<String>()
        val entries = buildList {
            while (rows.moveToNext()) {
                val documentId = rows.getString(idIndex)
                    ?: throw IOException("Document tree row has no document id: $treeUri")
                if (documentId.isBlank() || !seenIds.add(documentId)) {
                    throw IOException("Document tree contains an invalid or duplicate document id: $treeUri")
                }
                val mimeType = if (rows.isNull(mimeIndex)) null else rows.getString(mimeIndex)
                val reportedSize = if (sizeIndex < 0 || rows.isNull(sizeIndex)) -1L else rows.getLong(sizeIndex)
                add(
                    DocumentTreeEntry(
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId),
                        name = if (rows.isNull(nameIndex)) null else rows.getString(nameIndex),
                        mimeType = mimeType,
                        sizeBytes = reportedSize.coerceAtLeast(0L),
                        sizeKnown = reportedSize >= 0L,
                        modifiedMillis = if (modifiedIndex < 0 || rows.isNull(modifiedIndex)) 0L else rows.getLong(modifiedIndex).coerceAtLeast(0L),
                        isFile = mimeType != null && mimeType != DocumentsContract.Document.MIME_TYPE_DIR,
                    ),
                )
            }
        }
        requireCompleteDocumentListing(
            rows.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
            rows.extras.getString(DocumentsContract.EXTRA_ERROR),
        )
        entries
    }
}

private fun recoverStagedDocumentOutputs(
    context: Context,
    treeUri: Uri,
    files: List<DocumentTreeEntry>,
    suppressedIds: Set<String>,
): StagedRecoveryOutcome {
    var outcome = StagedRecoveryOutcome.NONE
    files.forEach { file ->
        if (file.uri.toString() in suppressedIds) return@forEach
        val name = file.name ?: return@forEach
        if (!file.isFile || !isStagingOutputName(name)) return@forEach
        val recovery = resolveStagingOutputRecovery(name) {
            verifiedExportStagingRecovery(context, RecordingStorageType.DOCUMENT, file.uri.toString())
        } ?: return@forEach
        val metadata = recovery.metadata
        val trackedFingerprint = recovery.fingerprint
        if (!shouldRecoverStagingOutput(metadata, verifiedTrackedExport = trackedFingerprint != null)) return@forEach
        if (metadata.finalDisplayName.endsWith(".flac", ignoreCase = true)) {
            if (trackedFingerprint == null) return@forEach
            val target = RecordingOutputTarget(file.uri.toString(), metadata.finalDisplayName, "audio/flac",
                RecordingStorageType.DOCUMENT, treeUri.toString(),
                resolveRecordingStartTimeMillis(metadata.finalDisplayName, file.modifiedMillis), uri = file.uri, staging = true)
            if (outcome == StagedRecoveryOutcome.NONE) outcome = StagedRecoveryOutcome.ATTEMPTED
            val recovered = runCatching { finalizeOutputTarget(context, target, trackedFingerprint) }
                .onFailure { Log.w(TAG, "Unable to recover verified FLAC staging ${target.id}", it) }.isSuccess
            if (recovered) removeVerifiedExportStaging(context, target.storageType, target.id, trackedFingerprint)
            if (recovered) outcome = StagedRecoveryOutcome.PUBLISHED
            return@forEach
        }
        if (!metadata.finalDisplayName.endsWith(".${ExportFormat.WAV.extension}", ignoreCase = true)) return@forEach
        val observation = runCatching {
            context.contentResolver.openInputStream(file.uri)?.use(::readRecoverableStagingWav)
        }.onFailure { Log.w(TAG, "Unable to inspect staging document ${file.uri}", it) }
            .getOrNull() ?: return@forEach
        val target = RecordingOutputTarget(
            id = file.uri.toString(),
            displayName = metadata.finalDisplayName,
            mimeType = file.mimeType ?: guessMimeType(metadata.finalDisplayName),
            storageType = RecordingStorageType.DOCUMENT,
            directoryId = treeUri.toString(),
            startedAtMillis = resolveRecordingStartTimeMillis(metadata.finalDisplayName, file.modifiedMillis),
            uri = file.uri,
            staging = true,
        )
        val publishFingerprint = trackedFingerprint ?: readStableOutputFingerprint(
            context,
            RecordingStorageType.DOCUMENT,
            file.uri.toString(),
        ) ?: return@forEach
        if (!copyDigestMatches(observation.digest, publishFingerprint.digest)) return@forEach
        if (outcome == StagedRecoveryOutcome.NONE) outcome = StagedRecoveryOutcome.ATTEMPTED
        val recovered = runCatching { finalizeOutputTarget(context, target, publishFingerprint) }
            .onFailure { Log.w(TAG, "Unable to publish recovered staging document ${file.uri}", it) }
            .isSuccess
        if (recovered) removeVerifiedExportStaging(context, target.storageType, target.id, publishFingerprint)
        if (recovered) outcome = StagedRecoveryOutcome.PUBLISHED
    }
    return outcome
}

internal fun fileDirectoryListingFailureIsAuthoritativeEmpty(
    directoryState: StoragePathState,
): Boolean = directoryState == StoragePathState.MISSING

internal enum class FileDirectoryEntryScanAction { SCAN, SKIP, FAIL_SCOPE }

internal fun fileDirectoryEntryScanAction(
    observation: StoragePathObservation,
): FileDirectoryEntryScanAction = when (observation.state) {
    StoragePathState.MISSING -> FileDirectoryEntryScanAction.SKIP
    StoragePathState.UNAVAILABLE -> FileDirectoryEntryScanAction.FAIL_SCOPE
    StoragePathState.PRESENT -> if (observation.isRegularFile) {
        FileDirectoryEntryScanAction.SCAN
    } else {
        FileDirectoryEntryScanAction.SKIP
    }
}

private fun listedRecordingFileSize(file: File): Long? = try {
    Files.size(file.toPath())
} catch (_: NoSuchFileException) {
    null
} catch (error: IOException) {
    throw IOException("Unable to inspect listed recording ${file.absolutePath}", error)
} catch (error: SecurityException) {
    throw IOException("Unable to inspect listed recording ${file.absolutePath}", error)
}

private fun listFileDirectoryRecordings(
    context: Context,
    directory: File,
    knownRecordings: Map<String, RecordingEntity>,
    suppressedIds: Set<String>,
): List<RecordingEntity> {
    val copyCandidates = pendingFileCopyCandidateIds(FileCopyPublications.snapshot(context))
    when (storageDirectoryState(directory)) {
        StoragePathState.MISSING -> return emptyList()
        StoragePathState.UNAVAILABLE -> throw IOException(
            "Recording directory is not a trustworthy directory entry: ${directory.absolutePath}",
        )
        StoragePathState.PRESENT -> Unit
    }
    var files = directory.listFiles() ?: if (
        fileDirectoryListingFailureIsAuthoritativeEmpty(storagePathState(directory))
    ) {
        emptyArray()
    } else {
        // A null listing on a present/unavailable path is not evidence that every recording
        // disappeared. Abort this reconciliation scope so existing catalog rows stay visible.
        throw IOException("Unable to list recordings directory: ${directory.absolutePath}")
    }
    val recovery = recoverStagedFileOutputs(context, directory, files, suppressedIds)
    if (recovery == StagedRecoveryOutcome.PUBLISHED) {
        files = directory.listFiles() ?: throw IOException("Unable to relist recordings directory: ${directory.absolutePath}")
    }
    // Failed recovery can durably suppress a visible result even when no recovery succeeds.
    // Keep both snapshots so this scan cannot relax an earlier suppression during replay.
    val recoveredSuppressedIds = if (recovery == StagedRecoveryOutcome.NONE) emptySet()
    else pendingOutputCleanupIds(context)
    val recoveredCopyCandidates = if (recovery == StagedRecoveryOutcome.NONE) emptySet()
    else pendingFileCopyCandidateIds(FileCopyPublications.snapshot(context))
    return files.asSequence()
        .filter { file ->
            val id = file.absolutePath
            id !in suppressedIds && id !in recoveredSuppressedIds &&
                id !in copyCandidates && id !in recoveredCopyCandidates
        }
        .filter { isDiscoverableFileRecordingName(it.name) }
        .mapNotNull { file ->
            when (fileDirectoryEntryScanAction(observeStoragePath(file))) {
                FileDirectoryEntryScanAction.SKIP -> return@mapNotNull null
                FileDirectoryEntryScanAction.FAIL_SCOPE -> throw IOException(
                    "Unable to inspect listed recording: ${file.absolutePath}",
                )
                FileDirectoryEntryScanAction.SCAN -> Unit
            }
            val id = file.absolutePath
            val listedSize = listedRecordingFileSize(file) ?: return@mapNotNull null
            val identity = resolveFileIdentity(file)
            val existing = knownRecordings[id]
            if (
                existing != null && existing.durationMillis > 0L &&
                existing.displayName == file.name && existing.sizeBytes == listedSize &&
                fileIdentityMatches(existing.fileIdentity, identity)
            ) {
                existing
            } else {
                val scan = try {
                    FileInputStream(file).use { input ->
                        val openedDescriptorIdentity = resolveFileDescriptorIdentity(input.fd)
                        if (
                            identity.isNotBlank() &&
                            !fileDescriptorIdentityMatches(identity, openedDescriptorIdentity)
                        ) {
                            throw IOException("Recording path changed before descriptor scan: $file")
                        }
                        val descriptorSize = input.channel.size()
                        // Publication re-hashes the final file. Reuse its complete decoded FLAC
                        // proof only while that exact native revision is still pinned here.
                        val verifiedFlac = if (file.extension.equals("flac", ignoreCase = true)) {
                            VerifiedFileDigestCache.current(file)?.takeIf { fingerprint ->
                                verifiedFileReadHandoffMatchesExpected(
                                    fingerprint.fileKey.orEmpty(), identity,
                                    openedDescriptorIdentity, resolveFileIdentity(file),
                                ) && fingerprint.digest.byteCount == descriptorSize
                            }?.let { VerifiedFlacMetadataCache.get(it.digest) }
                        } else null
                        val media = inspectSeekableWavStructure(context, input.channel, verifiedFlac)
                        val strictDuration = media.durationMillis
                        val startedAtMillis = resolveRecordingStartTimeMillis(
                            displayName = file.name,
                            fallbackMillis = resolveFileDescriptorModifiedTimeMillis(input.fd),
                        )
                        val afterReadDescriptorIdentity = resolveFileDescriptorIdentity(input.fd)
                        ScannedFileRecording(
                            strictDurationMillis = strictDuration,
                            sizeBytes = descriptorSize,
                            codecSummary = media.codecSummary,
                            startedAtMillis = startedAtMillis,
                            openedDescriptorIdentity = openedDescriptorIdentity,
                            afterReadDescriptorIdentity = afterReadDescriptorIdentity,
                        )
                    }
                } catch (error: FileNotFoundException) {
                    if (storagePathState(file) == StoragePathState.MISSING) return@mapNotNull null
                    throw IOException("Unable to validate discovered recording $file", error)
                } catch (error: Exception) {
                    throw IOException("Unable to validate discovered recording $file", error)
                }
                if (!scannedFileRecordingIdentityRemainsCurrent(
                        beforePathIdentity = identity,
                        openedDescriptorIdentity = scan.openedDescriptorIdentity,
                        afterReadDescriptorIdentity = scan.afterReadDescriptorIdentity,
                        afterPathIdentity = resolveFileIdentity(file),
                    )
                ) {
                    throw IOException("Recording changed while scanning $file")
                }
                if (scan.strictDurationMillis <= 0L || scan.sizeBytes <= 0L) return@mapNotNull null
                RecordingEntity(
                    id = id,
                    displayName = file.name,
                    mimeType = guessMimeType(file.name),
                    startedAtMillis = scan.startedAtMillis,
                    durationMillis = scan.strictDurationMillis,
                    sizeBytes = scan.sizeBytes,
                    codecSummary = scan.codecSummary,
                    storageType = RecordingStorageType.FILE,
                    directoryId = directory.absolutePath,
                    fileIdentity = identity,
                )
            }
        }
        .toList()
}

private data class ScannedFileRecording(
    val strictDurationMillis: Long,
    val sizeBytes: Long,
    val codecSummary: String,
    val startedAtMillis: Long,
    val openedDescriptorIdentity: String,
    val afterReadDescriptorIdentity: String,
)

private data class ScannedProviderRecording(
    val strictDurationMillis: Long,
    val media: RecordingMediaMetadata,
    val afterReadIdentity: String,
)

internal fun recoveredProviderCatalogIdentity(
    publishedIdentity: String,
    scannedIdentity: String,
): String? = publishedIdentity.takeIf {
    it.isNotBlank() && providerRecordingIdentityMatches(it, scannedIdentity)
}

private fun scanProviderRecording(
    context: Context,
    storageType: RecordingStorageType,
    uri: Uri,
    displayName: String,
    beforeIdentity: String,
): ScannedProviderRecording {
    val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IOException("Unable to open discovered recording $uri")
    val input = openChildOrCloseOwner(descriptor) { opened ->
        ParcelFileDescriptor.AutoCloseInputStream(opened)
    }
    return input.use { source ->
        val afterOpenIdentity = resolveProviderRecordingIdentity(context, storageType, uri, beforeIdentity)
        if (
            (beforeIdentity.isNotBlank() &&
                !providerRecordingIdentityMatches(beforeIdentity, afterOpenIdentity)) ||
            !providerDescriptorMatchesIdentity(afterOpenIdentity, source.fd)
        ) {
            throw IOException("Recording changed while opening scan descriptor $uri")
        }
        val pipeSource = if (descriptor.statSize < 0L) PushbackInputStream(source, 4) else null
        val seekableMetadata = when {
            pipeSource == null -> inspectSeekableWavStructure(context, source.channel)
            recordingStreamNeedsSeekableScan(displayName, pipeSource) ->
                withSeekableRecordingScanCopy(pipeSource, context.cacheDir) { channel ->
                    inspectSeekableWavStructure(context, channel)
                }
            else -> null
        }
        val strictDuration = seekableMetadata?.durationMillis
            ?: structurallyCompleteRecordingDurationMillis(displayName, pipeSource ?: source)
        val media = seekableMetadata ?: if (strictDuration > 0L) {
            inspectRecordingMedia(
                context = context,
                descriptor = source.fd,
                displayName = displayName,
                fallbackDurationMillis = strictDuration,
            )
        } else {
            RecordingMediaMetadata(durationMillis = 0L, codecSummary = "")
        }
        val afterReadIdentity = resolveProviderRecordingIdentity(context, storageType, uri, afterOpenIdentity)
        if (!scannedProviderRecordingIdentityRemainsCurrent(
                beforeOpenIdentity = beforeIdentity,
                afterOpenIdentity = afterOpenIdentity,
                afterReadIdentity = afterReadIdentity,
            ) || !providerDescriptorMatchesIdentity(afterReadIdentity, source.fd)
        ) {
            throw IOException("Recording changed while scanning $uri")
        }
        ScannedProviderRecording(
            strictDurationMillis = strictDuration,
            media = media,
            afterReadIdentity = afterReadIdentity,
        )
    }
}

private fun listDocumentTreeRecordings(
    context: Context,
    treeUri: Uri,
    knownRecordings: Map<String, RecordingEntity>,
    suppressedIds: Set<String>,
): List<RecordingEntity> {
    var files = queryDocumentTreeEntries(context, treeUri)
    val recovery = recoverStagedDocumentOutputs(context, treeUri, files, suppressedIds)
    if (recovery == StagedRecoveryOutcome.PUBLISHED) {
        files = queryDocumentTreeEntries(context, treeUri)
    }
    // Recovery can reject and suppress a published copy before another entry succeeds.
    // Read the journal after recovery/relisting, retaining the original exclusions too.
    val recoveredSuppressedIds = if (recovery == StagedRecoveryOutcome.NONE) emptySet()
    else pendingOutputCleanupIds(context)
    return files.asSequence()
        .filter { it.isFile }
        .filter { file ->
            val id = file.uri.toString()
            id !in suppressedIds && id !in recoveredSuppressedIds
        }
        .filter { file -> isSupportedRecordingName(file.name.orEmpty()) }
        .mapNotNull { file ->
            val uri = file.uri
            val name = file.name ?: return@mapNotNull null
            val size = file.sizeBytes
            val modifiedMillis = file.modifiedMillis
            val existing = knownRecordings[uri.toString()]
            // Optional metadata becoming available is not a content change. Keep a known
            // native identity when it still verifies, so refresh does not invalidate playback
            // and waveform state just because the provider filled in size or modification time.
            val nativeIdentity = existing?.fileIdentity
                ?.takeIf { parseDocumentNativeIdentity(it) != null }
                ?.let { resolveProviderRecordingIdentity(context, RecordingStorageType.DOCUMENT, uri, it) }
                ?.takeIf { it.isNotBlank() }
            val identity = nativeIdentity ?: listedProviderRecordingIdentity(
                storageType = RecordingStorageType.DOCUMENT,
                id = uri.toString(),
                sizeKnown = file.sizeKnown,
                sizeBytes = size,
                revisionToken = modifiedMillis,
            ).ifBlank { resolveProviderRecordingIdentity(context, RecordingStorageType.DOCUMENT, uri) }
            if (
                identity.isNotBlank() && existing != null && existing.durationMillis > 0L &&
                existing.displayName == name && (size == 0L || existing.sizeBytes == size) &&
                providerRecordingIdentityMatches(existing.fileIdentity, identity)
            ) {
                existing
            } else {
                val scan = try {
                    scanProviderRecording(
                        context = context,
                        storageType = RecordingStorageType.DOCUMENT,
                        uri = uri,
                        displayName = name,
                        beforeIdentity = identity,
                    )
                } catch (error: Exception) {
                    throw IOException("Unable to validate discovered recording $uri", error)
                }
                if (scan.strictDurationMillis <= 0L) return@mapNotNull null
                val media = scan.media
                RecordingEntity(
                    id = uri.toString(),
                    displayName = name,
                    mimeType = file.mimeType ?: guessMimeType(name),
                    startedAtMillis = resolveRecordingStartTimeMillis(name, modifiedMillis),
                    durationMillis = scan.strictDurationMillis,
                    sizeBytes = parseDocumentNativeIdentity(identity)?.sizeBytes ?: size,
                    codecSummary = media.codecSummary,
                    storageType = RecordingStorageType.DOCUMENT,
                    directoryId = treeUri.toString(),
                    fileIdentity = identity,
                )
            }
        }
        .toList()
}

internal fun mediaStoreListedPendingState(
    pendingKnown: Boolean,
    pending: Boolean,
): Boolean? = pending.takeIf { pendingKnown }

internal fun mediaStoreCatalogObservationIsPublished(
    pendingKnown: Boolean,
    pending: Boolean,
): Boolean = mediaStoreListedPendingState(pendingKnown, pending) == false

internal fun canReuseKnownMediaStoreRecording(
    existing: RecordingEntity?,
    displayName: String,
    sizeBytes: Long,
    identity: String,
): Boolean = identity.isNotBlank() &&
    existing != null &&
    existing.durationMillis > 0L &&
    existing.displayName == displayName &&
    (sizeBytes == 0L || existing.sizeBytes == sizeBytes) &&
    providerRecordingIdentityMatches(existing.fileIdentity, identity)

private fun listMediaStoreRecordings(
    context: Context,
    knownRecordings: Map<String, RecordingEntity>,
    suppressedIds: Set<String>,
): List<RecordingEntity> {
    if (!usesMediaStoreDefaultStorage()) return emptyList()
    val resolver = context.contentResolver
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val useGeneration = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val projection = buildList {
        add(MediaStore.MediaColumns._ID)
        add(MediaStore.MediaColumns.DISPLAY_NAME)
        add(MediaStore.MediaColumns.MIME_TYPE)
        add(MediaStore.MediaColumns.SIZE)
        add(MediaStore.MediaColumns.DATE_MODIFIED)
        if (useGeneration) add(MediaStore.MediaColumns.GENERATION_MODIFIED)
        add(MediaStore.MediaColumns.IS_PENDING)
    }.toTypedArray()
    val cursor = resolver.query(
            collection,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(MEDIA_STORE_RELATIVE_PATH),
            "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
        ) ?: throw IOException("MediaStore recording query returned no cursor")
    return cursor.use { cursor ->
            val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val modifiedIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            val generationIndex = if (useGeneration) {
                cursor.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
            } else -1
            val pendingIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)
            buildList {
                while (cursor.moveToNext()) {
                    val storedName = cursor.getString(nameIndex) ?: continue
                    val uri = ContentUris.withAppendedId(collection, cursor.getLong(idIndex))
                    if (uri.toString() in suppressedIds) continue
                    val collectionSize = cursor.optionalLong(sizeIndex)
                    val reportedSize = collectionSize ?: -1L
                    var size = reportedSize.coerceAtLeast(0L)
                    val pending = mediaStoreListedPendingState(
                        pendingKnown = !cursor.isNull(pendingIndex),
                        pending = if (cursor.isNull(pendingIndex)) false else cursor.getInt(pendingIndex) != 0,
                    ) ?: continue
                    val modifiedSeconds = cursor.optionalLong(modifiedIndex)?.coerceAtLeast(0L) ?: 0L
                    val modifiedMillis = if (modifiedSeconds > Long.MAX_VALUE / 1000L) Long.MAX_VALUE
                    else modifiedSeconds * 1000L
                    val generation = cursor.optionalLong(generationIndex) ?: 0L
                    val mimeType = cursor.getString(mimeIndex) ?: guessMimeType(storedName)

                    var name = storedName
                    var media: RecordingMediaMetadata? = null
                    var durationMillis = 0L
                    var recoveredPublishedIdentity: String? = null

                    if (pending) {
                        val recovery = resolveStagingOutputRecovery(storedName) {
                            verifiedExportStagingRecovery(
                                context,
                                RecordingStorageType.MEDIASTORE,
                                uri.toString(),
                            )
                        }
                        if (recovery != null) {
                            val metadata = recovery.metadata
                            val trackedFingerprint = recovery.fingerprint
                            if (!shouldRecoverStagingOutput(metadata, verifiedTrackedExport = trackedFingerprint != null)) {
                                continue
                            }
                            val observation = runCatching {
                                if (metadata.finalDisplayName.endsWith(".flac", ignoreCase = true)) {
                                    // Only persisted byte/object proof permits recovery of a tracked FLAC.
                                    if (trackedFingerprint == null) null else {
                                        context.contentResolver.openInputStream(uri)?.use { input ->
                                            RecoverableStagingWav(readFlacInfo(input).durationMillis, trackedFingerprint.digest)
                                        }
                                    }
                                } else context.contentResolver.openInputStream(uri)?.use(::readRecoverableStagingWav)
                            }.onFailure { Log.w(TAG, "Unable to inspect pending staged recording $uri", it) }
                                .getOrNull() ?: continue
                            if (reportedSize < 0L) size = observation.digest.byteCount
                            if (!canRecoverPendingMedia(size, observation.durationMillis)) continue
                            val stagedTarget = RecordingOutputTarget(
                                id = uri.toString(),
                                displayName = metadata.finalDisplayName,
                                mimeType = mimeType,
                                storageType = RecordingStorageType.MEDIASTORE,
                                directoryId = MEDIA_STORE_DIRECTORY_ID,
                                startedAtMillis = resolveRecordingStartTimeMillis(metadata.finalDisplayName, modifiedMillis),
                                uri = uri,
                                staging = true,
                            )
                            val publishFingerprint = trackedFingerprint ?: readStableOutputFingerprint(
                                context,
                                RecordingStorageType.MEDIASTORE,
                                uri.toString(),
                            ) ?: continue
                            if (!copyDigestMatches(observation.digest, publishFingerprint.digest)) continue
                            val finalized = runCatching {
                                finalizeOutputTarget(context, stagedTarget, publishFingerprint)
                            }.onFailure { Log.w(TAG, "Unable to publish recovered pending recording $uri", it) }
                                .getOrNull() ?: continue
                            retireListedStagingMarkers(context, stagedTarget.id, publishFingerprint, recovery.legacyMarkers)
                            name = finalized.displayName
                            val publishedScan = runCatching {
                                scanProviderRecording(
                                    context = context,
                                    storageType = RecordingStorageType.MEDIASTORE,
                                    uri = uri,
                                    displayName = name,
                                    beforeIdentity = finalized.publishedIdentity,
                                )
                            }.onFailure {
                                Log.w(TAG, "Unable to inspect published recovered recording $uri", it)
                            }.getOrNull() ?: continue
                            if (publishedScan.strictDurationMillis <= 0L) continue
                            recoveredPublishedIdentity = recoveredProviderCatalogIdentity(
                                publishedIdentity = finalized.publishedIdentity,
                                scannedIdentity = publishedScan.afterReadIdentity,
                            ) ?: continue
                            durationMillis = publishedScan.strictDurationMillis
                            media = publishedScan.media
                        } else {
                            // Older rows predate operation-kind/session staging, so they may
                            // represent either an export or a copy/move. That ambiguity is not
                            // enough authority to publish them as finished user recordings.
                            continue
                        }
                    } else {
                        if (!isSupportedRecordingName(name)) continue
                    }

                    val id = uri.toString()
                    val identity = if (pending) {
                        recoveredPublishedIdentity ?: continue
                    } else if (collectionSize == null && generation > 0L) {
                        val measured = try {
                            stableMediaStoreDescriptorSize(context, uri,
                                arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.GENERATION_MODIFIED,
                                    MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
                                    MediaStore.MediaColumns.IS_PENDING),
                                generation, MEDIA_STORE_RELATIVE_PATH, name, null)
                        } catch (error: Exception) {
                            throw IOException("Unable to validate discovered MediaStore recording $uri", error)
                        }
                        if (measured == null) "" else {
                            size = measured
                            providerRecordingIdentity(RecordingStorageType.MEDIASTORE, id, measured, generation)
                                .withMediaStoreRevisionProvenance(useGeneration, generation)
                        }
                    } else {
                        listedProviderRecordingIdentity(
                            storageType = RecordingStorageType.MEDIASTORE,
                            id = id,
                            sizeKnown = reportedSize >= 0L,
                            sizeBytes = size,
                            revisionToken = generation.takeIf { it > 0L } ?: modifiedMillis,
                        ).withMediaStoreRevisionProvenance(useGeneration, generation)
                    }
                    val existing = knownRecordings[id]
                    if (!pending && canReuseKnownMediaStoreRecording(existing, name, size, identity)) {
                        add(requireNotNull(existing))
                        continue
                    }
                    if (!pending) {
                        // MediaStore duration/name metadata does not prove that the underlying
                        // bytes are a complete recording. Match FILE/SAF reconciliation: only a
                        // new or changed row pays this read, while identity-stable rows above stay
                        // on the no-I/O fast path. Transport/read uncertainty aborts this scan
                        // scope so existing catalog state is preserved rather than treated empty.
                        val scan = try {
                            scanProviderRecording(
                                context = context,
                                storageType = RecordingStorageType.MEDIASTORE,
                                uri = uri,
                                displayName = name,
                                beforeIdentity = identity,
                            )
                        } catch (error: Exception) {
                            throw IOException("Unable to validate discovered MediaStore recording $uri", error)
                        }
                        if (scan.strictDurationMillis <= 0L) continue
                        durationMillis = scan.strictDurationMillis
                        media = scan.media
                    }
                    add(
                        RecordingEntity(
                            id = id,
                            displayName = name,
                            mimeType = mimeType,
                            startedAtMillis = resolveRecordingStartTimeMillis(name, modifiedMillis),
                            durationMillis = durationMillis.takeIf { it > 0L }
                                ?: media?.durationMillis?.coerceAtLeast(0L)
                                ?: 0L,
                            sizeBytes = size,
                            codecSummary = media?.codecSummary ?: resolveRecordingCodecInfo(
                                extension = name.substringAfterLast('.', ""),
                                bitrate = null,
                                sampleRate = null,
                            ),
                            storageType = RecordingStorageType.MEDIASTORE,
                            directoryId = MEDIA_STORE_DIRECTORY_ID,
                            fileIdentity = identity,
                        ),
                    )
                }
            }
        }
}


internal fun queryUriAssetState(
    context: Context,
    uri: Uri,
    projection: Array<String>,
    logId: String,
): RecordingAssetState = try {
    context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
        requireCompleteDocumentListing(
            cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
            cursor.extras.getString(DocumentsContract.EXTRA_ERROR),
        )
        val present = cursor.moveToFirst()
        requireCompleteDocumentListing(
            cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false),
            cursor.extras.getString(DocumentsContract.EXTRA_ERROR),
        )
        if (present) RecordingAssetState.PRESENT else RecordingAssetState.MISSING
    } ?: RecordingAssetState.UNAVAILABLE
} catch (error: Exception) {
    Log.w(TAG, "Unable to inspect recording $logId", error)
    RecordingAssetState.UNAVAILABLE
}

private fun queryContentSize(context: Context, uri: Uri): Long = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(MediaStore.MediaColumns.SIZE),
        null,
        null,
        null,
    )?.use { cursor ->
        if (!cursor.moveToFirst()) 0L else cursor.optionalLong(cursor.getColumnIndex(MediaStore.MediaColumns.SIZE))?.coerceAtLeast(0L) ?: 0L
    } ?: 0L
}.onFailure { Log.w(TAG, "Unable to query content size for $uri", it) }.getOrDefault(0L)


internal fun mediaStoreNameQueryOccupied(cursorAvailable: Boolean, hasMatchingRow: Boolean): Boolean {
    if (!cursorAvailable) throw IOException("MediaStore name query returned no cursor")
    return hasMatchingRow
}

private fun mediaStoreNameExists(context: Context, displayName: String): Boolean {
    if (!usesMediaStoreDefaultStorage()) return false
    val cursor = context.contentResolver.query(
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
        arrayOf(MEDIA_STORE_RELATIVE_PATH, displayName),
        null,
    )
    return mediaStoreNameQueryOccupied(
        cursorAvailable = cursor != null,
        hasMatchingRow = cursor?.use { it.moveToFirst() } ?: false,
    )
}

private fun queryContentDisplayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(
        uri,
        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
}.getOrNull()


internal fun isStagingOutputName(name: String): Boolean = name.startsWith(STAGING_OUTPUT_PREFIX)

internal fun isSupportedRecordingName(name: String): Boolean {
    if (isStagingOutputName(name)) return false
    val start = name.lastIndexOf('.') + 1
    if (start == 0) return "" in SUPPORTED_RECORDING_EXTENSIONS
    for (index in start until name.length) {
        if (name[index] > '\u007f') {
            // Retain the exact Unicode lowercase behavior, including multi-character mappings.
            return name.substringAfterLast('.', "").lowercase() in SUPPORTED_RECORDING_EXTENSIONS
        }
    }
    val length = name.length - start
    for (index in SUPPORTED_RECORDING_EXTENSIONS.indices) {
        val extension = SUPPORTED_RECORDING_EXTENSIONS[index]
        if (extension.length != length) continue
        var matches = true
        for (offset in extension.indices) {
            val char = name[start + offset]
            val lower = if (char in 'A'..'Z') char + ('a' - 'A') else char
            if (lower != extension[offset]) {
                matches = false
                break
            }
        }
        if (matches) return true
    }
    return false
}

internal fun isDirectChildBasename(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' } &&
        name.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == name

internal fun isDirectChildRecordingName(name: String): Boolean =
    isDirectChildBasename(name) && isSupportedRecordingName(name)

private fun isReservedFileRecordingArtifactName(name: String): Boolean =
    name.startsWith(STAGING_OUTPUT_PREFIX, ignoreCase = true) ||
        name.startsWith(DELETION_CLAIM_PREFIX, ignoreCase = true)

// A user-visible final name may start with a dot. Only app artifact namespaces are
// excluded here; the scanner still requires current suppression, structure and identity proof.
internal fun isDiscoverableFileRecordingName(name: String): Boolean =
    isDirectChildRecordingName(name) && !isReservedFileRecordingArtifactName(name)

internal fun normalizeFileRecordingDisplayName(name: String): String {
    val sanitized = sanitizeBaseName(name)
    return if (isReservedFileRecordingArtifactName(sanitized)) "$FALLBACK_DISPLAY_NAME $sanitized" else sanitized
}

internal fun decodeRecordingBasename(encodedName: String): String? = runCatching {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Base64.getUrlDecoder().decode(encodedName))).toString()
        .takeIf(::isDirectChildRecordingName)
}.getOrNull()

private fun stagingFinalNameDigest(name: String): String =
    MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).toHexString()

internal fun stagingOutputName(
    finalDisplayName: String,
    token: String,
    sessionId: String = OUTPUT_STAGING_SESSION_ID,
    kind: StagingOutputKind = StagingOutputKind.COPY,
): String {
    if (!isDirectChildRecordingName(finalDisplayName)) throw IOException("Output staging requires a recording basename")
    val extension = finalDisplayName.substringAfterLast('.', "tmp").lowercase().ifBlank { "tmp" }
    val encodedName = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(finalDisplayName.toByteArray(Charsets.UTF_8))
    fun buildName(nameField: String) = buildString {
        append(STAGING_OUTPUT_PREFIX)
        append(kind.storageCode.toInt())
        append(STAGING_SESSION_SEPARATOR)
        append(sessionId)
        append(STAGING_SESSION_SEPARATOR)
        append(token)
        append(STAGING_SESSION_SEPARATOR)
        append(nameField)
        append('.')
        append(extension)
    }
    val inlineName = buildName(encodedName)
    if (inlineName.toByteArray(Charsets.UTF_8).size <= MAX_RECORDING_COMPONENT_UTF8_BYTES) return inlineName
    // The verified-export journal already owns durable recovery authority. Long names use
    // that same record for their full display name rather than expanding the path component.
    val compactName = buildName(STAGING_NAME_DIGEST_PREFIX + stagingFinalNameDigest(finalDisplayName))
    if (compactName.toByteArray(Charsets.UTF_8).size > MAX_RECORDING_COMPONENT_UTF8_BYTES) {
        throw IOException("Output staging identity exceeds the filename component budget")
    }
    return compactName
}

private data class StagingOutputNameParts(
    val kind: StagingOutputKind,
    val sessionId: String,
    val nameField: String,
) {
    fun metadata(verifiedFinalDisplayName: String?): StagingOutputMetadata? {
        val finalName = if (nameField.startsWith(STAGING_NAME_DIGEST_PREFIX)) {
            val candidate = verifiedFinalDisplayName?.takeIf(::isDirectChildRecordingName) ?: return null
            if (nameField != STAGING_NAME_DIGEST_PREFIX + stagingFinalNameDigest(candidate)) return null
            candidate
        } else decodeRecordingBasename(nameField) ?: return null
        return StagingOutputMetadata(kind, sessionId, finalName)
    }
}

private fun parseStagingOutputNameParts(name: String): StagingOutputNameParts? = runCatching {
    if (!isStagingOutputName(name)) return@runCatching null
    val stem = name.substringBeforeLast('.', name).removePrefix(STAGING_OUTPUT_PREFIX)
    val parts = stem.split(STAGING_SESSION_SEPARATOR, limit = 4)
    if (parts.size != 4) return@runCatching null
    val kind = StagingOutputKind.fromWireValue(parts[0]) ?: return@runCatching null
    val sessionId = parts[1].takeIf { it.isNotBlank() } ?: return@runCatching null
    if (parts[2].isBlank()) return@runCatching null
    StagingOutputNameParts(kind, sessionId, parts[3])
}.getOrNull()

internal fun isDurableSaveCopyStagingName(name: String, finalName: String): Boolean {
    val metadata = parseStagingOutputNameParts(name)?.metadata(finalName) ?: return false
    return metadata.kind == StagingOutputKind.COPY && metadata.finalDisplayName == finalName
}

internal data class StagingOutputRecovery(
    val metadata: StagingOutputMetadata,
    val fingerprint: StableOutputFingerprint?,
    val legacyMarkers: Set<String> = emptySet(),
)

internal fun resolveStagingOutputRecovery(
    name: String,
    readVerifiedRecovery: () -> VerifiedExportStagingRecovery?,
): StagingOutputRecovery? {
    val parts = parseStagingOutputNameParts(name) ?: return null
    val inlineMetadata = parts.metadata(null)
    if (inlineMetadata == null && !parts.nameField.startsWith(STAGING_NAME_DIGEST_PREFIX)) return null
    val verified = if (parts.kind == StagingOutputKind.EXPORT_TRACKED) readVerifiedRecovery() else null
    val metadata = inlineMetadata ?: parts.metadata(verified?.finalDisplayName) ?: return null
    val legacyMarkers = verified?.legacyMarkers.orEmpty()
    if (legacyMarkers.isNotEmpty() && verified?.finalDisplayName != null &&
        metadata.finalDisplayName != verified.finalDisplayName
    ) return null
    return StagingOutputRecovery(metadata, verified?.fingerprint, legacyMarkers)
}

internal fun shouldRecoverStagingOutput(
    metadata: StagingOutputMetadata?,
    currentSessionId: String = OUTPUT_STAGING_SESSION_ID,
    verifiedTrackedExport: Boolean = false,
): Boolean {
    val resolved = metadata ?: return false
    if (resolved.sessionId == currentSessionId) return false
    return when (resolved.kind) {
        StagingOutputKind.EXPORT -> true // Legacy staging predates durable verification markers.
        StagingOutputKind.EXPORT_TRACKED -> verifiedTrackedExport
        StagingOutputKind.COPY -> false
    }
}

internal fun canRecoverPendingMedia(sizeBytes: Long, durationMillis: Long): Boolean =
    sizeBytes > 0L && durationMillis > 0L

internal fun forceRecordingDirectoryDurable(directory: File) {
    val beforeIdentity = resolveDirectoryIdentity(directory).takeIf { it.isNotBlank() }
        ?: throw IOException("Recording directory is not a trustworthy directory: ${directory.absolutePath}")
    if (beforeIdentity.startsWith("dirstat:")) {
        val descriptor = Os.open(
            directory.path,
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,
            0,
        )
        withOwnedResource(descriptor, release = { Os.close(it) }) { opened ->
            val stat = Os.fstat(opened)
            if (!OsConstants.S_ISDIR(stat.st_mode) || beforeIdentity != "dirstat:${stat.st_dev}:${stat.st_ino}") {
                throw IOException("Recording directory changed before durability barrier")
            }
            Os.fsync(opened)
            if (!fileIdentityMatches(beforeIdentity, resolveDirectoryIdentity(directory))) {
                throw IOException("Recording directory replaced during durability barrier")
            }
        }
    } else {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            channel.force(true)
        }
    }
    val afterIdentity = resolveDirectoryIdentity(directory)
    if (!fileIdentityMatches(beforeIdentity, afterIdentity)) {
        throw IOException("Recording directory changed across durability barrier: ${directory.absolutePath}")
    }
}

/** Publishes the destination and its immediate parent beneath an existing storage anchor. */
internal fun ensureRecordingDirectoryDurable(
    directory: File,
    forceDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
) {
    val parent = directory.parentFile
        ?: throw IOException("Recording directory has no parent: ${directory.path}")
    val anchor = parent.parentFile
        ?: throw IOException("Recording directory parent has no storage anchor: ${parent.path}")
    val anchorIdentity = resolveDirectoryIdentity(anchor).takeIf { it.isNotBlank() }
        ?: throw IOException("Recording storage anchor is unavailable: ${anchor.path}")

    fun requireCurrent(path: File, identity: String) {
        if (!fileIdentityMatches(identity, resolveDirectoryIdentity(path))) {
            throw IOException("Recording directory changed during preparation: ${path.path}")
        }
    }
    fun createAndBind(path: File): String {
        when (storageDirectoryState(path)) {
            StoragePathState.PRESENT -> Unit
            StoragePathState.UNAVAILABLE -> throw IOException("Recording directory is unavailable: ${path.path}")
            StoragePathState.MISSING -> try {
                // Never mkdirs here: only this immediate parent and destination are owned.
                Files.createDirectory(path.toPath())
            } catch (_: FileAlreadyExistsException) {
                // A concurrent creator is acceptable only if the final entry is a directory.
            }
        }
        return resolveDirectoryIdentity(path).takeIf { it.isNotBlank() }
            ?: throw IOException("Recording directory identity is unavailable: ${path.path}")
    }

    val parentIdentity = createAndBind(parent)
    // PRESENT is not a successful prior barrier. A previous call/process may have created
    // either entry and failed its parent fsync. Re-prove both links before writing audio or
    // returning database-reset authority, including when every directory already exists.
    forceDirectory(anchor)
    requireCurrent(anchor, anchorIdentity)
    requireCurrent(parent, parentIdentity)
    val directoryIdentity = createAndBind(directory)
    forceDirectory(parent)
    requireCurrent(anchor, anchorIdentity)
    requireCurrent(parent, parentIdentity)
    requireCurrent(directory, directoryIdentity)
}

internal fun confirmFileDirectoryStateDurable(file: File): Boolean = runCatching {
    val parent = file.parentFile ?: return@runCatching false
    forceRecordingDirectoryDurable(parent)
    true
}.onFailure { Log.w(TAG, "Unable to persist recording directory state for $file", it) }
    .getOrDefault(false)

internal fun confirmMissingFileRecordingDurable(file: File): Boolean =
    storagePathState(file) == StoragePathState.MISSING && confirmFileDirectoryStateDurable(file)

private fun createLocalOutputTarget(
    context: Context,
    requestedDisplayName: String,
    mimeType: String,
    startedAtMillis: Long,
    storageDir: File = getSavedRecordingsDirectory(context),
    stagingKind: StagingOutputKind = StagingOutputKind.COPY,
    beforeCreate: (String) -> Unit = {},
): RecordingOutputTarget {
    ensureRecordingDirectoryDurable(storageDir)

    // Document-provider display names are metadata, not trusted filesystem paths.
    // A name such as "../recording.wav" must never escape app-local storage when
    // recordings are moved from SAF back into the app directory.
    val safeDisplayName = normalizeFileRecordingDisplayName(requestedDisplayName)
    // UUID staging does not reserve the final name. Resolve collisions only when
    // publication can claim that name, after the complete output is verified.
    val created = createLocalStagingFile(
        storageDir = storageDir,
        finalDisplayName = safeDisplayName,
        stagingKind = stagingKind,
        beforeCreate = beforeCreate,
    )
    val file = created.file
    val stagingIdentity = created.identity
    return RecordingOutputTarget(
        id = file.absolutePath,
        displayName = safeDisplayName,
        mimeType = mimeType,
        storageType = RecordingStorageType.FILE,
        directoryId = storageDir.absolutePath,
        startedAtMillis = startedAtMillis,
        file = file,
        staging = true,
        stagingDisplayName = file.name,
        stagingIdentity = stagingIdentity,
    )
}

internal data class CreatedLocalStagingFile(
    val file: File,
    val identity: String,
)

internal interface LocalStagingCreationHandle {
    fun descriptorIdentity(): String
    fun close()
}

internal interface LocalStagingCreationIo {
    fun openExclusive(file: File): LocalStagingCreationHandle?
    fun forceDirectory(directory: File)
    fun resolveIdentity(file: File): String
}

private object DefaultLocalStagingCreationIo : LocalStagingCreationIo {
    override fun openExclusive(file: File): LocalStagingCreationHandle? {
        val descriptor = try {
            Os.open(
                file.absolutePath,
                OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_RDWR or OsConstants.O_NOFOLLOW,
                0x1B6,
            )
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.EEXIST) return null
            throw IOException("Unable to create output staging entry", error)
        }
        return object : LocalStagingCreationHandle {
            override fun descriptorIdentity(): String = resolveFileDescriptorIdentity(descriptor)
            override fun close() {
                try {
                    Os.close(descriptor)
                } catch (error: ErrnoException) {
                    throw IOException("Unable to close output staging creation descriptor", error)
                }
            }
        }
    }

    override fun forceDirectory(directory: File) = forceRecordingDirectoryDurable(directory)
    override fun resolveIdentity(file: File): String = resolveFileIdentity(file)
}

internal fun createLocalStagingFile(
    storageDir: File,
    finalDisplayName: String,
    stagingKind: StagingOutputKind,
    token: () -> String = { UUID.randomUUID().toString() },
    io: LocalStagingCreationIo = DefaultLocalStagingCreationIo,
    beforeCreate: (String) -> Unit = {},
): CreatedLocalStagingFile {
    while (true) {
        val file = File(storageDir, stagingOutputName(finalDisplayName, token(), kind = stagingKind))
        beforeCreate(file.name)
        val handle = io.openExclusive(file) ?: continue
        var failure: Throwable? = null
        var created: CreatedLocalStagingFile? = null
        try {
            val descriptorIdentity = handle.descriptorIdentity().takeIf { it.isNotBlank() }
                ?: throw IOException("Unable to bind new output staging descriptor to a stable identity")
            val beforeIdentity = io.resolveIdentity(file).takeIf { it.isNotBlank() }
                ?: throw IOException("Unable to bind new output staging path to a stable identity")
            if (!fileDescriptorIdentityMatches(beforeIdentity, descriptorIdentity)) {
                throw IOException("Output staging path changed during creation")
            }
            io.forceDirectory(storageDir)
            val afterIdentity = io.resolveIdentity(file).takeIf { it.isNotBlank() }
                ?: throw IOException("Output staging path became unavailable during creation")
            if (!fileDescriptorIdentityMatches(afterIdentity, descriptorIdentity)) {
                throw IOException("Output staging path changed across creation durability barrier")
            }
            created = CreatedLocalStagingFile(file, afterIdentity)
        } catch (error: Throwable) {
            failure = if (error is IOException) error
            else IOException("Unable to persist output staging entry", error)
        }
        failure = closePreservingPrimaryFailure(failure) { handle.close() }
        failure?.let { error ->
            throw if (error is IOException) error else IOException("Unable to close output staging creation", error)
        }
        return requireNotNull(created)
    }
}

private fun renameFileRecording(
    context: Context,
    recording: RecordingEntity,
    displayName: String,
): RecordingEntity? = FileCopyPublications.withSource(File(recording.id)) {
    renameFileRecordingOwned(context, recording, displayName)
}

private fun renameFileRecordingOwned(
    context: Context,
    recording: RecordingEntity,
    displayName: String,
): RecordingEntity? {
    val source = File(recording.id)
    val parent = source.parentFile ?: return null
    if (displayName == source.name) return recording

    val (name, extension) = fileRecordingDisplayNameParts(displayName)
    val beforeDigest = sha256StableRecording(context, recording) ?: return null
    val expected = StableOutputFingerprint(beforeDigest, recording.fileIdentity, null)
    fun copiedRecording(copy: FileCopyPublication): RecordingEntity = rebindRecordingWaveformCache(
        recording, recording.copy(id = copy.targetId, displayName = File(copy.targetId).name,
            fileIdentity = copy.targetIdentity),
    )
    recoverCopiedFileRecord(context, source, displayName, expected)?.let { return copiedRecording(it) }
    var suffix = 1
    while (suffix > 0) {
        val uniqueName = if (suffix == 1) displayName else generatedRecordingDisplayName(name, " ($suffix)", extension)
        val target = File(parent, uniqueName)
        try {
            try {
                attemptRecordingRenameMove { NoReplaceFileMove.moveFileWithoutOverwrite(source, target) }
            } catch (_: NoReplaceMoveUnsupported) {
                return copiedRecording(copyFileForPublication(ContextFileCopyPublicationStore(context),
                    DefaultFileCopyPublicationIo, source, target, displayName, expected, FileCopyPurpose.RENAME))
            }
            val renamedIdentity = resolveFileIdentity(target)
            val sameObject = sameFileObjectAcrossRename(recording.fileIdentity, renamedIdentity)
            if (!sameObject) {
                val protected = preserveUnexpectedRenameTarget(
                    source = source,
                    moved = target,
                    originalDisplayName = recording.displayName,
                    onUnexpectedMovedFile = { unexpected, digest ->
                        suppressFileOutputWithoutDeletion(
                            context = context,
                            id = unexpected.absolutePath,
                            digest = digest,
                        )
                    },
                )
                if (!protected) {
                    Log.e(TAG, "Unexpected rename target could not be durably suppressed or restored: $target")
                    RecordingIncidentStore.recordUnexpectedErrorInBackground(
                        context,
                        "Unprotected recording rename target",
                        IllegalStateException("Unable to durably protect unexpected rename target ${target.name}"),
                    )
                }
                throw IllegalStateException("Recording changed on disk during rename")
            }
            val renamed = recording.copy(
                id = target.absolutePath,
                displayName = uniqueName,
                fileIdentity = renamedIdentity,
            )
            val afterDigest = sha256StableRecording(context, renamed)
            if (!renameContentContinuityIsSafe(sameObject, beforeDigest, afterDigest)) {
                val protected = preserveUnexpectedRenameTarget(
                    source = source,
                    moved = target,
                    originalDisplayName = recording.displayName,
                )
                if (!protected) {
                    Log.e(TAG, "Content-changed rename target could not be durably restored: $target")
                    RecordingIncidentStore.recordUnexpectedErrorInBackground(
                        context,
                        "Recording changed during rename recovery",
                        IllegalStateException("Unable to durably restore content-changed rename target ${target.name}"),
                    )
                }
                throw IllegalStateException("Recording content changed during rename")
            }
            confirmFileRenameDurability(source, target)
            if (parent.absolutePath == getSharedMusicRecordingsDirectory().absolutePath) {
                MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(recording.mimeType), null)
            }
            return rebindRecordingWaveformCache(
                source = recording,
                target = renamed,
            )
        } catch (_: FileAlreadyExistsException) {
            suffix++
        } catch (error: IllegalStateException) {
            throw error
        } catch (uncertain: RecordingRenameStateUncertainException) {
            throw uncertain
        } catch (error: IOException) {
            if (fileRenameMoveFailureIsUncertain(error)) {
                throw RecordingRenameStateUncertainException(
                    "File rename result is uncertain: ${recording.id}",
                    error,
                )
            }
            throw error
        } catch (error: SecurityException) {
            throw error
        }
    }
    return null
}

/** Runs only after the moved file's object identity and complete content were verified. */
internal fun confirmFileRenameDurability(
    source: File,
    target: File,
    syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
    rollbackMove: (File, File) -> Unit = NoReplaceFileMove::moveFileWithoutOverwrite,
) {
    val parent = source.parentFile ?: throw IOException("Recording source has no parent")
    try {
        syncDirectory(parent)
    } catch (durabilityError: Exception) {
        try {
            rollbackMove(target, source)
            syncDirectory(parent)
        } catch (rollbackError: Exception) {
            if (rollbackError !== durabilityError) durabilityError.addSuppressed(rollbackError)
        }
        // Even a durably restored basename has a new ctime revision after the two moves.
        // The caller must reconcile the restored or surviving target before reusing either
        // catalog identity. A plain rejection would leave the visible row and editor stale.
        throw RecordingRenameStateUncertainException(
            "File rename requires reconciliation after a durability failure: ${source.path}",
            durabilityError,
        )
    }
}

internal fun preserveUnexpectedRenameTarget(
    source: File,
    moved: File,
    originalDisplayName: String,
    onUnexpectedMovedFile: ((File, CopyDigest) -> Boolean)? = null,
    moveFile: (File, File) -> Unit = NoReplaceFileMove::moveFileWithoutOverwrite,
): Boolean {
    val suppressed = if (onUnexpectedMovedFile == null) false else {
        val suppressionDigest = readStableFileOutputFingerprint(moved)?.digest ?: runCatching {
            FileInputStream(moved).use(::sha256)
        }.getOrNull()
        suppressionDigest != null &&
            runCatching { onUnexpectedMovedFile(moved, suppressionDigest) }.getOrDefault(false)
    }

    try {
        moveFile(moved, source)
        val restoredDurably = source.parentFile?.takeIf { it.isDirectory }?.let { parent ->
            runCatching {
                forceRecordingDirectoryDurable(parent)
                true
            }.getOrDefault(false)
        } == true
        return suppressed || restoredDurably
    } catch (_: FileAlreadyExistsException) {
        // A new file owns the original path. Preserve the object we accidentally moved
        // under a separate visible recovery name rather than overwrite either object.
    } catch (_: IOException) {
        // Fall through to recovery-name publication.
    } catch (_: SecurityException) {
        // Fall through to recovery-name publication.
    }

    val parent = moved.parentFile ?: return suppressed
    val extension = originalDisplayName.substringAfterLast('.', "").takeIf { it.isNotBlank() }
    val suffix = extension?.let { ".$it" }.orEmpty()
    val base = "recovered-rename-race-${System.currentTimeMillis()}"
    for (index in 0 until 10_000) {
        val name = if (index == 0) "$base$suffix" else "$base-$index$suffix"
        val recovery = File(parent, name)
        try {
            moveFile(moved, recovery)
            val recoveryDurable = runCatching {
                forceRecordingDirectoryDurable(parent)
                true
            }.getOrDefault(false)
            return suppressed || recoveryDurable
        } catch (_: FileAlreadyExistsException) {
            continue
        } catch (_: Exception) {
            return suppressed
        }
    }
    return suppressed
}

internal class RecordingRenameStateUncertainException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

// A provider has already accepted the rename. Read/close failures cannot prove a no-op.
internal inline fun <T> verifyProviderRenamePostcondition(
    recordingId: String,
    verify: () -> T,
): T = try {
    verify()
} catch (uncertain: RecordingRenameStateUncertainException) {
    throw uncertain
} catch (error: Exception) {
    throw RecordingRenameStateUncertainException(
        "Unable to verify provider rename result: $recordingId",
        error,
    )
}

// Every rejected returned document candidate has one terminal suppression attempt.
// The source URI is never hidden, and suppression carries no deletion authority.
internal inline fun <T> verifyDocumentRenamePostcondition(
    recordingId: String,
    sourceUriUnchanged: Boolean,
    suppressReturned: () -> Boolean,
    verify: () -> T,
): T = try {
    verifyProviderRenamePostcondition(recordingId, verify)
} catch (uncertain: RecordingRenameStateUncertainException) {
    if (rejectedDocumentRenameShouldSuppressReturnedUri(sourceUriUnchanged)) {
        try {
            if (!suppressReturned()) {
                uncertain.addSuppressed(IOException("Unable to persist rejected document rename suppression"))
            }
        } catch (suppressionFailure: Exception) {
            if (suppressionFailure !== uncertain) uncertain.addSuppressed(suppressionFailure)
        }
    }
    throw uncertain
}

internal fun providerRenameStateIsUncertain(
    mutationAccepted: Boolean,
    contentContinuityVerified: Boolean,
    displayNameVerified: Boolean = true,
): Boolean = mutationAccepted && (!contentContinuityVerified || !displayNameVerified)

internal fun fileRenameMoveFailureIsUncertain(error: Throwable): Boolean =
    error is IOException && error !is FileAlreadyExistsException && error !is RecordingRenameDefiniteFailure

internal data class MediaStoreRenameObservation(
    val displayName: String,
    val fingerprint: StableOutputFingerprint,
)

internal fun mediaStoreRenameObservationMatchesExpected(
    expectedDisplayName: String,
    beforeIdentity: String,
    beforeDigest: CopyDigest,
    observation: MediaStoreRenameObservation?,
): Boolean {
    val current = observation ?: return false
    if (current.displayName != expectedDisplayName) return false
    return sameProviderObjectAcrossMutation(
        beforeIdentity,
        current.fingerprint.providerIdentity.orEmpty(),
    ) && copyDigestMatches(beforeDigest, current.fingerprint.digest)
}

internal fun readStableMediaStoreRenameObservation(
    context: Context,
    uri: Uri,
    allowNativeRevisionDrift: Boolean = false,
): MediaStoreRenameObservation? {
    val beforeName = queryContentDisplayName(context, uri)?.takeIf { it.isNotBlank() } ?: return null
    val fingerprint = readStableOutputFingerprint(
        context,
        RecordingStorageType.MEDIASTORE,
        uri.toString(),
        allowNativeRevisionDrift = allowNativeRevisionDrift,
    ) ?: return null
    val afterName = queryContentDisplayName(context, uri)?.takeIf { it.isNotBlank() } ?: return null
    if (beforeName != afterName) return null
    return MediaStoreRenameObservation(afterName, fingerprint)
}

private fun renameMediaStoreRecording(
    context: Context,
    recording: RecordingEntity,
    displayName: String,
    allowWriteConsent: Boolean,
    consent: RecordingRenameConsentRequired?,
): RecordingEntity? {
    val uri = recording.id.toUri()
    return try {
        val admittedDisplayName = consent?.displayName
        val uniqueName = findAvailableDisplayName(admittedDisplayName ?: displayName) { candidate ->
            candidate != recording.displayName && mediaStoreNameExists(context, candidate)
        }
        if (admittedDisplayName != null && uniqueName != admittedDisplayName) {
            throw IOException("Rename destination changed while requesting permission")
        }
        if (uniqueName == recording.displayName) return recording
        val before = readStableMediaStoreRenameObservation(context, uri)
            ?: throw IOException("Unable to verify recording before rename")
        if (before.displayName != recording.displayName || !providerRecordingIdentityMatches(
                recording.fileIdentity, before.fingerprint.providerIdentity.orEmpty())) {
            throw IOException("Recording changed before rename")
        }
        if (consent != null && !renameConsentObservationMatches(consent.before, before)) {
            throw IOException("Recording changed before approved rename")
        }
        val beforeDigest = before.fingerprint.digest
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, uniqueName) }
        var updateFailure: Throwable? = null
        val updated = try {
            context.contentResolver.update(uri, values, null, null)
        } catch (error: Exception) {
            updateFailure = error
            -1
        }
        if (updated <= 0) {
            // A remote provider may commit metadata before binder/transport failure, and a buggy
            // provider may even report zero rows after doing so. Re-observe the exact selected
            // object and accept only a byte-identical same-object result under the requested name.
            val observed = verifyProviderRenamePostcondition(recording.id) {
                readStableMediaStoreRenameObservation(context, uri, allowNativeRevisionDrift = true)
            }
            if (mediaStoreRenameObservationMatchesExpected(
                    expectedDisplayName = uniqueName,
                    beforeIdentity = recording.fileIdentity,
                    beforeDigest = beforeDigest,
                    observation = observed,
                )
            ) {
                val recovered = recording.copy(
                    displayName = uniqueName,
                    fileIdentity = requireNotNull(observed).fingerprint.providerIdentity.orEmpty(),
                )
                return rebindRecordingWaveformCache(recording, recovered)
            }
            if (mediaStoreRenameObservationMatchesExpected(
                    expectedDisplayName = recording.displayName,
                    beforeIdentity = recording.fileIdentity,
                    beforeDigest = beforeDigest,
                    observation = observed,
                )
            ) {
                // A changed revision still needs catalog reconciliation even if the name is unchanged.
                if (!renameConsentObservationMatches(before, observed)) {
                    throw RecordingRenameStateUncertainException(
                        "Recording revision changed during rejected rename: ${recording.id}", updateFailure)
                }
                // Only a proved unchanged target can request permission; uncertain writes never retry.
                if (updateFailure is SecurityException && allowWriteConsent &&
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
                     (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && updateFailure is RecoverableSecurityException))) {
                    val legacySender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        (updateFailure as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
                    } else null
                    throw RecordingRenameConsentRequired(recording, uniqueName, before, updateFailure, legacySender)
                }
                throw RecordingRenameDefiniteFailure("The provider did not rename the recording",
                    updateFailure ?: IOException("MediaStore did not rename the recording"))
            }
            throw RecordingRenameStateUncertainException(
                "MediaStore rename result is uncertain: ${recording.id}",
                updateFailure,
            )
        }

        verifyProviderRenamePostcondition(recording.id) {
            val renamedIdentity = resolveProviderRecordingIdentity(context, RecordingStorageType.MEDIASTORE, uri)
            val renamedDisplayName = queryContentDisplayName(context, uri)?.takeIf { it.isNotBlank() }
            val sameObject = sameProviderObjectAcrossMutation(recording.fileIdentity, renamedIdentity)
            val renamed = recording.copy(
                displayName = renamedDisplayName ?: uniqueName,
                fileIdentity = renamedIdentity,
            )
            val afterDigest = if (sameObject) sha256StableRecording(context, renamed) else null
            val continuityVerified = renameContentContinuityIsSafe(sameObject, beforeDigest, afterDigest)
            if (providerRenameStateIsUncertain(
                    mutationAccepted = true,
                    contentContinuityVerified = continuityVerified,
                    displayNameVerified = renamedDisplayName == uniqueName,
                )
            ) {
                throw RecordingRenameStateUncertainException(
                    "MediaStore rename postcondition is uncertain: ${recording.id}",
                )
            }
            rebindRecordingWaveformCache(recording, renamed)
        }
    } catch (consent: RecordingRenameConsentRequired) {
        throw consent
    } catch (uncertain: RecordingRenameStateUncertainException) {
        Log.w(TAG, uncertain.message.orEmpty(), uncertain)
        throw uncertain
    } catch (error: Exception) {
        Log.w(TAG, "Unable to rename MediaStore recording ${recording.id}", error)
        throw error
    }
}

internal fun renameContentContinuityIsSafe(
    sameObject: Boolean,
    beforeDigest: CopyDigest?,
    afterDigest: CopyDigest?,
): Boolean {
    if (!sameObject) return false
    val before = beforeDigest ?: return false
    val after = afterDigest ?: return false
    return copyDigestMatches(before, after)
}

internal fun documentRenameTransitionIsSafe(
    sourceUriUnchanged: Boolean,
    oldUriStateAfterRename: RecordingAssetState,
    beforeIdentity: String,
    afterIdentity: String,
    beforeDigest: CopyDigest?,
    afterDigest: CopyDigest?,
): Boolean {
    if (afterIdentity.isBlank()) return false
    val before = beforeDigest ?: return false
    val after = afterDigest ?: return false
    if (!copyDigestMatches(before, after)) return false
    if (sourceUriUnchanged) {
        return sameProviderObjectAcrossMutation(beforeIdentity, afterIdentity)
    }
    return oldUriStateAfterRename == RecordingAssetState.MISSING &&
        documentProviderIdentitiesShareTree(beforeIdentity, afterIdentity)
}

internal fun rejectedDocumentRenameShouldSuppressReturnedUri(sourceUriUnchanged: Boolean): Boolean =
    !sourceUriUnchanged

private fun renameDocumentRecording(
    context: Context,
    recording: RecordingEntity,
    displayName: String,
): RecordingEntity? {
    return runCatching {
        val sourceUri = recording.id.toUri()
        val uniqueName = if (displayName == recording.displayName) displayName else findAvailableDocumentDisplayName(
            context = context,
            treeUri = recording.directoryId.toUri(),
            requestedDisplayName = displayName,
            excludedUri = sourceUri,
        )
        // A provider is allowed to return a new URI when rename changes its document ID.
        // Pin the selected bytes before mutation so a URI-changing result can be proven to
        // represent the same recording rather than an unrelated equal-looking document.
        val beforeDigest = if (uniqueName == recording.displayName) null else {
            sha256StableRecording(context, recording) ?: return@runCatching null
        }
        // The provider can change the name without changing the content revision. Check the
        // expected source name and identity together after the read, including during rollback.
        val before = resolveProviderCatalogObservation(context, RecordingStorageType.DOCUMENT, sourceUri,
            recording.fileIdentity)
        if (before == null || before.displayName != recording.displayName ||
            !providerRecordingIdentityMatches(recording.fileIdentity, before.identity)
        ) {
            throw RecordingRenameStateUncertainException("Document recording changed before rename: ${recording.id}")
        }
        if (beforeDigest == null) return@runCatching recording
        var renameFailure: Throwable? = null
        val returnedRenamedUri = try {
            DocumentsContract.renameDocument(context.contentResolver, sourceUri, uniqueName)
                ?: throw IOException("Document rename returned no result")
        } catch (error: Exception) {
            renameFailure = error
            null
        }
        val directRenamedUri = returnedRenamedUri?.takeIf { returned ->
            documentRecordingBelongsToTree(returned.toString(), recording.directoryId)
        }
        if (returnedRenamedUri != null && directRenamedUri == null) {
            renameFailure = IOException(
                "Document rename returned URI outside configured tree: $returnedRenamedUri",
            )
        }
        val renamedUri = directRenamedUri ?: run {
            val expectedFingerprint = StableOutputFingerprint(
                digest = beforeDigest,
                fileKey = null,
                providerIdentity = recording.fileIdentity,
            )
            val observed = runCatching {
                readStableDocumentPublicationObservation(
                    context = context,
                    treeUri = recording.directoryId.toUri(),
                    sourceUri = sourceUri,
                    finalDisplayName = uniqueName,
                    preferredIdentity = recording.fileIdentity,
                    allowNativeRevisionDrift = true,
                )
            }.onFailure { error ->
                Log.w(TAG, "Unable to resolve ambiguous document rename $sourceUri", error)
            }.getOrNull()
            if (documentPublicationMatchesExpected(uniqueName, expectedFingerprint, observed?.state)) {
                val recovered = recording.copy(
                    id = requireNotNull(observed).uri.toString(),
                    displayName = uniqueName,
                    fileIdentity = observed.state.fingerprint.providerIdentity.orEmpty(),
                )
                return@runCatching rebindRecordingWaveformCache(recording, recovered)
            }
            if (observed != null &&
                observed.uri != sourceUri &&
                copyDigestMatches(beforeDigest, observed.state.fingerprint.digest) &&
                !suppressProviderOutputWithoutDeletion(
                    context = context,
                    storageType = RecordingStorageType.DOCUMENT,
                    id = observed.uri.toString(),
                    digest = beforeDigest,
                )
            ) {
                Log.w(TAG, "Unable to suppress rejected ambiguous document rename result ${observed.uri}")
            }
            throw RecordingRenameStateUncertainException(
                "Document rename result is uncertain: ${recording.id}",
                renameFailure,
            )
        }
        verifyDocumentRenamePostcondition(
            recordingId = recording.id,
            sourceUriUnchanged = renamedUri == sourceUri,
            suppressReturned = {
                // Content-bound suppression survives transient verification failures but can
                // never authorize deletion or hide a returned URI after its bytes change.
                suppressProviderOutputWithoutDeletion(
                    context = context,
                    storageType = RecordingStorageType.DOCUMENT,
                    id = renamedUri.toString(),
                    digest = beforeDigest,
                )
            },
        ) {
            val renamedObservation = resolveProviderCatalogObservation(
                context, RecordingStorageType.DOCUMENT, renamedUri, recording.fileIdentity,
            )
            val renamedIdentity = renamedObservation?.identity.orEmpty()
            val renamedDisplayName = renamedObservation?.displayName?.takeIf { it.isNotBlank() }
            val renamed = recording.copy(
                id = renamedUri.toString(),
                displayName = renamedDisplayName ?: uniqueName,
                fileIdentity = renamedIdentity,
            )
            val sourceUriUnchanged = renamedUri == sourceUri
            val oldState = documentSourceState(context, recording.directoryId.toUri(), sourceUri, renamedUri)
            // Rename is metadata, not a content mutation. Verify the selected bytes again even when
            // the provider keeps the same URI; document ID continuity alone cannot prove that a
            // buggy/provider-side rename did not rewrite or truncate the recording.
            val afterDigest = sha256StableRecording(context, renamed)
            val continuityVerified = documentRenameTransitionIsSafe(
                sourceUriUnchanged = sourceUriUnchanged,
                oldUriStateAfterRename = oldState,
                beforeIdentity = recording.fileIdentity,
                afterIdentity = renamedIdentity,
                beforeDigest = beforeDigest,
                afterDigest = afterDigest,
            )
            if (providerRenameStateIsUncertain(
                    mutationAccepted = true,
                    contentContinuityVerified = continuityVerified,
                    displayNameVerified = renamedDisplayName == uniqueName,
                )
            ) {
                throw RecordingRenameStateUncertainException(
                    "Document recording changed during rename: ${recording.id} -> $renamedUri",
                )
            }
            rebindRecordingWaveformCache(recording, renamed)
        }
    }.fold(
        onSuccess = { it },
        onFailure = { error ->
            Log.w(TAG, "Unable to rename recording ${recording.id}", error)
            throw error
        },
    )
}

internal data class NewlyCreatedOutputObservation(
    val displayName: String?,
    val sizeBytes: Long,
    val sizeKnown: Boolean,
    val isFile: Boolean,
    val pending: Boolean?,
    val directoryMatches: Boolean,
    val providerIdentity: String = "",
    val stagingDescriptorProof: ProviderPayloadRevision? = null,
)

internal fun newlyCreatedOutputMayBeWritten(
    expectedDisplayName: String,
    requirePending: Boolean,
    observation: NewlyCreatedOutputObservation?,
): Boolean {
    val current = observation ?: return false
    return current.displayName == expectedDisplayName &&
        current.sizeKnown &&
        current.sizeBytes == 0L &&
        current.isFile &&
        current.directoryMatches &&
        (!requirePending || current.pending == true)
}

internal fun stagingFileDescriptorMatchesCreation(
    expectedIdentity: String,
    currentPathIdentity: String,
    descriptorIdentity: String,
    descriptorSize: Long,
): Boolean = descriptorSize == 0L &&
    fileIdentityMatches(expectedIdentity, currentPathIdentity) &&
    fileDescriptorIdentityMatches(expectedIdentity, descriptorIdentity)

private fun queryCreatedFileOutput(target: RecordingOutputTarget): NewlyCreatedOutputObservation? {
    val file = target.file ?: return null
    val attributes = try {
        Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
    } catch (_: Exception) {
        return null
    }
    return NewlyCreatedOutputObservation(
        displayName = file.name,
        sizeBytes = attributes.size().coerceAtLeast(0L),
        sizeKnown = true,
        isFile = attributes.isRegularFile,
        pending = null,
        directoryMatches = file.parentFile?.absolutePath == target.directoryId,
    )
}

internal fun queryCreatedDocumentOutput(
    context: Context,
    treeUri: Uri,
    documentUri: Uri,
): NewlyCreatedOutputObservation? {
    val entry = queryDocumentTreeEntries(context, treeUri)
        .singleOrNull { candidate -> candidate.uri == documentUri }
        ?: return null
    val nativeIdentity = if (!entry.sizeKnown) {
        readDocumentCatalogObservation(context, documentUri)?.identity
            ?.let(::parseDocumentNativeIdentity)
    } else null
    return NewlyCreatedOutputObservation(
        displayName = entry.name,
        sizeBytes = nativeIdentity?.sizeBytes ?: entry.sizeBytes,
        sizeKnown = entry.sizeKnown || nativeIdentity != null,
        isFile = entry.isFile,
        pending = null,
        directoryMatches = true,
        providerIdentity = nativeIdentity?.encode().orEmpty(),
    )
}

private fun requireWritableStagingTargetStillEmpty(
    context: Context,
    target: RecordingOutputTarget,
    openedDescriptor: FileDescriptor? = null,
) {
    if (!target.staging || target.stagingDisplayName.isBlank()) {
        throw IOException("Output write requires owned staging metadata: ${target.id}")
    }
    val observation = when (target.storageType) {
        RecordingStorageType.FILE -> queryCreatedFileOutput(target)
        RecordingStorageType.DOCUMENT -> queryCreatedDocumentOutput(
            context,
            target.directoryId.toUri(),
            requireNotNull(target.uri),
        )
        RecordingStorageType.MEDIASTORE -> {
            val uri = requireNotNull(target.uri)
            queryCreatedMediaStoreOutput(context, uri, target.stagingDisplayName,
                probeMissingSize = target.stagingIdentity.isBlank() || target.stagingDescriptorProof != null,
                openedDescriptor = openedDescriptor,
            )?.takeIf { current ->
                val created = target.stagingDescriptorProof
                created == null || current.providerIdentity.isNotBlank() &&
                    (current.stagingDescriptorProof == null ||
                        providerPayloadObjectMatches(created, current.stagingDescriptorProof)) &&
                    (openedDescriptor != null || current.providerIdentity == target.stagingIdentity) &&
                    (openedDescriptor == null || current.stagingDescriptorProof != null ||
                        providerPayloadObjectMatches(created, nativeProviderPayloadRevision(openedDescriptor)))
            }
        }
    }
    if (!newlyCreatedOutputMayBeWritten(
            expectedDisplayName = target.stagingDisplayName,
            requirePending = target.storageType == RecordingStorageType.MEDIASTORE,
            observation = observation,
        )
    ) {
        throw IOException("Output staging changed before write: ${target.id}")
    }
    when (target.storageType) {
        RecordingStorageType.FILE -> {
            if (target.stagingIdentity.isBlank() ||
                !fileIdentityMatches(target.stagingIdentity, resolveFileIdentity(requireNotNull(target.file)))
            ) {
                throw IOException("Output staging file identity changed before write: ${target.id}")
            }
        }
        RecordingStorageType.DOCUMENT,
        RecordingStorageType.MEDIASTORE,
        -> if (target.stagingIdentity.isNotBlank()) {
            val observedIdentity = observation?.providerIdentity.orEmpty()
            val current = when {
                target.storageType == RecordingStorageType.MEDIASTORE -> observedIdentity
                // The size probe already identified this native document in this admission check.
                observedIdentity.isNotBlank() && parseDocumentNativeIdentity(target.stagingIdentity) != null -> observedIdentity
                else -> resolveProviderRecordingIdentity(context, target.storageType, requireNotNull(target.uri),
                    target.stagingIdentity)
            }
            if (!sameProviderObjectAcrossMutation(target.stagingIdentity, current)) {
                throw IOException("Output staging provider identity changed before write: ${target.id}")
            }
        }
    }
}

private fun regularDescriptorSize(descriptor: FileDescriptor): Long? = try {
    val stat = Os.fstat(descriptor)
    stat.st_size.takeIf { OsConstants.S_ISREG(stat.st_mode) && it >= 0L }
} catch (_: android.system.ErrnoException) {
    null
}

private fun probeMediaStoreStagingSize(context: Context, uri: Uri): Long? = try {
    context.contentResolver.openFileDescriptor(uri, "r")?.use { regularDescriptorSize(it.fileDescriptor) }
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

internal fun queryCreatedMediaStoreOutput(
    context: Context,
    uri: Uri,
    expectedDisplayName: String,
    probeMissingSize: Boolean = false,
    openedDescriptor: FileDescriptor? = null,
): NewlyCreatedOutputObservation? {
    val useGeneration = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
    val projection = arrayOf(
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.IS_PENDING,
        MediaStore.MediaColumns.RELATIVE_PATH,
        MediaStore.MediaColumns.DATE_MODIFIED,
    ).let { if (useGeneration) it + MediaStore.MediaColumns.GENERATION_MODIFIED else it }
    val cursor = try {
        context.contentResolver.query(uri, projection, null, null, null)
    } catch (error: Exception) {
        throw IOException("Unable to verify created MediaStore output $uri", error)
    } ?: throw IOException("Created MediaStore output returned no verification cursor: $uri")
    return cursor.use { rows ->
        if (!rows.moveToFirst()) return@use null
        val nameIndex = rows.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val mimeIndex = rows.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
        val sizeIndex = rows.getColumnIndex(MediaStore.MediaColumns.SIZE)
        val pendingIndex = rows.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)
        val pathIndex = rows.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
        val modifiedIndex = rows.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
        val generationIndex = if (useGeneration) {
            rows.getColumnIndex(MediaStore.MediaColumns.GENERATION_MODIFIED)
        } else -1
        val mimeType = if (rows.isNull(mimeIndex)) null else rows.getString(mimeIndex)
        val pending = if (rows.isNull(pendingIndex)) null else rows.getInt(pendingIndex) != 0
        val directoryMatches = !rows.isNull(pathIndex) && rows.getString(pathIndex) == MEDIA_STORE_RELATIVE_PATH
        val displayName = rows.getString(nameIndex)
        val reportedSize = rows.optionalLong(sizeIndex)
        val generation = rows.optionalLong(generationIndex)
        val canProbe = probeMissingSize && reportedSize == null && displayName == expectedDisplayName &&
            pending == true && directoryMatches && !mimeType.isNullOrBlank()
        var stagingProof: ProviderPayloadRevision? = null
        val observedSize = when {
            !canProbe -> reportedSize
            generation != null && generation > 0L -> stableMediaStoreDescriptorSize(context, uri,
                projection, generation, MEDIA_STORE_RELATIVE_PATH, expectedDisplayName, null,
                observeEmptyStaging = { stagingProof = it }, openedDescriptor = openedDescriptor)
            openedDescriptor != null -> regularDescriptorSize(openedDescriptor)
            else -> probeMediaStoreStagingSize(context, uri)
        }
        val identitySize = reportedSize ?: observedSize?.takeIf { generation != null && generation > 0L }
        val modifiedKnown = modifiedIndex >= 0 && !rows.isNull(modifiedIndex)
        NewlyCreatedOutputObservation(
            displayName = displayName,
            sizeBytes = observedSize?.coerceAtLeast(0L) ?: 0L,
            sizeKnown = observedSize != null && observedSize >= 0L,
            isFile = !mimeType.isNullOrBlank(),
            pending = pending,
            directoryMatches = directoryMatches,
            stagingDescriptorProof = stagingProof,
            // Keep the exact row's revision with the staging metadata at this handoff.
            providerIdentity = mediaStoreProviderIdentityFromMetadata(
                id = uri.toString(),
                sizeKnown = identitySize != null && identitySize >= 0L,
                sizeBytes = identitySize ?: 0L,
                modifiedKnown = modifiedKnown,
                modifiedSeconds = if (modifiedKnown) rows.getLong(modifiedIndex) else 0L,
                generationKnown = generation != null,
                generationModified = generation ?: 0L,
            ).withMediaStoreRevisionProvenance(useGeneration, generation ?: 0L),
        )
    }
}

private fun createMediaStoreOutputTarget(
    context: Context,
    requestedDisplayName: String,
    mimeType: String,
    startedAtMillis: Long,
    stagingKind: StagingOutputKind,
    beforeCreate: (String) -> Unit = {},
): RecordingOutputTarget {
    check(usesMediaStoreDefaultStorage()) { "MediaStore output requires Android 10+" }
    val safeDisplayName = sanitizeBaseName(requestedDisplayName)
    val stagingName = stagingOutputName(safeDisplayName, UUID.randomUUID().toString(), kind = stagingKind)
    beforeCreate(stagingName)
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, stagingName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, MEDIA_STORE_RELATIVE_PATH)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
        // MediaStore may not create the backing file until the first descriptor open,
        // leaving SIZE null on insert. Seed our empty pending row explicitly; admission
        // still re-queries it and verifies the actual descriptor is empty before writing.
        put(MediaStore.MediaColumns.SIZE, 0L)
    }
    val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Unable to create MediaStore recording")
    val observation = queryCreatedMediaStoreOutput(context, uri, stagingName, probeMissingSize = true)
    if (!newlyCreatedOutputMayBeWritten(stagingName, requirePending = true, observation)) {
        // The returned URI is not enough authority to truncate/write an arbitrary provider row.
        // Preserve an unproven object untouched; pending/staging naming keeps a genuine partial
        // creation out of Library recovery until a later pass can prove its ownership/content.
        throw IOException("MediaStore returned an unverified output row: $uri")
    }
    return RecordingOutputTarget(
        id = uri.toString(),
        displayName = safeDisplayName,
        mimeType = mimeType,
        storageType = RecordingStorageType.MEDIASTORE,
        directoryId = MEDIA_STORE_DIRECTORY_ID,
        startedAtMillis = startedAtMillis,
        uri = uri,
        staging = true,
        stagingDisplayName = stagingName,
        stagingIdentity = observation?.providerIdentity.orEmpty(),
    ).withStagingDescriptorProof(observation?.stagingDescriptorProof)
}

private fun createDocumentOutputTarget(
    context: Context,
    treeUri: Uri,
    requestedDisplayName: String,
    mimeType: String,
    startedAtMillis: Long,
    stagingKind: StagingOutputKind,
    beforeCreate: (String) -> Unit = {},
): RecordingOutputTarget {
    val safeDisplayName = sanitizeBaseName(requestedDisplayName)
    val stagingName = stagingOutputName(safeDisplayName, UUID.randomUUID().toString(), kind = stagingKind)
    beforeCreate(stagingName)
    val documentUri = DocumentsContract.createDocument(
        context.contentResolver,
        DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri)),
        mimeType,
        stagingName,
    ) ?: throw IOException("Unable to create output document")
    val observation = queryCreatedDocumentOutput(context, treeUri, documentUri)
    if (!newlyCreatedOutputMayBeWritten(stagingName, requirePending = false, observation)) {
        // Never open a provider-returned URI with truncating write mode until the strict tree
        // listing proves that it is the exact new, empty high-entropy staging child we requested.
        throw IOException("Document provider returned an unverified output document: $documentUri")
    }

    return RecordingOutputTarget(
        id = documentUri.toString(),
        displayName = safeDisplayName,
        mimeType = mimeType,
        storageType = RecordingStorageType.DOCUMENT,
        directoryId = treeUri.toString(),
        startedAtMillis = startedAtMillis,
        uri = documentUri,
        staging = true,
        stagingDisplayName = stagingName,
        stagingIdentity = observation?.providerIdentity.orEmpty().ifBlank {
            resolveProviderRecordingIdentity(context, RecordingStorageType.DOCUMENT, documentUri)
        },
    )
}

private fun findAvailableDocumentDisplayName(
    context: Context,
    treeUri: Uri,
    requestedDisplayName: String,
    excludedUri: Uri? = null,
): String {
    val occupied = queryDocumentTreeEntries(context, treeUri)
        .asSequence()
        .filter { entry -> excludedUri == null || entry.uri != excludedUri }
        .mapNotNullTo(HashSet()) { entry -> entry.name?.takeIf { it.isNotBlank() } }
    return findAvailableDisplayName(requestedDisplayName) { candidate -> candidate in occupied }
}

internal fun findAvailableDisplayName(
    requestedDisplayName: String,
    exists: (String) -> Boolean,
): String {
    val dotIndex = requestedDisplayName.lastIndexOf('.')
    val name = if (dotIndex > 0) requestedDisplayName.substring(0, dotIndex) else requestedDisplayName
    val extension = if (dotIndex > 0) requestedDisplayName.substring(dotIndex) else ""
    return findAvailableDisplayNameWithParts(requestedDisplayName, name, extension, exists)
}

private fun fileRecordingDisplayNameParts(displayName: String): Pair<String, String> {
    val dotIndex = displayName.lastIndexOf('.')
    if (dotIndex < 0) return displayName to ""
    // Keep a free extension-only name exact; generated collision alternatives still need
    // a supported extension and a nonempty basename.
    return displayName.substring(0, dotIndex).ifEmpty { FALLBACK_DISPLAY_NAME } to displayName.substring(dotIndex)
}

internal fun findAvailableFileDisplayName(
    requestedDisplayName: String,
    exists: (String) -> Boolean,
): String {
    val (name, extension) = fileRecordingDisplayNameParts(requestedDisplayName)
    return findAvailableDisplayNameWithParts(requestedDisplayName, name, extension, exists)
}

private fun findAvailableDisplayNameWithParts(
    requestedDisplayName: String,
    name: String,
    extension: String,
    exists: (String) -> Boolean,
): String {
    var candidate = requestedDisplayName
    var suffix = 2
    while (exists(candidate)) {
        candidate = generatedRecordingDisplayName(name, " ($suffix)", extension)
        if (suffix == Int.MAX_VALUE) throw IOException("No recording filename is available")
        suffix++
    }
    return candidate
}

internal fun generatedRecordingDisplayName(
    baseName: String,
    suffix: String,
    extension: String,
    reserveCollisionSuffix: Boolean = false,
): String {
    val ending = suffix + extension
    val reserved = if (reserveCollisionSuffix) MAX_COLLISION_SUFFIX_UTF8_BYTES else 0
    val baseBudget = MAX_RECORDING_COMPONENT_UTF8_BYTES - reserved - ending.toByteArray(Charsets.UTF_8).size
    if (baseBudget <= 0) throw IOException("Generated recording suffix exceeds the filename component budget")
    var end = 0
    var bytes = 0
    while (end < baseName.length) {
        val codePoint = baseName.codePointAt(end)
        val width = when {
            codePoint <= 0x7f -> 1
            codePoint <= 0x7ff -> 2
            codePoint <= 0xffff -> 3
            else -> 4
        }
        if (bytes + width > baseBudget) break
        bytes += width
        end += Character.charCount(codePoint)
    }
    // Only automatically generated names enter this helper. Explicit rename/save names
    // retain their exact spelling until a collision requires an alternate name.
    return baseName.substring(0, end) + ending
}

private fun sanitizeBaseName(name: String): String {
    val sanitized = buildString {
        var prevWasSpace = false
        for (c in name) {
            val isWhitespace = c in ILLEGAL_FILENAME_CHARS || c == ' ' || c == '\t' || c == '\n' || c == '\r'
            if (!isWhitespace) {
                append(c)
                prevWasSpace = false
            } else if (!prevWasSpace) {
                append(' ')
                prevWasSpace = true
            }
        }
    }.trim()
    val nonEmpty = sanitized.ifEmpty { FALLBACK_DISPLAY_NAME }
    return if (nonEmpty.startsWith(STAGING_OUTPUT_PREFIX, ignoreCase = true)) {
        "${FALLBACK_DISPLAY_NAME} $nonEmpty"
    } else {
        nonEmpty
    }
}

private fun guessMimeType(displayName: String): String {
    val ext = displayName.substringAfterLast('.', "").lowercase()
    return ExportFormat.entries.firstOrNull { it.extension == ext }?.outputMimeType
        ?: FALLBACK_MIME_TYPE_AUDIO
}

private fun parseRecordingStartTimeMillis(value: String): Long? {
    val normalized = if (!value.endsWith(")")) value else {
        val openParen = value.lastIndexOf(" (")
        if (openParen < 0) value else {
            val suffix = value.substring(openParen + 2, value.length - 1)
            if (suffix.all { it in '0'..'9' }) value.substring(0, openParen) else value
        }
    }
    return normalized.toLongOrNull()?.takeIf { it >= 0L }
}

/** Preserve the four-byte prefix for the chosen reader; the caller owns the source stream. */
internal fun recordingStreamNeedsSeekableScan(
    displayName: String,
    input: PushbackInputStream,
): Boolean {
    if (displayName.substringAfterLast('.', "").equals(ExportFormat.FLAC.extension, ignoreCase = true)) return true
    val prefix = ByteArray(4)
    var count = 0
    while (count < prefix.size) {
        checkRecordingScanInterrupted()
        var read = input.read(prefix, count, prefix.size - count)
        if (read < 0) break
        if (read == 0) {
            val byte = input.read()
            if (byte < 0) break
            prefix[count] = byte.toByte()
            read = 1
        }
        count += read
    }
    checkRecordingScanInterrupted()
    input.unread(prefix, 0, count)
    return count == prefix.size && prefix.regionMatchesAscii(0, "fLaC")
}

/** A pipe cannot serve the decoder's random reads. Keep its original descriptor open and
 * identity-bound while validating a private copy. Half the currently available cache space
 * bounds an unknown-length stream without imposing a smaller recording-format limit.
 * Capacity/read/decode failures escape as unavailable, never as an empty discovery result.
 */
internal fun <T> withSeekableRecordingScanCopy(
    input: InputStream,
    cacheDirectory: File,
    maxBytes: Long = cacheDirectory.usableSpace / 2L,
    checkCancelled: () -> Unit = ::checkRecordingScanInterrupted,
    inspect: (FileChannel) -> T,
): T {
    checkCancelled()
    if (maxBytes <= 0L) throw IOException("No temporary space available to validate recording")
    val temporary = File(cacheDirectory, "recording-scan-${UUID.randomUUID()}.tmp")
    return FileChannel.open(
        temporary.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
        StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE,
    ).use { channel ->
        // Unlink before copying even on a filesystem that defers DELETE_ON_CLOSE to close.
        // The pinned channel remains readable; process death cannot leave audio in the cache.
        Files.deleteIfExists(temporary.toPath())
        val bytes = ByteArray(FILE_COPY_BUFFER_BYTES)
        val buffer = ByteBuffer.wrap(bytes)
        var copied = 0L
        while (true) {
            checkCancelled()
            var count = input.read(bytes)
            if (count < 0) break
            if (count == 0) {
                val byte = input.read()
                if (byte < 0) break
                bytes[0] = byte.toByte()
                count = 1
            }
            checkCancelled()
            if (count.toLong() > maxBytes - copied) {
                throw IOException("Recording exceeds temporary validation space")
            }
            buffer.clear()
            buffer.limit(count)
            while (buffer.hasRemaining()) {
                checkCancelled()
                channel.write(buffer)
            }
            copied += count
        }
        checkCancelled()
        channel.position(0L)
        inspect(channel)
    }
}

private fun checkRecordingScanInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Recording scan cancelled")
}

internal fun structurallyCompleteRecordingDurationMillis(
    displayName: String,
    input: InputStream,
): Long = when (displayName.substringAfterLast('.', "").lowercase()) {
    ExportFormat.WAV.extension -> readRecoverableStagingWavDurationMillis(input)
    else -> 0L
}

/** Catalog discovery needs complete container geometry, not a second digest of all PCM.
 * Actual I/O failures still escape; only positively malformed readable structure is skipped.
 * Export/recovery verification retains the separate full-byte hash below.
 */
private fun inspectSeekableWavStructure(
    context: Context,
    channel: FileChannel,
    verifiedFlac: FlacInfo? = null,
): RecordingMediaMetadata = try {
    if (channelHasFlac(channel)) {
        val info = verifiedFlac ?: verifyFlacPcm(channel, checkCancelled = ::checkRecordingScanInterrupted)
        RecordingMediaMetadata(info.durationMillis, buildCodecSummary(context, ExportFormat.FLAC,
            info.sampleRate, info.channelCount, PcmSampleFormat.PCM_16, info.compressionLevel))
    } else {
    val layout = readWavPcmLayout(channel)
    RecordingMediaMetadata(
        durationMillis = layout.frameCount * 1000L / layout.sampleRate,
        codecSummary = buildCodecSummary(context, ExportFormat.WAV, layout.sampleRate,
            layout.channelCount, layout.sampleFormat),
    )
    }
} catch (_: InvalidWavStructureException) {
    RecordingMediaMetadata(durationMillis = 0L, codecSummary = "")
} catch (_: InvalidFlacException) {
    RecordingMediaMetadata(durationMillis = 0L, codecSummary = "")
}

internal data class RecoverableStagingWav(
    val durationMillis: Long,
    val digest: CopyDigest,
)

internal fun readRecoverableStagingWavDurationMillis(input: InputStream): Long =
    readCompleteWavStreamStructure(input)?.durationMillis ?: 0L

internal fun readRecoverableStagingWav(input: InputStream): RecoverableStagingWav? {
    val digest = MessageDigest.getInstance("SHA-256")
    val structure = readCompleteWavStreamStructure(DigestInputStream(input, digest)) ?: return null
    return RecoverableStagingWav(structure.durationMillis, CopyDigest(structure.byteCount, digest.digest()))
}

private data class WavStreamStructure(val durationMillis: Long, val byteCount: Long)

private fun readCompleteWavStreamStructure(source: InputStream): WavStreamStructure? {
    val riffHeader = ByteArray(12)
    if (!source.readFully(riffHeader)) return null
    if (!riffHeader.regionMatchesAscii(0, "RIFF") || !riffHeader.regionMatchesAscii(8, "WAVE")) {
        return null
    }
    val expectedTotalBytes = littleEndianUnsignedInt(riffHeader, 4) + 8L
    if (expectedTotalBytes < 44L) return null

    var consumedBytes = 12L
    var byteRate = 0L
    var blockAlign = 0L
    var dataSize = -1L
    var sawFormat = false
    var sawData = false
    val chunkHeader = ByteArray(8)
    val discardBuffer = ByteArray(FILE_COPY_BUFFER_BYTES)
    while (consumedBytes < expectedTotalBytes) {
        if (expectedTotalBytes - consumedBytes < chunkHeader.size) return null
        if (!source.readFully(chunkHeader)) return null
        consumedBytes += chunkHeader.size
        val chunkSize = littleEndianUnsignedInt(chunkHeader, 4)
        val paddedChunkSize = chunkSize + (chunkSize and 1L)
        if (paddedChunkSize > expectedTotalBytes - consumedBytes) return null

        if (chunkHeader.regionMatchesAscii(0, "fmt ")) {
            if (sawFormat || chunkSize < 16L) return null
            val format = ByteArray(16)
            if (!source.readFully(format)) return null
            consumedBytes += format.size
            val formatTag = littleEndianUnsignedShort(format, 0)
            val channelCount = littleEndianUnsignedShort(format, 2)
            val sampleRate = littleEndianUnsignedInt(format, 4)
            val declaredByteRate = littleEndianUnsignedInt(format, 8)
            val declaredBlockAlign = littleEndianUnsignedShort(format, 12).toLong()
            val bitsPerSample = littleEndianUnsignedShort(format, 14)
            val sampleBytes = when {
                formatTag == 1 && bitsPerSample == 8 -> 1L
                formatTag == 1 && bitsPerSample == 16 -> 2L
                formatTag == 3 && bitsPerSample == 32 -> 4L
                else -> return null
            }
            if (channelCount !in 1..2 || sampleRate !in 1L..Int.MAX_VALUE.toLong()) return null
            val expectedBlockAlign = channelCount.toLong() * sampleBytes
            val expectedByteRate = sampleRate * expectedBlockAlign
            if (declaredBlockAlign != expectedBlockAlign || declaredByteRate != expectedByteRate) {
                return null
            }
            byteRate = declaredByteRate
            blockAlign = declaredBlockAlign
            sawFormat = true
            val remainder = chunkSize - format.size.toLong()
            if (!source.discardFully(remainder, discardBuffer)) return null
            consumedBytes += remainder
        } else {
            if (chunkHeader.regionMatchesAscii(0, "data")) {
                if (sawData) return null
                dataSize = chunkSize
                sawData = true
            }
            if (!source.discardFully(chunkSize, discardBuffer)) return null
            consumedBytes += chunkSize
        }
        if ((chunkSize and 1L) != 0L) {
            if (source.read() < 0) return null
            consumedBytes++
        }
    }
    if (consumedBytes != expectedTotalBytes || source.read() >= 0) return null
    if (!sawFormat || !sawData || byteRate <= 0L || blockAlign <= 0L || dataSize <= 0L) return null
    if (dataSize % blockAlign != 0L) return null
    val durationMillis = (dataSize * 1000L / byteRate).takeIf { it > 0L } ?: return null
    return WavStreamStructure(durationMillis, consumedBytes)
}

private fun InputStream.discardFully(byteCount: Long, buffer: ByteArray): Boolean {
    var remaining = byteCount
    while (remaining > 0L) {
        val requested = minOf(buffer.size.toLong(), remaining).toInt()
        val read = read(buffer, 0, requested)
        if (read < 0) return false
        if (read == 0) {
            if (read() < 0) return false
            remaining--
        } else {
            remaining -= read.toLong()
        }
    }
    return true
}

private fun littleEndianInt(
    data: ByteArray,
    offset: Int,
): Int {
    return (data[offset].toInt() and 0xFF) or
        ((data[offset + 1].toInt() and 0xFF) shl 8) or
        ((data[offset + 2].toInt() and 0xFF) shl 16) or
        ((data[offset + 3].toInt() and 0xFF) shl 24)
}

private fun littleEndianUnsignedInt(data: ByteArray, offset: Int): Long {
    return littleEndianInt(data, offset).toLong() and 0xFFFF_FFFFL
}

private fun littleEndianUnsignedShort(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

private fun ByteArray.regionMatchesAscii(offset: Int, expected: String): Boolean {
    if (offset < 0 || expected.length > size - offset) return false
    for (index in expected.indices) {
        if ((this[offset + index].toInt() and 0xFF) != expected[index].code) return false
    }
    return true
}

private fun InputStream.readFully(buffer: ByteArray): Boolean {
    var offset = 0
    while (offset < buffer.size) {
        val read = read(buffer, offset, buffer.size - offset)
        if (read < 0) return false
        if (read == 0) {
            val value = read()
            if (value < 0) return false
            buffer[offset] = value.toByte()
            offset++
        } else {
            offset += read
        }
    }
    return true
}

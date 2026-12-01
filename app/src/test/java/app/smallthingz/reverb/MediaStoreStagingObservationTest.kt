package app.smallthingz.reverb

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [PlaybackSessionOsShadow::class])
class MediaStoreStagingObservationTest {
    @Test
    @Config(sdk = [29, 35])
    fun observesOneFreshRowAtCreationAndOnBothSidesOfOpen() = withProvider { app, provider ->
        val hasGenerationColumn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val target = createTarget(app)
        val revision = if (hasGenerationColumn) 9L else 100_000L
        assertEquals(providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(), 0L, revision),
            target.stagingIdentity)
        provider.onOpen = {
            provider.generation = 10L
            provider.modified = 101L
        }
        openWritableParcelFileDescriptor(app, target).use { assertEquals(0L, it.statSize) }

        assertEquals(listOf("insert", "query", "query", "open:rw", "query"), provider.events)
        for (projection in provider.projections) {
            assertTrue(projection.containsAll(listOf(MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATE_MODIFIED)))
            assertEquals(hasGenerationColumn, MediaStore.MediaColumns.GENERATION_MODIFIED in projection)
        }
    }

    @Test fun missingGenerationUsesThePositiveModifiedTimeFromTheSameRow() = withProvider { app, provider ->
        provider.generation = null
        val target = createTarget(app)
        assertEquals(providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(), 0L, 100_000L) + ":date",
            target.stagingIdentity)
        openWritableParcelFileDescriptor(app, target).use { assertEquals(0L, it.statSize) }
        assertEquals(3, provider.projections.size)
    }

    @Test
    @Config(sdk = [29, 35])
    fun omittedRevisionColumnsStillAllowMetadataOnlyStagingAdmission() = withProvider { app, provider ->
        val modifiedColumn = MediaStore.MediaColumns.DATE_MODIFIED
        val generationColumn = MediaStore.MediaColumns.GENERATION_MODIFIED
        provider.omittedColumns = setOf(modifiedColumn, generationColumn)
        val target = createTarget(app)
        assertEquals("", target.stagingIdentity)
        openWritableParcelFileDescriptor(app, target).use { assertEquals(0L, it.statSize) }

        assertEquals(listOf("insert", "query", "query", "open:rw", "query"), provider.events)
        for (projection in provider.projections) {
            assertTrue(modifiedColumn in projection)
            assertEquals(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R, generationColumn in projection)
        }
    }

    @Test
    fun omittedSizeAtCreationAcceptsAnEmptyReadOnlyDescriptor() = withProvider { app, provider ->
        provider.omittedColumns = setOf(MediaStore.MediaColumns.SIZE)
        createTarget(app)
        assertEquals(listOf("insert", "query", "open:r", "query"), provider.events)
    }

    @Test fun descriptorSizedStagingAllowsGenerationAdvanceOnWritableOpen() = withProvider { app, provider ->
        provider.omittedColumns = setOf(MediaStore.MediaColumns.SIZE)
        val target = createTarget(app)
        provider.onOpen = { provider.generation = 10L }
        openWritableParcelFileDescriptor(app, target).use { assertEquals(0L, it.statSize) }
        assertEquals(1, provider.events.count { it == "open:rw" })
    }

    @Test fun descriptorSizedStagingRejectsDifferentEmptyWritableInode() = withProvider { app, provider ->
        provider.omittedColumns = setOf(MediaStore.MediaColumns.SIZE)
        val target = createTarget(app)
        val original = File(provider.payload.parentFile, "original-staging")
        provider.onOpen = {
            check(provider.payload.renameTo(original))
            check(provider.payload.createNewFile())
        }
        assertThrows(IOException::class.java) {
            ParcelFileDescriptor.AutoCloseOutputStream(openWritableParcelFileDescriptor(app, target)).use { it.write(1) }
        }
        assertEquals(0L, original.length())
        assertEquals(0L, provider.payload.length())
        assertEquals(1, provider.events.count { it == "open:rw" })
        assertTrue(provider.descriptors.none { it.valid() })
    }

    @Test
    fun omittedSizeAtCreationRequiresPositiveEvidenceOfAnEmptyFile() {
        for (readUnavailable in listOf(false, true)) withProvider { app, provider ->
            val existing = byteArrayOf(4, 5, 6)
            provider.omittedColumns = setOf(MediaStore.MediaColumns.SIZE)
            provider.onInsert = { provider.payload.writeBytes(existing) }
            provider.readUnavailable = readUnavailable

            assertThrows(IOException::class.java) { createTarget(app) }
            assertEquals(listOf("insert", "query", "open:r"), provider.events)
            assertArrayEquals(existing, provider.payload.readBytes())
        }
    }

    @Test fun missingSizeWhileEmptyAllowsVerifiedWavPublicationOnceSizeAppears() {
        checkWavPublication(sizeAppears = true)
    }

    @Test fun stableGenerationAndRegularDescriptorPublishAndRegisterWithPersistentlyMissingSize() {
        checkWavPublication(sizeAppears = false)
    }

    private enum class VerificationFault { DATE_ONLY, CHANGING_GENERATION, NONREGULAR_DESCRIPTOR, FAILED_READ_CLOSE, WRONG_DIGEST }

    @Test fun missingSizeRetainsPendingBytesWhenVerificationCannotProvePublication() {
        for (fault in VerificationFault.values()) checkWavPublication(sizeAppears = false, fault = fault)
    }

    private fun checkWavPublication(sizeAppears: Boolean, fault: VerificationFault? = null) {
        for (omitSize in listOf(false, true)) withProvider { app, provider ->
            val sizeColumn = MediaStore.MediaColumns.SIZE
            provider.hideSize = { !sizeAppears || provider.payload.length() == 0L }
            provider.omitHiddenSize = omitSize
            if (fault == VerificationFault.DATE_ONLY) provider.generation = null
            val target = createTarget(app)
            val creation = listOf("insert", "query", "open:r") +
                if (provider.generation != null) listOf("query") else emptyList()
            assertEquals(creation, provider.events)
            val pcm = byteArrayOf(1, 2, 3, 4)
            val header = buildWavHeaderBytes(48_000, 1, PcmSampleFormat.PCM_16, pcm.size.toLong())
            val wav = header + pcm
            val descriptor = openWritableParcelFileDescriptor(app, target)
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                val admission = if (provider.generation != null)
                    listOf("query", "open:r", "query", "open:rw", "query", "query")
                else listOf("query", "open:r", "open:rw", "query")
                assertEquals(admission, provider.events.drop(creation.size))
                output.write(wav)
                assertEquals(wav.size.toLong(), descriptor.statSize)
                val native = requireNotNull(nativeProviderPayloadRevision(descriptor.fileDescriptor))
                assertEquals(wav.size.toLong(), native.sizeBytes)
            }
            assertTrue(provider.projections.all { sizeColumn in it })
            val sha = MessageDigest.getInstance("SHA-256")
            if (fault == VerificationFault.CHANGING_GENERATION) {
                provider.onReadOpen = { provider.generation = requireNotNull(provider.generation) + 1 }
            }
            provider.pipeReads = fault == VerificationFault.NONREGULAR_DESCRIPTOR
            provider.failReadClose = fault == VerificationFault.FAILED_READ_CLOSE
            val expectedPcm = if (fault == VerificationFault.WRONG_DIGEST) byteArrayOf(4, 3, 2, 1) else pcm
            fun publish(): RecordingOutputTarget {
                val fingerprint = verifyWavOutputTargetAndDigest(app, target, wav.size.toLong(),
                    header, header.size.toLong(), pcm.size.toLong(), sha.digest(expectedPcm))
                assertArrayEquals(sha.digest(wav), fingerprint.digest.sha256)
                return finalizeOutputTarget(app, target, fingerprint)
            }
            if (fault == null) {
                val opensBeforePublication = provider.events.count { it == "open:r" }
                val published = publish()
                assertEquals(false, published.staging)
                assertEquals("clip.wav", published.displayName)
                assertEquals(published.displayName, provider.name)
                assertEquals(providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(),
                    wav.size.toLong(), requireNotNull(provider.generation)), published.publishedIdentity)
                assertEquals(0, provider.pending)
                if (sizeAppears) {
                    assertEquals(3, provider.events.count { it == "open:r" } - opensBeforePublication)
                }
                registerPublishedWav(app, provider, published, wav.size.toLong(), sizeAppears)
            } else {
                assertThrows(IOException::class.java) { publish() }
                assertEquals(1, provider.pending)
                assertEquals(target.stagingDisplayName, provider.name)
            }
            assertEquals(0, provider.events.count { it == "delete" })
            assertArrayEquals(wav, provider.payload.readBytes())
        }
    }

    private fun registerPublishedWav(
        app: Application,
        provider: StagingMediaProvider,
        published: RecordingOutputTarget,
        byteCount: Long,
        sizeReported: Boolean,
    ) = runBlocking {
        val db = RecordingDatabase.getInstance(app)
        val dao = db.recordingDao()
        val expectedPath = app.getDatabasePath(checkNotNull(db.databaseName)).canonicalFile
        assertEquals(expectedPath, File(db.writableDatabase.path).canonicalFile)
        check(dao.findById(published.id) == null)
        try {
            val opens = provider.events.count { it == "open:r" }
            val recording = buildRecordingEntity(app, published, 1L, "WAV", byteCount)
            val registered = RecordingRepository.register(app, recording)
            assertEquals(registered, dao.findById(published.id))
            assertEquals(byteCount, registered.sizeBytes)
            assertEquals(published.publishedIdentity, registered.fileIdentity)
            if (sizeReported) assertEquals(opens, provider.events.count { it == "open:r" })
        } finally {
            try {
                dao.deleteById(published.id)
            } finally {
                RecordingDatabase.resetAfterCorruption()
            }
        }
    }

    @Test fun omittedSizeDoesNotTriggerAProbeForInvalidMetadata() {
        val invalidRows: List<StagingMediaProvider.() -> Unit> = listOf(
            { pending = 0 },
            { relativePath = "Music/Elsewhere/" },
        )
        for (invalidate in invalidRows) withProvider { app, provider ->
            provider.omittedColumns = setOf(MediaStore.MediaColumns.SIZE)
            provider.onInsert = { provider.invalidate() }
            assertThrows(IOException::class.java) { createTarget(app) }
            assertEquals(listOf("insert", "query"), provider.events)
        }
    }

    @Test fun creationRequiresAPositivelyPendingRow() = withProvider { app, provider ->
        provider.onInsert = { provider.pending = null }
        assertThrows(IOException::class.java) { createTarget(app) }
        assertEquals(listOf("insert", "query"), provider.events)
    }

    @Test fun stagingGuardsRejectChangesBeforeOrDuringDescriptorOpen() {
        val invalidRows: List<StagingMediaProvider.() -> Unit> = listOf(
            { name = "another.wav" },
            { mimeType = null },
            { relativePath = "Music/Elsewhere/" },
            { pending = null },
            { pending = 0 },
            { reportedSize = null },
            { reportedSize = 1L },
            { generation = null; modified = null },
        )
        for (invalidate in invalidRows) for (afterOpen in listOf(false, true)) withProvider { app, provider ->
            val target = createTarget(app)
            if (afterOpen) provider.onOpen = { provider.invalidate() } else provider.invalidate()
            assertThrows(IOException::class.java) { openWritableParcelFileDescriptor(app, target).close() }
            assertEquals(if (afterOpen) 1 else 0, provider.descriptors.size)
        }
    }

    @Test fun aKnownEmptyRowCannotAuthorizeAWriteToANonemptyDescriptor() = withProvider { app, provider ->
        val target = createTarget(app)
        val existing = byteArrayOf(1, 2, 3)
        provider.payload.writeBytes(existing)
        assertThrows(IOException::class.java) { openWritableParcelFileDescriptor(app, target).close() }
        assertEquals(listOf("insert", "query", "query", "open:rw"), provider.events)
        assertArrayEquals(existing, provider.payload.readBytes())
    }

    @Test fun legacyNonjobCompactStagingPublishesOnceAfterProcessDeath() =
        checkLegacyStagingRecovery(changeBytes = false, jobOwned = false)

    @Test fun legacyNonjobCompactStagingKeepsEqualLengthReplacementPending() =
        checkLegacyStagingRecovery(changeBytes = true, jobOwned = false)

    @Test fun mixedLegacyJobAndNonjobMarkersRemainOwnedByJob() =
        checkLegacyStagingRecovery(changeBytes = false, jobOwned = true)

    @Test fun malformedLegacyMarkerDoesNotGrantPublication() =
        checkLegacyStagingRecovery(changeBytes = false, jobOwned = false, malformed = true)

    private fun checkLegacyStagingRecovery(changeBytes: Boolean, jobOwned: Boolean, malformed: Boolean = false) = withProvider { app, provider ->
        val finalName = "trim-" + "a".repeat(185) + ".wav"
        val stagingName = stagingOutputName(finalName, "token", "previous-process", StagingOutputKind.EXPORT_TRACKED)
        assertTrue(resolveStagingOutputRecovery(stagingName) { null } == null)
        val pcm = ByteArray(160) { it.toByte() }
        val wav = buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_16, pcm.size.toLong()) + pcm
        val size = wav.size.toLong()
        val id = provider.uri.toString()
        val type = RecordingStorageType.MEDIASTORE
        val record = VerifiedExportStagingRecord(type, id, size,
            MessageDigest.getInstance("SHA-256").digest(wav).toHexString(), null,
            providerRecordingIdentity(type, id, size, 100_000L), finalName)
        val prefs = getRecorderPreferences(app)
        val key = PrefKey.VERIFIED_EXPORT_STAGING
        val old = prefs.requireDurableStringSet(key)
        check(old.isEmpty())
        val encoded = encodeVerifiedExportStagingRecord(record)
        val marker = if (malformed) encoded.split('|').toMutableList().apply { this[5] = "%" }.joinToString("|") else encoded
        val sentinel = encodeVerifiedExportStagingRecord(record.copy(id = id.dropLast(1) + "3"))
        val markers = mutableSetOf(marker, sentinel)
        if (jobOwned) markers += encodeVerifiedExportStagingRecord(record.copy(jobId = java.util.UUID.randomUUID().toString()))
        val actual = wav.clone()
        if (changeBytes) actual[actual.lastIndex] = 23
        provider.payload.writeBytes(actual)
        provider.name = stagingName
        provider.mimeType = "audio/wav"
        provider.relativePath = "Music/Reverb/"
        provider.pending = 1
        provider.generation = null
        provider.reportedSize = size
        check(prefs.commitDurableStringSetReplacement(key, old, markers))
        try {
            var known = emptyMap<String, RecordingEntity>()
            repeat(2) {
                val listed = listOutputDirectoryRecordings(app, null, known)
                if (changeBytes || jobOwned || malformed) {
                    assertTrue(listed.isEmpty())
                    assertEquals(stagingName, provider.name)
                    assertEquals(1, provider.pending)
                    assertEquals(markers, prefs.requireDurableStringSet(key))
                } else {
                    val row = listed.single()
                    assertEquals(id, row.id)
                    assertEquals(finalName, row.displayName)
                    assertEquals(0, provider.pending)
                    assertEquals(setOf(sentinel), prefs.requireDurableStringSet(key))
                    known = mapOf(id to row)
                }
            }
            assertEquals(if (changeBytes || jobOwned || malformed) 0 else 1, provider.events.count { it == "update" })
            assertEquals(0, provider.events.count { it == "delete" })
            assertArrayEquals(actual, provider.payload.readBytes())
        } finally {
            check(prefs.commitDurableStringSetReplacement(key, prefs.requireDurableStringSet(key), old))
        }
    }

    private fun createTarget(app: Application): RecordingOutputTarget =
        createOutputTargetInDirectory(app, null, "clip.wav", "audio/wav", 1L)

    private fun withProvider(body: (Application, StagingMediaProvider) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "media-staging-observation-").toFile()
        val provider = StagingMediaProvider(File(root, "clip.wav"))
        val previousPath = PlaybackSessionOsShadow.targetPath
        try {
            PlaybackSessionOsShadow.targetPath = provider.payload.absolutePath
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            body(app, provider)
        } finally {
            PlaybackSessionOsShadow.targetPath = previousPath
            check(root.deleteRecursively())
            check(provider.descriptors.none(FileDescriptor::valid))
        }
    }
}

private class StagingMediaProvider(val payload: File) : ContentProvider() {
    val uri: Uri = Uri.parse("content://media/external/audio/media/29402")
    val events = mutableListOf<String>()
    val projections = mutableListOf<List<String>>()
    val descriptors = mutableListOf<FileDescriptor>()
    var name: String? = null
    var mimeType: String? = null
    var relativePath: String? = null
    var reportedSize: Long? = null
    var pending: Int? = null
    var generation: Long? = 9L
    var modified: Long? = 100L
    var omittedColumns = emptySet<String>()
    var hideSize: (() -> Boolean)? = null
    var omitHiddenSize = false
    var readUnavailable = false
    var onInsert: () -> Unit = {}
    var onOpen: () -> Unit = {}
    var onReadOpen: () -> Unit = {}
    var pipeReads = false
    var failReadClose = false

    override fun onCreate() = true

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        check(uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
        events += "insert"
        val row = requireNotNull(values)
        name = row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
        mimeType = row.getAsString(MediaStore.MediaColumns.MIME_TYPE)
        relativePath = row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
        reportedSize = row.getAsLong(MediaStore.MediaColumns.SIZE)
        pending = row.getAsInteger(MediaStore.MediaColumns.IS_PENDING)
        check(payload.createNewFile())
        onInsert()
        return this.uri
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val listing = uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI &&
            selection == "${MediaStore.MediaColumns.RELATIVE_PATH}=?" && selectionArgs?.singleOrNull() == relativePath
        if (!listing && uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI) {
            val args = requireNotNull(selectionArgs)
            return MatrixCursor(requireNotNull(projection)).apply {
                if (args.toList() == listOf(relativePath, name)) {
                    addRow(listOf(this@StagingMediaProvider.uri.lastPathSegment!!.toLong()))
                }
            }
        }
        check(listing || uri == this.uri)
        events += "query"
        val requested = checkNotNull(projection).toList()
        projections += requested
        val sizeHidden = hideSize?.invoke() == true
        val columns = requested.filterNot { column ->
            column in omittedColumns || (column == MediaStore.MediaColumns.SIZE && omitHiddenSize && sizeHidden)
        }.toTypedArray()
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    MediaStore.MediaColumns._ID -> this@StagingMediaProvider.uri.lastPathSegment!!.toLong()
                    MediaStore.MediaColumns.DISPLAY_NAME -> name
                    MediaStore.MediaColumns.MIME_TYPE -> mimeType
                    MediaStore.MediaColumns.RELATIVE_PATH -> relativePath
                    MediaStore.MediaColumns.SIZE -> when {
                        sizeHidden -> null
                        hideSize != null -> payload.length()
                        else -> reportedSize
                    }
                    MediaStore.MediaColumns.IS_PENDING -> pending
                    MediaStore.MediaColumns.GENERATION_MODIFIED -> generation
                    MediaStore.MediaColumns.DATE_MODIFIED -> modified
                    else -> error("Unexpected staging column $column")
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == this.uri)
        events += "open:$mode"
        val flags = when (mode) {
            "r" -> {
                if (readUnavailable) throw java.io.FileNotFoundException("Read probe unavailable")
                onReadOpen()
                if (pipeReads) {
                    val (reader, writer) = ParcelFileDescriptor.createPipe()
                    ParcelFileDescriptor.AutoCloseOutputStream(writer).use { it.write(payload.readBytes()) }
                    descriptors += reader.fileDescriptor
                    return reader
                }
                ParcelFileDescriptor.MODE_READ_ONLY
            }
            "rw" -> {
                onOpen()
                ParcelFileDescriptor.MODE_READ_WRITE
            }
            else -> error("Unexpected staging open mode $mode")
        }
        val descriptor = ParcelFileDescriptor.open(payload, flags)
        descriptors += descriptor.fileDescriptor
        if (mode != "r" || !failReadClose) return descriptor
        return object : ParcelFileDescriptor(descriptor) {
            override fun close() {
                descriptor.close()
                throw IOException("Staging read descriptor close failed")
            }
        }
    }

    override fun getType(uri: Uri) = mimeType
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        check(uri == this.uri && pending == 1)
        events += "update"
        val row = requireNotNull(values)
        check(row.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0)
        name = requireNotNull(row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        pending = 0
        generation = generation?.plus(1L)
        return 1
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        events += "delete"
        error("Unexpected delete")
    }
}

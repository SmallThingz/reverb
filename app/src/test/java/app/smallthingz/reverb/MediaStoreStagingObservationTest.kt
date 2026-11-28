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
@Config(sdk = [35], application = Application::class)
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
        assertEquals(providerRecordingIdentity(RecordingStorageType.MEDIASTORE, provider.uri.toString(), 0L, 100_000L),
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

    private fun createTarget(app: Application): RecordingOutputTarget =
        createOutputTargetInDirectory(app, null, "clip.wav", "audio/wav", 1L)

    private fun withProvider(body: (Application, StagingMediaProvider) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "media-staging-observation-").toFile()
        val provider = StagingMediaProvider(File(root, "clip.wav"))
        try {
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            body(app, provider)
        } finally {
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
    var onInsert: () -> Unit = {}
    var onOpen: () -> Unit = {}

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
        check(uri == this.uri)
        events += "query"
        val requested = checkNotNull(projection).toList()
        projections += requested
        val columns = requested.filterNot { it in omittedColumns }.toTypedArray()
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    MediaStore.MediaColumns.DISPLAY_NAME -> name
                    MediaStore.MediaColumns.MIME_TYPE -> mimeType
                    MediaStore.MediaColumns.RELATIVE_PATH -> relativePath
                    MediaStore.MediaColumns.SIZE -> reportedSize
                    MediaStore.MediaColumns.IS_PENDING -> pending
                    MediaStore.MediaColumns.GENERATION_MODIFIED -> generation
                    MediaStore.MediaColumns.DATE_MODIFIED -> modified
                    else -> error("Unexpected staging column $column")
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == this.uri && mode == "rw")
        events += "open:$mode"
        onOpen()
        return ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_WRITE).also {
            descriptors += it.fileDescriptor
        }
    }

    override fun getType(uri: Uri) = mimeType
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Unexpected update")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected delete")
}

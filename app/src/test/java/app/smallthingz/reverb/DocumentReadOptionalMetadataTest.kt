package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.RecordingReadCleanup
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.nio.file.Files
import java.nio.file.Path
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
@Config(sdk = [35], application = Application::class, shadows = [ServiceStateOsShadow::class])
class DocumentReadOptionalMetadataTest {
    @Test fun lastModifiedDriftDuringProbeKeepsSelectedFileReadable() {
        val transitions = listOf<Pair<Long?, Long?>>(
            null to MODIFIED_MILLIS,
            MODIFIED_MILLIS to (MODIFIED_MILLIS + 1L),
            MODIFIED_MILLIS to null,
        )
        for ((before, after) in transitions) {
            fixture(before, after) { context, provider, selected ->
                openInlinePlayerMediaSource(context, selected, RecordingReadCleanup.Propagate).use { source ->
                    assertTrue(providerDescriptorMatchesIdentity(selected.fileIdentity, source.descriptor))
                }
                assertEquals(listOf(before, after), provider.modifiedQueries.take(2))
            }
        }
    }

    @Test fun lastModifiedAppearingDoesNotAuthorizeDifferentDocumentId() = fixture { context, provider, selected ->
        provider.changeDocumentIdOnOpen = true
        val failure = assertThrows(IllegalStateException::class.java) {
            openInlinePlayerMediaSource(context, selected, RecordingReadCleanup.Propagate).close()
        }
        assertEquals("Recording changed in provider", failure.message)
        assertEquals(listOf(null, MODIFIED_MILLIS), provider.modifiedQueries)
    }

    @Test fun lastModifiedAppearingDoesNotAuthorizeReplacementPayloadDescriptor() = fixture { context, provider, selected ->
        // The identity probes still open the selected file. Only the payload open gets the other inode.
        provider.replacementOpen = provider.openCount + 2
        val failure = assertThrows(IllegalStateException::class.java) {
            openInlinePlayerMediaSource(context, selected, RecordingReadCleanup.Propagate).close()
        }
        assertEquals("Recording changed in provider while opening", failure.message)
        assertEquals(provider.replacementOpen + 1, provider.openCount)
        assertEquals(listOf(null, MODIFIED_MILLIS), provider.modifiedQueries.take(2))
    }

    private fun fixture(
        beforeModifiedMillis: Long? = null,
        afterModifiedMillis: Long? = MODIFIED_MILLIS,
        block: (Context, HydratingDocumentProvider, RecordingEntity) -> Unit,
    ) {
        val context = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "document-read-")
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        try {
            ServiceStateOsShadow.fixtureRoot = root
            val source = Files.write(root.resolve("clip.wav"), byteArrayOf(1, 2, 3, 4))
            val replacement = Files.copy(source, root.resolve("replacement.wav"))
            val authority = "reverb.document.read.${root.fileName}"
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
            val item = DocumentsContract.buildDocumentUriUsingTree(tree, "clip")
            val provider = HydratingDocumentProvider(item, source, replacement)
            provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
            ShadowContentResolver.registerProviderInternal(authority, provider)
            val identity = resolveProviderRecordingIdentity(context, RecordingStorageType.DOCUMENT, item)
            val native = checkNotNull(parseDocumentNativeIdentity(identity))
            val selected = RecordingEntity(item.toString(), "clip.wav", "audio/wav", 1L, 100L,
                native.sizeBytes, "WAV", RecordingStorageType.DOCUMENT, tree.toString(), identity)
            provider.setModifiedTransition(beforeModifiedMillis, afterModifiedMillis)
            block(context, provider, selected)
        } finally {
            ServiceStateOsShadow.fixtureRoot = previousRoot
            check(root.toFile().deleteRecursively())
        }
    }

    private class HydratingDocumentProvider(
        private val item: Uri,
        private val source: Path,
        private val replacement: Path,
    ) : ContentProvider() {
        private var modifiedMillis: Long? = null
        private var reportedDocumentId = DocumentsContract.getDocumentId(item)
        private var afterOpenModifiedMillis: Long? = null
        var changeDocumentIdOnOpen = false
        var replacementOpen = -1
        var openCount = 0
            private set
        val modifiedQueries = mutableListOf<Long?>()

        fun setModifiedTransition(before: Long?, after: Long?) {
            modifiedMillis = before
            afterOpenModifiedMillis = after
            modifiedQueries.clear()
        }

        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            check(uri == item)
            modifiedQueries += modifiedMillis
            val columns = checkNotNull(projection)
            return MatrixCursor(columns).apply {
                addRow(columns.map { column ->
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> reportedDocumentId
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "clip.wav"
                        DocumentsContract.Document.COLUMN_MIME_TYPE -> "audio/wav"
                        DocumentsContract.Document.COLUMN_SIZE -> Files.size(source)
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> modifiedMillis
                        else -> error("Unexpected document column $column")
                    }
                })
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(uri == item && mode == "r")
            openCount++
            modifiedMillis = afterOpenModifiedMillis
            if (changeDocumentIdOnOpen) reportedDocumentId = "different"
            val payload = if (openCount == replacementOpen) replacement else source
            return ParcelFileDescriptor.open(payload.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri) = "audio/wav"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Unexpected update")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            error("Unexpected delete")
    }

    private companion object {
        const val MODIFIED_MILLIS = 100_000L
    }
}

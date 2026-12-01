package app.smallthingz.reverb

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.StructStat
import android.system.StructTimespec
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [MetadataLessSafVerificationOsShadow::class])
class MetadataLessSafVerificationTest {
    @Test fun wavVerificationAcceptsSameObjectCtimeChangeWithoutRereading() = withWavFixture { f ->
        val initial = f.nativeIdentity()
        val verified = f.verify { MetadataLessSafVerificationOsShadow.ctimeAdvanced = true }

        val current = f.nativeIdentity()
        assertEquals(initial.copy(changedSeconds = initial.changedSeconds + 1), current)
        assertEquals("The first complete payload read already proved the expected bytes", 1, f.completedReads)
        assertEquals(current.encode(), verified.providerIdentity)
        assertEquals(f.wav.size.toLong(), verified.digest.byteCount)
        assertArrayEquals(digest(f.wav), verified.digest.sha256)
        f.assertNoReusableDigest(initial, current)
    }

    @Test fun omittedMetadataColumnsAllowVerifiedReadAndCreationRecoveryListing() = withWavFixture { f ->
        f.provider.omitOptionalColumns = true
        val verified = f.verify {}
        assertArrayEquals(digest(f.wav), verified.digest.sha256)
        assertEquals(f.nativeIdentity().encode(), verified.providerIdentity)
        val present = stagingOutputName("clip.wav", "fixture", kind = StagingOutputKind.EXPORT_TRACKED)
        f.provider.displayName = present
        assertFalse(durableSaveCreationAttemptIsAbsent(f.context, f.target.directoryId, present))
        val missing = stagingOutputName("missing.wav", "fixture", kind = StagingOutputKind.EXPORT_TRACKED)
        assertTrue(durableSaveCreationAttemptIsAbsent(f.context, f.target.directoryId, missing))
    }

    @Test fun writableAdmissionUsesOneNativeSizeAndIdentityProbeOnEachSideOfOpen() = withWavFixture { f ->
        Files.write(f.provider.payload, byteArrayOf())
        val target = f.target.copy(stagingDisplayName = f.provider.displayName, stagingIdentity = f.nativeIdentity().encode())
        f.provider.openModes.clear()
        f.provider.queries = 0
        ParcelFileDescriptor.AutoCloseOutputStream(openWritableParcelFileDescriptor(f.context, target)).use {
            it.write(f.wav)
        }
        assertEquals(listOf("r", "rw", "r"), f.provider.openModes)
        assertEquals(6, f.provider.queries) // One listing and two item queries on each side of rw.
        assertArrayEquals(f.wav, Files.readAllBytes(f.provider.payload))
    }

    @Test fun writableAdmissionRejectsDifferentEmptyInodeBeforeWriting() = withWavFixture { f ->
        val original = Files.write(f.provider.payload, byteArrayOf())
        val other = Files.createFile(original.resolveSibling("other.wav"))
        assertFalse(Files.isSameFile(original, other))
        MetadataLessSafVerificationOsShadow.payloads += setOf(other)
        f.provider.writablePayload = other
        val target = f.target.copy(stagingDisplayName = f.provider.displayName, stagingIdentity = f.nativeIdentity().encode())
        f.provider.openModes.clear()
        assertThrows(IOException::class.java) {
            ParcelFileDescriptor.AutoCloseOutputStream(openWritableParcelFileDescriptor(f.context, target)).use {
                it.write(f.wav)
            }
        }
        assertTrue("the mismatched writable descriptor was opened", "rw" in f.provider.openModes)
        assertEquals(0L, Files.size(original))
        assertEquals(0L, Files.size(other))
        assertTrue(f.provider.descriptors.none { it.valid() })
    }

    @Test fun wavVerificationRejectsSameBytesFromReplacementInodeAfterRead() = withWavFixture { f ->
        val initial = f.nativeIdentity()
        val replacement = Files.write(f.provider.payload.resolveSibling("replacement.wav"), f.wav)
        MetadataLessSafVerificationOsShadow.payloads += setOf(replacement)
        val replacementStat = hostUnixStat(replacement, noFollowLinks = true)
        assertEquals(initial.device, replacementStat.st_dev)
        assertEquals(initial.sizeBytes, replacementStat.st_size)
        assertNotEquals(initial.inode, replacementStat.st_ino)

        assertThrows(IOException::class.java) {
            f.verify { f.provider.payload = replacement }
        }

        assertEquals("The replacement is introduced after reading the original payload", 1, f.completedReads)
        val current = f.nativeIdentity()
        assertEquals(initial.id, current.id)
        assertEquals(replacementStat.st_ino, current.inode)
        assertArrayEquals(f.wav, Files.readAllBytes(replacement))
        f.assertNoReusableDigest(initial, current)
    }

    private fun withWavFixture(test: (WavFixture) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "metadata-less-saf-")
        val shadow = MetadataLessSafVerificationOsShadow
        try {
            val pcm = byteArrayOf(1, 2, 3, 4)
            val prefix = buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_16, pcm.size.toLong())
            val payload = Files.write(root.resolve("payload.wav"), prefix + pcm)
            val tree = Uri.parse("content://reverb.saf.${root.fileName}/tree/root")
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "staged")
            val provider = MetadataLessSafVerificationProvider(uri, payload)
            provider.attachInfo(app, ProviderInfo().apply { authority = tree.authority })
            ShadowContentResolver.registerProviderInternal(checkNotNull(tree.authority), provider)
            shadow.payloads = setOf(payload)
            val initialIdentity = resolveProviderRecordingIdentity(app, RecordingStorageType.DOCUMENT, uri)
            checkNotNull(parseDocumentNativeIdentity(initialIdentity))
            val target = RecordingOutputTarget(uri.toString(), "clip.wav", "audio/wav", RecordingStorageType.DOCUMENT,
                tree.toString(), 1L, uri = uri, staging = true, stagingIdentity = initialIdentity)
            test(WavFixture(app, target, provider, prefix, pcm))
            assertTrue(provider.descriptors.all { !it.valid() })
        } finally {
            shadow.ctimeAdvanced = false
            shadow.payloads = emptySet()
            check(root.toFile().deleteRecursively())
        }
    }

    private class WavFixture(
        val context: Context,
        val target: RecordingOutputTarget,
        val provider: MetadataLessSafVerificationProvider,
        private val prefix: ByteArray,
        private val pcm: ByteArray,
    ) {
        val wav = prefix + pcm
        var completedReads = 0
            private set

        fun nativeIdentity(): DocumentNativeIdentity = checkNotNull(parseDocumentNativeIdentity(
            resolveProviderRecordingIdentity(context, target.storageType, requireNotNull(target.uri)),
        ))

        fun verify(onFirstCompleteRead: () -> Unit): StableOutputFingerprint {
            val positions = mutableMapOf<FileDescriptor, Long>()
            return verifyWavOutputTargetAndDigest(context, target, wav.size.toLong(), prefix, prefix.size.toLong(),
                pcm.size.toLong(), digest(pcm), checkCancelled = {
                    val reader = provider.descriptors.singleOrNull { it.valid() }
                    if (reader != null) {
                        val offset = MetadataLessSafVerificationOsShadow.position(reader)
                        val previous = positions.put(reader, offset)
                        // Count a return to EOF after a rewind as a new traversal, while repeated
                        // callbacks at the same EOF position belong to the same traversal.
                        if (offset == wav.size.toLong() && previous != offset) {
                            completedReads++
                            if (completedReads == 1) onFirstCompleteRead()
                        }
                    }
                })
        }

        fun assertNoReusableDigest(vararg identities: DocumentNativeIdentity) {
            for (identity in identities) {
                assertNull("An unstable or rejected read must not seed digest reuse",
                    VerifiedProviderDigestCache.read(target.storageType, target.id, identity.encode(),
                        ProviderPayloadRevision(identity.device, identity.inode, identity.sizeBytes,
                            identity.changedSeconds, identity.changedNanos)))
            }
        }
    }
}

private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

private class MetadataLessSafVerificationProvider(private val item: Uri, var payload: Path) : ContentProvider() {
    var displayName = "staged.wav"
    var writablePayload: Path? = null
    var omitOptionalColumns = false
    val openModes = mutableListOf<String>()
    var queries = 0
    val descriptors = mutableListOf<FileDescriptor>()

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(item, DocumentsContract.getTreeDocumentId(item))
        check(uri == item || uri == children)
        queries++
        val columns = checkNotNull(projection).filterNot {
            omitOptionalColumns && (it == DocumentsContract.Document.COLUMN_SIZE ||
                it == DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        }.toTypedArray()
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> DocumentsContract.getDocumentId(item)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> displayName
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "audio/wav"
                    DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED -> null
                    else -> error("Unexpected document column $column")
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == item)
        openModes += mode
        val flags = when (mode) {
            "r" -> ParcelFileDescriptor.MODE_READ_ONLY
            "rw" -> ParcelFileDescriptor.MODE_READ_WRITE
            else -> error("Unexpected mode $mode")
        }
        val file = if (mode == "rw") writablePayload ?: payload else payload
        return ParcelFileDescriptor.open(file.toFile(), flags).also {
            descriptors.add(it.fileDescriptor)
        }
    }

    override fun getType(uri: Uri) = "audio/wav"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Unexpected update")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Unexpected delete")
}

@Implements(Os::class)
class MetadataLessSafVerificationOsShadow {
    companion object {
        var payloads: Set<Path> = emptySet()
        var ctimeAdvanced = false
        private val fdNumber = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }

        fun position(descriptor: FileDescriptor): Long = Files.readAllLines(Path.of("/proc/self/fdinfo/${fdNumber.getInt(descriptor)}"))
            .first { it.startsWith("pos:") }.substringAfter(':').trim().toLong()

        @JvmStatic @Implementation fun fstat(descriptor: FileDescriptor): StructStat {
            val path = Path.of("/proc/self/fd/${fdNumber.getInt(descriptor)}")
            check(payloads.any { Files.isSameFile(path, it) })
            val stat = hostUnixStat(path, noFollowLinks = false)
            if (!ctimeAdvanced) return stat
            return StructStat(stat.st_dev, stat.st_ino, stat.st_mode, stat.st_nlink, stat.st_uid, stat.st_gid,
                stat.st_rdev, stat.st_size, stat.st_atim, stat.st_mtim,
                StructTimespec(stat.st_ctim.tv_sec + 1, stat.st_ctim.tv_nsec), stat.st_blksize, stat.st_blocks)
        }
    }
}

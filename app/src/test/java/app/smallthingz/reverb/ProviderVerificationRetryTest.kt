package app.smallthingz.reverb

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructTimespec
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.Pipe
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [VerificationStatShadow::class])
class ProviderVerificationRetryTest {
    private val unstableNativeStats =
        listOf(StatFault.CTIME, StatFault.UNAVAILABLE, StatFault.DEVICE, StatFault.INODE, StatFault.ZERO_SIZE)

    @Test fun fullVerificationReadsOnceDespiteOptionalNativeStatChanges() {
        for (fault in unstableNativeStats) fixture { f ->
            if (fault == StatFault.ZERO_SIZE) {
                // Report an empty descriptor before reading the actual complete recording.
                VerificationStatShadow.script(fault, StatFault.STABLE)
            } else {
                VerificationStatShadow.script(StatFault.STABLE, fault)
            }
            val offsets = mutableListOf<Long>()
            VerificationStatShadow.beforeSample = { _, descriptor -> offsets += descriptor.position() }
            f.assertExact(f.verify())
            assertEquals(1, f.provider.opens)
            assertEquals(listOf(0L, f.bytes.size.toLong()), offsets)
            VerificationStatShadow.observed.filterNotNull().forEach { assertNull(f.cached(it)) }
        }
    }

    @Test fun uncachedPrepublicationRecheckReadsOnceAndStrictReadsStayStrict() {
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.CTIME)
            f.assertExact(checkNotNull(f.fingerprint(recheck = true)))
            assertEquals(1, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
        }
        for (fault in unstableNativeStats) {
            for (requireObject in listOf(false, true)) fixture { f ->
                VerificationStatShadow.script(StatFault.STABLE, fault)
                val required = if (requireObject) hostUnixStat(f.provider.payload.toPath(), false).revision() else null
                assertNull(f.fingerprint(recheck = requireObject, required = required))
                assertEquals(1, f.provider.opens)
            }
        }
    }

    @Test fun invalidatedCacheHitReadsSameDescriptorDespiteOptionalNativeStatChanges() {
        for (fault in unstableNativeStats + StatFault.STALE_POSITIVE_SIZE) fixture { f ->
            f.verify()
            val warmedRevision = VerificationStatShadow.observed[0]
            assertNotNull(f.cached(warmedRevision))
            val finalStat = if (fault == StatFault.STALE_POSITIVE_SIZE) StatFault.STABLE else fault
            VerificationStatShadow.script(StatFault.STABLE, fault, finalStat)
            val offsets = mutableListOf<Long>()
            VerificationStatShadow.beforeSample = { _, descriptor -> offsets += descriptor.position() }
            f.assertExact(checkNotNull(f.fingerprint(recheck = true)))
            assertEquals(2, f.provider.opens) // Seed and one descriptor for the recheck.
            assertEquals(listOf(0L, 0L, f.bytes.size.toLong()), offsets)
            assertEquals(3, VerificationStatShadow.calls)
            VerificationStatShadow.observed.drop(1).filterNotNull().filter { it != warmedRevision }
                .forEach { assertNull(f.cached(it)) }
        }
    }

    @Test fun invalidatedCacheHitRejectsChangedBytesOnTheSameDescriptor() = fixture { f ->
        val staged = f.verify()
        assertNotNull(f.cached(VerificationStatShadow.observed[0]))
        VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE)
        VerificationStatShadow.beforeSample = { index, _ ->
            if (index == 1) f.provider.payload.writeBytes(f.changedBytes())
        }
        assertThrows(IOException::class.java) { finalizeOutputTarget(f.app, f.target, staged) }
        assertEquals(0, f.provider.updates)
        assertEquals(2, f.provider.opens)
        assertEquals(2, VerificationStatShadow.calls)
    }

    @Test fun mediaStorePublicationReadsFinalPayloadOnceDespiteOptionalNativeStatChanges() {
        for (fault in listOf(StatFault.CTIME, StatFault.ZERO_SIZE)) fixture { f ->
            val staged = f.verify()
            VerificationStatShadow.script(StatFault.STABLE, StatFault.STABLE,
                StatFault.STABLE, fault, StatFault.STABLE, fault, StatFault.STABLE, fault)
            val published = finalizeOutputTarget(f.app, f.target, staged)
            assertFalse(published.staging)
            assertEquals(f.target.id, published.id)
            assertEquals(1, f.provider.updates)
            assertEquals(3, f.provider.opens) // Initial verification, staging cache check, one final full read.
            assertArrayEquals(f.bytes, f.provider.payload.readBytes())
        }
    }

    @Test fun publishedCompletionRejectsRealPositiveResizeAfterEof() {
        for (append in listOf(true, false)) fixture { f ->
            val verified = f.verify()
            val uri = requireNotNull(f.target.uri)
            assertEquals(1, f.provider.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, f.target.displayName)
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null))
            val originalSize = f.bytes.size.toLong()
            f.provider.reportedSize = originalSize
            val rowIdentity = resolveProviderRecordingIdentity(f.app, f.target.storageType, uri)
            val published = f.target.copy(staging = false, publishedIdentity = rowIdentity)
            val expected = outputCleanupFingerprintForTarget(published, verified)
            val changedSize = originalSize + if (append) 1L else -1L
            val opensBeforeCompletion = f.provider.opens
            var mutations = 0

            // Both fstat samples are real. Mutate the backing file after exact EOF and
            // while the completion FD is still open, before the closing fstat observes it.
            VerificationStatShadow.script(StatFault.STABLE, StatFault.STABLE)
            VerificationStatShadow.beforeSample = { index, descriptor ->
                if (index == 1) {
                    assertTrue(descriptor.valid())
                    assertEquals(originalSize, descriptor.position())
                    assertTrue(Files.isSameFile(descriptor.procPath(), f.provider.payload.toPath()))
                    RandomAccessFile(f.provider.payload, "rw").use {
                        if (append) {
                            it.seek(originalSize)
                            it.write(0x7f)
                        } else {
                            it.setLength(changedSize)
                        }
                        it.fd.sync()
                    }
                    mutations++
                }
            }
            val proof = readPublishedSaveCompletionProof(f.app, published, expected)
            assertEquals(1, mutations)
            assertEquals(opensBeforeCompletion + 1, f.provider.opens)
            assertEquals(rowIdentity, resolveProviderRecordingIdentity(f.app, f.target.storageType, uri))
            val (opening, closing) = VerificationStatShadow.observed.map { requireNotNull(it) }
            assertEquals(listOf(opening.device, opening.inode), listOf(closing.device, closing.inode))
            assertEquals(originalSize, opening.sizeBytes)
            assertEquals(changedSize, closing.sizeBytes)
            assertEquals(changedSize, f.provider.payload.length())
            assertNull("A stale digest cannot authorize retirement of the source PCM pins", proof)
        }
    }

    @Test fun stalePositiveOpeningLengthDoesNotRejectCorrectBytes() {
        for (closing in listOf(StatFault.STALE_POSITIVE_SIZE, StatFault.STABLE)) fixture { f ->
            VerificationStatShadow.script(StatFault.STALE_POSITIVE_SIZE, closing)
            f.assertExact(f.verify())
            assertEquals(1, f.provider.opens)
            VerificationStatShadow.observed.filterNotNull().forEach { assertNull(f.cached(it)) }
        }
    }

    @Test fun fullVerificationRejectsCorruptAndTruncatedBytes() {
        for (truncate in listOf(false, true)) fixture { f ->
            f.provider.reportedSize = f.bytes.size.toLong()
            f.provider.onOpen = {
                f.provider.payload.writeBytes(if (truncate) f.bytes.copyOf(f.bytes.size - 1) else f.changedBytes())
            }
            val expected = if (truncate) "Unexpected EOF verifying recording payload" else "Export payload verification failed"
            assertEquals(expected, assertThrows(IOException::class.java) { f.verify() }.message)
            assertEquals(1, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
        }
    }

    @Test fun rejectsProviderIdentityChangesOnOpenOrAfterPayloadRead() {
        fixture { f ->
            f.provider.onOpen = { f.provider.generation++ }
            assertThrows(IOException::class.java) { f.verify() }
            assertEquals(1, f.provider.opens)
            assertEquals(0, VerificationStatShadow.calls)
        }
        fixture { f ->
            VerificationStatShadow.beforeSample = { _, _ -> f.provider.generation++ }
            val failure = assertThrows(IOException::class.java) { f.verify() }
            assertEquals("Exported provider object changed while verifying", failure.message)
            assertEquals(1, f.provider.opens)
            assertEquals(1, VerificationStatShadow.calls)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
        }
    }

    @Test fun failedCloseNeverGrantsVerificationOrCacheAuthority() = fixture { f ->
        VerificationStatShadow.script(StatFault.STABLE, StatFault.CTIME)
        f.provider.failClose = true
        val failure = assertThrows(IOException::class.java) { f.verify() }
        assertTrue(failure.message.orEmpty().contains("injected descriptor close failure"))
        assertEquals(1, f.provider.opens)
        assertNull(f.cached(VerificationStatShadow.observed[0]))
    }

    @Test fun verifiesRealPipeWithoutNativeEvidence() = fixture { f ->
        f.provider.usePipe = true
        f.assertExact(f.verify())
        assertEquals(1, f.provider.opens)
        assertEquals(listOf<ProviderPayloadRevision?>(null, null), VerificationStatShadow.observed)
        f.assertExact(checkNotNull(f.fingerprint(recheck = true)))
        assertEquals(2, f.provider.opens)
    }

    private fun fixture(body: (Fixture) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "provider-verification-").toFile()
        val bytes = buildWavHeaderBytes(8000, 1, PcmSampleFormat.PCM_16, 4L) + byteArrayOf(1, 2, 3, 4)
        val payload = File(root, "payload").apply { writeBytes(bytes) }
        val id = UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE
        val uri = Uri.parse("content://media/external/audio/media/${id.coerceAtLeast(1L)}")
        val provider = VerificationMediaProvider(uri, payload)
        val priorPath = PlaybackSessionOsShadow.targetPath
        check(priorPath.isEmpty())
        try {
            PlaybackSessionOsShadow.targetPath = payload.absolutePath
            VerificationStatShadow.script()
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            val identity = resolveProviderRecordingIdentity(app, RecordingStorageType.MEDIASTORE, uri)
            val target = RecordingOutputTarget(uri.toString(), "clip.wav", "audio/wav", RecordingStorageType.MEDIASTORE,
                MEDIA_STORE_DIRECTORY_ID, 1L, uri = uri, staging = true, stagingIdentity = identity)
            assertTrue(identity.isNotBlank())
            body(Fixture(app, provider, target, bytes))
            assertTrue(provider.ownedDescriptors.all { !it.valid() })
        } finally {
            VerificationStatShadow.script()
            PlaybackSessionOsShadow.targetPath = priorPath
            check(root.deleteRecursively())
        }
    }

    private class Fixture(val app: Application, val provider: VerificationMediaProvider,
        val target: RecordingOutputTarget, val bytes: ByteArray) {
        fun verify(): StableOutputFingerprint = verifyWavOutputTargetAndDigest(app, target, bytes.size.toLong(),
            bytes.copyOfRange(0, bytes.size - 4), (bytes.size - 4).toLong(), 4L,
            sha(bytes.copyOfRange(bytes.size - 4, bytes.size)))
        fun fingerprint(recheck: Boolean, required: ProviderPayloadRevision? = null) = readStableOutputFingerprint(
            app, target.storageType, target.id, target.stagingIdentity, reuseVerifiedProviderRevision = recheck,
            requiredProviderObject = required,
        )
        fun assertExact(value: StableOutputFingerprint) {
            assertEquals(target.stagingIdentity, value.providerIdentity)
            assertEquals(bytes.size.toLong(), value.digest.byteCount)
            assertArrayEquals(sha(bytes), value.digest.sha256)
        }
        fun cached(revision: ProviderPayloadRevision?) = VerifiedProviderDigestCache.read(
            target.storageType, target.id, target.stagingIdentity, checkNotNull(revision),
        )
        fun changedBytes() = bytes.clone().also { it[it.lastIndex] = 99 }
        private fun sha(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
    }
}

private class VerificationMediaProvider(private val uri: Uri, val payload: File) : ContentProvider() {
    var opens = 0
        private set
    var generation = 9L
    var reportedSize: Long? = null
    var updates = 0
        private set
    private var name = "reverb-partial-test.wav"
    private var pending = 1
    var onOpen: (Int) -> Unit = {}
    var failClose = false
    var usePipe = false
    val ownedDescriptors = mutableListOf<FileDescriptor>()

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val columns = checkNotNull(projection)
        if (uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI) return MatrixCursor(columns)
        check(uri == this.uri)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    MediaStore.MediaColumns.SIZE -> reportedSize ?: payload.length()
                    MediaStore.MediaColumns.DISPLAY_NAME -> name
                    MediaStore.MediaColumns.IS_PENDING -> pending
                    MediaStore.MediaColumns.DATE_MODIFIED -> 100L
                    MediaStore.MediaColumns.GENERATION_MODIFIED -> generation
                    MediaStore.MediaColumns.RELATIVE_PATH -> "Music/Reverb/"
                    else -> error("Unexpected verification column $column")
                }
            })
        }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == this.uri && mode == "r")
        onOpen(++opens)
        val descriptor = if (usePipe) openPipe() else ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY)
        ownedDescriptors += descriptor.fileDescriptor
        if (!failClose) return descriptor
        return object : ParcelFileDescriptor(descriptor) {
            override fun close() {
                try { descriptor.close() } finally { throw IOException("injected descriptor close failure") }
            }
        }
    }
    private fun openPipe(): ParcelFileDescriptor {
        val bytes = ByteBuffer.wrap(payload.readBytes())
        check(bytes.remaining() <= 4096)
        // Robolectric's createPipe uses a temporary file. Transfer a real host FIFO read end.
        val pipe = Pipe.open()
        return pipe.source().use { source ->
            pipe.sink().use { sink ->
                val fd = source.javaClass.getDeclaredField("fd").apply { isAccessible = true }.get(source) as FileDescriptor
                val path = fd.procPath()
                check(OsConstants.S_ISFIFO(Files.getAttribute(path, "unix:mode") as Int))
                while (bytes.hasRemaining()) sink.write(bytes)
                val input = FileInputStream(path.toFile())
                object : ParcelFileDescriptor(null) {
                    override fun getFileDescriptor(): FileDescriptor = input.fd
                    override fun getStatSize(): Long = -1L
                    override fun close() = input.close()
                }
            }
        }
    }
    override fun getType(uri: Uri) = "audio/wav"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        check(uri == this.uri)
        val publication = checkNotNull(values)
        name = checkNotNull(publication.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        pending = checkNotNull(publication.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        generation++
        updates++
        return 1
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected delete")
}

internal enum class StatFault { STABLE, CTIME, UNAVAILABLE, DEVICE, INODE, ZERO_SIZE, STALE_POSITIVE_SIZE }

@Implements(Os::class)
class VerificationStatShadow {
    companion object {
        private var faults = emptyList<StatFault>()
        internal var beforeSample: (Int, FileDescriptor) -> Unit = { _, _ -> }
        internal val observed = mutableListOf<ProviderPayloadRevision?>()
        internal val calls: Int get() = observed.size

        internal fun script(vararg faults: StatFault) {
            this.faults = faults.toList()
            beforeSample = { _, _ -> }
            observed.clear()
        }

        @JvmStatic @Implementation fun fstat(descriptor: FileDescriptor): StructStat {
            beforeSample(calls, descriptor)
            val actual = hostUnixStat(descriptor.procPath(), noFollowLinks = false)
            val fault = faults.getOrElse(calls) { StatFault.STABLE }
            if (fault == StatFault.UNAVAILABLE) {
                observed.add(null)
                throw ErrnoException("fstat", OsConstants.EIO)
            }
            val stat = StructStat(actual.st_dev + if (fault == StatFault.DEVICE) 1L else 0L,
                actual.st_ino + if (fault == StatFault.INODE) 1L else 0L,
                actual.st_mode, actual.st_nlink, actual.st_uid, actual.st_gid, actual.st_rdev,
                when (fault) {
                    StatFault.ZERO_SIZE -> 0L
                    StatFault.STALE_POSITIVE_SIZE -> actual.st_size + 1L
                    else -> actual.st_size
                },
                actual.st_atim, actual.st_mtim,
                if (fault == StatFault.CTIME) StructTimespec(actual.st_ctim.tv_sec + 1, actual.st_ctim.tv_nsec) else actual.st_ctim,
                actual.st_blksize, actual.st_blocks)
            observed.add(stat.takeIf { OsConstants.S_ISREG(it.st_mode) }?.revision())
            return stat
        }
    }
}

private fun StructStat.revision() = ProviderPayloadRevision(st_dev, st_ino, st_size, st_ctim.tv_sec, st_ctim.tv_nsec)

private fun FileDescriptor.number(): Int =
    FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(this)

private fun FileDescriptor.procPath() = java.nio.file.Path.of("/proc/self/fd/${number()}")

private fun FileDescriptor.position(): Long = Files.readAllLines(java.nio.file.Path.of("/proc/self/fdinfo/${number()}"))
    .first { it.startsWith("pos:") }.substringAfter(':').trim().toLong()

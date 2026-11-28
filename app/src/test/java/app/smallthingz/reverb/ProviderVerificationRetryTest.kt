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
    @Test fun verifiesAgainAfterOneCtimeChangeOrUnavailableFinalStat() {
        for (fault in listOf(StatFault.CTIME, StatFault.UNAVAILABLE)) fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, fault, StatFault.CTIME, StatFault.CTIME)
            val verified = f.verify()
            assertEquals(2, f.provider.opens)
            assertEquals(4, VerificationStatShadow.calls)
            f.assertExact(verified)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
            assertNotNull(f.cached(VerificationStatShadow.observed[2]))
        }
    }

    @Test fun optedInRecheckReadsFreshPayloadAndNeverRetriesStrictReads() {
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.CTIME, StatFault.CTIME, StatFault.CTIME)
            f.assertExact(checkNotNull(f.fingerprint(recheck = true)))
            assertEquals(2, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
            assertNotNull(f.cached(VerificationStatShadow.observed[2]))
        }
        for (requireObject in listOf(false, true)) fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE)
            val required = if (requireObject) hostUnixStat(f.provider.payload.toPath(), false).revision() else null
            assertNull(f.fingerprint(recheck = requireObject, required = required))
            assertEquals(1, f.provider.opens)
        }
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE, StatFault.STABLE, StatFault.STABLE)
            f.provider.onOpen = { if (it == 2) f.provider.payload.writeBytes(f.changedBytes()) }
            assertNull(f.fingerprint(recheck = true))
            assertEquals(2, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[2]))
        }
    }

    @Test fun rejectsPersistentInstabilityAndVerifiedByteChanges() {
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.CTIME, StatFault.STABLE, StatFault.CTIME)
            assertTrue(assertThrows(IOException::class.java) { f.verify() }.message.orEmpty().contains("ctime"))
            assertEquals(2, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[0]))
        }
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE, StatFault.STABLE)
            f.provider.onOpen = { if (it == 2) f.provider.payload.writeBytes(f.changedBytes()) }
            assertEquals("Export payload verification failed", assertThrows(IOException::class.java) { f.verify() }.message)
            assertEquals(2, f.provider.opens)
            assertNull(f.cached(VerificationStatShadow.observed[2]))
        }
    }

    @Test fun rejectsObservedObjectSizeAndProviderIdentityChanges() {
        for (fault in listOf(StatFault.DEVICE, StatFault.INODE, StatFault.SIZE)) {
            for (onRetry in listOf(false, true)) fixture { f ->
                if (onRetry) VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE, fault)
                else VerificationStatShadow.script(StatFault.STABLE, fault)
                val failure = assertThrows(IOException::class.java) { f.verify() }
                assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains(fault.name.lowercase()))
                assertEquals(if (onRetry) 2 else 1, f.provider.opens)
                assertNull(f.cached(VerificationStatShadow.observed[0]))
            }
        }
        fixture { f ->
            VerificationStatShadow.script(StatFault.STABLE, StatFault.UNAVAILABLE)
            f.provider.onOpen = { if (it == 2) f.provider.generation++ }
            assertThrows(IOException::class.java) { f.verify() }
            assertEquals(2, f.provider.opens)
            assertEquals(2, VerificationStatShadow.calls)
        }
    }

    @Test fun closeFailureAbortsBeforeRetryAndNeverCaches() = fixture { f ->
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
    var onOpen: (Int) -> Unit = {}
    var failClose = false
    var usePipe = false
    val ownedDescriptors = mutableListOf<FileDescriptor>()

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        check(uri == this.uri)
        val columns = checkNotNull(projection)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    MediaStore.MediaColumns.SIZE -> payload.length()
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
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Unexpected update")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected delete")
}

internal enum class StatFault { STABLE, CTIME, UNAVAILABLE, DEVICE, INODE, SIZE }

@Implements(Os::class)
class VerificationStatShadow {
    companion object {
        private var faults = emptyList<StatFault>()
        internal val observed = mutableListOf<ProviderPayloadRevision?>()
        internal val calls: Int get() = observed.size

        internal fun script(vararg faults: StatFault) {
            this.faults = faults.toList()
            observed.clear()
        }

        @JvmStatic @Implementation fun fstat(descriptor: FileDescriptor): StructStat {
            val actual = hostUnixStat(descriptor.procPath(), noFollowLinks = false)
            val fault = faults.getOrElse(calls) { StatFault.STABLE }
            if (fault == StatFault.UNAVAILABLE) {
                observed.add(null)
                throw ErrnoException("fstat", OsConstants.EIO)
            }
            val stat = StructStat(actual.st_dev + if (fault == StatFault.DEVICE) 1L else 0L,
                actual.st_ino + if (fault == StatFault.INODE) 1L else 0L,
                actual.st_mode, actual.st_nlink, actual.st_uid, actual.st_gid, actual.st_rdev,
                actual.st_size + if (fault == StatFault.SIZE) 1L else 0L,
                actual.st_atim, actual.st_mtim,
                if (fault == StatFault.CTIME) StructTimespec(actual.st_ctim.tv_sec + 1, actual.st_ctim.tv_nsec) else actual.st_ctim,
                actual.st_blksize, actual.st_blocks)
            observed.add(stat.takeIf { OsConstants.S_ISREG(it.st_mode) }?.revision())
            return stat
        }
    }
}

private fun StructStat.revision() = ProviderPayloadRevision(st_dev, st_ino, st_size, st_ctim.tv_sec, st_ctim.tv_nsec)

private fun FileDescriptor.procPath() = java.nio.file.Path.of("/proc/self/fd/" +
    FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }.getInt(this))

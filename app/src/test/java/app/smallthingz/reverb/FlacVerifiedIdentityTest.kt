package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.RecordingReadCleanup
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [VerificationStatShadow::class])
class FlacVerifiedIdentityTest {
    @Test fun verifiedIdentitySkipsOnlyTheEntityLookup() = withVerifiedFlac { app, target, provider, fingerprint ->
        val before = provider.queries
        val verified = buildRecordingEntity(app, target, 1, "FLAC", fingerprint.digest.byteCount,
            knownIdentity = fingerprint.providerIdentity)
        assertEquals("The verified identity needs no additional provider query", before, provider.queries)

        val observed = buildRecordingEntity(app, target, 1, "FLAC", fingerprint.digest.byteCount)
        assertEquals("Callers without an identity still resolve it", before + 1, provider.queries)
        assertEquals(observed.copy(createdAtMillis = verified.createdAtMillis, lastSeenAtMillis = verified.lastSeenAtMillis),
            verified)

        val beforeRead = provider.queries
        val info = withRecordingWavChannel(app, verified, RecordingReadCleanup.Propagate, ::readFlacInfo)
        assertEquals("The guarded read still checks identity before open, after open, and after consumption",
            beforeRead + 3, provider.queries)
        assertEquals(2, provider.opens)
        assertEquals(16L, info.frameCount)
        assertEquals(8_000, info.sampleRate)
        assertEquals(1, info.channelCount)
        assertArrayEquals(MessageDigest.getInstance("MD5").digest(ByteArray(32) { it.toByte() }), info.md5)
    }

    @Test fun verifiedIdentityDoesNotAdmitAChangedProviderRevision() = withVerifiedFlac { app, target, provider, fingerprint ->
        val verified = buildRecordingEntity(app, target, 1, "FLAC", fingerprint.digest.byteCount,
            knownIdentity = fingerprint.providerIdentity)
        provider.beforeOpen = { if (provider.opens == 2) provider.generation++ }

        val failure = assertThrows(IOException::class.java) {
            withRecordingWavChannel(app, verified, RecordingReadCleanup.Propagate) {
                error("A different provider revision reached the FLAC reader")
            }
        }
        assertEquals("Recording changed in provider while opening", failure.message)
        assertEquals(2, provider.opens)
    }

    private fun withVerifiedFlac(
        test: (Application, RecordingOutputTarget, FlacIdentityProvider, StableOutputFingerprint) -> Unit,
    ) {
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "flac-verified-identity-").toFile()
        val bytes = Base64.getDecoder().decode(FLAC_FIXTURE)
        val payload = File(root, "clip.flac").apply { writeBytes(bytes) }
        val uri = Uri.parse("content://media/external/audio/media/29401")
        val provider = FlacIdentityProvider(uri, payload)
        try {
            VerificationStatShadow.script()
            provider.attachInfo(app, ProviderInfo().apply { authority = "media" })
            ShadowContentResolver.registerProviderInternal("media", provider)
            val initialIdentity = resolveProviderRecordingIdentity(app, RecordingStorageType.MEDIASTORE, uri)
            val target = RecordingOutputTarget(uri.toString(), "clip.flac", "audio/flac", RecordingStorageType.MEDIASTORE,
                MEDIA_STORE_DIRECTORY_ID, 1L, uri = uri, staging = true, stagingIdentity = initialIdentity)
            val headerBytes = 90
            val before = provider.queries
            val fingerprint = verifyWavOutputTargetAndDigest(app, target, bytes.size.toLong(),
                bytes.copyOfRange(0, headerBytes), headerBytes.toLong(), (bytes.size - headerBytes).toLong(),
                sha256(bytes.copyOfRange(headerBytes, bytes.size)))
            assertEquals(before + 3, provider.queries)
            assertEquals(1, provider.opens)
            assertEquals(initialIdentity, fingerprint.providerIdentity)
            assertEquals(bytes.size.toLong(), fingerprint.digest.byteCount)
            assertArrayEquals(sha256(bytes), fingerprint.digest.sha256)
            test(app, target, provider, fingerprint)
        } finally {
            VerificationStatShadow.script()
            check(root.deleteRecursively())
            check(provider.descriptors.none(FileDescriptor::valid))
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        // FFmpeg encoding of 16 mono PCM16 frames at 8 kHz, with decoded bytes 0 through 31.
        const val FLAC_FIXTURE =
            "ZkxhQwAAACIAwADAAAATAAATAfQA8AAAABC0/8sjc3zsMVpKTRqipiDOhAAALAwAAABMYXZmNjEuNy4xMDMBAAAAFAAAAGVuY29kZXI9" +
                "TGF2ZjYxLjcuMTAz//hkCAAPzhWAgAMCEGHh4eDtOw=="
    }
}

private class FlacIdentityProvider(private val outputUri: Uri, private val payload: File) : ContentProvider() {
    var queries = 0
        private set
    var opens = 0
        private set
    var generation = 9L
    var beforeOpen: () -> Unit = {}
    val descriptors = mutableListOf<FileDescriptor>()

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        check(uri == outputUri)
        queries++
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
        check(uri == outputUri && mode == "r")
        opens++
        beforeOpen()
        return ParcelFileDescriptor.open(payload, ParcelFileDescriptor.MODE_READ_ONLY).also {
            descriptors += it.fileDescriptor
        }
    }

    override fun getType(uri: Uri) = "audio/flac"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unexpected insert")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        error("Unexpected update")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("Unexpected delete")
}

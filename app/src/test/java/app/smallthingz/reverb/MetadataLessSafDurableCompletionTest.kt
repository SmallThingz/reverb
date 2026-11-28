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
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import smallthingz.ui.util.closePreservingPrimaryFailure

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SafDurableCompletionOsShadow::class])
class MetadataLessSafDurableCompletionTest {
    private enum class CompletionCase { DURING_FINAL_READ, STALE_JOURNAL, REPLACED_OBJECT, ALTERED_BYTES }

    @Test fun finalProofRebindsPublishedDocumentAndRetiresPins() = verifyCompletion(CompletionCase.DURING_FINAL_READ)
    @Test fun recoveredPublishedJournalRebindsAnOlderNativeRevision() = verifyCompletion(CompletionCase.STALE_JOURNAL)
    @Test fun finalProofRejectsIdenticalBytesOnAReplacementObject() = verifyCompletion(CompletionCase.REPLACED_OBJECT)
    @Test fun finalProofRejectsDifferentBytesOnTheSameObject() = verifyCompletion(CompletionCase.ALTERED_BYTES)

    private fun verifyCompletion(case: CompletionCase) = withAdmissionFixture { context, root, store, pcm ->
        val prefix = buildWavHeaderBytes(8_000, 1, PcmSampleFormat.PCM_16, pcm.size.toLong())
        val wav = prefix + pcm
        val payload = File(root, "published.wav").apply { writeBytes(wav) }.toPath()
        val authority = "reverb.saf." + UUID.randomUUID().toString()
        val tree = Uri.parse("content://$authority/tree/root")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "published")
        val provider = SafDurableCompletionProvider(uri, payload)
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply { this.authority = authority })
        val registryField = ShadowContentResolver::class.java.getDeclaredField("providers").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val registry = registryField.get(null) as MutableMap<String, ContentProvider>
        check(authority !in registry)
        ShadowContentResolver.registerProviderInternal(authority, provider)
        SafDurableCompletionOsShadow.payload = payload

        val prefs = getRecorderPreferences(context)
        fun suppressions() = prefs.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP)
        val originalSuppressions = suppressions()
        val databaseField = RecordingDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val ownsDatabase = databaseField.get(null) == null
        val dao = RecordingDatabase.getInstance(context).recordingDao()
        val journal = DurableSaveJournal(durableSaveJournalRoot(context))
        val completedReaders = mutableSetOf<FileDescriptor>()
        var markerCleanup: (() -> Unit)? = null
        var ownedJob: String? = null
        var failure: Throwable? = null
        try {
            assertNull(runBlocking { dao.findById(uri.toString()) })
            fun newCoordinator() = DurableSaveCoordinator::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }.newInstance(context)
            val admission = newCoordinator()
            val request = DurableSaveRequest("clip", tree.toString(), ExportFormat.WAV,
                ExportCodec.PCM_16, 8_000, 1, PcmSampleFormat.PCM_16, 5)
            val handle = checkNotNull(store.acquireRange(0.0, store.durationSeconds())).use {
                admission.admit(it, request)
            }
            ownedJob = handle.id
            val queued = journal.read(handle.id)
            val pins = queued.source.objects
            assertTrue(pins.isNotEmpty() && pins.all { DurablePcmPins.isProtected(File(it.sourcePath)) })

            val fingerprint = checkNotNull(readStableOutputFingerprint(context, RecordingStorageType.DOCUMENT, uri.toString()))
            val oldIdentity = checkNotNull(fingerprint.providerIdentity)
            val oldNative = checkNotNull(parseDocumentNativeIdentity(oldIdentity))
            assertEquals(wav.size.toLong(), fingerprint.digest.byteCount)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(wav), fingerprint.digest.sha256)
            val target = RecordingOutputTarget(uri.toString(), "clip.wav", "audio/wav", RecordingStorageType.DOCUMENT,
                tree.toString(), 1L, uri = uri, staging = false, publishedIdentity = oldIdentity)
            journal.write(queued.copy(stage = DurableSaveStage.PUBLISHED, output = target, fingerprint = fingerprint,
                materializedDurationMillis = pcm.size * 1000L / 16_000L))

            assertTrue(putVerifiedExportStaging(context, target.copy(staging = true), fingerprint, handle.id))
            markerCleanup = { check(removeVerifiedExportStagingForJob(context, handle.id, target.storageType, fingerprint)) }
            assertTrue(suppressProviderOutputWithoutDeletion(context, target.storageType, target.id, fingerprint.digest))
            val suppression = pendingOutputCleanupRawEntriesForId(suppressions(), target.id).single()
            val expectedIdentity = oldNative.copy(changedSeconds = oldNative.changedSeconds + 1).encode()
            val rejectsChange = case == CompletionCase.REPLACED_OBJECT || case == CompletionCase.ALTERED_BYTES
            val alteredBytes = wav.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            val retainedOriginal = File(root, "original-published.wav").toPath()
            var catalogReached = false
            var firstCompletionOpen = -1
            var changedAtCompletion = false
            var verifiedBeforeRelease = false
            provider.beforeQuery = {
                val reader = provider.descriptors.singleOrNull { it.valid() }
                if (reader != null) {
                    val position = SafDurableCompletionOsShadow.position(reader)
                    if (rejectsChange && firstCompletionOpen >= 0 && !changedAtCompletion && position == 0L &&
                        provider.descriptors.getOrNull(firstCompletionOpen + 1) === reader
                    ) {
                        // The first open only samples native identity. The second is the
                        // terminal payload descriptor, still at zero in its after-open query.
                        if (case == CompletionCase.REPLACED_OBJECT) {
                            Files.move(payload, retainedOriginal)
                            Files.write(payload, wav)
                        } else {
                            Files.write(payload, alteredBytes)
                        }
                        changedAtCompletion = true
                    }
                    if (position == wav.size.toLong() && completedReaders.add(reader) &&
                        case == CompletionCase.DURING_FINAL_READ
                    ) SafDurableCompletionOsShadow.ctimeAdvanced = true
                }
            }
            val coordinator = if (case == CompletionCase.STALE_JOURNAL) {
                SafDurableCompletionOsShadow.ctimeAdvanced = true
                assertEquals(oldIdentity, journal.read(handle.id).fingerprint?.providerIdentity)
                newCoordinator().also { assertEquals(handle.id, it.recover().single().id) }
            } else admission
            DurableSaveFaultHooks.onBoundary = { id, boundary ->
                if (id == handle.id) when (boundary) {
                    "AFTER_CATALOG" -> {
                        val expectedCatalog = if (case == CompletionCase.STALE_JOURNAL) expectedIdentity else oldIdentity
                        assertEquals(expectedCatalog, runBlocking { dao.findById(target.id) }?.fileIdentity)
                        assertTrue(suppression in suppressions())
                        catalogReached = true
                    }
                    "COMPLETE_DURABLE" -> firstCompletionOpen = provider.descriptors.size
                    "BEFORE_PIN_RELEASE" -> {
                        assertFalse("Changed output cannot reach pin retirement", rejectsChange)
                        val complete = journal.read(handle.id)
                        assertEquals(DurableSaveStage.COMPLETE, complete.stage)
                        assertEquals(expectedIdentity, complete.output?.publishedIdentity)
                        assertEquals(expectedIdentity, complete.fingerprint?.providerIdentity)
                        assertEquals(expectedIdentity, runBlocking { dao.findById(target.id) }?.fileIdentity)
                        assertEquals(originalSuppressions, suppressions())
                        assertTrue(pins.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
                        verifiedBeforeRelease = true
                    }
                    else -> Unit
                }
            }

            if (rejectsChange) {
                val suppressedBeforeCompletion = suppressions()
                val markersBeforeCompletion = prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)
                var failureReceipts = 0
                assertThrows(IOException::class.java) {
                    coordinator.materialize(handle.id, onFailurePublished = { failureReceipts++ },
                        onReady = { fail("Changed output reached success") }, checkActive = {})
                }
                assertTrue(catalogReached && changedAtCompletion)
                assertEquals(1, failureReceipts)
                assertFalse(verifiedBeforeRelease)
                val retained = journal.read(handle.id)
                assertEquals(DurableSaveStage.COMPLETE, retained.stage)
                assertTrue(retained.error.isNotBlank())
                assertEquals(oldIdentity, retained.fingerprint?.providerIdentity)
                assertEquals(oldIdentity, runBlocking { dao.findById(target.id) }?.fileIdentity)
                assertEquals(suppressedBeforeCompletion, suppressions())
                assertEquals(markersBeforeCompletion, prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING))
                assertTrue(pins.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
                assertEquals(1, coordinator.pendingCount())
                val currentNative = checkNotNull(parseDocumentNativeIdentity(
                    resolveProviderRecordingIdentity(context, target.storageType, uri, oldIdentity)))
                assertEquals(oldNative.sizeBytes, currentNative.sizeBytes)
                if (case == CompletionCase.REPLACED_OBJECT) {
                    assertNotEquals(oldNative.inode, currentNative.inode)
                    assertArrayEquals(wav, Files.readAllBytes(retainedOriginal))
                    assertArrayEquals(wav, Files.readAllBytes(payload))
                } else {
                    assertEquals(oldNative.inode, currentNative.inode)
                    assertArrayEquals(alteredBytes, Files.readAllBytes(payload))
                }
                assertTrue(provider.descriptors.all { !it.valid() })
            } else {
                val recording = coordinator.materialize(handle.id, checkActive = {})
                assertTrue(catalogReached && verifiedBeforeRelease)
                val expectedReads = if (case == CompletionCase.STALE_JOURNAL) 2 else 1
                assertEquals("One terminal read, plus one rebinding read for stale crash recovery",
                    expectedReads, completedReaders.size)
                assertEquals(expectedIdentity, recording.fileIdentity)
                assertEquals(recording, runBlocking { dao.findById(target.id) })
                assertEquals(originalSuppressions, suppressions())
                assertArrayEquals(wav, Files.readAllBytes(payload))
                assertFalse(journal.directory(handle.id).exists())
                assertTrue(pins.none { DurablePcmPins.isProtected(File(it.sourcePath)) })
                assertEquals(0, coordinator.pendingCount())
                assertTrue(provider.descriptors.all { !it.valid() })
                DurableSaveJobs.acknowledgePublished(mapOf(recording.id to recording.fileIdentity))
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            DurableSaveFaultHooks.onBoundary = null
            provider.beforeQuery = {}
            failure = closePreservingPrimaryFailure(failure) { markerCleanup?.invoke() }
            failure = closePreservingPrimaryFailure(failure) {
                val current = suppressions()
                val remaining = current - pendingOutputCleanupRawEntriesForId(current, uri.toString())
                if (remaining != current) check(prefs.edit().putStringSet(PrefKey.PENDING_OUTPUT_CLEANUP.name, remaining).commit())
            }
            failure = closePreservingPrimaryFailure(failure) { runBlocking { dao.deleteById(uri.toString()) } }
            failure = closePreservingPrimaryFailure(failure) { if (ownsDatabase) RecordingDatabase.resetAfterCorruption() }
            failure = closePreservingPrimaryFailure(failure) { check(registry.remove(authority) === provider) }
            failure = closePreservingPrimaryFailure(failure) {
                // Remove only this synthetic presentation after asserting on its durable recovery state.
                DurableSaveJobs.state.value.singleOrNull { it.id == ownedJob }?.let { job ->
                    DurableSaveJobs.publish(job.copy(publishedRecordingId = null, publishedRecordingIdentity = null))
                    DurableSaveJobs.remove(job.id)
                }
            }
            SafDurableCompletionOsShadow.ctimeAdvanced = false
            SafDurableCompletionOsShadow.payload = null
        }
        failure?.let { throw it }
    }

    // Reuse the isolated store, journal and notification cleanup without changing the shared test fixture.
    private fun withAdmissionFixture(body: (Context, File, PersistentAudioChunkStore, ByteArray) -> Unit) {
        val fixture = DurableSaveCoordinatorAdmissionTest::class.java
            .getDeclaredMethod("withFixture", Function4::class.java).apply { isAccessible = true }
        try {
            fixture.invoke(DurableSaveCoordinatorAdmissionTest(), body)
        } catch (error: InvocationTargetException) {
            throw checkNotNull(error.cause)
        }
    }
}

private class SafDurableCompletionProvider(private val item: Uri, private val payload: Path) : ContentProvider() {
    val descriptors = CopyOnWriteArrayList<FileDescriptor>()
    @Volatile var beforeQuery: () -> Unit = {}
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        check(uri == item)
        beforeQuery()
        val columns = checkNotNull(projection)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> DocumentsContract.getDocumentId(item)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> "clip.wav"
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "audio/wav"
                    DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED -> null
                    else -> error("Unexpected document column $column")
                }
            })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        check(uri == item && mode == "r")
        return ParcelFileDescriptor.open(payload.toFile(), ParcelFileDescriptor.MODE_READ_ONLY).also {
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
class SafDurableCompletionOsShadow {
    companion object {
        @Volatile var payload: Path? = null
        @Volatile var ctimeAdvanced = false
        private val fdNumber = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }

        fun position(descriptor: FileDescriptor): Long =
            Files.readAllLines(Path.of("/proc/self/fdinfo/${fdNumber.getInt(descriptor)}"))
                .first { it.startsWith("pos:") }.substringAfter(':').trim().toLong()

        @JvmStatic @Implementation fun fstat(descriptor: FileDescriptor): StructStat {
            val stat = JournalHostIoShadow.fstat(descriptor)
            val target = payload ?: return stat
            if (!ctimeAdvanced || !Files.isSameFile(Path.of("/proc/self/fd/${fdNumber.getInt(descriptor)}"), target)) return stat
            return StructStat(stat.st_dev, stat.st_ino, stat.st_mode, stat.st_nlink, stat.st_uid, stat.st_gid,
                stat.st_rdev, stat.st_size, stat.st_atim, stat.st_mtim,
                StructTimespec(stat.st_ctim.tv_sec + 1, stat.st_ctim.tv_nsec), stat.st_blksize, stat.st_blocks)
        }

        @JvmStatic @Implementation fun lstat(path: String) = JournalHostIoShadow.lstat(path)
        @JvmStatic @Implementation fun dup(source: FileDescriptor) = JournalHostIoShadow.dup(source)
        @JvmStatic @Implementation fun open(path: String, flags: Int, mode: Int) = JournalHostIoShadow.open(path, flags, mode)
        @JvmStatic @Implementation fun read(fd: FileDescriptor, buffer: ByteArray, offset: Int, byteCount: Int) =
            JournalHostIoShadow.read(fd, buffer, offset, byteCount)
        @JvmStatic @Implementation fun fsync(fd: FileDescriptor) = JournalHostIoShadow.fsync(fd)
        @JvmStatic @Implementation fun close(fd: FileDescriptor) = JournalHostIoShadow.close(fd)
    }
}

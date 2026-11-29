package app.smallthingz.reverb

import android.app.Application
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class DurablePcmBatchBarrierTest {
    @Test fun multiStorePublicationSyncsExactAuthorityDirectoriesOnce() = fixture(listOf(3, 5)) { f ->
        val barriers = mutableListOf<File>()
        val batch = f.pin(syncDirectory = {
            assertFalse(Thread.holdsLock(DurablePcmPins.mutationLock))
            barriers += it
            forceRecordingDirectoryDurable(it)
        })
        assertEquals(f.stores.flatMap { listOf(File(it, "durable-pcm-refs"), it, File(it, BUFFER_CHUNKS_FOLDER_NAME)) }, barriers)
        assertEquals(8, batch.snapshot.objects.size)
        assertTrue(batch.snapshot.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
        f.assertSourcesUnchanged()
    }

    @Test fun finalChunksBarrierFailureCannotReturnAcceptedPublication() = fixture(listOf(3, 5)) { f ->
        val lastChunks = File(f.stores.last(), BUFFER_CHUNKS_FOLDER_NAME)
        val failure = IOException("final chunks directory barrier failed")
        val barriers = mutableListOf<File>()
        assertSame(failure, assertThrows(IOException::class.java) {
            f.pin(syncDirectory = {
                barriers += it
                if (it == lastChunks) throw failure
                forceRecordingDirectoryDurable(it)
            })
        })
        assertEquals(f.stores.flatMap { listOf(File(it, "durable-pcm-refs"), it, File(it, BUFFER_CHUNKS_FOLDER_NAME)) }, barriers)
        val plan = f.batches.single()
        assertEquals(8, plan.snapshot.objects.size)
        assertTrue("Failed admission must retain all recoverable source references",
            plan.snapshot.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
        f.assertSourcesUnchanged()
    }

    @Test fun missingBatchRetryUsesOneBarrierAtEveryFanoutAndPreservesOtherJob() {
        for (count in listOf(1, 8, 64)) fixture(listOf(count)) { f ->
            val batch = f.pin()
            val other = f.pin(f.range.copy(segments = f.range.segments.take(1), durationSeconds = 2.0 / 48_000))
            val otherMarker = DurablePcmPins.referenceFile(other.directory, other.snapshot.objects.single())
            val otherBytes = otherMarker.readBytes()
            val marker = DurablePcmPins.referenceFile(batch.directory, batch.snapshot.objects.first())
            val failure = IOException("unlink visible but directory barrier failed")
            assertSame(failure, assertThrows(IOException::class.java) {
                DurablePcmPins.release(batch.directory, batch.snapshot.objects, syncDirectory = { throw failure })
            })
            assertFalse(marker.exists())
            assertTrue(batch.snapshot.objects.all { DurablePcmPins.hasReference(batch.directory, it) })
            assertTrue(batch.snapshot.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })

            repeat(2) { retry ->
                val before = JournalHostIoShadow.directorySyncAttempts
                DurablePcmPins.release(batch.directory, batch.snapshot.objects)
                val barriers = JournalHostIoShadow.directorySyncAttempts - before
                println("Missing batch retry: proofs=$count retry=$retry directory barriers=$barriers")
                assertEquals("Absent legacy directories share one durability parent, fanout=$count retry=$retry", 1, barriers)
                assertTrue(batch.snapshot.objects.none { DurablePcmPins.hasReference(batch.directory, it) })
                assertArrayEquals(otherBytes, otherMarker.readBytes())
                assertTrue(DurablePcmPins.isProtected(File(other.snapshot.objects.single().sourcePath)))
                assertTrue(batch.snapshot.objects.drop(1).none { DurablePcmPins.isProtected(File(it.sourcePath)) })
            }
            f.assertSourcesUnchanged()
        }
    }

    @Test fun missingBatchFallbackPreservesOverlappingLegacyOwner() = fixture(listOf(8)) { f ->
        val batch = f.pin()
        val other = f.pin(f.range.copy(segments = f.range.segments.take(1), durationSeconds = 2.0 / 48_000))
        val proof = other.snapshot.objects.single()
        val otherMarker = DurablePcmPins.referenceFile(other.directory, proof)
        val refsRoot = otherMarker.parentFile
        val legacy = File(File(refsRoot, File(proof.sourcePath).name), other.directory.name)
        assertTrue(legacy.parentFile.mkdir())
        legacy.writeText("reverb-pcm-reference-v1\n${other.directory.name}\n${proof.name}\n${proof.sourcePath}\n${proof.identity}\n" +
            "${proof.payloadOffset}\n${proof.payloadBytes}\n${proof.checksum}\n${proof.sourceDirectoryIdentity}\n${proof.storeDirectoryIdentity}\n")
        assertTrue(otherMarker.delete())
        forceRecordingDirectoryDurable(legacy.parentFile)
        forceRecordingDirectoryDurable(refsRoot)
        val legacyBytes = legacy.readBytes()
        assertTrue(DurablePcmPins.referenceFile(batch.directory, batch.snapshot.objects.first()).delete())

        DurablePcmPins.release(batch.directory, batch.snapshot.objects)
        assertArrayEquals(legacyBytes, legacy.readBytes())
        assertTrue(DurablePcmPins.hasReference(other.directory, proof))
        assertTrue(DurablePcmPins.isProtected(File(proof.sourcePath)))
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.hasReference(batch.directory, it) })
        assertTrue(batch.snapshot.objects.drop(1).none { DurablePcmPins.isProtected(File(it.sourcePath)) })
        f.assertSourcesUnchanged()
    }

    @Test fun legacyDirectoryAppearingAcrossAbsenceBarrierKeepsRetryOwnership() = fixture(listOf(8)) { f ->
        val batch = f.pin()
        val marker = DurablePcmPins.referenceFile(batch.directory, batch.snapshot.objects.first())
        val refsRoot = marker.parentFile
        val legacyParent = File(refsRoot, File(batch.snapshot.objects.last().sourcePath).name)
        assertTrue(marker.delete())
        assertThrows(IOException::class.java) {
            DurablePcmPins.release(batch.directory, batch.snapshot.objects, syncDirectory = {
                assertEquals(refsRoot, it)
                forceRecordingDirectoryDurable(it)
                assertTrue(legacyParent.mkdir())
            })
        }
        assertTrue(batch.snapshot.objects.all { DurablePcmPins.hasReference(batch.directory, it) })
        assertTrue(batch.snapshot.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
        assertTrue(legacyParent.delete())
        forceRecordingDirectoryDurable(refsRoot)
        val before = JournalHostIoShadow.directorySyncAttempts
        DurablePcmPins.release(batch.directory, batch.snapshot.objects)
        assertEquals(1, JournalHostIoShadow.directorySyncAttempts - before)
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.hasReference(batch.directory, it) })
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.isProtected(File(it.sourcePath)) })
        f.assertSourcesUnchanged()
    }

    @Test fun missingBatchRetryRevalidatesSourceDirectoryAfterBarrier() = fixture(listOf(8)) { f ->
        val batch = f.pin()
        val marker = DurablePcmPins.referenceFile(batch.directory, batch.snapshot.objects.first())
        val chunks = File(f.stores.single(), BUFFER_CHUNKS_FOLDER_NAME)
        val saved = File(f.stores.single(), "held-original-chunks")
        assertTrue(marker.delete())
        var moved = false
        var primaryFailure: Throwable? = null
        try {
            assertThrows(IOException::class.java) {
                DurablePcmPins.release(batch.directory, batch.snapshot.objects, syncDirectory = {
                    forceRecordingDirectoryDurable(it)
                    Files.move(chunks.toPath(), saved.toPath())
                    moved = true
                    assertTrue(chunks.mkdir())
                })
            }
            assertTrue("Changed source authority must not retire absence ownership",
                batch.snapshot.objects.all { DurablePcmPins.hasReference(batch.directory, it) })
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            try {
                if (moved) {
                    if (chunks.exists()) check(chunks.delete())
                    Files.move(saved.toPath(), chunks.toPath())
                    forceRecordingDirectoryDurable(f.stores.single())
                }
            } catch (cleanup: Throwable) {
                val primary = primaryFailure
                if (primary == null) throw cleanup
                if (primary !== cleanup) primary.addSuppressed(cleanup)
            }
        }
        DurablePcmPins.release(batch.directory, batch.snapshot.objects)
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.hasReference(batch.directory, it) })
        f.assertSourcesUnchanged()
    }

    @Test fun missingBatchCannotRetireWhileVerifiedDescriptorIsStillClosing() = fixture(listOf(8)) { f ->
        val batch = f.pin()
        val proof = batch.snapshot.objects.first()
        val marker = DurablePcmPins.referenceFile(batch.directory, proof)
        var closes = 0
        var descriptor: java.io.FileDescriptor? = null
        DurablePcmPins.verify(batch.directory, proof, accessCloser = { input ->
            closes++
            descriptor = input.fd
            try {
                assertTrue(input.fd.valid())
                assertFalse(Thread.holdsLock(DurablePcmPins.mutationLock))
                // Actual verification owns the hold until this terminal close returns.
                // Model out-of-band marker disappearance, not an injected hold-map entry.
                assertTrue(marker.delete())
                assertThrows(IOException::class.java) {
                    DurablePcmPins.release(batch.directory, batch.snapshot.objects)
                }
                assertTrue(batch.snapshot.objects.all { DurablePcmPins.hasReference(batch.directory, it) })
                assertTrue(batch.snapshot.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
            } finally {
                input.close()
            }
        })
        assertEquals(1, closes)
        assertFalse(checkNotNull(descriptor).valid())
        val before = JournalHostIoShadow.directorySyncAttempts
        DurablePcmPins.release(batch.directory, batch.snapshot.objects)
        assertEquals(1, JournalHostIoShadow.directorySyncAttempts - before)
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.hasReference(batch.directory, it) })
        assertTrue(batch.snapshot.objects.none { DurablePcmPins.isProtected(File(it.sourcePath)) })
        f.assertSourcesUnchanged()
    }

    private data class Batch(val directory: File, val snapshot: DurablePcmPins.Snapshot)

    private class Fixture(val root: File, counts: List<Int>) : java.io.Closeable {
        val stores = counts.indices.map { File(root, "store-$it") }
        val sourceBytes = linkedMapOf<File, ByteArray>()
        val batches = mutableListOf<Batch>()
        val range: FrozenPcmRange

        init {
            val segments = mutableListOf<PersistentAudioChunkStore.Segment>()
            for ((storeIndex, count) in counts.withIndex()) repeat(count) { index ->
                val payload = byteArrayOf(index.toByte(), storeIndex.toByte(), 17, 93)
                val checksum = CRC32().apply { update(payload) }.value.toInt()
                val file = File(stores[storeIndex], "$BUFFER_CHUNKS_FOLDER_NAME/${index + 1}")
                check(file.parentFile.isDirectory || file.parentFile.mkdirs())
                val bytes = ByteArray(16) + payload
                file.writeBytes(bytes)
                sourceBytes[file] = bytes
                val record = PersistentAudioChunkStore.ChunkRecord((index + 1).toUInt(), file,
                    PersistentAudioChunkStore.ChunkState.FINALIZED, 1_000L, 4L, 2L,
                    48_000, 1, PcmSampleFormat.PCM_16, checksum, 1L, 16L)
                val firstFrame = segments.size * 2L
                segments += PersistentAudioChunkStore.Segment(record, 0L, 2L, 16L, 4L, checksum,
                    firstFrame / 48_000.0, (firstFrame + 2) / 48_000.0, timelineStartFrame = firstFrame)
            }
            range = FrozenPcmRange(segments, emptyList(), emptyList(), 1_000L, 1_001L, segments.size * 2.0 / 48_000)
        }

        fun pin(source: FrozenPcmRange = range,
            syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable): Batch {
            val directory = File(File(root, "jobs"), UUID.randomUUID().toString())
            check(directory.mkdirs())
            var owner: Batch? = null
            DurablePcmPins.link(directory, source, syncDirectory = syncDirectory) {
                owner = Batch(directory, it).also(batches::add)
            }
            return checkNotNull(owner)
        }

        fun assertSourcesUnchanged() {
            sourceBytes.forEach { (file, bytes) -> assertArrayEquals(file.absolutePath, bytes, file.readBytes()) }
        }

        override fun close() {
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    val primary = failure
                    if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
                }
            }
            // Attempt every overlapping owner before checking protection or removing files.
            batches.forEach { batch -> cleanup { DurablePcmPins.release(batch.directory, batch.snapshot.objects) } }
            cleanup { check(sourceBytes.keys.none { DurablePcmPins.isProtected(it) }) }
            cleanup { assertSourcesUnchanged() }
            cleanup { JournalHostIoShadow.finishFixture()?.let { throw it } }
            failure?.let { throw it } // Retain root and its ownership if cleanup is uncertain.
            ServiceStateOsShadow.fixtureRoot = null
            check(root.deleteRecursively())
        }
    }

    private fun fixture(counts: List<Int>, test: (Fixture) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        JournalHostIoShadow.reset()
        val root = Files.createTempDirectory("pcm-batch-barrier").toFile().absoluteFile
        ServiceStateOsShadow.fixtureRoot = root.toPath()
        Fixture(root, counts).use(test)
    }
}

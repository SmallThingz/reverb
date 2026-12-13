package app.smallthingz.reverb

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentAudioChunkStoreRecoveryIndexTest {
    @Test fun parallelHeadersStayDistinctAcrossBatchesAndActiveTailIsReproved() = withRoot { root ->
        assertTrue(chunk(root, 0).parentFile.mkdirs())
        val expected = ByteArray(513 * 96)
        for (id in 0..512) {
            val pcm = ByteArray(96) { (id * 47 + it * 29).toByte() }
            pcm.copyInto(expected, id * pcm.size)
            val active = id == 512
            val prefix = if (active) 64 else pcm.size
            val checksum = CRC32().apply { update(pcm, 0, prefix) }.value.toInt()
            val header = ByteArray(128)
            assertTrue(CaptureWriter.encodeChunkHeader(header, id, 1000L + id, 8000, 1,
                PcmSampleFormat.PCM_16.storageCode.toInt(), false, if (active) 1 else 2,
                checksum, prefix.toLong(), prefix / 2L))
            chunk(root, id).writeBytes(header + pcm)
        }
        repeat(2) {
            open(root).use { store ->
                configure(store)
                assertEquals(513, requireNotNull(store.peekSnapshot()).chunkCount)
                assertArrayEquals(expected, readAll(store))
            }
        }
    }

    @Test
    fun noncanonicalRetirementFilenameLeavesLivePcmInTimeline() = withRoot { root ->
        val parts = seed(root)
        val marker = File(root, "retired/00")
        marker.parentFile.mkdirs()
        marker.writeText("unrecognized")
        open(root).use { recovered ->
            configure(recovered)
            assertArrayEquals(join(parts), readAll(recovered))
        }
        assertTrue(marker.isFile)
        assertTrue(preserved(root).isEmpty())
    }

    @Test
    fun indexExcludedAudio_isPreservedAndReportedWithoutResurrection() {
        for (excludedId in 0..2) withRoot { root ->
            val parts = seed(root)
            val excluded = chunk(root, excludedId)
            val originalFile = excluded.readBytes()
            assertFalse(File(root, "retired/$excludedId").exists())
            // Supply a valid, newer index that excludes an existing chunk. This is an
            // ambiguous recovery state, not a claim that healthy append creates it.
            excludeFromIndexes(root, excludedId)
            val reports = mutableListOf<String>()
            open(root) { detail ->
                // The callback must follow successful preservation, before load returns.
                assertFalse(excluded.exists())
                assertArrayEquals(originalFile, preserved(root).single().readBytes())
                reports += detail
            }.use { recovered ->
                configure(recovered)
                assertArrayEquals(join(parts.filterIndexed { id, _ -> id != excludedId }), readAll(recovered))
                assertEquals(listOf("Recovered index-excluded audio chunk $excludedId"), reports)
                assertArrayEquals(originalFile, preserved(root).single().readBytes())
            }

            // Both ordinary restart and total index loss must leave quarantined bytes out
            // of the timeline and must not report that same artifact again.
            for (loseIndexes in listOf(false, true)) {
                if (loseIndexes) deleteIndexes(root)
                open(root, reports::add).use { recovered ->
                    configure(recovered)
                    assertArrayEquals(join(parts.filterIndexed { id, _ -> id != excludedId }), readAll(recovered))
                }
                assertEquals(1, reports.size)
                assertArrayEquals(originalFile, preserved(root).single().readBytes())
            }
        }
    }

    @Test
    fun missingInteriorRows_reportOnceAndCheckpointSurvivingPcm() = withRoot { root ->
        val parts = seed(root, count = 5)
        Files.delete(chunk(root, 1).toPath())
        Files.delete(chunk(root, 3).toPath())
        val expected = parts[0] + parts[2] + parts[4]
        val reports = mutableListOf<String>()
        open(root, reports::add).use { recovered ->
            configure(recovered)
            assertArrayEquals(expected, readAll(recovered))
            // Reopen before close can write another index: startup itself must checkpoint.
            open(root, reports::add).use { restarted ->
                configure(restarted)
                assertArrayEquals(expected, readAll(restarted))
            }
        }
        assertEquals(listOf("Missing indexed audio chunks between recovered chunks: 2"), reports)
    }

    @Test
    fun malformedAndMarkedInteriorRows_doNotAddMissingChunkIncident() = withRoot { root ->
        val parts = seed(root, count = 4)
        chunk(root, 1).writeBytes(byteArrayOf(1))
        Files.delete(chunk(root, 2).toPath())
        val marker = File(root, "retired/2")
        marker.parentFile.mkdirs()
        marker.writeText("legacy or damaged marker")
        val reports = mutableListOf<String>()
        open(root, reports::add).use { recovered ->
            configure(recovered)
            assertArrayEquals(parts[0] + parts[3], readAll(recovered))
        }
        assertFalse(marker.exists())
        assertEquals(listOf("Recovered malformed audio chunk 1"), reports)
    }

    @Test
    fun incrementalClear_missingIndexedPrefixIsExpectedAndNotReported() = withRoot { root ->
        val parts = seed(root)
        val reports = mutableListOf<String>()
        val interrupted = open(root, reports::add)
        configure(interrupted)
        val oldIndexes = indexes(root).associate { it.name to it.readBytes() }
        val step = interrupted.clearOneChunk()
        assertFalse(step.complete)
        assertEquals(parts.first().size.toLong(), step.removedPayloadBytes)
        assertFalse(chunk(root, 0).exists())
        assertFalse(File(root, "retired/0").exists())
        oldIndexes.forEach { (name, bytes) -> assertArrayEquals(bytes, File(root, name).readBytes()) }

        // Do not close/checkpoint the interrupted store: Clear has legitimately removed
        // both bytes and marker, while the still-valid index continues to name that chunk.
        open(root, reports::add).use { recovered ->
            configure(recovered)
            assertArrayEquals(join(parts.drop(1)), readAll(recovered))
        }
        assertTrue(reports.isEmpty())
        assertTrue(preserved(root).isEmpty())
    }

    @Test
    fun deferredOneShotShrink_missingIndexedSuffixIsExpectedAndNotReported() = withRoot { root ->
        val parts = seed(root, overwriteOldest = false)
        val reports = mutableListOf<String>()
        val interrupted = open(root, overwriteOldest = false, onRecovery = reports::add)
        configure(interrupted)
        val oldIndexes = indexes(root).associate { it.name to it.readBytes() }
        interrupted.configure(RetentionMode.SIZE, parts.first().size.toLong(), 8_000, 1,
            deferRetentionCleanup = true)
        val step = interrupted.performRetentionMaintenanceStep()
        assertTrue(step.progressed)
        assertTrue(step.needsMore)
        assertFalse(chunk(root, 2).exists())
        assertFalse(File(root, "retired/2").exists())
        oldIndexes.forEach { (name, bytes) -> assertArrayEquals(bytes, File(root, name).readBytes()) }

        open(root, overwriteOldest = false, onRecovery = reports::add).use { recovered ->
            // Grow again to inspect exactly what survived the one completed retirement.
            configure(recovered)
            assertArrayEquals(join(parts.take(2)), readAll(recovered))
        }
        assertTrue(reports.isEmpty())
        assertTrue(preserved(root).isEmpty())
    }

    @Test
    fun clearedLeaseChunks_areNotReportedOrResurrectedWithOrWithoutIndexes() {
        for (loseIndexes in listOf(false, true)) withRoot { root ->
            val parts = seed(root)
            val reports = mutableListOf<String>()
            val interrupted = open(root, reports::add)
            configure(interrupted)
            val abandonedLease = requireNotNull(interrupted.acquireRange(0.0, interrupted.durationSeconds()))
            interrupted.clear()
            assertArrayEquals(join(parts), readStoreTestPcm16Mono8Khz(abandonedLease))
            interrupted.close()
            assertTrue(chunk(root, 0).exists())
            assertTrue(File(root, "retired/0").isFile)
            if (loseIndexes) deleteIndexes(root)

            open(root, reports::add).use { recovered ->
                configure(recovered)
                assertFalse(recovered.hasData())
            }
            assertFalse(chunk(root, 0).exists())
            assertTrue(reports.isEmpty())
            assertTrue(preserved(root).isEmpty())
            // As with real process death, the old in-memory lease must not run cleanup.
        }
    }

    @Test
    fun unindexedNewTail_isRecoveredWithoutReportingOrPreservation() = withRoot { root ->
        val parts = seed(root)
        val reports = mutableListOf<String>()
        val interrupted = open(root, reports::add)
        configure(interrupted)
        val oldIndexes = indexes(root).associate { it.name to it.readBytes() }
        val tail = ByteArray(320) { (it * 19 + 7).toByte() }
        assertEquals(tail.size, interrupted.appendCapturedAt(tail, 0, tail.size, 4_000L))
        interrupted.sealCaptureGap()
        oldIndexes.forEach { (name, bytes) -> assertArrayEquals(bytes, File(root, name).readBytes()) }
        open(root, reports::add).use { recovered ->
            configure(recovered)
            assertArrayEquals(join(parts) + tail, readAll(recovered))
        }
        assertTrue(reports.isEmpty())
        assertTrue(preserved(root).isEmpty())
    }

    @Test
    fun missingIndexedSuffixBeforeOrphanTail_isQuiet() = withRoot { root ->
        val parts = seed(root)
        val writer = open(root)
        configure(writer)
        val tail = ByteArray(320) { 73 }
        assertEquals(tail.size, writer.appendCapturedAt(tail, 0, tail.size, 4_000L))
        writer.sealCaptureGap()
        Files.delete(chunk(root, 2).toPath())
        val reports = mutableListOf<String>()
        open(root, reports::add).use { recovered ->
            configure(recovered)
            assertArrayEquals(join(parts.take(2)) + tail, readAll(recovered))
        }
        assertTrue(reports.isEmpty())
    }

    @Test
    fun olderOrTiedSecondIndexDoesNotHideTheFirstTimeline() {
        for (difference in listOf(0L, -1L)) withRoot { root ->
            val parts = seed(root)
            val first = File(root, BUFFER_INDEX_A_FILE_NAME)
            val second = File(root, BUFFER_INDEX_B_FILE_NAME)
            // Any healthy slot serves as the complete first timeline. Form an
            // older or tied competing index large enough to span several reads.
            val original = indexes(root).maxByOrNull { it.length() }!!.readBytes()
            first.writeBytes(original)
            val generation = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).getLong(8)
            val obsolete = ByteBuffer.allocate(24 + 4096 * 48 + 4).order(ByteOrder.LITTLE_ENDIAN)
            obsolete.put(original, 0, 24)
            obsolete.putLong(8, generation + difference)
            obsolete.putInt(16, 5096)
            obsolete.putInt(20, 4096)
            for (row in 0 until 4096) {
                val at = 24 + row * 48
                original.copyInto(obsolete.array(), at, 24, 72)
                obsolete.putInt(at, 1000 + row)
            }
            obsolete.putInt(obsolete.capacity() - 4, CRC32().run {
                update(obsolete.array(), 0, obsolete.capacity() - 4)
                value.toInt()
            })
            second.writeBytes(obsolete.array())

            val reports = mutableListOf<String>()
            open(root, reports::add).use { recovered ->
                configure(recovered)
                assertArrayEquals(join(parts), readAll(recovered))
            }
            assertEquals(emptyList<String>(), reports)
            assertTrue(preserved(root).isEmpty())
        }
    }

    private fun open(root: File, onRecovery: (String) -> Unit = {}) =
        open(root, overwriteOldest = true, onRecovery = onRecovery)

    private fun open(root: File, overwriteOldest: Boolean, onRecovery: (String) -> Unit) =
        PersistentAudioChunkStore(root, legacyDirectory = null, overwriteOldest = overwriteOldest,
            onUnexpectedRecovery = onRecovery)

    private fun configure(store: PersistentAudioChunkStore) =
        store.configure(RetentionMode.SIZE, 512 * 1024L, 8_000, 1)

    private fun seed(root: File, overwriteOldest: Boolean = true, count: Int = 3): List<ByteArray> {
        val parts = (0 until count).map { id -> ByteArray(320) { (it * 29 + id * 47).toByte() } }
        open(root, overwriteOldest, {}).use { store ->
            configure(store)
            parts.forEachIndexed { id, pcm ->
                assertEquals(pcm.size, store.appendCapturedAt(pcm, 0, pcm.size, (id + 1) * 1_000L))
                store.sealActiveChunk()
            }
        }
        assertTrue(parts.indices.all { chunk(root, it).isFile })
        return parts
    }

    private fun excludeFromIndexes(root: File, id: Int) {
        for (file in indexes(root)) {
            val original = file.readBytes()
            val input = ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(3, input.getInt(20))
            val records = (0 until 3).filter { input.getInt(24 + it * 48) != id }
            assertEquals(2, records.size)
            val edited = ByteArray(24 + records.size * 48 + 4)
            original.copyInto(edited, endIndex = 24)
            records.forEachIndexed { position, old ->
                original.copyInto(edited, 24 + position * 48, 24 + old * 48, 24 + (old + 1) * 48)
            }
            val output = ByteBuffer.wrap(edited).order(ByteOrder.LITTLE_ENDIAN)
            output.putInt(20, records.size)
            val crc = CRC32().apply { update(edited, 0, edited.size - 4) }
            output.putInt(edited.size - 4, crc.value.toInt())
            file.writeBytes(edited)
        }
    }

    private fun indexes(root: File) = listOf(BUFFER_INDEX_A_FILE_NAME, BUFFER_INDEX_B_FILE_NAME)
        .map { File(root, it) }.filter { it.isFile }

    private fun deleteIndexes(root: File) = indexes(root).forEach { Files.delete(it.toPath()) }
    private fun chunk(root: File, id: Int) = File(File(root, BUFFER_CHUNKS_FOLDER_NAME), id.toString())
    private fun preserved(root: File) = File(root, "preserved").listFiles().orEmpty().toList()
    private fun join(parts: List<ByteArray>) = parts.fold(byteArrayOf()) { result, part -> result + part }
    private fun readAll(store: PersistentAudioChunkStore) =
        requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use(::readStoreTestPcm16Mono8Khz)

    private inline fun withRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("store-recovery-index-").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }
}
